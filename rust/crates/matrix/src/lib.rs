//! Matrix backend: matrix-sdk + matrix-sdk-ui behind the [`Network`] trait.
//!
//! - [`MatrixContext`] holds what every Matrix client needs and restores saved accounts
//!   ([`Backend`]).
//! - [`MatrixNetwork`] is a live, signed-in account: the sync service plus background tasks that
//!   mirror the room list into [`ChatSummary`] rows, index messages for search and keep the
//!   session file up to date.
//!
//! Each account's directory holds the sealed `session.bin`, the SDK's encrypted store in `store/`
//! and the message search index `search.db` (see [`index`]).

// matrix-sdk's HTTP futures are deeply nested; proving they are `Send` needs a deeper limit
// (like estuary-core, and matrix-sdk's own FFI crate).
#![recursion_limit = "256"]

mod address;
pub mod calls;
mod catch_up;
mod convert;
mod extras;
mod forward;
mod index;
pub mod keys;
mod leave_space;
mod lists;
pub mod login;
mod mentions;
mod message_info;
mod notification_settings;
mod notify;
mod outgoing;
mod packs;
mod people;
mod pins;
mod private_reply;
pub mod qr_login;
mod reads;
pub mod references;
mod session;
pub mod sessions;
mod settings;
mod space;
mod subscriptions;
mod timeline;
mod trust;
pub mod widgets;

use std::{path::Path, pin::pin, sync::Arc, time::Duration};

use async_trait::async_trait;
use futures_util::{StreamExt, stream::BoxStream};
use matrix_sdk::{
    Client, ClientBuildError, ClientBuilder, Room, RoomState, SessionChange, SqliteStoreConfig,
    encryption::{BackupDownloadStrategy, EncryptionSettings, verification::VerificationRequest},
    ruma::{
        RoomId, UserId, api::error::ErrorKind,
        events::key::verification::request::ToDeviceKeyVerificationRequestEvent,
        profile::DisplayName,
    },
    sliding_sync::VersionBuilder,
};
use matrix_sdk_ui::{
    eyeball_im::{Vector, VectorDiff},
    room_list_service::{RoomListItem, RoomListService, filters},
    spaces::{SpaceFilter, SpaceService},
    sync_service::{self, SyncService},
    timeline::{LatestEventValue, LatestEventValueLocalState, RoomExt},
};
use tokio::sync::{
    broadcast::{self, error::RecvError},
    watch,
};
use tracing::{debug, info, warn};

pub use self::trust::FollowedVerification;
use self::{
    address::ChatAddress,
    index::MessageIndex,
    session::{SavedAuth, SavedSession, SessionFile, SlidingSyncFlavor},
};
use estuary_base::networks::{Network, NetworkSpace, NetworkSpaceView, NetworkTimeline};
use estuary_base::{
    accounts::{AccountHandle, AccountRegistry, Backend, NewAccount},
    api::{
        OAuthClientConfig,
        types::{
            Account, AccountDetails, ChatInvite, ChatPreview, ChatRef, ChatSummary,
            ConnectionState, DirectoryPage, DirectoryRoom, EditablePack, ImagePack, NetworkKind,
            NewRoom, PersonResult, StickerSource,
        },
    },
    error::CoreError,
    runtime::{self, AbortOnDrop},
    search::{MessageMatch, MessageQuery},
    secrets::StoreKeys,
    util::watch_stream,
};

/// Connections each of a Matrix account's SQLite stores may hold open.
const SQLITE_CONNECTIONS: usize = 4;
/// Each connection's page cache, in bytes.
const SQLITE_CACHE_BYTES: u32 = 1_000_000;
/// How big a store's write-ahead log may stay after a burst, in bytes.
const SQLITE_JOURNAL_LIMIT_BYTES: u32 = 2_000_000;

/// Page size for the room list: all rooms. The inbox index pages them for the UI.
const ALL_ROOMS: usize = u32::MAX as usize;

/// Name of the SDK store directory inside an account directory.
const STORE_DIR: &str = "store";

/// Everything a Matrix client needs from the app, shared by login flows and live accounts.
pub struct MatrixContext {
    pub keys: Arc<StoreKeys>,
    pub device_display_name: String,
    pub user_agent: String,
    pub oauth: OAuthClientConfig,
}

impl MatrixContext {
    /// Builder for a client with persistent, encrypted storage in `store_dir`. Makes no network
    /// requests: the homeserver URL and sliding sync flavour are already known.
    fn client_builder(
        &self,
        homeserver_url: &str,
        sliding_sync: SlidingSyncFlavor,
        store_dir: &Path,
    ) -> ClientBuilder {
        let version = match sliding_sync {
            SlidingSyncFlavor::Stable => VersionBuilder::Stable,
            SlidingSyncFlavor::Unstable => VersionBuilder::Unstable,
        };
        Client::builder()
            .homeserver_url(homeserver_url)
            .sliding_sync_version_builder(version)
            .sqlite_store_with_config_and_cache_path(
                // The SDK's defaults are a desktop's: up to four connections per CPU core, each
                // with a 2 MB page cache, for each of the four stores (state, events, media,
                // crypto), so up to about 256 MB per account on an eight-core phone. Bounded here
                // (the core runs on four threads at most anyway).
                SqliteStoreConfig::new(store_dir)
                    .key(Some(self.keys.sqlite_key()))
                    .pool_max_size(SQLITE_CONNECTIONS)
                    .cache_size(SQLITE_CACHE_BYTES)
                    .journal_size_limit(SQLITE_JOURNAL_LIMIT_BYTES),
                None::<&Path>,
            )
            .handle_refresh_tokens()
            // Cross-signing and key backup are only set up when the user says so (the security
            // screen, shown after a sign-in too), so signing in never alters account security.
            .with_encryption_settings(EncryptionSettings {
                auto_enable_cross_signing: false,
                backup_download_strategy: BackupDownloadStrategy::AfterDecryptionFailure,
                auto_enable_backups: false,
            })
            .user_agent(&self.user_agent)
    }

    async fn open_saved(
        &self,
        saved: &SavedSession,
        account_dir: &Path,
    ) -> Result<Client, CoreError> {
        let client = self
            .client_builder(
                &saved.homeserver_url,
                saved.sliding_sync,
                &account_dir.join(&saved.store_dir),
            )
            .build()
            .await
            .map_err(map_build_error)?;
        let restored = match &saved.auth {
            SavedAuth::Password(session) => client.restore_session(session.clone()).await,
            SavedAuth::OAuth(session) => client.restore_session(session.clone()).await,
        };
        restored.map_err(|e| CoreError::authentication(e.to_string()))?;
        Ok(client)
    }

    /// Takes over a client that a login flow just signed in and adds it to the registry.
    pub async fn add_account(
        &self,
        registry: &AccountRegistry,
        client: Client,
        new: NewAccount,
    ) -> Result<Account, CoreError> {
        let saved = SavedSession::capture(&client, STORE_DIR)?;
        SessionFile::new(new.handle().dir())
            .save(&self.keys, &saved)
            .await?;
        let network = MatrixNetwork::start(client, new.handle().clone(), self.keys.clone()).await?;
        info!("signed in to Matrix");
        registry.add(new, network).await
    }
}

#[async_trait]
impl Backend for MatrixContext {
    fn kind(&self) -> NetworkKind {
        NetworkKind::Matrix
    }

    async fn restore(&self, account: AccountHandle) -> Result<Arc<dyn Network>, CoreError> {
        let saved = SessionFile::new(account.dir())
            .load(&self.keys)
            .await
            .ok_or_else(|| CoreError::storage("no readable Matrix session"))?;
        let client = self.open_saved(&saved, account.dir()).await?;
        let network = MatrixNetwork::start(client, account, self.keys.clone()).await?;
        Ok(network)
    }
}

pub(crate) fn map_build_error(error: ClientBuildError) -> CoreError {
    match &error {
        ClientBuildError::SlidingSyncVersion(_) => CoreError::unsupported(
            "this homeserver doesn't support native sliding sync (MSC4186), which Estuary needs",
        ),
        ClientBuildError::InvalidServerName | ClientBuildError::Url(_) => {
            CoreError::invalid_argument("not a valid server name or address")
        }
        ClientBuildError::SqliteStore(_) => CoreError::storage(error.to_string()),
        _ => {
            // With its causes: the outermost ("error sending request") doesn't say why.
            let reason = estuary_base::error::error_chain(&error);
            warn!("cannot reach the homeserver: {reason}");
            CoreError::network(format!("cannot reach the homeserver: {reason}"))
        }
    }
}

