//! The UniFFI surface. Everything Kotlin can call or receive is declared in this module.
//!
//! Conventions, so later milestones stay consistent:
//! - One long-lived [`EstuaryCore`] object per process; Kotlin creates it once.
//! - Request/response calls are `async fn`s that do their work through [`runtime::run`].
//! - Streams of state are push-based: Kotlin passes a listener (a `#[uniffi::export(foreign)]`
//!   trait) and gets back a [`TaskHandle`] that stops the stream. Kotlin adapts this into a `Flow`.
//! - Only the unified types in [`types`] cross the boundary, never backend types.

mod audio;
mod call_media;
mod calls;
pub(crate) mod chat_info;
pub(crate) mod matrix_account;
mod matrix_login;
mod media_extra;
pub(crate) mod references_extra;
mod remote;
mod reports;
mod security;
mod space;
mod storage;
mod task;
mod timeline;
pub mod types;
mod whatsapp_calls;
mod whatsapp_sound;
mod whatsapp_video;
mod whatsapp_extra;
mod whatsapp_updates;
mod whatsapp_link;
mod widgets;

use std::{
    path::PathBuf,
    sync::Arc,
    thread,
    time::{Duration, Instant},
};

use futures_util::StreamExt;
use tokio::{sync::OnceCell, time::MissedTickBehavior};

use self::types::{
    Account, AccountsListener, AvatarListener, ChatList, ChatRef, ImportedStickerPack, ChatSummary, ChatTypingListener, DirectoryPage,
    HistoryShare, InboxListener, InboxQuery,
    MessageSearchPage, NewRoom, PersonResult, QrMatrix, SpaceListListener, WhatsAppLinkListener,
};
pub use estuary_base::api::OAuthClientConfig;

pub use self::{
    matrix_account::MatrixQrLogin,
    matrix_login::MatrixLogin,
    security::{IdentityReset, MatrixSecurity, MatrixVerification},
    space::SpaceView,
    task::TaskHandle,
    timeline::ChatTimeline,
    whatsapp_link::WhatsAppLink,
};
use crate::{
    accounts::{AccountRegistry, Backend},
    error::CoreError,
    inbox::Inbox,
    logging,
    networks::{
        matrix::{MatrixContext, login},
        whatsapp::WhatsAppContext,
    },
    runtime::{self, AbortOnDrop},
    secrets::StoreKeys,
    util::watch_stream,
};

/// Everything the core needs from the app at startup.
#[derive(Clone, uniffi::Record)]
pub struct CoreConfig {
    /// Private, non-backed-up directory for all of the core's state.
    pub data_dir: String,
    /// At least 32 random bytes from platform-protected storage; encrypts all local stores.
    pub store_key: Vec<u8>,
    /// Shown in the account's session list on other devices, e.g. "Estuary on Pixel 9".
    pub device_display_name: String,
    /// HTTP User-Agent, e.g. "Estuary/1.0 (Android 17; Pixel 9)".
    pub user_agent: String,
    pub oauth: OAuthClientConfig,
    /// Where downloaded files and avatars are cached (the app's cache directory, which Android
    /// may clear). Defaults to `<data_dir>/cache`.
    #[uniffi(default = None)]
    pub cache_dir: Option<String>,
}

/// Entry point to the Rust core. Kotlin creates exactly one per process.
#[derive(uniffi::Object)]
pub struct EstuaryCore {
    shared: Arc<Shared>,
    started_at: Instant,
}

struct Shared {
    data_dir: PathBuf,
    cache_dir: PathBuf,
    user_agent: String,
    matrix: Arc<MatrixContext>,
    accounts: Arc<AccountRegistry>,
    inbox: Arc<Inbox>,
    /// Keeps the inbox index in step with the accounts, once they are restored.
    started: OnceCell<AbortOnDrop<()>>,
}

#[uniffi::export]
impl EstuaryCore {
    /// Creates the core: validates the configuration, creates the data directory and starts the
    /// shared runtime. Does blocking file I/O, so call it off the main thread. Then call
    /// [`Self::start`].
    #[uniffi::constructor]
    pub fn new(config: CoreConfig) -> Result<Arc<Self>, CoreError> {
        logging::init();
        // Both rustls crypto backends end up in the binary (matrix-sdk: aws-lc-rs; whatsapp-rust's
        // WebSocket transport: ring), so rustls can't pick a default by itself. Use aws-lc-rs.
        let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
        if config.data_dir.trim().is_empty() {
            return Err(CoreError::invalid_argument("data_dir must not be empty"));
        }
        let data_dir = PathBuf::from(&config.data_dir);
        std::fs::create_dir_all(&data_dir).map_err(|e| {
            CoreError::storage(format!("cannot create {}: {e}", data_dir.display()))
        })?;
        logging::set_log_dir(data_dir.join("logs"));
        let keys = Arc::new(StoreKeys::derive(&config.store_key)?);

        // Start the runtime now rather than lazily, so a failure surfaces at startup.
        runtime::handle();

        let matrix = Arc::new(MatrixContext {
            keys,
            device_display_name: config.device_display_name,
            user_agent: config.user_agent.clone(),
            oauth: config.oauth,
        });
        let backends: Vec<Arc<dyn Backend>> = vec![matrix.clone(), Arc::new(WhatsAppContext)];
        let accounts = AccountRegistry::new(data_dir.join("accounts"), backends);
        let inbox = Inbox::open(data_dir.join("inbox.db"))?;
        Ok(Arc::new(Self {
            shared: Arc::new(Shared {
                cache_dir: config
                    .cache_dir
                    .as_deref()
                    .filter(|d| !d.trim().is_empty())
                    .map_or_else(|| data_dir.join("cache"), PathBuf::from),
                data_dir,
                user_agent: config.user_agent,
                matrix,
                accounts,
                inbox,
                started: OnceCell::new(),
            }),
            started_at: Instant::now(),
        }))
    }