/// A signed-in, syncing Matrix account.
pub struct MatrixNetwork {
    handle: AccountHandle,
    client: Client,
    sync_service: Arc<SyncService>,
    /// `None` until the room list has loaded.
    chats: watch::Receiver<Option<Vec<ChatSummary>>>,
    /// `None` until the spaces have loaded.
    spaces: watch::Receiver<Option<Vec<NetworkSpace>>>,
    space_service: Arc<SpaceService>,
    /// Which spaces are the user's chat lists (kept out of spaces and chats).
    lists: Arc<lists::ListMarks>,
    index: MessageIndex,
    /// Verification requests from the user's other sessions and from other people.
    verification_requests: broadcast::Sender<VerificationRequest>,
    /// New messages to notify.
    incoming: broadcast::Sender<estuary_base::api::types::IncomingMessage>,
    /// New reactions to the user's messages, to notify.
    reactions: broadcast::Sender<estuary_base::api::types::IncomingReaction>,
    /// Messages redacted, for their notifications to go.
    removed: broadcast::Sender<estuary_base::api::types::RemovedMessage>,
    /// Calls others start, to ring or notify.
    calls: broadcast::Sender<estuary_base::api::types::IncomingCall>,
    /// Rooms with a call going on.
    active_calls: watch::Receiver<Vec<String>>,
    /// Who's typing in each room (sync's typing events), for the chat list.
    typing: broadcast::Sender<(String, Vec<String>)>,
    /// Chats read here, shown as read before the server confirms.
    reads: Arc<reads::Reads>,
    /// Names of people the store doesn't know, looked up on the server.
    people: Arc<people::People>,
    account: watch::Receiver<Account>,
    /// Rooms with an open timeline, subscribed in sliding sync (for their pinned messages).
    subscriptions: Arc<subscriptions::RoomSubscriptions>,
    /// The account's push rules for the notification settings screen, made on first use.
    push_settings: tokio::sync::OnceCell<matrix_sdk::notification_settings::NotificationSettings>,
    _tasks: Vec<AbortOnDrop<()>>,
}

/// Events kept off a timeline even though the app doesn't know them: their senders' own
/// bookkeeping (call keys and members, bridges' delivery reports and markers, the data of
/// widgets such as Nordeck's and Estuary's own), not messages. What types start with; the app's
/// setting begins with the same ones (`AppPrefs.DEFAULT_HIDDEN_TYPES`).
const UNSHOWN_TYPES: [&str; 9] = [
    "io.element.call.",
    "org.matrix.msc4143.",
    "org.matrix.msc3401.call",
    "m.rtc.",
    "m.call.",
    "com.beeper.message_send_status",
    "fi.mau.dummy.",
    "net.nordeck.",
    "chat.estuary.widget.",
];

/// The types the user keeps off timelines instead of [`UNSHOWN_TYPES`] (Settings), once the app
/// has said ([`set_hidden_types`]).
static HIDDEN_TYPES: std::sync::RwLock<Option<Vec<String>>> = std::sync::RwLock::new(None);

/// Keeps events whose type starts with one of `types` off the timelines opened from now on, in
/// place of the default ones.
pub fn set_hidden_types(types: Vec<String>) {
    let types = types.into_iter().filter(|kind| !kind.trim().is_empty()).collect();
    *HIDDEN_TYPES.write().unwrap_or_else(std::sync::PoisonError::into_inner) = Some(types);
}

/// Whether the user (or the defaults) keep message events of this type off timelines.
fn is_hidden_type(event_type: &str) -> bool {
    match &*HIDDEN_TYPES.read().unwrap_or_else(std::sync::PoisonError::into_inner) {
        Some(types) => types.iter().any(|hidden| event_type.starts_with(hidden.as_str())),
        None => UNSHOWN_TYPES.iter().any(|hidden| event_type.starts_with(hidden)),
    }
}

/// Now, in Unix milliseconds.
fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX))
}

/// What a timeline shows: what the SDK shows by default, and also messages of a type it doesn't
/// know (shown by their fallback text) and events it doesn't know (shown as unsupported, which
/// the app can hide), so nobody's message goes missing without a trace.
fn shown_event(
    event: &matrix_sdk::ruma::events::AnySyncTimelineEvent,
    rules: &matrix_sdk::ruma::room_version_rules::RoomVersionRules,
) -> bool {
    use matrix_sdk::ruma::events::{
        AnyMessageLikeEventContent, AnySyncTimelineEvent,
        room::message::{MessageType, Relation},
    };
    // Call membership is state (one per member's device, renewed while they're in the call),
    // which the SDK shows like any unknown state change: "org.matrix.msc3401.call.member
    // changed", over and over. Message events of these kinds are matched below; "call started"
    // notices (m.rtc.notification) are messages the SDK shows and stay.
    if let AnySyncTimelineEvent::State(state) = event {
        let event_type = state.event_type().to_string();
        if UNSHOWN_TYPES.iter().any(|unshown| event_type.starts_with(unshown)) {
            return false;
        }
    }
    if matrix_sdk_ui::timeline::default_event_filter(event, rules) {
        return true;
    }
    let AnySyncTimelineEvent::MessageLike(event) = event else {
        return false;
    };
    match event.original_content() {
        Some(AnyMessageLikeEventContent::RoomMessage(content)) => {
            matches!(content.msgtype, MessageType::_Custom(_))
                && !matches!(content.relates_to, Some(Relation::Replacement(_)))
        }
        Some(AnyMessageLikeEventContent::_Custom { .. }) => {
            !is_hidden_type(&event.event_type().to_string())
        }
        _ => false,
    }
}

impl MatrixNetwork {
    async fn start(
        client: Client,
        handle: AccountHandle,
        keys: Arc<StoreKeys>,
    ) -> Result<Arc<Self>, CoreError> {
        let sync_service = SyncService::builder(client.clone())
            .with_offline_mode()
            .build()
            .await
            .map_err(|e| CoreError::network(format!("cannot set up sync: {e}")))?;
        let sync_service = Arc::new(sync_service);
        let index = MessageIndex::open(handle.dir().join(index::SEARCH_DB)).await?;
        let space_service = Arc::new(SpaceService::new(client.clone()).await);
        let lists = lists::ListMarks::load(&client).await;

        // Another session of the user asks to verify this one (e.g. "verify this session"), or
        // another person asks to verify the user (see `trust`).
        let (verification_requests, _) = broadcast::channel(8);
        trust::forward_incoming(&client, verification_requests.clone());
        let requests = verification_requests.clone();
        client.add_event_handler(
            move |event: ToDeviceKeyVerificationRequestEvent, client: Client| {
                let requests = requests.clone();
                async move {
                    if client.user_id() != Some(&*event.sender) {
                        return;
                    }
                    if let Some(request) = client
                        .encryption()
                        .get_verification_request(&event.sender, &event.content.transaction_id)
                        .await
                    {
                        let _ = requests.send(request);
                    }
                }
            },
        );

        // Who's typing in every room the sync covers, by name (the others, a few at most).
        let (typing, _) = broadcast::channel(32);
        let typing_tx = typing.clone();
        client.add_event_handler(
            move |event: matrix_sdk::ruma::events::typing::SyncTypingEvent,
                  room: Room,
                  client: Client| {
                let typing = typing_tx.clone();
                async move {
                    // Nobody showing typing (no chat list or chat open): no member look-ups.
                    if typing.receiver_count() == 0 {
                        return;
                    }
                    let own = client.user_id().map(ToOwned::to_owned);
                    let mut names = Vec::new();
                    let others = event
                        .content
                        .user_ids
                        .iter()
                        .filter(|user| Some(*user) != own.as_ref());
                    for user in others.take(3) {
                        let name = match room.get_member_no_sync(user).await {
                            Ok(Some(member)) => member.display_name().map(ToOwned::to_owned),
                            _ => None,
                        };
                        names.push(name.unwrap_or_else(|| user.localpart().to_owned()));
                    }
                    let _ = typing.send((room.room_id().to_string(), names));
                }
            },
        );

        // Messages redacted in any room the sync covers, so their notifications can go.
        let (removed, _) = broadcast::channel(32);
        let removed_tx = removed.clone();
        let removed_account = handle.id().to_string();
        client.add_event_handler(
            move |event: matrix_sdk::ruma::events::room::redaction::OriginalSyncRoomRedactionEvent,
                  room: Room| {
                let removed = removed_tx.clone();
                let account_id = removed_account.clone();
                async move {
                    if removed.receiver_count() == 0 {
                        return;
                    }
                    let Some(target) = event.redacts.or(event.content.redacts) else {
                        return;
                    };
                    let _ = removed.send(estuary_base::api::types::RemovedMessage {
                        chat: estuary_base::api::types::ChatRef {
                            account_id,
                            network: estuary_base::api::types::NetworkKind::Matrix,
                            id: room.room_id().to_string(),
                        },
                        event_id: target.to_string(),
                    });
                }
            },
        );

        // Widget events of every room the sync covers, for the chats' Widgets.
        widgets::keep_live(&client);

        let (chats_tx, chats) = watch::channel(None);
        let (spaces_tx, spaces) = watch::channel(None);
        let (account_tx, account) = watch::channel(describe_account(&client, &handle));
        let (incoming, _) = broadcast::channel(64);
        let (reactions, _) = broadcast::channel(32);
        let (calls, _) = broadcast::channel(8);
        let (active_calls_tx, active_calls) = watch::channel(Vec::new());
        let reads = Arc::new(reads::Reads::default());
        let people = people::People::new();
        let subscriptions = subscriptions::RoomSubscriptions::new(sync_service.room_list_service());
        let tasks = vec![
            runtime::spawn_guarded(catch_up::find_missing_rooms(
                client.clone(),
                sync_service.clone(),
                subscriptions.clone(),
            )),
            runtime::spawn_guarded(mirror_spaces(
                space_service.clone(),
                client.clone(),
                lists.clone(),
                spaces_tx,
            )),
            runtime::spawn_guarded(
                lists
                    .clone()
                    .check_new_spaces(client.clone(), space_service.clone()),
            ),
            runtime::spawn_guarded(mirror_room_list(
                sync_service.room_list_service(),
                handle.id().clone(),
                chats_tx,
                reads.clone(),
                people.clone(),
                lists.clone(),
            )),
            runtime::spawn_guarded({
                let (reads, client, index) = (reads.clone(), client.clone(), index.clone());
                async move { reads.resend(client, index).await }
            }),
            runtime::spawn_guarded({
                let (reads, index) = (reads.clone(), index.clone());
                async move { reads.load_prefs(&index).await }
            }),
            runtime::spawn_guarded(index::run(client.clone(), index.clone())),
            runtime::spawn_guarded(notify::run(
                client.clone(),
                handle.id().clone(),
                index.clone(),
                people.clone(),
                incoming.clone(),
                reactions.clone(),
                calls.clone(),
            )),
            runtime::spawn_guarded(calls::watch_active_calls(client.clone(), active_calls_tx)),
            runtime::spawn_guarded(supervise_sync(sync_service.clone(), account_tx)),
            runtime::spawn_guarded(watch_session(client.clone(), handle.clone(), keys)),
        ];
        sync_service.start().await;

        Ok(Arc::new(Self {
            subscriptions,
            push_settings: tokio::sync::OnceCell::new(),
            handle,
            client,
            sync_service,
            chats,
            spaces,
            space_service,
            lists,
            index,
            verification_requests,
            incoming,
            reactions,
            removed,
            calls,
            active_calls,
            typing,
            reads,
            people,
            account,
            _tasks: tasks,
        }))
    }
}