    /// Restores saved accounts and starts syncing them. Later calls return immediately.
    ///
    /// The inbox ([`Self::subscribe_inbox`]) can be read before: it shows the chats stored at the
    /// last run until the accounts are back.
    pub async fn start(&self) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .started
                .get_or_try_init(|| async {
                    shared.accounts.restore().await?;
                    runtime::handle().spawn(prune_cache(shared.cache_dir.clone()));
                    Ok::<_, CoreError>(shared.inbox.mirror(shared.accounts.subscribe()))
                })
                .await
                .map(|_| ())
        })
        .await
    }

    /// Streams all accounts and their connection state, in the order they were added. Emits the
    /// current list first, then again on every change.
    pub fn subscribe_accounts(&self, listener: Arc<dyn AccountsListener>) -> Arc<TaskHandle> {
        let registry = self.shared.accounts.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut list = registry.subscribe();
            let mut last: Option<Vec<Account>> = None;
            loop {
                let networks = list.borrow_and_update().clone();
                let mut current: Vec<Account> = networks
                    .iter()
                    .map(|network| network.account().borrow().clone())
                    .collect();
                let mut updates = futures_util::stream::select_all(
                    networks.iter().enumerate().map(|(i, network)| {
                        watch_stream(network.account()).map(move |account| (i, account))
                    }),
                );
                loop {
                    if last.as_ref() != Some(&current) {
                        listener.on_accounts(current.clone());
                        last = Some(current.clone());
                    }
                    tokio::select! {
                        changed = list.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                        Some((i, account)) = updates.next() => current[i] = account,
                    }
                }
            }
        }))
    }

    /// Streams the first `limit` chats of the unified inbox that match `query`: invitations
    /// first, then the most recently active. Emits now and whenever they change. To show more,
    /// subscribe again with a higher limit.
    pub fn subscribe_inbox(
        &self,
        query: InboxQuery,
        limit: u32,
        listener: Arc<dyn InboxListener>,
    ) -> Arc<TaskHandle> {
        TaskHandle::new(self.shared.inbox.subscribe(query, limit, listener))
    }

    /// Tells `listener` who's typing in any chat of any account, as it changes (the chat list's
    /// "typing…").
    pub fn subscribe_chat_typing(&self, listener: Arc<dyn ChatTypingListener>) -> Arc<TaskHandle> {
        let registry = self.shared.accounts.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut list = registry.subscribe();
            loop {
                let networks = list.borrow_and_update().clone();
                let mut streams = futures_util::stream::select_all(networks.iter().map(|n| {
                    let account = n.id().to_string();
                    let kind = n.kind();
                    n.chat_typing()
                        .map(move |(id, names)| (account.clone(), kind, id, names))
                }));
                loop {
                    tokio::select! {
                        changed = list.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                        Some((account_id, network, id, names)) = streams.next() => {
                            listener.on_chat_typing(ChatRef { account_id, network, id }, names);
                        }
                    }
                }
            }
        }))
    }

    /// Streams the spaces of all accounts (top-level ones first, by name).
    pub fn subscribe_spaces(&self, listener: Arc<dyn SpaceListListener>) -> Arc<TaskHandle> {
        TaskHandle::new(self.shared.inbox.subscribe_spaces(listener))
    }

    /// Searches the messages of all accounts for `text`: every word, as the start of a word,
    /// ignoring case and accents. Newest first, `limit` per page; pass the page's
    /// `next_before_ms` as `before_ms` for the next one.
    pub async fn search_messages(
        &self,
        text: String,
        before_ms: Option<u64>,
        limit: u32,
    ) -> Result<MessageSearchPage, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let networks = shared.accounts.list();
            shared
                .inbox
                .search_messages(networks, &text, before_ms, limit)
                .await
        })
        .await
    }

    /// Events in every account's chats that haven't ended yet (or started in the last day, when
    /// they have no end), soonest first.
    pub async fn upcoming_events(&self) -> Result<Vec<types::ChatEvent>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            const DAY_MS: u64 = 24 * 60 * 60 * 1000;
            let now = u64::try_from(chrono::Utc::now().timestamp_millis()).unwrap_or_default();
            let after = now.saturating_sub(DAY_MS);
            let networks = shared.accounts.list();
            let found = futures_util::future::join_all(
                networks.iter().map(|network| network.upcoming_events(after)),
            )
            .await;
            let mut events: Vec<types::ChatEvent> = found
                .into_iter()
                .filter_map(|result| {
                    result
                        .inspect_err(|e| tracing::warn!("cannot list events: {e}"))
                        .ok()
                })
                .flatten()
                .filter(|e| e.event.ends_at_ms.is_none_or(|end| end >= now))
                .collect();
            events.sort_by_key(|e| e.event.starts_at_ms.unwrap_or(u64::MAX));
            Ok(events)
        })
        .await
    }

    /// Opens a chat's timeline.
    pub async fn open_timeline(&self, chat: ChatRef) -> Result<Arc<ChatTimeline>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            Ok(ChatTimeline::new(network.open_timeline(&chat.id).await?, &chat))
        })
        .await
    }

    /// Opens the thread started at `root_event_id` in a chat (Matrix).
    pub async fn open_thread(
        &self,
        chat: ChatRef,
        root_event_id: String,
    ) -> Result<Arc<ChatTimeline>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            Ok(ChatTimeline::new(
                network.open_thread(&chat.id, &root_event_id).await?,
                &chat,
            ))
        })
        .await
    }

    /// Opens the existing chat with, or starts a new one for, `address` from the account
    /// `account_id`. Matrix accepts `@user:server` (or just `user` on your own server),
    /// `#alias:server`, `!roomid:server`, and matrix.to / matrix: links. Returns the chat to
    /// navigate to.
    pub async fn start_chat(
        &self,
        account_id: String,
        address: String,
    ) -> Result<ChatSummary, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move { shared.accounts.get(&account_id)?.start_chat(&address).await })
            .await
    }

    /// Accepts (joins) or declines an invitation. The chat list updates by itself.
    pub async fn respond_to_invite(&self, chat: ChatRef, accept: bool) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .respond_to_invite(&chat.id, accept)
                .await
        })
        .await
    }

    /// Marks a chat as a favourite (Matrix: favourite tag; WhatsApp: pinned) or not.
    pub async fn set_favourite(&self, chat: ChatRef, favourite: bool) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .set_favourite(&chat.id, favourite)
                .await
        })
        .await
    }

    /// All accounts' chat lists (WhatsApp custom lists), each account's in its order. An account
    /// that can't read its lists right now is left out.
    pub async fn chat_lists(&self) -> Result<Vec<ChatList>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let mut all = Vec::new();
            for network in shared.accounts.list() {
                match network.chat_lists().await {
                    Ok(lists) => all.extend(lists),
                    Err(e) => tracing::warn!("cannot read chat lists: {e}"),
                }
            }
            Ok(all)
        })
        .await
    }

    /// Makes a new chat list on an account, with `chat_ids` in it; returns the list.
    pub async fn create_chat_list(
        &self,
        account_id: String,
        name: String,
        chat_ids: Vec<String>,
    ) -> Result<ChatList, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            let name = name.trim().to_owned();
            if name.is_empty() {
                return Err(CoreError::invalid_argument("the list needs a name"));
            }
            let id = network.create_chat_list(&name).await?;
            for chat in &chat_ids {
                network.set_in_chat_list(&id, chat, true).await?;
            }
            Ok(ChatList {
                account_id,
                id,
                name,
                chat_ids,
            })
        })
        .await
    }

    /// Fetches the sticker pack a link leads to (WhatsApp: `https://wa.me/stickerpack/<id>`) with
    /// an account of that network, into the folder `dir`.
    pub async fn import_sticker_pack(
        &self,
        account_id: String,
        link: String,
        dir: String,
    ) -> Result<ImportedStickerPack, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&account_id)?
                .import_sticker_pack(&link, &dir)
                .await
        })
        .await
    }

    /// Renames a chat list.
    pub async fn rename_chat_list(
        &self,
        account_id: String,
        list_id: String,
        name: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let name = name.trim().to_owned();
            if name.is_empty() {
                return Err(CoreError::invalid_argument("the list needs a name"));
            }
            shared
                .accounts
                .get(&account_id)?
                .rename_chat_list(&list_id, &name)
                .await
        })
        .await
    }

    /// Deletes a chat list; its chats stay.
    pub async fn delete_chat_list(&self, account_id: String, list_id: String) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&account_id)?
                .delete_chat_list(&list_id)
                .await
        })
        .await
    }

    /// Puts a chat in one of its account's chat lists, or takes it out.
    pub async fn set_in_chat_list(
        &self,
        chat: ChatRef,
        list_id: String,
        member: bool,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .set_in_chat_list(&list_id, &chat.id, member)
                .await
        })
        .await
    }

    /// Marks a chat as low priority (Matrix: low-priority tag; WhatsApp: archived) or not.
    pub async fn set_low_priority(&self, chat: ChatRef, low: bool) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .set_low_priority(&chat.id, low)
                .await
        })
        .await
    }

    /// Browses a space's rooms and sub-spaces (Matrix) or a community's groups (WhatsApp),
    /// including ones the user hasn't joined.
    pub async fn open_space(&self, space: ChatRef) -> Result<Arc<SpaceView>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let view = shared
                .accounts
                .get(&space.account_id)?
                .open_space(&space.id)
                .await?;
            Ok(SpaceView::new(view))
        })
        .await
    }

    /// People to start a chat with, from every account: Matrix user directories and WhatsApp
    /// contacts whose name or address matches `query`.
    pub async fn search_people(&self, query: String) -> Result<Vec<PersonResult>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let query = query.trim().to_owned();
            if query.is_empty() {
                return Ok(Vec::new());
            }
            let networks = shared.accounts.list();
            let results = futures_util::future::join_all(
                networks.iter().map(|network| network.search_people(&query)),
            )
            .await;
            let mut people = Vec::new();
            for result in results {
                match result {
                    Ok(found) => people.extend(found),
                    Err(e) => tracing::warn!("people search failed: {e}"),
                }
            }
            Ok(people)
        })
        .await
    }

    /// Creates a room, space (Matrix), group or community (WhatsApp) on account `account_id`.
    pub async fn create_room(
        &self,
        account_id: String,
        room: NewRoom,
    ) -> Result<ChatSummary, CoreError> {
        // A direct chat is named after the other person.
        if room.name.trim().is_empty() && !room.is_direct {
            return Err(CoreError::invalid_argument("give it a name"));
        }
        let shared = self.shared.clone();
        runtime::run(async move { shared.accounts.get(&account_id)?.create_room(room).await }).await
    }

    /// Searches the public room directory of `server` (default: the account's homeserver) for
    /// `term`. Pass the previous page's `next_batch` as `since` for more.
    pub async fn search_room_directory(
        &self,
        account_id: String,
        term: Option<String>,
        server: Option<String>,
        since: Option<String>,
    ) -> Result<DirectoryPage, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&account_id)?
                .search_directory(term, server, since)
                .await
        })
        .await
    }

    /// Verification and recovery of a Matrix account's device.
    pub fn matrix_security(&self, account_id: String) -> Result<Arc<MatrixSecurity>, CoreError> {
        let network = self.shared.accounts.get(&account_id)?;
        let matrix = network
            .as_any()
            .downcast_ref::<crate::networks::matrix::MatrixNetwork>()
            .ok_or_else(|| CoreError::invalid_argument("not a Matrix account"))?;
        Ok(MatrixSecurity::new(matrix.client().clone()))
    }

    /// The room a Matrix link points at (`room`: its ID or alias; `via`: servers from the link),
    /// to show the link by name; with `event_id` (a link to a message), also the message's sender
    /// and start when the user can read it. May ask the server about rooms the user isn't in.
    pub async fn matrix_room_reference(
        &self,
        account_id: String,
        room: String,
        event_id: Option<String>,
        via: Vec<String>,
    ) -> Result<types::RoomReference, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            crate::networks::matrix::references::room(&*network, &room, event_id.as_deref(), &via)
                .await
        })
        .await
    }

    /// The person a Matrix link points at, as they appear in `chat` (where the link was sent).
    pub async fn matrix_person_reference(
        &self,
        chat: ChatRef,
        user_id: String,
    ) -> Result<types::PersonReference, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            crate::networks::matrix::references::person(&*network, &chat.id, &user_id).await
        })
        .await
    }

    /// A `matrix.to` link to message `event_id` of a Matrix chat, for sharing ("Copy link").
    pub async fn matrix_message_link(
        &self,
        chat: ChatRef,
        event_id: String,
    ) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            crate::networks::matrix::references::message_link(&*network, &chat.id, &event_id).await
        })
        .await
    }

    /// Tells `listener` whenever another session of a Matrix account asks to verify this
    /// device, or another person asks to verify the user
    /// ([`MatrixVerification::other_user_id`] tells which).
    pub fn subscribe_verification_requests(
        &self,
        listener: Arc<dyn types::IncomingVerificationListener>,
    ) -> Arc<TaskHandle> {
        let registry = self.shared.accounts.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut list = registry.subscribe();
            loop {
                let networks = list.borrow_and_update().clone();
                let mut requests =
                    futures_util::stream::select_all(networks.iter().filter_map(|n| {
                        let matrix = n
                            .as_any()
                            .downcast_ref::<crate::networks::matrix::MatrixNetwork>()?;
                        let network = n.clone();
                        Some(
                            crate::util::broadcast_stream(matrix.verification_requests())
                                .map(move |request| (network.clone(), request))
                                .boxed(),
                        )
                    }));
                loop {
                    tokio::select! {
                        changed = list.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                        Some((network, request)) = requests.next() => {
                            let Some(matrix) = network
                                .as_any()
                                .downcast_ref::<crate::networks::matrix::MatrixNetwork>()
                            else {
                                continue;
                            };
                            listener.on_request(
                                network.id().to_string(),
                                MatrixVerification::followed(matrix.follow_verification(request)),
                            );
                        }
                    }
                }
            }
        }))
    }

    /// Downloads a message's file or thumbnail (`MediaInfo::source` / `thumbnail`) into the
    /// cache, or finds it there, and returns its path.
    pub async fn load_media(
        &self,
        account_id: String,
        source: String,
    ) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let dir = shared.cache_dir.join("media").join(&account_id);
            let path = dir.join(cache_name(&source));
            if tokio::fs::try_exists(&path).await.unwrap_or(false) {
                return Ok(path.to_string_lossy().into_owned());
            }
            let bytes = shared
                .accounts
                .get(&account_id)?
                .load_media(&source)
                .await?;
            write_file(&dir, &path, &bytes).await?;
            storage::note_download(&dir, &account_id, &source).await;
            Ok(path.to_string_lossy().into_owned())
        })
        .await
    }

    /// The path of a small avatar image for `avatar` (an `avatar_url`), fetched at most every
    /// [`AVATAR_FRESH`] (and when the network says it changed); `None` if there is none.
    pub async fn load_avatar(
        &self,
        account_id: String,
        avatar: String,
    ) -> Result<Option<String>, CoreError> {
        cached_avatar(self.shared.clone(), account_id, avatar, false, AVATAR_FRESH).await
    }

    /// The avatar `avatar` at full size (a file path), for viewing it on its own; `None` if
    /// there is none. Always fetched again (the cached copy when that fails), and the small
    /// picture with it: opening a picture shows it as it is now. The app then looks at its small
    /// avatars again.
    pub async fn load_full_avatar(
        &self,
        account_id: String,
        avatar: String,
    ) -> Result<Option<String>, CoreError> {
        let full = cached_avatar(self.shared.clone(), account_id.clone(), avatar.clone(), true, Duration::ZERO).await?;
        let _ = cached_avatar(self.shared.clone(), account_id, avatar, false, Duration::ZERO).await;
        Ok(full)
    }

    /// Forgets the cached copies of avatar `avatar` (it changed), so the next load fetches it.
    pub async fn forget_avatar(&self, account_id: String, avatar: String) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            forget_cached_avatar(&shared, &account_id, &avatar).await;
            Ok(())
        })
        .await
    }

    /// Tells `listener` of avatars whose picture changed (someone set or removed it), once their
    /// cached copies are gone, so the app shows them again. Networks whose avatar URLs change
    /// with the picture (Matrix's) don't need to.
    pub fn subscribe_avatar_changes(&self, listener: Arc<dyn AvatarListener>) -> Arc<TaskHandle> {
        let shared = self.shared.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut list = shared.accounts.subscribe();
            loop {
                let networks = list.borrow_and_update().clone();
                let mut streams = futures_util::stream::select_all(networks.iter().map(|n| {
                    let account = n.id().to_string();
                    n.avatar_changes().map(move |avatar| (account.clone(), avatar))
                }));
                loop {
                    tokio::select! {
                        changed = list.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                        Some((account_id, avatar)) = streams.next() => {
                            forget_cached_avatar(&shared, &account_id, &avatar).await;
                            listener.on_avatar_changed(account_id, avatar);
                        }
                    }
                }
            }
        }))
    }

    /// The chat's details and settings, and what the user may change.
    pub async fn chat_details(&self, chat: ChatRef) -> Result<types::ChatDetails, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .chat_details(&chat.id)
                .await
        })
        .await
    }

    /// Everyone in the chat, with their roles.
    pub async fn chat_members(&self, chat: ChatRef) -> Result<Vec<types::ChatMember>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .chat_members(&chat.id)
                .await
        })
        .await
    }

    /// Changes one of the chat's details or settings (see `ChatDetails::can`).
    pub async fn change_chat(
        &self,
        chat: ChatRef,
        change: types::ChatChange,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .change_chat(&chat.id, change)
                .await
        })
        .await
    }

    /// Kicks, bans, unbans, changes the role of, or answers the join request of a member.
    pub async fn member_action(
        &self,
        chat: ChatRef,
        user_id: String,
        action: types::MemberAction,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .member_action(&chat.id, &user_id, action)
                .await
        })
        .await
    }

    /// Invites (Matrix) or adds (WhatsApp) people to the chat.
    pub async fn invite(&self, chat: ChatRef, user_ids: Vec<String>) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .invite(&chat.id, user_ids)
                .await
        })
        .await
    }

    /// Leaves the chat.
    pub async fn leave(&self, chat: ChatRef) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move { shared.accounts.get(&chat.account_id)?.leave(&chat.id).await })
            .await
    }

    /// A link to join the chat; `reset` replaces the old one (WhatsApp).
    pub async fn invite_link(&self, chat: ChatRef, reset: bool) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .invite_link(&chat.id, reset)
                .await
        })
        .await
    }

    /// A member's profile (name, picture, About / status, role), seen from a chat.
    pub async fn user_info(
        &self,
        chat: ChatRef,
        user_id: String,
    ) -> Result<types::UserInfo, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .user_info(&chat.id, &user_id)
                .await
        })
        .await
    }

    /// The group chats the user shares with person `user_id` of account `account_id` (Matrix
    /// rooms, WhatsApp groups), as in the chat list, for their profile.
    pub async fn common_chats(
        &self,
        account_id: String,
        user_id: String,
    ) -> Result<Vec<ChatSummary>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let ids = shared
                .accounts
                .get(&account_id)?
                .common_chats(&user_id)
                .await?;
            if ids.is_empty() {
                return Ok(Vec::new());
            }
            let query = InboxQuery {
                account_id: Some(account_id),
                chat_ids: Some(ids),
                ..Default::default()
            };
            Ok(shared.inbox.chats(query, 100).await?.chats)
        })
        .await
    }

    /// The direct chat with a person (e.g. someone from a group), made if needed.
    pub async fn open_direct_chat(
        &self,
        account_id: String,
        user_id: String,
    ) -> Result<ChatSummary, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&account_id)?
                .open_direct(&user_id)
                .await
        })
        .await
    }

    /// The people the user blocked (Matrix: ignores) on an account.
    pub async fn blocked_people(
        &self,
        account_id: String,
    ) -> Result<Vec<types::BlockedPerson>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move { shared.accounts.get(&account_id)?.blocked().await }).await
    }

    /// Marks everything in a chat as read. It shows as read at once, in the chat list too; the
    /// read receipts go out in the background, and later if they can't now.
    pub async fn mark_chat_read(&self, chat: ChatRef) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared.accounts.get(&chat.account_id)?.mark_chat_read(&chat.id).await?;
            shared.inbox.mark_read(chat).await
        })
        .await
    }

    /// Marks a chat as unread, or not (synced, like on the phone / other clients).
    pub async fn set_marked_unread(&self, chat: ChatRef, unread: bool) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .set_marked_unread(&chat.id, unread)
                .await
        })
        .await
    }

    /// Names from the phone's contacts, for WhatsApp people: replaces the ones given before
    /// (empty forgets them). They stay on the device.
    pub async fn set_phonebook(
        &self,
        entries: Vec<types::PhonebookEntry>,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            for network in shared.accounts.list() {
                network.set_phonebook(&entries).await?;
            }
            Ok(())
        })
        .await
    }

    /// Read receipts and typing notifications on an account.
    pub async fn account_prefs(
        &self,
        account_id: String,
    ) -> Result<types::AccountPrefs, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move { shared.accounts.get(&account_id)?.prefs().await }).await
    }

    pub async fn set_account_prefs(
        &self,
        account_id: String,
        prefs: types::AccountPrefs,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move { shared.accounts.get(&account_id)?.set_prefs(prefs).await }).await
    }

    /// WhatsApp privacy settings of an account (empty for Matrix).
    pub async fn privacy_settings(
        &self,
        account_id: String,
    ) -> Result<Vec<types::PrivacySetting>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move { shared.accounts.get(&account_id)?.privacy().await }).await
    }

    pub async fn set_privacy(
        &self,
        account_id: String,
        key: types::PrivacyKey,
        value: types::PrivacyChoice,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&account_id)?
                .set_privacy(key, value)
                .await
        })
        .await
    }

    /// Searches the messages of one chat, newest first (like [`Self::search_messages`]).
    pub async fn search_chat(
        &self,
        chat: ChatRef,
        text: String,
        before_ms: Option<u64>,
        limit: u32,
    ) -> Result<MessageSearchPage, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            shared
                .inbox
                .search_in(vec![network], Some(chat.id), &text, before_ms, limit)
                .await
        })
        .await
    }

    /// Stars a message: kept here (with a copy of it), and on WhatsApp synced to the phone.
    pub async fn star_message(&self, message: types::StarredMessage) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&message.chat.account_id)?;
            if let Err(e) = network
                .star(&message.chat.id, &message.event_id, true)
                .await
            {
                tracing::warn!("star not synced: {e}");
            }
            shared.inbox.star(message).await
        })
        .await
    }

    pub async fn unstar_message(&self, chat: ChatRef, event_id: String) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            if let Err(e) = network.star(&chat.id, &event_id, false).await {
                tracing::warn!("unstar not synced: {e}");
            }
            shared.inbox.unstar(chat, event_id).await
        })
        .await
    }

    /// Starred messages, newest first: of one chat, or (`None`) of all accounts.
    pub async fn starred_messages(
        &self,
        chat: Option<ChatRef>,
    ) -> Result<Vec<types::StarredMessage>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move { shared.inbox.starred(chat).await }).await
    }

    /// Deletes a message for the user only (WhatsApp: synced to the phone; Matrix, which has
    /// no such thing: hidden in this app).
    pub async fn delete_for_me(&self, chat: ChatRef, event_id: String) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            if !network.delete_for_me(&chat.id, &event_id).await? {
                shared.inbox.hide(chat, event_id).await?;
            }
            Ok(())
        })
        .await
    }

    /// Deletes the chat's messages for the user (WhatsApp: synced to the phone), keeping the
    /// chat in the list; `delete_chat`: the chat goes too, until a new message brings it back.
    pub async fn clear_chat(&self, chat: ChatRef, delete_chat: bool) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .clear_chat(&chat.id, delete_chat)
                .await
        })
        .await
    }

    /// Messages of a chat deleted for the user (to leave out of its timeline).
    pub async fn hidden_messages(&self, chat: ChatRef) -> Result<Vec<String>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move { shared.inbox.hidden(chat).await }).await
    }

    /// A page of a chat's pictures and videos, files or links; `from` is the previous page's
    /// `next`.
    pub async fn chat_gallery(
        &self,
        chat: ChatRef,
        kind: types::GalleryKind,
        from: Option<String>,
        limit: u32,
    ) -> Result<types::GalleryPage, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .gallery(&chat.id, kind, from, limit.clamp(1, 100))
                .await
        })
        .await
    }

    /// A page of a Matrix room's threads; `from` is the previous page's `next`.
    pub async fn thread_list(
        &self,
        chat: ChatRef,
        from: Option<String>,
    ) -> Result<types::ThreadPage, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .thread_list(&chat.id, from)
                .await
        })
        .await
    }

    /// A preview of a link in a chat (Matrix: from the homeserver; in encrypted rooms only
    /// with `allow_encrypted`).
    pub async fn link_preview(
        &self,
        chat: ChatRef,
        url: String,
        allow_encrypted: bool,
    ) -> Result<Option<types::LinkPreview>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .link_preview(&chat.id, &url, allow_encrypted)
                .await
        })
        .await
    }

    /// Starts sharing the user's live location in a chat (Matrix) for `duration_ms`.
    pub async fn start_live_location(
        &self,
        chat: ChatRef,
        duration_ms: u64,
        description: Option<String>,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .start_live_location(&chat.id, duration_ms, description)
                .await
        })
        .await
    }

    /// The user's next place while sharing their live location.
    pub async fn update_live_location(
        &self,
        chat: ChatRef,
        latitude: f64,
        longitude: f64,
    ) -> Result<(), CoreError> {
        if !(-90.0..=90.0).contains(&latitude) || !(-180.0..=180.0).contains(&longitude) {
            return Err(CoreError::invalid_argument("not a place on Earth"));
        }
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .update_live_location(&chat.id, latitude, longitude)
                .await
        })
        .await
    }

    pub async fn stop_live_location(&self, chat: ChatRef) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .stop_live_location(&chat.id)
                .await
        })
        .await
    }

    /// Blocks or unblocks a person on an account.
    pub async fn block(
        &self,
        account_id: String,
        user_id: String,
        blocked: bool,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&account_id)?
                .block(&user_id, blocked)
                .await
        })
        .await
    }

    /// Reports a message, or the chat (`event_id` `None`).
    pub async fn report(
        &self,
        chat: ChatRef,
        event_id: Option<String>,
        reason: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .report(&chat.id, event_id, reason)
                .await
        })
        .await
    }

    /// The user's name, picture and About on an account.
    pub async fn own_profile(&self, account_id: String) -> Result<types::OwnProfile, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move { shared.accounts.get(&account_id)?.own_profile().await }).await
    }

    /// Changes the user's name, picture (path to a file, `""` to remove) or About.
    pub async fn set_own_profile(
        &self,
        account_id: String,
        name: Option<String>,
        avatar: Option<String>,
        about: Option<String>,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&account_id)?
                .set_own_profile(name, avatar, about)
                .await
        })
        .await
    }

    /// Whether the chat is muted.
    pub async fn is_muted(&self, chat: ChatRef) -> Result<bool, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .is_muted(&chat.id)
                .await
        })
        .await
    }

    /// Mutes or unmutes the chat everywhere (Matrix: the account's notification rules;
    /// WhatsApp: synced to the phone).
    pub async fn set_muted(&self, chat: ChatRef, muted: bool) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .set_muted(&chat.id, muted)
                .await
        })
        .await
    }

    /// Tells `listener` about every new message to notify, from every account (also accounts
    /// added later).
    pub fn subscribe_incoming(
        &self,
        listener: Arc<dyn types::IncomingMessageListener>,
    ) -> Arc<TaskHandle> {
        let registry = self.shared.accounts.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut list = registry.subscribe();
            loop {
                let networks = list.borrow_and_update().clone();
                let mut messages =
                    futures_util::stream::select_all(networks.iter().map(|n| n.incoming()));
                loop {
                    tokio::select! {
                        changed = list.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                        Some(message) = messages.next() => listener.on_message(message),
                    }
                }
            }
        }))
    }

    /// Tells `listener` about every new reaction of someone else to one of the user's messages,
    /// from every account (also accounts added later), to notify.
    pub fn subscribe_incoming_reactions(
        &self,
        listener: Arc<dyn types::IncomingReactionListener>,
    ) -> Arc<TaskHandle> {
        let registry = self.shared.accounts.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut list = registry.subscribe();
            loop {
                let networks = list.borrow_and_update().clone();
                let mut reactions = futures_util::stream::select_all(
                    networks.iter().map(|n| n.incoming_reactions()),
                );
                loop {
                    tokio::select! {
                        changed = list.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                        Some(reaction) = reactions.next() => listener.on_reaction(reaction),
                    }
                }
            }
        }))
    }

    /// Tells `listener` about every message deleted for everyone, in every account (also accounts
    /// added later), so notifications showing them can drop them.
    pub fn subscribe_removed(
        &self,
        listener: Arc<dyn types::RemovedMessageListener>,
    ) -> Arc<TaskHandle> {
        let registry = self.shared.accounts.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut list = registry.subscribe();
            loop {
                let networks = list.borrow_and_update().clone();
                let mut removed = futures_util::stream::select_all(
                    networks.iter().map(|n| n.removed_messages()),
                );
                loop {
                    tokio::select! {
                        changed = list.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                        Some(message) = removed.next() => listener.on_removed(message),
                    }
                }
            }
        }))
    }

    /// Tells `listener` which chats each account's network has locked (WhatsApp's chat lock),
    /// for Estuary's locked chats to follow, now and whenever that changes.
    pub fn subscribe_locked_chats(
        &self,
        listener: Arc<dyn types::LockedChatsListener>,
    ) -> Arc<TaskHandle> {
        let registry = self.shared.accounts.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut list = registry.subscribe();
            loop {
                let networks = list.borrow_and_update().clone();
                let mut locked = futures_util::stream::select_all(networks.iter().map(|n| {
                    let account = n.id().to_string();
                    n.locked_chats().map(move |chats| (account.clone(), chats))
                }));
                loop {
                    tokio::select! {
                        changed = list.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                        Some((account, chats)) = locked.next() => listener.on_locked(account, chats),
                    }
                }
            }
        }))
    }

    /// Adds people to a group and shares its recent messages with them (WhatsApp's history
    /// sharing); where that isn't possible, only adds them. Says what became of the messages.
    pub async fn invite_sharing_history(
        &self,
        chat: ChatRef,
        user_ids: Vec<String>,
    ) -> Result<HistoryShare, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .invite_sharing_history(&chat.id, user_ids)
                .await
        })
        .await
    }

    /// Has account `account_id`'s server push to this device at `target` (`None`: stop), in place
    /// of this device's earlier push addresses (`replaces`). Only Matrix accounts have push; others
    /// ignore it.
    pub async fn set_push(
        &self,
        account_id: String,
        target: Option<types::PushTarget>,
        replaces: Vec<String>,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&account_id)?
                .set_push(target, replaces)
                .await
        })
        .await
    }

    /// Sets the user's own tag in a group (WhatsApp member tags); empty removes it.
    pub async fn set_member_label(&self, chat: ChatRef, label: String) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .set_member_label(&chat.id, &label)
                .await
        })
        .await
    }

    /// Locks or unlocks the chat on its network too, where the network has a chat lock.
    pub async fn set_chat_locked(&self, chat: ChatRef, locked: bool) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            shared
                .accounts
                .get(&chat.account_id)?
                .set_chat_locked(&chat.id, locked)
                .await
        })
        .await
    }

    /// Copies the core's data (accounts, keys, chats) into `dest_dir`, a folder that must not
    /// exist yet, consistently while everything keeps running: for the app's backup file. Logs
    /// are left out. Returns the bytes written. The copy is as sensitive as the data: delete it
    /// once it's packed.
    pub async fn snapshot_data(&self, dest_dir: String) -> Result<u64, CoreError> {
        let data_dir = self.shared.data_dir.clone();
        runtime::run(async move {
            tokio::task::spawn_blocking(move || {
                crate::backup::snapshot(&data_dir, std::path::Path::new(&dest_dir))
            })
            .await
            .map_err(|e| CoreError::storage(format!("the copy failed: {e}")))?
        })
        .await
    }

    /// The device switched networks (or came back online): reconnect every account now.
    pub async fn reconnect(&self) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let networks = shared.accounts.list();
            futures_util::future::join_all(networks.iter().map(|n| n.reconnect())).await;
            Ok(())
        })
        .await
    }

    /// `text` as a QR code, e.g. to share an invite link. `None` if it is too long.
    pub fn qr_code(&self, text: String) -> Option<QrMatrix> {
        crate::util::qr_matrix(&text)
    }

    /// Step 1 of signing in to Matrix: resolve `server` (a server name like `matrix.org` or a
    /// URL) and check it supports native sliding sync and a usable sign-in method.
    pub async fn matrix_begin_login(&self, server: String) -> Result<Arc<MatrixLogin>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let details = login::discover(&server, &shared.user_agent).await?;
            Ok(MatrixLogin::new(
                shared.matrix.clone(),
                shared.accounts.clone(),
                details,
            ))
        })
        .await
    }

    /// Starts linking a WhatsApp account as a device of the user's phone. `listener` receives QR
    /// codes to show, then the outcome; on success the account is added (accounts listeners
    /// fire). Keep the returned object while linking; closing it cancels.
    pub async fn whatsapp_begin_link(
        &self,
        listener: Arc<dyn WhatsAppLinkListener>,
    ) -> Result<Arc<WhatsAppLink>, CoreError> {
        let registry = self.shared.accounts.clone();
        runtime::run(async move {
            let listener = Arc::new(whatsapp_link::LinkListener(listener));
            let network = WhatsAppContext::begin_link(registry, listener).await?;
            Ok(WhatsAppLink::new(network))
        })
        .await
    }

    /// Links a WhatsApp account again after the phone unlinked it (its connection is
    /// `SignedOut`). Works like [`Self::whatsapp_begin_link`]; stored chats are kept, unless a
    /// different phone number is linked.
    pub async fn whatsapp_relink(
        &self,
        account_id: String,
        listener: Arc<dyn WhatsAppLinkListener>,
    ) -> Result<Arc<WhatsAppLink>, CoreError> {
        let registry = self.shared.accounts.clone();
        runtime::run(async move {
            let network = registry.get(&account_id)?;
            let listener = Arc::new(whatsapp_link::LinkListener(listener));
            let network = WhatsAppContext::relink(&network, registry, listener).await?;
            Ok(WhatsAppLink::new(network))
        })
        .await
    }

    /// Signs out of an account (on the server too, best effort) and deletes its local data.
    pub async fn sign_out(&self, account_id: String) -> Result<(), CoreError> {
        let registry = self.shared.accounts.clone();
        runtime::run(async move { registry.remove(&account_id, true).await }).await
    }

    // --- Diagnostics --------------------------------------------------------------------------

    /// Static facts about the loaded native library.
    pub fn info(&self) -> CoreInfo {
        CoreInfo {
            version: env!("CARGO_PKG_VERSION").to_owned(),
            arch: std::env::consts::ARCH.to_owned(),
            build_profile: if cfg!(debug_assertions) {
                "debug"
            } else {
                "release"
            }
            .to_owned(),
            runtime_worker_threads: u32::try_from(runtime::worker_threads()).unwrap_or(u32::MAX),
            data_dir: self.shared.data_dir.display().to_string(),
        }
    }

    /// Async round trip through the shared runtime: sleeps `delay_ms` on a Tokio timer, then
    /// reports which thread did the work.
    pub async fn ping(&self, delay_ms: u32) -> Result<Pong, CoreError> {
        let delay = Duration::from_millis(delay_ms.into());
        runtime::run(async move {
            let start = Instant::now();
            tokio::time::sleep(delay).await;
            Ok(Pong {
                thread_name: thread::current().name().unwrap_or("<unnamed>").to_owned(),
                slept_ms: millis(start.elapsed()),
            })
        })
        .await
    }

    /// Calls `listener` every `interval_ms` until the returned handle is cancelled.
    pub fn subscribe_heartbeat(
        &self,
        interval_ms: u32,
        listener: Arc<dyn HeartbeatListener>,
    ) -> Result<Arc<TaskHandle>, CoreError> {
        if interval_ms == 0 {
            return Err(CoreError::invalid_argument(
                "interval_ms must be greater than zero",
            ));
        }
        let period = Duration::from_millis(interval_ms.into());
        let started_at = self.started_at;
        Ok(TaskHandle::new(runtime::handle().spawn(async move {
            let mut ticker = tokio::time::interval(period);
            ticker.set_missed_tick_behavior(MissedTickBehavior::Delay);
            let mut sequence = 0u64;
            loop {
                ticker.tick().await;
                listener.on_heartbeat(Heartbeat {
                    sequence,
                    uptime_ms: millis(started_at.elapsed()),
                });
                sequence = sequence.wrapping_add(1);
            }
        })))
    }
}

/// How long a cached avatar is used before it's fetched again: a few days. Pictures are only
/// fetched as they're shown (WhatsApp: at most three at a time), never all at once; one that
/// changed is fetched again when the network says so (`subscribe_avatar_changes`).
const AVATAR_FRESH: Duration = Duration::from_secs(3 * 24 * 60 * 60);

/// Deletes the cached copies of `avatar` (small and full size, and "has none").
async fn forget_cached_avatar(shared: &Shared, account_id: &str, avatar: &str) {
    let dir = shared.cache_dir.join("avatars").join(account_id);
    for full in [false, true] {
        let path = dir.join(avatar_file(avatar, full));
        let _ = tokio::fs::remove_file(&path).await;
        let _ = tokio::fs::remove_file(path.with_extension("none")).await;
    }
}

/// An avatar from the disk cache (if younger than `fresh`), else fetched and cached: a file
/// path, or `None` if there is no picture.
async fn cached_avatar(
    shared: Arc<Shared>,
    account_id: String,
    avatar: String,
    full: bool,
    fresh: Duration,
) -> Result<Option<String>, CoreError> {
    runtime::run(async move {
        let dir = shared.cache_dir.join("avatars").join(&account_id);
        let path = dir.join(avatar_file(&avatar, full));
        let none = path.with_extension("none");
        let age = |p: &std::path::Path| {
            std::fs::metadata(p)
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.elapsed().ok())
        };
        // A Matrix picture never changes (a new one has a new address): once here, it stays.
        if age(&path).is_some_and(|a| a < fresh || avatar.starts_with("mxc://")) {
            return Ok(Some(path.to_string_lossy().into_owned()));
        }
        if age(&none).is_some_and(|a| a < fresh) {
            return Ok(None);
        }
        let network = shared.accounts.get(&account_id)?;
        let loaded = if full {
            network.load_full_avatar(&avatar).await
        } else {
            network.load_avatar(&avatar).await
        };
        match loaded {
            Ok(Some(bytes)) => {
                write_file(&dir, &path, &bytes).await?;
                let _ = tokio::fs::remove_file(&none).await;
                Ok(Some(path.to_string_lossy().into_owned()))
            }
            Ok(None) => {
                write_file(&dir, &none, &[]).await?;
                let _ = tokio::fs::remove_file(&path).await;
                Ok(None)
            }
            // Offline or rate-limited: an older picture is better than none.
            Err(e) if age(&path).is_some() => {
                tracing::debug!("avatar refresh failed: {e}");
                Ok(Some(path.to_string_lossy().into_owned()))
            }
            Err(e) => Err(e),
        }
    })
    .await
}