fn describe_account(client: &Client, handle: &AccountHandle) -> Account {
    Account {
        id: handle.id().to_string(),
        network: NetworkKind::Matrix,
        user_id: client
            .user_id()
            .map(ToString::to_string)
            .unwrap_or_default(),
        display_name: None,
        connection: ConnectionState::Connecting,
        details: AccountDetails::Matrix {
            device_id: client
                .device_id()
                .map(ToString::to_string)
                .unwrap_or_default(),
            homeserver_url: client.homeserver().to_string(),
        },
    }
}

#[async_trait]
impl Network for MatrixNetwork {
    fn id(&self) -> &Arc<str> {
        self.handle.id()
    }

    fn kind(&self) -> NetworkKind {
        NetworkKind::Matrix
    }

    fn as_any(&self) -> &dyn std::any::Any {
        self
    }

    fn account(&self) -> watch::Receiver<Account> {
        self.account.clone()
    }

    fn incoming(&self) -> BoxStream<'static, estuary_base::api::types::IncomingMessage> {
        estuary_base::util::broadcast_stream(self.incoming.subscribe())
    }

    fn incoming_reactions(&self) -> BoxStream<'static, estuary_base::api::types::IncomingReaction> {
        estuary_base::util::broadcast_stream(self.reactions.subscribe())
    }

    fn removed_messages(&self) -> BoxStream<'static, estuary_base::api::types::RemovedMessage> {
        estuary_base::util::broadcast_stream(self.removed.subscribe())
    }

    /// Pushers: the homeserver calls the push gateway with only room and event ids
    /// (`event_id_only`); the phone then fetches the message itself. Each account appends its
    /// pusher, so accounts sharing the device's push address don't replace each other's.
    async fn set_push(
        &self,
        target: Option<estuary_base::api::types::PushTarget>,
        replaces: Vec<String>,
    ) -> Result<(), CoreError> {
        use matrix_sdk::ruma::{
            api::client::push::{PusherIds, PusherInit, PusherKind, get_pushers},
            push::{HttpPusherData, PushFormat},
        };
        if !replaces.is_empty() {
            let existing = self
                .client
                .send(get_pushers::v3::Request::new())
                .await
                .map_err(|e| CoreError::network(format!("cannot read the push settings: {e}")))?;
            // These are the whole account's: the other devices' stay.
            let current = target.as_ref().map(|target| target.pushkey.as_str());
            for pusher in existing.pushers {
                if is_replaced(&pusher.ids.pushkey, &replaces, current) {
                    self.client
                        .pusher()
                        .delete(pusher.ids.clone())
                        .await
                        .map_err(|e| {
                            CoreError::network(format!("cannot remove an old push setting: {e}"))
                        })?;
                }
            }
        }
        if let Some(target) = target {
            let mut data = HttpPusherData::new(target.gateway_url);
            data.format = Some(PushFormat::EventIdOnly);
            let pusher = PusherInit {
                ids: PusherIds::new(target.pushkey, target.app_id),
                kind: PusherKind::Http(data),
                app_display_name: "Estuary".to_owned(),
                device_display_name: target.device_name,
                profile_tag: None,
                lang: "en".to_owned(),
            };
            self.client
                .pusher()
                .set(pusher.into(), true)
                .await
                .map_err(|e| CoreError::network(format!("cannot turn on push: {e}")))?;
        }
        Ok(())
    }

    fn incoming_calls(&self) -> BoxStream<'static, estuary_base::api::types::IncomingCall> {
        estuary_base::util::broadcast_stream(self.calls.subscribe())
    }

    fn active_calls(&self) -> BoxStream<'static, Vec<String>> {
        watch_stream(self.active_calls.clone())
    }

    fn chat_typing(&self) -> BoxStream<'static, (String, Vec<String>)> {
        estuary_base::util::broadcast_stream(self.typing.subscribe())
    }

    /// Rooms (not direct chats or spaces) both are in. The server says, where it can
    /// (`/v1/mutual_rooms`, Matrix 1.19, or MSC2666's unstable path); else the members the store
    /// knows, where a big room whose members haven't loaded may miss the person.
    async fn common_chats(&self, user_id: &str) -> Result<Vec<String>, CoreError> {
        use matrix_sdk::ruma::{UserId, events::room::member::MembershipState};
        let user = UserId::parse(user_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad user id: {e}")))?;
        let shared = match mutual_rooms(&self.client, &user).await {
            Some(ids) => ids,
            None => {
                let mut found = Vec::new();
                for room in self.client.joined_rooms() {
                    if let Ok(Some(member)) = room.get_member_no_sync(&user).await
                        && *member.membership() == MembershipState::Join
                    {
                        found.push(room.room_id().to_owned());
                    }
                }
                found
            }
        };
        let mut chats = Vec::new();
        for id in shared {
            let Some(room) = self.client.get_room(&id) else {
                continue;
            };
            if room.is_space() || room.is_direct().await.unwrap_or(false) {
                continue;
            }
            chats.push(id.to_string());
        }
        Ok(chats)
    }

    async fn load_media(&self, source: &str) -> Result<Vec<u8>, CoreError> {
        use matrix_sdk::{
            media::{MediaFormat, MediaRequestParameters, MediaThumbnailSettings},
            ruma::{UInt, events::room::MediaSource},
        };
        let (json, thumbnail) = match source.strip_prefix(convert::THUMBNAIL) {
            Some(rest) => (rest, true),
            None => (source, false),
        };
        let source: MediaSource = serde_json::from_str(json)
            .map_err(|e| CoreError::invalid_argument(format!("bad media source: {e}")))?;
        let format = if thumbnail {
            MediaFormat::Thumbnail(MediaThumbnailSettings::new(
                UInt::from(800u32),
                UInt::from(800u32),
            ))
        } else {
            MediaFormat::File
        };
        // Our own file cache keeps it; the SDK's media store would only hold a second copy.
        self.client
            .media()
            .get_media_content(&MediaRequestParameters { source, format }, false)
            .await
            .map_err(|e| CoreError::network(format!("cannot download the file: {e}")))
    }

    async fn load_avatar(&self, avatar: &str) -> Result<Option<Vec<u8>>, CoreError> {
        use matrix_sdk::{
            media::{MediaFormat, MediaRequestParameters, MediaThumbnailSettings},
            ruma::{OwnedMxcUri, UInt, events::room::MediaSource, media::Method},
        };
        let request = MediaRequestParameters {
            source: MediaSource::Plain(OwnedMxcUri::from(avatar)),
            format: MediaFormat::Thumbnail(MediaThumbnailSettings {
                method: Method::Crop,
                width: UInt::from(192u32),
                height: UInt::from(192u32),
                animated: false,
            }),
        };
        self.picture(&request, false).await
    }

    async fn load_full_avatar(&self, avatar: &str) -> Result<Option<Vec<u8>>, CoreError> {
        use matrix_sdk::{
            media::{MediaFormat, MediaRequestParameters},
            ruma::{OwnedMxcUri, events::room::MediaSource},
        };
        let request = MediaRequestParameters {
            source: MediaSource::Plain(OwnedMxcUri::from(avatar)),
            format: MediaFormat::File,
        };
        self.picture(&request, true).await
    }

    async fn chat_details(
        &self,
        chat_id: &str,
    ) -> Result<estuary_base::api::types::ChatDetails, CoreError> {
        settings::details(&self.client, &self.room(chat_id)?, self.handle.id()).await
    }

    async fn chat_members(
        &self,
        chat_id: &str,
    ) -> Result<Vec<estuary_base::api::types::ChatMember>, CoreError> {
        settings::members(&self.client, &self.room(chat_id)?).await
    }

    async fn change_chat(
        &self,
        chat_id: &str,
        change: estuary_base::api::types::ChatChange,
    ) -> Result<(), CoreError> {
        settings::change(&self.client, &self.room(chat_id)?, change).await
    }

    async fn member_action(
        &self,
        chat_id: &str,
        user_id: &str,
        action: estuary_base::api::types::MemberAction,
    ) -> Result<(), CoreError> {
        settings::member_action(&self.room(chat_id)?, user_id, action).await
    }

    async fn invite(&self, chat_id: &str, user_ids: Vec<String>) -> Result<(), CoreError> {
        settings::invite(&self.room(chat_id)?, user_ids).await
    }

    async fn leave(&self, chat_id: &str) -> Result<(), CoreError> {
        self.room(chat_id)?
            .leave()
            .await
            .map_err(|e| CoreError::network(format!("cannot leave: {e}")))
    }

    async fn invite_link(&self, chat_id: &str, _reset: bool) -> Result<String, CoreError> {
        Ok(settings::invite_link(&self.room(chat_id)?))
    }

    async fn block(&self, user_id: &str, blocked: bool) -> Result<(), CoreError> {
        settings::block(&self.client, user_id, blocked).await
    }

    async fn blocked(&self) -> Result<Vec<estuary_base::api::types::BlockedPerson>, CoreError> {
        extras::blocked(&self.client).await
    }

    async fn user_info(
        &self,
        chat_id: &str,
        user_id: &str,
    ) -> Result<estuary_base::api::types::UserInfo, CoreError> {
        extras::user_info(&self.room(chat_id)?, user_id).await
    }

    async fn set_marked_unread(&self, chat_id: &str, unread: bool) -> Result<(), CoreError> {
        self.room(chat_id)?
            .set_unread_flag(unread)
            .await
            .map_err(|e| CoreError::network(format!("cannot mark it: {e}")))
    }

    async fn mark_chat_read(&self, chat_id: &str) -> Result<(), CoreError> {
        let room = self.room(chat_id)?;
        let id = room.room_id().to_owned();
        // Read at once in the inbox, up to the message it shows (whose server's clock may be
        // ahead of ours); the receipt follows, and is kept if it can't go now.
        let shown = latest_preview(&room, None).await.1.unwrap_or(0);
        self.reads.mark(id.clone(), now_ms().max(shown), None);
        let reads = self.reads.clone();
        runtime::handle().spawn(async move {
            match catch_up::newest_event(&room).await {
                Some((event, at)) => {
                    reads.mark(id, now_ms().max(shown).max(at), Some(event.clone()));
                    reads.send(&room, event).await;
                }
                // Nothing to send a receipt for: only the mark goes.
                None => {
                    if let Err(e) = room.set_unread_flag(false).await {
                        debug!("cannot clear a chat's unread mark: {e}");
                    }
                }
            }
        });
        Ok(())
    }

    async fn prefs(&self) -> Result<estuary_base::api::types::AccountPrefs, CoreError> {
        Ok(self.reads.prefs())
    }

    async fn set_prefs(
        &self,
        prefs: estuary_base::api::types::AccountPrefs,
    ) -> Result<(), CoreError> {
        self.reads.save_prefs(&self.index, prefs).await
    }

    async fn gallery(
        &self,
        chat_id: &str,
        kind: estuary_base::api::types::GalleryKind,
        from: Option<String>,
        limit: u32,
    ) -> Result<estuary_base::api::types::GalleryPage, CoreError> {
        extras::gallery(&self.room(chat_id)?, kind, from, limit).await
    }

    async fn thread_list(
        &self,
        chat_id: &str,
        from: Option<String>,
    ) -> Result<estuary_base::api::types::ThreadPage, CoreError> {
        extras::thread_list(&self.room(chat_id)?, from).await
    }

    async fn link_preview(
        &self,
        chat_id: &str,
        url: &str,
        allow_encrypted: bool,
    ) -> Result<Option<estuary_base::api::types::LinkPreview>, CoreError> {
        extras::link_preview(&self.room(chat_id)?, url, allow_encrypted).await
    }

    async fn start_live_location(
        &self,
        chat_id: &str,
        duration_ms: u64,
        description: Option<String>,
    ) -> Result<(), CoreError> {
        extras::start_live_location(&self.room(chat_id)?, duration_ms, description).await
    }

    async fn update_live_location(
        &self,
        chat_id: &str,
        latitude: f64,
        longitude: f64,
    ) -> Result<(), CoreError> {
        extras::update_live_location(&self.room(chat_id)?, latitude, longitude).await
    }

    async fn stop_live_location(&self, chat_id: &str) -> Result<(), CoreError> {
        extras::stop_live_location(&self.room(chat_id)?).await
    }

    async fn report(
        &self,
        chat_id: &str,
        event_id: Option<String>,
        reason: String,
    ) -> Result<(), CoreError> {
        settings::report(&self.room(chat_id)?, event_id, reason).await
    }

    async fn own_profile(&self) -> Result<estuary_base::api::types::OwnProfile, CoreError> {
        settings::own_profile(&self.client).await
    }

    async fn set_own_profile(
        &self,
        name: Option<String>,
        avatar: Option<String>,
        about: Option<String>,
    ) -> Result<(), CoreError> {
        settings::set_own_profile(&self.client, name, avatar, about).await
    }

    async fn is_muted(&self, chat_id: &str) -> Result<bool, CoreError> {
        let room = self.room(chat_id)?;
        Ok(matches!(
            room.notification_mode().await,
            Some(matrix_sdk::notification_settings::RoomNotificationMode::Mute)
        ))
    }

    async fn set_muted(&self, chat_id: &str, muted: bool) -> Result<(), CoreError> {
        let room = self.room(chat_id)?;
        let settings = self.client.notification_settings().await;
        let result = if muted {
            settings
                .set_room_notification_mode(
                    room.room_id(),
                    matrix_sdk::notification_settings::RoomNotificationMode::Mute,
                )
                .await
        } else {
            let encrypted = room
                .latest_encryption_state()
                .await
                .is_ok_and(|s| s.is_encrypted());
            settings
                .unmute_room(
                    room.room_id(),
                    encrypted.into(),
                    (room.active_members_count() == 2).into(),
                )
                .await
        };
        result.map_err(|e| CoreError::network(format!("cannot change notifications: {e}")))
    }

    async fn reconnect(&self) {
        // A running sync may be stuck on the old network's connection until it times out:
        // restart it. Otherwise (offline, failed) start it now instead of after the backoff.
        if matches!(
            self.sync_service.state().get(),
            sync_service::State::Running
        ) {
            self.sync_service.stop().await;
        }
        self.sync_service.start().await;
    }

    async fn sign_out(&self) {
        self.sync_service.stop().await;
        if let Err(e) = self.client.logout().await {
            warn!("server-side Matrix logout failed (local data is deleted anyway): {e}");
        }
    }

    async fn shutdown(&self) {
        self.sync_service.stop().await;
    }

    fn chats(&self) -> BoxStream<'static, Vec<ChatSummary>> {
        watch_stream(self.chats.clone())
            .filter_map(|chats| async move { chats })
            .boxed()
    }

    fn spaces(&self) -> BoxStream<'static, Vec<NetworkSpace>> {
        watch_stream(self.spaces.clone())
            .filter_map(|spaces| async move { spaces })
            .boxed()
    }

    async fn search_messages(&self, query: &MessageQuery) -> Result<Vec<MessageMatch>, CoreError> {
        self.index.search(query.clone()).await
    }

    async fn open_timeline(&self, chat_id: &str) -> Result<Arc<dyn NetworkTimeline>, CoreError> {
        use matrix_sdk_ui::timeline::{RoomExt as _, TimelineFocus};
        // All events, thread replies included: the app leaves those out of the chat itself
        // (hiding them here left rooms with busy threads empty).
        let timeline = self
            .room(chat_id)?
            .timeline_builder()
            .with_focus(TimelineFocus::Live {
                hide_threaded_events: false,
            })
            .event_filter(shown_event)
            .build()
            .await
            .map_err(|e| CoreError::network(format!("cannot open timeline: {e}")))?;
        let subscription = self.subscriptions.hold(timeline.room().room_id());
        Ok(Arc::new(
            timeline::MatrixTimeline::new(
                timeline,
                self.client.user_id().map(ToOwned::to_owned),
                self.reads.clone(),
                self.people.clone(),
            )
            .holding(subscription),
        ))
    }

    async fn open_thread(
        &self,
        chat_id: &str,
        root_event_id: &str,
    ) -> Result<Arc<dyn NetworkTimeline>, CoreError> {
        use matrix_sdk_ui::timeline::{RoomExt as _, TimelineFocus};
        let thread_id = matrix_sdk::ruma::OwnedEventId::try_from(root_event_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
        let timeline = self
            .room(chat_id)?
            .timeline_builder()
            .with_focus(TimelineFocus::Thread { thread_id })
            .event_filter(shown_event)
            .build()
            .await
            .map_err(|e| CoreError::network(format!("cannot open the thread: {e}")))?;
        let subscription = self.subscriptions.hold(timeline.room().room_id());
        Ok(Arc::new(
            timeline::MatrixTimeline::new(
                timeline,
                self.client.user_id().map(ToOwned::to_owned),
                self.reads.clone(),
                self.people.clone(),
            )
            .holding(subscription),
        ))
    }

    async fn start_chat(&self, address: &str) -> Result<ChatSummary, CoreError> {
        let own_user = self.client.user_id();
        let room = match address::parse(address, own_user.map(|u| u.server_name()))? {
            ChatAddress::User(user_id) => {
                if own_user == Some(&*user_id) {
                    return Err(CoreError::invalid_argument("that's your own account"));
                }
                match self.client.get_dm_room(&user_id) {
                    Some(room) => room,
                    None => {
                        // A 404 proves the user doesn't exist; other failures (e.g. servers that
                        // restrict profile lookups) don't, so go ahead and invite.
                        if let Err(e) = self.client.account().fetch_user_profile_of(&user_id).await
                            && matches!(e.client_api_error_kind(), Some(ErrorKind::NotFound))
                        {
                            return Err(CoreError::not_found(format!("{user_id} doesn't exist")));
                        }
                        self.client
                            .create_dm(&user_id)
                            .await
                            .map_err(|e| room_error("cannot start the chat", e))?
                    }
                }
            }
            ChatAddress::Room { id, via } => {
                // A room the user is in already: just open it.
                let joined = <&RoomId>::try_from(&*id)
                    .ok()
                    .and_then(|room_id| self.client.get_room(room_id))
                    .filter(|room| room.state() == RoomState::Joined);
                match joined {
                    Some(room) => room,
                    None => self
                        .client
                        .join_room_by_id_or_alias(&id, &via)
                        .await
                        .map_err(|e| room_error(&format!("cannot join {id}"), e))?,
                }
            }
        };
        // Compute the name now; a brand-new room has no cached name until the next sync.
        let _ = room.display_name().await;
        Ok(chat_summary(&room, self.handle.id()).await)
    }

    async fn respond_to_invite(&self, chat_id: &str, accept: bool) -> Result<(), CoreError> {
        let room = self.room(chat_id)?;
        if accept {
            room.join()
                .await
                .map_err(|e| room_error("cannot accept the invitation", e))
        } else {
            room.leave()
                .await
                .map_err(|e| room_error("cannot decline the invitation", e))
        }
    }

    async fn set_favourite(&self, chat_id: &str, favourite: bool) -> Result<(), CoreError> {
        self.room(chat_id)?
            .set_is_favourite(favourite, None)
            .await
            .map_err(|e| room_error("cannot change the favourite tag", e))
    }

    async fn set_low_priority(&self, chat_id: &str, low: bool) -> Result<(), CoreError> {
        self.room(chat_id)?
            .set_is_low_priority(low, None)
            .await
            .map_err(|e| room_error("cannot change the low-priority tag", e))
    }

    async fn chat_lists(&self) -> Result<Vec<estuary_base::api::types::ChatList>, CoreError> {
        self.chat_lists_impl().await
    }

    async fn create_chat_list(&self, name: &str) -> Result<String, CoreError> {
        self.create_chat_list_impl(name).await
    }

    async fn rename_chat_list(&self, list_id: &str, name: &str) -> Result<(), CoreError> {
        self.rename_chat_list_impl(list_id, name).await
    }

    async fn delete_chat_list(&self, list_id: &str) -> Result<(), CoreError> {
        self.delete_chat_list_impl(list_id).await
    }

    async fn set_in_chat_list(
        &self,
        list_id: &str,
        chat_id: &str,
        member: bool,
    ) -> Result<(), CoreError> {
        self.set_in_chat_list_impl(list_id, chat_id, member).await
    }

    async fn open_space(&self, space_id: &str) -> Result<Arc<dyn NetworkSpaceView>, CoreError> {
        let space_id = RoomId::parse(space_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad space id {space_id}: {e}")))?;
        let view = space::MatrixSpaceView::open(
            self.client.clone(),
            &self.space_service,
            self.handle.id().clone(),
            space_id,
        )
        .await;
        Ok(view)
    }

    async fn search_people(&self, query: &str) -> Result<Vec<PersonResult>, CoreError> {
        let own = self.client.user_id().map(ToOwned::to_owned);
        let person =
            |user_id: &UserId, name: Option<String>, avatar: Option<String>| PersonResult {
                account_id: self.handle.id().to_string(),
                network: NetworkKind::Matrix,
                address: user_id.to_string(),
                display_name: name,
                avatar_url: avatar,
            };
        let mut people = Vec::new();
        // A full user ID first: directories often only know people who share a room with us.
        if query.starts_with('@')
            && let Ok(user_id) = UserId::parse(query)
            && Some(&user_id) != own.as_ref()
        {
            let name = match self.client.account().fetch_user_profile_of(&user_id).await {
                Ok(profile) => profile.get_static::<DisplayName>().ok().flatten(),
                Err(_) => None,
            };
            people.push(person(&user_id, name, None));
        }
        match self.client.search_users(query, 20).await {
            Ok(response) => {
                for user in response.results {
                    if Some(&user.user_id) == own.as_ref()
                        || people.iter().any(|p| p.address == user.user_id.as_str())
                    {
                        continue;
                    }
                    people.push(person(
                        &user.user_id,
                        user.display_name,
                        user.avatar_url.map(|url| url.to_string()),
                    ));
                }
            }
            Err(e) => warn!("Matrix user directory search failed: {e}"),
        }
        Ok(people)
    }

    async fn create_room(&self, new: NewRoom) -> Result<ChatSummary, CoreError> {
        use matrix_sdk::ruma::{
            api::client::room::{
                Visibility,
                create_room::v3::{CreationContent, Request, RoomPreset},
            },
            events::{InitialStateEvent, room::encryption::RoomEncryptionEventContent},
            room::RoomType,
            serde::Raw,
        };
        let own_server = self.client.user_id().map(|u| u.server_name().to_owned());
        let mut request = Request::new();
        request.name = Some(new.name.trim().to_owned()).filter(|name| !name.is_empty());
        request.topic = new
            .topic
            .map(|t| t.trim().to_owned())
            .filter(|t| !t.is_empty());
        for invitee in new
            .invite
            .iter()
            .map(|i| i.trim())
            .filter(|i| !i.is_empty())
        {
            match address::parse(invitee, own_server.as_deref())? {
                ChatAddress::User(user_id) => request.invite.push(user_id),
                ChatAddress::Room { .. } => {
                    return Err(CoreError::invalid_argument(format!(
                        "{invitee} isn't a person"
                    )));
                }
            }
        }
        if new.is_public {
            request.preset = Some(RoomPreset::PublicChat);
            request.visibility = Visibility::Public;
            request.room_alias_name = new
                .address
                .map(|a| a.trim().trim_start_matches('#').to_owned())
                .filter(|a| !a.is_empty());
        } else {
            // A direct chat: both are admins, and it's marked as one (`m.direct`).
            request.preset = Some(if new.is_direct {
                RoomPreset::TrustedPrivateChat
            } else {
                RoomPreset::PrivateChat
            });
            request.is_direct = new.is_direct;
            request.visibility = Visibility::Private;
            if !new.is_space && new.encrypted {
                request.initial_state = vec![
                    InitialStateEvent::with_empty_state_key(
                        RoomEncryptionEventContent::with_recommended_defaults(),
                    )
                    .to_raw_any(),
                ];
            }
        }
        if new.is_space {
            let mut content = CreationContent::new();
            content.room_type = Some(RoomType::Space);
            request.creation_content =
                Some(Raw::new(&content).map_err(|e| CoreError::invalid_argument(e.to_string()))?);
        }
        let room = self
            .client
            .create_room(request)
            .await
            .map_err(|e| room_error("cannot create the room", e))?;
        if new.is_space {
            // Not a chat list: shown as a space at once, without asking the server.
            self.lists.set(&self.client, room.room_id(), Some(false)).await;
        }
        if let Some(parent) = new.parent.as_deref()
            && let Ok(parent_id) = matrix_sdk::ruma::RoomId::parse(parent)
            && let Some(space) = self.client.get_room(&parent_id)
            && let Err(e) =
                settings::set_children(&space, &[room.room_id().to_string()], true).await
        {
            tracing::warn!("created a room but cannot add it to its space: {e}");
        }
        let _ = room.display_name().await;
        Ok(chat_summary(&room, self.handle.id()).await)
    }

    async fn search_directory(
        &self,
        term: Option<String>,
        server: Option<String>,
        since: Option<String>,
    ) -> Result<DirectoryPage, CoreError> {
        use matrix_sdk::ruma::{
            ServerName, api::client::directory::get_public_rooms_filtered::v3::Request,
            directory::Filter, room::RoomType, uint,
        };
        let server = server
            .map(|s| s.trim().to_owned())
            .filter(|s| !s.is_empty())
            .map(|s| {
                ServerName::parse(&s)
                    .map_err(|_| CoreError::invalid_argument(format!("{s} isn't a server name")))
            })
            .transpose()?;
        let mut filter = Filter::new();
        filter.generic_search_term = term.map(|t| t.trim().to_owned()).filter(|t| !t.is_empty());
        let mut request = Request::new();
        request.limit = Some(uint!(30));
        request.since = since;
        request.server = server.clone();
        request.filter = filter;
        let response = self
            .client
            .public_rooms_filtered(request)
            .await
            .map_err(|e| CoreError::network(format!("cannot search the room directory: {e}")))?;
        let listed_by = server
            .map(|s| s.to_string())
            .or_else(|| self.client.user_id().map(|u| u.server_name().to_string()))
            .unwrap_or_default();
        Ok(DirectoryPage {
            rooms: response
                .chunk
                .into_iter()
                .map(|room| DirectoryRoom {
                    id: room.room_id.to_string(),
                    alias: room.canonical_alias.map(|a| a.to_string()),
                    name: room.name,
                    topic: room.topic,
                    avatar_url: room.avatar_url.map(|url| url.to_string()),
                    member_count: room.num_joined_members.into(),
                    is_space: room.room_type == Some(RoomType::Space),
                    server: listed_by.clone(),
                    is_joined: self
                        .client
                        .get_room(&room.room_id)
                        .is_some_and(|r| r.state() == RoomState::Joined),
                })
                .collect(),
            next_batch: response.next_batch,
        })
    }
}

impl MatrixNetwork {
    /// Adds an image to the user's own sticker pack: an `mxc://` one already on the server, or a
    /// file at `path` (uploaded first). Returns its shortcode.
    pub async fn add_sticker(
        &self,
        source: StickerSource,
        name: String,
    ) -> Result<String, CoreError> {
        let (url, info) = self.upload_source(source).await?;
        extras::add_sticker(&self.client, &url, &name, Some(info)).await
    }

    /// The user's own image pack (`room_id` `None`) or a room's, to manage.
    pub async fn image_pack(&self, room_id: Option<String>) -> Result<EditablePack, CoreError> {
        match room_id {
            Some(id) => packs::editable(&self.client, packs::Target::Room(&self.room(&id)?)).await,
            None => packs::editable(&self.client, packs::Target::Own).await,
        }
    }

    /// Adds a picture to the user's own pack or room `room_id`'s, as an emoji and/or a sticker.
    pub async fn image_pack_add(
        &self,
        room_id: Option<String>,
        source: StickerSource,
        name: String,
        emoji: bool,
        sticker: bool,
    ) -> Result<String, CoreError> {
        let (url, info) = self.upload_source(source).await?;
        let room = room_id.map(|id| self.room(&id)).transpose()?;
        let target = room.as_ref().map_or(packs::Target::Own, packs::Target::Room);
        packs::add(&self.client, target, &url, &name, Some(info), emoji, sticker).await
    }

    /// Renames picture `shortcode` of a pack and sets what it's used as.
    pub async fn image_pack_edit(
        &self,
        room_id: Option<String>,
        shortcode: String,
        name: String,
        emoji: bool,
        sticker: bool,
    ) -> Result<(), CoreError> {
        let room = room_id.map(|id| self.room(&id)).transpose()?;
        let target = room.as_ref().map_or(packs::Target::Own, packs::Target::Room);
        packs::edit(&self.client, target, &shortcode, &name, emoji, sticker).await
    }

    /// Takes picture `shortcode` out of a pack.
    pub async fn image_pack_remove(&self, room_id: Option<String>, shortcode: String) -> Result<(), CoreError> {
        let room = room_id.map(|id| self.room(&id)).transpose()?;
        let target = room.as_ref().map_or(packs::Target::Own, packs::Target::Room);
        packs::remove(&self.client, target, &shortcode).await
    }

    /// Names a pack.
    pub async fn image_pack_rename(&self, room_id: Option<String>, name: String) -> Result<(), CoreError> {
        let room = room_id.map(|id| self.room(&id)).transpose()?;
        let target = room.as_ref().map_or(packs::Target::Own, packs::Target::Room);
        packs::rename(&self.client, target, &name).await
    }

    /// Uses (or stops using) room `room_id`'s pack in every chat.
    pub async fn image_pack_use_everywhere(&self, room_id: String, on: bool) -> Result<(), CoreError> {
        let room = RoomId::parse(&room_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad room id {room_id}: {e}")))?;
        packs::use_everywhere(&self.client, &room, on).await
    }

    /// The packs of rooms the user uses in every chat (each pack's id is its room's).
    pub async fn image_packs_used_everywhere(&self) -> Result<Vec<ImagePack>, CoreError> {
        packs::used_everywhere(&self.client).await
    }

    /// `source` on the server: its `mxc://` URL and image info.
    async fn upload_source(&self, source: StickerSource) -> Result<(String, serde_json::Value), CoreError> {
        Ok(match source {
            StickerSource::Mxc {
                url,
                mimetype,
                width,
                height,
                size,
            } => (
                url,
                serde_json::json!({ "mimetype": mimetype, "w": width, "h": height, "size": size }),
            ),
            StickerSource::File {
                path,
                mimetype,
                width,
                height,
            } => {
                let bytes = tokio::fs::read(&path)
                    .await
                    .map_err(|e| CoreError::storage(format!("cannot read the picture: {e}")))?;
                let mime: mime::Mime = mimetype.parse().unwrap_or(mime::IMAGE_PNG);
                let size = bytes.len();
                let uploaded = self
                    .client
                    .media()
                    .upload(&mime, bytes, None)
                    .await
                    .map_err(|e| CoreError::network(format!("cannot upload the sticker: {e}")))?;
                (
                    uploaded.content_uri.to_string(),
                    serde_json::json!({ "mimetype": mimetype, "w": width, "h": height, "size": size }),
                )
            }
        })
    }

    pub fn client(&self) -> &Client {
        &self.client
    }

    /// Verification requests from the user's other sessions and from other people, from now
    /// on.
    pub fn verification_requests(&self) -> broadcast::Receiver<VerificationRequest> {
        self.verification_requests.subscribe()
    }

    fn room(&self, chat_id: &str) -> Result<Room, CoreError> {
        let room_id = RoomId::parse(chat_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad room id {chat_id}: {e}")))?;
        self.client
            .get_room(&room_id)
            .ok_or_else(|| CoreError::not_found(format!("room {chat_id}")))
    }
}

/// Whether a registered push address is one this device had before (`replaces`) and no longer
/// uses. Any other belongs to another of the account's devices.
fn is_replaced(pushkey: &str, replaces: &[String], current: Option<&str>) -> bool {
    current != Some(pushkey) && replaces.iter().any(|old| old == pushkey)
}

fn room_error(action: &str, error: matrix_sdk::Error) -> CoreError {
    match error.client_api_error_kind() {
        Some(ErrorKind::NotFound) => CoreError::not_found(format!("{action}: not found")),
        Some(ErrorKind::Forbidden) => CoreError::authentication(format!("{action}: not allowed")),
        _ => CoreError::network(format!("{action}: {error}")),
    }
}

// --- Background tasks ---------------------------------------------------------------------------

/// Keeps `tx` equal to the room list (joined rooms and invitations) as chat summaries.
async fn mirror_room_list(
    service: Arc<RoomListService>,
    account_id: Arc<str>,
    tx: watch::Sender<Option<Vec<ChatSummary>>>,
    reads: Arc<reads::Reads>,
    people: Arc<people::People>,
    lists: Arc<lists::ListMarks>,
) {
    loop {
        if let Err(e) =
            mirror_room_list_once(&service, &account_id, &tx, &reads, &people, &lists).await
        {
            warn!("room list stopped: {e}");
        }
        tokio::time::sleep(Duration::from_secs(5)).await;
    }
}

async fn mirror_room_list_once(
    service: &RoomListService,
    account_id: &Arc<str>,
    tx: &watch::Sender<Option<Vec<ChatSummary>>>,
    reads: &reads::Reads,
    people: &Arc<people::People>,
    lists: &lists::ListMarks,
) -> Result<(), CoreError> {
    let mut learned = people.learned();
    let mut list_marks = lists.subscribe();
    let list = service
        .all_rooms()
        .await
        .map_err(|e| CoreError::network(format!("room list unavailable: {e}")))?;
    let (entries, controller) = list.entries_with_dynamic_adapters(ALL_ROOMS);
    // Joined rooms and pending invitations; not spaces (they have their own list), and only the
    // current version of upgraded rooms.
    controller.set_filter(Box::new(filters::new_filter_all(vec![
        Box::new(filters::new_filter_non_left()),
        Box::new(filters::new_filter_not(Box::new(
            filters::new_filter_space(),
        ))),
        Box::new(filters::new_filter_deduplicate_versions()),
    ])));
    let mut entries = pin!(entries);

    // Rows mirror the SDK list index-for-index; only changed rooms are recomputed.
    let mut rows: Vec<ChatSummary> = Vec::new();
    loop {
        tokio::select! {
            diffs = entries.next() => {
                let Some(diffs) = diffs else { break };
                for diff in diffs {
                    apply_room_diff(&mut rows, account_id, people, diff).await;
                }
            }
            // Read here: show it at once.
            () = reads.changed.notified() => {}
            // A chat list made here: out of the chats at once (see below).
            Ok(()) = list_marks.changed() => {}
            // The name of someone the store doesn't know: the sender of a chat's latest message?
            // (`people` keeps the channel open.)
            learned = learned.recv() => {
                let Ok(learned) = learned else { continue };
                let Some(index) = rows
                    .iter()
                    .position(|row| row.chat.id == learned.room_id.as_str())
                else {
                    continue;
                };
                let Ok(room) = service.room(&learned.room_id) else { continue };
                if latest_sender(&room).await.as_deref() != Some(&*learned.user_id) {
                    continue;
                }
                rows[index] = listed_chat(&room, account_id, Some(people)).await;
            }
        }
        let mut shown = rows.clone();
        reads.apply(&mut shown);
        // Spaces are filtered out above, but a list just made isn't known as one until it syncs.
        lists.drop_lists(&mut shown);
        tx.send_replace(Some(shown));
    }
    Ok(())
}

async fn apply_room_diff(
    rows: &mut Vec<ChatSummary>,
    account_id: &Arc<str>,
    people: &Arc<people::People>,
    diff: VectorDiff<RoomListItem>,
) {
    match diff {
        VectorDiff::Append { values } => {
            for item in &values {
                rows.push(listed_chat(item, account_id, Some(people)).await);
            }
        }
        VectorDiff::Clear => rows.clear(),
        VectorDiff::PushFront { value } => {
            rows.insert(0, listed_chat(&value, account_id, Some(people)).await)
        }
        VectorDiff::PushBack { value } => {
            rows.push(listed_chat(&value, account_id, Some(people)).await)
        }
        VectorDiff::PopFront => {
            if !rows.is_empty() {
                rows.remove(0);
            }
        }
        VectorDiff::PopBack => {
            rows.pop();
        }
        VectorDiff::Insert { index, value } => {
            let summary = listed_chat(&value, account_id, Some(people)).await;
            rows.insert(index.min(rows.len()), summary);
        }
        VectorDiff::Set { index, value } => {
            let summary = listed_chat(&value, account_id, Some(people)).await;
            if let Some(row) = rows.get_mut(index) {
                *row = summary;
            }
        }
        VectorDiff::Remove { index } => {
            if index < rows.len() {
                rows.remove(index);
            }
        }
        VectorDiff::Truncate { length } => rows.truncate(length),
        VectorDiff::Reset { values } => {
            rows.clear();
            for item in &values {
                rows.push(listed_chat(item, account_id, Some(people)).await);
            }
        }
    }
}

fn count(n: u64) -> u32 {
    u32::try_from(n).unwrap_or(u32::MAX)
}

/// The rooms the user shares with `user`, asked of the server: the spec's `/v1/mutual_rooms`, then
/// MSC2666's unstable path (a few pages at most). `None` if the server has neither.
async fn mutual_rooms(
    client: &Client,
    user: &matrix_sdk::ruma::UserId,
) -> Option<Vec<matrix_sdk::ruma::OwnedRoomId>> {
    use matrix_sdk::ruma::api::client::membership::get_mutual_rooms::{msc2666, v1};
    const MAX_PAGES: usize = 5;
    let mut rooms = Vec::new();
    let mut from: Option<String> = None;
    for page in 0..MAX_PAGES {
        let mut request = v1::Request::new(user.to_owned());
        request.from = from.clone();
        match client.send(request).await {
            Ok(response) => {
                rooms.extend(response.joined);
                from = response.next_batch;
            }
            Err(_) if page == 0 => break,
            Err(_) => return Some(rooms),
        }
        if from.is_none() {
            return Some(rooms);
        }
    }
    if !rooms.is_empty() {
        return Some(rooms);
    }
    from = None;
    for page in 0..MAX_PAGES {
        let mut request = msc2666::Request::new(user.to_owned());
        request.from = from.clone();
        match client.send(request).await {
            Ok(response) => {
                rooms.extend(response.joined);
                from = response.next_batch;
            }
            Err(_) if page == 0 => return None,
            Err(_) => return Some(rooms),
        }
        if from.is_none() {
            return Some(rooms);
        }
    }
    Some(rooms)
}

/// How long an avatar may take: matrix-sdk sets no limit on downloads and tries a server that
/// can't reach the picture again for many minutes.
const PICTURE_TIMEOUT: Duration = Duration::from_secs(20);

impl MatrixNetwork {
    /// A small picture (an avatar); `None` if the server says there's no such picture.
    async fn picture(
        &self,
        request: &matrix_sdk::media::MediaRequestParameters,
        use_cache: bool,
    ) -> Result<Option<Vec<u8>>, CoreError> {
        let media = self.client.media();
        match tokio::time::timeout(PICTURE_TIMEOUT, media.get_media_content(request, use_cache)).await {
            Ok(Ok(bytes)) => Ok(Some(bytes)),
            Ok(Err(e)) if matches!(e.client_api_error_kind(), Some(ErrorKind::NotFound)) => Ok(None),
            Ok(Err(e)) => Err(CoreError::network(format!("cannot download the avatar: {e}"))),
            Err(_) => Err(CoreError::network("the avatar takes too long to download")),
        }
    }
}

async fn chat_summary(room: &Room, account_id: &Arc<str>) -> ChatSummary {
    listed_chat(room, account_id, None).await
}

/// `room` as a chat summary. `people` names the sender of its latest message when the store
/// doesn't know them (looking them up in the background; the room list shows the name when it
/// arrives).
async fn listed_chat(
    room: &Room,
    account_id: &Arc<str>,
    people: Option<&Arc<people::People>>,
) -> ChatSummary {
    let name = room
        .cached_display_name()
        .map(|name| name.to_string())
        .unwrap_or_else(|| room.room_id().to_string());
    let (preview, last_activity_ms) = latest_preview(room, people).await;
    ChatSummary {
        chat: ChatRef {
            account_id: account_id.to_string(),
            network: NetworkKind::Matrix,
            id: room.room_id().to_string(),
        },
        name,
        avatar_url: room.avatar_url().map(|url| url.to_string()),
        is_direct: room.is_direct().await.unwrap_or(false),
        last_activity_ms,
        unread_count: count(room.num_unread_messages()),
        mention_count: count(room.num_unread_mentions()),
        is_marked_unread: room.is_marked_unread(),
        is_favourite: room.is_favourite(),
        is_low_priority: room.is_low_priority(),
        is_muted: matches!(
            room.cached_user_defined_notification_mode(),
            Some(matrix_sdk::notification_settings::RoomNotificationMode::Mute)
        ),
        preview,
        invite: invite_details(room).await,
        is_channel: false,
    }
}

async fn invite_details(room: &Room) -> Option<ChatInvite> {
    if room.state() != RoomState::Invited {
        return None;
    }
    Some(match room.invite_details().await {
        Ok(invite) => ChatInvite {
            inviter_name: invite
                .inviter
                .as_ref()
                .and_then(|member| member.display_name().map(ToOwned::to_owned)),
            inviter_id: Some(invite.inviter_id.to_string()),
        },
        Err(e) => {
            warn!(room_id = %room.room_id(), "cannot read invite details: {e}");
            ChatInvite {
                inviter_id: None,
                inviter_name: None,
            }
        }
    })
}

/// The sender of `room`'s latest message (not one being sent).
async fn latest_sender(room: &Room) -> Option<matrix_sdk::ruma::OwnedUserId> {
    match RoomExt::latest_event(room).await {
        LatestEventValue::Remote { sender, .. } => Some(sender),
        _ => None,
    }
}

async fn latest_preview(
    room: &Room,
    people: Option<&Arc<people::People>>,
) -> (Option<ChatPreview>, Option<u64>) {
    match RoomExt::latest_event(room).await {
        LatestEventValue::Remote {
            timestamp,
            sender,
            is_own,
            profile,
            content,
            ..
        } => (
            Some(ChatPreview {
                sender_name: convert::display_name(&profile)
                    .or_else(|| {
                        let people = people.filter(|_| !is_own)?;
                        match people.cached(room.room_id(), &sender) {
                            Some(person) => person.name,
                            None => {
                                people.request(room, &sender);
                                None
                            }
                        }
                    })
                    .or_else(|| Some(sender.localpart().to_owned())),
                is_own,
                content: shown_preview(room, convert::event_content(&content)),
                is_sending: false,
            }),
            Some(convert::millis(timestamp)),
        ),
        LatestEventValue::Local {
            timestamp,
            profile,
            content,
            state,
            ..
        } => (
            Some(ChatPreview {
                sender_name: convert::display_name(&profile),
                is_own: true,
                content: match convert::event_content(&content) {
                    // Being sent: Estuary's own fallbacks off (its extra content isn't here).
                    estuary_base::api::types::EventContent::Message { body } => {
                        estuary_base::api::types::EventContent::Message {
                            body: convert::shown_without_content(body).body,
                        }
                    }
                    state => state,
                },
                is_sending: matches!(state, LatestEventValueLocalState::IsSending),
            }),
            Some(convert::millis(timestamp)),
        ),
        // An invite carries no time of its own (0.20's was when it was first seen, made up), so
        // invites, listed first, keep no time and go by name among themselves.
        LatestEventValue::RemoteInvite { .. } => (None, None),
        // No message among the little that was synced: the chat keeps its place by its newest
        // event's time, and its history is looked through (see `catch_up`).
        LatestEventValue::None if room.state() == RoomState::Joined => {
            if people.is_some() {
                catch_up::fill_once(room);
            }
            (None, catch_up::newest_event(room).await.map(|(_, at)| at))
        }
        LatestEventValue::None => (None, None),
    }
}

/// What the chat list shows of `room`'s latest message (`content`): a forward's original, a
/// private reply's answer, without the fallbacks for other clients.
fn shown_preview(
    room: &Room,
    content: estuary_base::api::types::EventContent,
) -> estuary_base::api::types::EventContent {
    use estuary_base::api::types::EventContent;
    use matrix_sdk_base::latest_event::LatestEventValue as Stored;
    let EventContent::Message { body } = content else {
        return content;
    };
    let special = match (**room).latest_event() {
        Stored::Remote(event) => convert::special_content(event.raw().json().get()),
        _ => None,
    };
    EventContent::Message {
        body: match special {
            Some(special) => convert::shown(&special, body, false).body,
            None => body,
        },
    }
}

/// Keeps `tx` equal to the account's joined spaces (top level and one level below), each with the
/// rooms it contains. The user's chat lists (spaces to the SDK) are left out, as spaces and as
/// rooms in spaces.
async fn mirror_spaces(
    service: Arc<SpaceService>,
    client: Client,
    lists: Arc<lists::ListMarks>,
    tx: watch::Sender<Option<Vec<NetworkSpace>>>,
) {
    let (initial, mut updates) = service.subscribe_to_space_filters().await;
    let mut filters: Vector<SpaceFilter> = initial;
    let mut list_marks = lists.subscribe();
    loop {
        let hides = |id: &RoomId| lists.hides_id(&client, id);
        let entries: Vec<(&str, u8)> = filters
            .iter()
            .map(|filter| (filter.space_room.room_id.as_str(), filter.level))
            .collect();
        let hidden: std::collections::HashSet<&str> = filters
            .iter()
            .map(|filter| &filter.space_room.room_id)
            .filter(|id| hides(id))
            .map(|id| id.as_str())
            .collect();
        let shown = lists::shown_spaces(&entries, |id| hidden.contains(id))
            .into_iter()
            .map(|(index, is_top_level)| network_space(&filters[index], is_top_level, &hides))
            .collect();
        tx.send_replace(Some(shown));
        tokio::select! {
            diffs = updates.next() => {
                let Some(diffs) = diffs else { return };
                for diff in diffs {
                    diff.apply(&mut filters);
                }
            }
            // Learned whether a space is a list.
            Ok(()) = list_marks.changed() => {}
        }
    }
}

fn network_space(
    filter: &SpaceFilter,
    is_top_level: bool,
    hides: &impl Fn(&RoomId) -> bool,
) -> NetworkSpace {
    let room = &filter.space_room;
    NetworkSpace {
        id: room.room_id.to_string(),
        name: room.display_name.clone(),
        avatar_url: room.avatar_url.as_ref().map(ToString::to_string),
        member_count: room.num_joined_members,
        children: filter
            .descendants
            .iter()
            .filter(|id| !hides(id))
            .map(ToString::to_string)
            .collect(),
        is_top_level,
    }
}

/// Mirrors the sync service state into `tx` and restarts sync after errors, with backoff.
async fn supervise_sync(sync: Arc<SyncService>, tx: watch::Sender<Account>) {
    const MIN_BACKOFF: Duration = Duration::from_secs(2);
    const MAX_BACKOFF: Duration = Duration::from_secs(60);

    let mut states = sync.state();
    let mut backoff = MIN_BACKOFF;
    loop {
        let state = states.get();
        let connection = match &state {
            sync_service::State::Idle => ConnectionState::Connecting,
            sync_service::State::Running => ConnectionState::Connected,
            sync_service::State::Offline => ConnectionState::Offline,
            sync_service::State::Error(e) => ConnectionState::Error {
                message: e.to_string(),
            },
            sync_service::State::Terminated => ConnectionState::Error {
                message: "sync stopped".to_owned(),
            },
        };
        tx.send_if_modified(|account| {
            let changed = account.connection != connection;
            account.connection = connection;
            changed
        });
        match state {
            sync_service::State::Error(_) | sync_service::State::Terminated => {
                tokio::time::sleep(backoff).await;
                backoff = (backoff * 2).min(MAX_BACKOFF);
                sync.start().await;
            }
            sync_service::State::Running => backoff = MIN_BACKOFF,
            _ => {}
        }
        if states.next().await.is_none() {
            return;
        }
    }
}

/// Persists refreshed tokens, and forgets the account if the server revokes the session.
async fn watch_session(client: Client, account: AccountHandle, keys: Arc<StoreKeys>) {
    let session_file = SessionFile::new(account.dir());
    let mut changes = client.subscribe_to_session_changes();
    loop {
        match changes.recv().await {
            Ok(SessionChange::TokensRefreshed) | Err(RecvError::Lagged(_)) => {
                let saved = SavedSession::capture(&client, STORE_DIR);
                let result = match saved {
                    Ok(saved) => session_file.save(&keys, &saved).await,
                    Err(e) => Err(e),
                };
                if let Err(e) = result {
                    warn!("cannot save refreshed Matrix tokens: {e}");
                }
            }
            Ok(SessionChange::UnknownToken(data)) => {
                warn!(soft_logout = data.soft_logout, "Matrix session was revoked");
                account.forget();
                return;
            }
            Err(RecvError::Closed) => return,
        }
    }
}

#[cfg(test)]
mod tests {
    use matrix_sdk::ruma::{events::AnySyncTimelineEvent, room_version_rules::RoomVersionRules};
    use serde_json::json;

    fn shown(event: serde_json::Value) -> bool {
        let event: AnySyncTimelineEvent = serde_json::from_value(event).expect("an event");
        super::shown_event(&event, &RoomVersionRules::V11)
    }

    fn state(event_type: &str, content: serde_json::Value) -> serde_json::Value {
        json!({
            "type": event_type, "state_key": "_@alice:example.org_DEVICE", "content": content,
            "event_id": "$state", "sender": "@alice:example.org", "origin_server_ts": 1,
        })
    }

    /// Setting up push here leaves the account's other phones' push alone.
    #[test]
    fn only_this_devices_old_push_addresses_are_replaced() {
        let replaces = ["old".to_owned(), "new".to_owned()];
        assert!(super::is_replaced("old", &replaces, Some("new")));
        assert!(super::is_replaced("old", &replaces, None));
        assert!(!super::is_replaced("new", &replaces, Some("new")));
        assert!(!super::is_replaced("other phone", &replaces, Some("new")));
        assert!(!super::is_replaced("other phone", &replaces, None));
    }

    /// Calls' membership state stays off the timeline; other state changes don't.
    #[test]
    fn call_membership_is_not_shown() {
        assert!(!shown(state("org.matrix.msc3401.call.member", json!({ "application": "m.call" }))));
        assert!(!shown(state("m.rtc.member", json!({}))));
        assert!(!shown(state("m.call.member", json!({}))));
        let mut name = state("m.room.name", json!({ "name": "Family" }));
        name["state_key"] = json!("");
        assert!(shown(name));
    }
}