/// The cache file of an avatar: the small one, or the full-size one.
fn avatar_file(avatar: &str, full: bool) -> String {
    if full {
        format!("full-{}", cache_name(avatar))
    } else {
        cache_name(avatar)
    }
}

fn cache_name(key: &str) -> String {
    use sha2::{Digest, Sha256};
    Sha256::digest(key.as_bytes())
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// Writes `bytes` to `path` all at once (a partial file never appears under the final name).
async fn write_file(
    dir: &std::path::Path,
    path: &std::path::Path,
    bytes: &[u8],
) -> Result<(), CoreError> {
    let storage = |e: std::io::Error| CoreError::storage(format!("cannot write the cache: {e}"));
    tokio::fs::create_dir_all(dir).await.map_err(storage)?;
    let tmp = path.with_extension("part");
    tokio::fs::write(&tmp, bytes).await.map_err(storage)?;
    tokio::fs::rename(&tmp, path).await.map_err(storage)
}

/// Deletes cached files nobody opened for a month, and copies of sent files (`outgoing`, made
/// by the app to send them) after a week: a send that failed that long ago isn't retried.
async fn prune_cache(dir: PathBuf) {
    const MAX_AGE: Duration = Duration::from_secs(30 * 24 * 60 * 60);
    const MAX_OUTGOING_AGE: Duration = Duration::from_secs(7 * 24 * 60 * 60);
    let outgoing = dir.join("outgoing");
    let mut stack = vec![dir];
    while let Some(dir) = stack.pop() {
        let Ok(mut entries) = tokio::fs::read_dir(&dir).await else {
            continue;
        };
        let (max_age, used) = if dir == outgoing {
            (MAX_OUTGOING_AGE, false)
        } else {
            (MAX_AGE, true)
        };
        while let Ok(Some(entry)) = entries.next_entry().await {
            let Ok(meta) = entry.metadata().await else {
                continue;
            };
            if meta.is_dir() {
                stack.push(entry.path());
            } else if (if used { meta.accessed().or_else(|_| meta.modified()) } else { meta.modified() })
                .ok()
                .and_then(|t| t.elapsed().ok())
                .is_some_and(|age| age > max_age)
                && entry.file_name() != storage::INDEX
            {
                let _ = tokio::fs::remove_file(entry.path()).await;
            }
        }
    }
}

fn millis(duration: Duration) -> u64 {
    u64::try_from(duration.as_millis()).unwrap_or(u64::MAX)
}

/// Static facts about the loaded native library.
#[derive(Debug, Clone, uniffi::Record)]
pub struct CoreInfo {
    /// Version of the `estuary-core` crate.
    pub version: String,
    /// CPU architecture the library was compiled for, e.g. `aarch64`.
    pub arch: String,
    /// `debug` or `release`.
    pub build_profile: String,
    /// Number of worker threads in the shared Tokio runtime.
    pub runtime_worker_threads: u32,
    /// Directory where the core keeps its state.
    pub data_dir: String,
}

/// Result of [`EstuaryCore::ping`].
#[derive(Debug, Clone, uniffi::Record)]
pub struct Pong {
    /// Name of the thread that ran the request; proves it ran on the shared runtime.
    pub thread_name: String,
    /// How long the request slept on a Tokio timer, as measured inside Rust.
    pub slept_ms: u64,
}

/// One tick of the diagnostic heartbeat stream.
#[derive(Debug, Clone, uniffi::Record)]
pub struct Heartbeat {
    /// 0 for the first heartbeat of a subscription, then increasing by one.
    pub sequence: u64,
    /// Milliseconds since the [`EstuaryCore`] was created.
    pub uptime_ms: u64,
}

/// Receives heartbeats. Implemented in Kotlin; called on a core thread, so return quickly.
#[uniffi::export(foreign)]
pub trait HeartbeatListener: Send + Sync {
    fn on_heartbeat(&self, heartbeat: Heartbeat);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_config(name: &str) -> CoreConfig {
        CoreConfig {
            data_dir: std::env::temp_dir()
                .join(format!("estuary-core-{name}-{}", std::process::id()))
                .display()
                .to_string(),
            store_key: vec![9; 32],
            device_display_name: "test".into(),
            user_agent: "estuary-test".into(),
            oauth: OAuthClientConfig {
                client_name: "Estuary".into(),
                client_uri: "https://estuary.devs.surf".into(),
                redirect_uri: "surf.devs.estuary:/oauth/callback".into(),
                policy_uri: None,
                tos_uri: None,
                logo_uri: None,
            },
            cache_dir: None,
        }
    }

    #[test]
    fn new_rejects_empty_data_dir_and_short_key() {
        let mut config = test_config("bad");
        config.data_dir = " ".into();
        assert!(matches!(
            EstuaryCore::new(config),
            Err(CoreError::InvalidArgument { .. })
        ));
        let mut config = test_config("bad-key");
        config.store_key = vec![1; 8];
        assert!(matches!(
            EstuaryCore::new(config),
            Err(CoreError::InvalidArgument { .. })
        ));
    }

    #[tokio::test]
    async fn starts_signed_out_and_ping_uses_core_runtime() {
        let core = EstuaryCore::new(test_config("start")).unwrap();
        core.start().await.unwrap();
        assert!(core.shared.accounts.list().is_empty());
        let pong = core.ping(1).await.unwrap();
        assert_eq!(pong.thread_name, runtime::THREAD_NAME);
    }
}
