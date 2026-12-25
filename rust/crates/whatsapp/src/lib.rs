//! WhatsApp backend: whatsapp-rust behind the [`Network`] trait, as a linked device.
//!
//! - [`WhatsAppContext`] restores saved accounts ([`Backend`]) and starts new links.
//! - [`WhatsAppNetwork`] is one account. While linked it runs a *session*: the whatsapp-rust client
//!   (which reconnects by itself) and an event loop that writes everything worth keeping into our
//!   [`MessageStore`]. A task mirrors the store's chat list; another imports history sync off the
//!   live event path.
//!
//! If the phone unlinks the device, the session ends for good: its keys are deleted, nothing is
//! retried, and the account shows as signed out (with its stored chats) until the user relinks.
//!
//! Each account's directory holds `whatsapp.db` (whatsapp-rust's session and Signal keys) and
//! `messages.db` (chats, messages and names, which whatsapp-rust doesn't keep). People are stored
//! under stable identity ids that cover both their phone-number JID and their LID (see
//! [`messages`]).

mod call_log;
pub mod calls;
mod channels;
mod comments;
mod community;
mod convert;
mod disappearing;
mod extras;
mod group_events;
mod history;
mod http;
mod links;
mod lists;
mod markup;
mod media_extra;
mod mentions;
mod message_info;
pub(crate) mod messages;
mod outgoing;
mod payments;
mod poll_answers;

/// WhatsApp's newer poll options (see `WhatsAppNetwork::send_poll`).
#[derive(Debug, Clone, Default)]
pub(crate) struct PollExtras {
    /// Everyone may add answers.
    pub(crate) allow_add: bool,
    /// Voting closes then (Unix ms).
    pub(crate) ends_at_ms: Option<u64>,
    /// Voters' names are hidden.
    pub(crate) anonymous: bool,
    /// A quiz with this right answer.
    pub(crate) correct: Option<String>,
}
mod reupload;
mod rich;
pub mod scheduled;
mod settings;
mod status;
mod sticker_import;
mod sync_actions;
mod timeline;
mod updates;
mod view_once;

use std::{
    any::Any,
    collections::{HashMap, HashSet},
    path::Path,
    sync::{
        Arc, Mutex as StdMutex, MutexGuard, PoisonError, RwLock, Weak,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::Duration,
};

use async_trait::async_trait;
use futures_util::{StreamExt, stream::BoxStream};
use tokio::sync::{Mutex, mpsc, watch};
use tracing::{debug, info, warn};
use whatsapp_rust::{
    Jid,
    pair_code::PairCodeOptions,
    prelude::{Bot, BotHandle, Client, Event, EventHandler, MessageBuilderExt, MessageInfo, wa},
    types::{
        events::{DecryptFailMode, Receipt},
        presence::ReceiptType,
    },
    wacore::{stanza::groups::GroupNotificationAction, store::DevicePropsOverride},
    wacore_binary::JidExt,
};
use whatsapp_rust_sqlite_storage::SqliteStore;

use self::{
    convert::{
        Incoming, Quote, incoming, is_supported_chat, media_reference, phone_label, quote,
        quote_text,
    },
    http::ReqwestHttpClient,
    messages::{
        ChatRow, DueReceipt, GroupInfo, MessageStore, NewMessage, PersonRow, Status, StoredBody,
        StoredReply, StoredResponse, StoredRsvp,
    },
};
use estuary_base::networks::{Network, NetworkSpace, NetworkSpaceView, NetworkTimeline};
use estuary_base::{
    accounts::{AccountHandle, AccountRegistry, Backend, NewAccount},
    api::types::{
        Account, AccountDetails, ChatPreview, ChatRef, ChatSummary, ConnectionState, EventContent,
        NetworkKind, NewRoom, PersonResult, WhatsAppLinkEvent,
    },
    error::CoreError,
    runtime::{self, AbortOnDrop},
    search::{MessageMatch, MessageQuery},
    util::watch_stream,
};

/// Whether WhatsApp's Status and Channels are wanted (Preferences â€º WhatsApp Status / Channels;
/// the same for every account). Returns which were just turned on: `(status, channels)`. Then
/// call [`WhatsAppNetwork::updates_changed`] on every account.
pub fn set_updates(status: bool, channels: bool) -> (bool, bool) {
    updates::set(status, channels)
}

pub use sync_actions::set_sync_deletes;

/// Receives the QR codes and the outcome of linking an account. estuary-core passes Kotlin's
/// `WhatsAppLinkListener` through it.
pub trait WhatsAppLinkListener: Send + Sync {
    fn on_event(&self, event: WhatsAppLinkEvent);
}

/// How long to let store writes settle before rebuilding the chat list (history sync writes a
/// lot at once).
const CHAT_LIST_DEBOUNCE: Duration = Duration::from_millis(250);

/// How often the full lists of groups and channels are fetched again (after a connect).
const RESYNC_EVERY: Duration = Duration::from_secs(12 * 60 * 60);
/// When the groups (and the channels) were last fetched in full, in ms (the store's meta).
/// Linking another number forgets every key ending in `_synced_ms` (see `MessageStore::clear`).
const META_GROUPS_SYNCED_MS: &str = "groups_synced_ms";
const META_CHANNELS_SYNCED_MS: &str = "channels_synced_ms";
/// When people's phone numbers and LIDs were last matched up, and the account's timer for new
/// chats last read, after a connect.
const META_PEOPLE_SYNCED_MS: &str = "people_synced_ms";
const META_DEFAULT_TIMER_SYNCED_MS: &str = "default_timer_synced_ms";

/// The longest member tag WhatsApp phones accept.
const MAX_MEMBER_LABEL_CHARS: usize = 30;

/// Shared group history (at most a hundred or so messages) never comes near this; anything
/// bigger is cut off rather than filling memory.
const MAX_SHARED_HISTORY_BYTES: u64 = 16 * 1024 * 1024;

/// How this device appears in WhatsApp's Linked devices list.
const DEVICE_NAME: &str = "Estuary";

const SESSION_DB: &str = "whatsapp.db";
const MESSAGES_DB: &str = "messages.db";

/// Keys in the message store's `meta` table: what we show for the account while unlinked.
const META_NUMBER: &str = "number";
const META_PUSH_NAME: &str = "push_name";
/// When this device was linked: messages from before it aren't notified.
const META_LINKED_AT: &str = "linked_at";
/// Set once the mutes made before Estuary stored them were downloaded.
const META_MUTES_SYNCED: &str = "mutes_synced";
/// Set once contact names stored by 0.1 were repaired (see `repair_names_once`).
const META_NAMES_REPAIRED: &str = "names_repaired";

const UNLINKED: &str = "WhatsApp unlinked this device. Relink it to keep receiving messages.";

/// Restores saved WhatsApp accounts.
pub struct WhatsAppContext;

#[async_trait]
impl Backend for WhatsAppContext {
    fn kind(&self) -> NetworkKind {
        NetworkKind::WhatsApp
    }

    async fn restore(&self, account: AccountHandle) -> Result<Arc<dyn Network>, CoreError> {
        let network = WhatsAppNetwork::create(account).await?;
        if tokio::fs::try_exists(network.handle.dir().join(SESSION_DB))
            .await
            .unwrap_or(false)
        {
            network.start_session(None).await?;
            if network.client_opt().and_then(|c| c.pn()).is_none() {
                // An unfinished relink: nothing to connect with.
                network.drop_session(UNLINKED).await;
            }
        } else {
            network.set_connection(ConnectionState::SignedOut {
                message: UNLINKED.to_owned(),
            });
        }
        Ok(network)
    }
}

impl WhatsAppContext {
    /// Starts linking a new account. `listener` receives QR codes and the outcome; the network is
    /// only added to the registry once linking succeeds.
    pub async fn begin_link(
        registry: Arc<AccountRegistry>,
        listener: Arc<dyn WhatsAppLinkListener>,
    ) -> Result<Arc<WhatsAppNetwork>, CoreError> {
        let new = registry.begin(NetworkKind::WhatsApp).await?;
        let network = WhatsAppNetwork::create(new.handle().clone()).await?;
        network
            .start_session(Some(PendingLink {
                new: Some(new),
                previous_number: None,
                registry,
                listener,
                paired: false,
            }))
            .await?;
        Ok(network)
    }

    /// Links an existing, unlinked account again.
    pub async fn relink(
        network: &Arc<dyn Network>,
        registry: Arc<AccountRegistry>,
        listener: Arc<dyn WhatsAppLinkListener>,
    ) -> Result<Arc<WhatsAppNetwork>, CoreError> {
        let network = network
            .as_any()
            .downcast_ref::<WhatsAppNetwork>()
            .and_then(|n| n.me.upgrade())
            .ok_or_else(|| CoreError::invalid_argument("not a WhatsApp account"))?;
        if network.client_opt().is_some() {
            return Err(CoreError::invalid_argument("this account is still linked"));
        }
        let previous_number =
            Some(network.account.borrow().user_id.clone()).filter(|number| !number.is_empty());
        network
            .start_session(Some(PendingLink {
                new: None,
                previous_number,
                registry,
                listener,
                paired: false,
            }))
            .await?;
        Ok(network)
    }
}

/// A link in progress, and who to tell how it goes. `new` is the directory of a new account;
/// `None` when relinking an existing one.
struct PendingLink {
    new: Option<NewAccount>,
    /// Relinking: the number the stored chats belong to.
    previous_number: Option<String>,
    registry: Arc<AccountRegistry>,
    listener: Arc<dyn WhatsAppLinkListener>,
    /// The phone confirmed the link; it completes on the next connect (can take ~20 s).
    paired: bool,
}

/// A running client. Dropping it stops the event loop.
struct Session {
    bot: BotHandle,
    _events: AbortOnDrop<()>,
}

/// One WhatsApp account (or a link in progress).
pub struct WhatsAppNetwork {
    /// Ourselves, for tasks and timelines (which must not keep the account alive).
    me: Weak<Self>,
    handle: AccountHandle,
    store: MessageStore,
    /// `None` until the store has been read.
    chats: watch::Receiver<Option<Vec<ChatSummary>>>,
    /// Communities, as spaces; `None` until the store has been read.
    spaces: watch::Receiver<Option<Vec<NetworkSpace>>>,
    /// Groups the server last said we're in.
    joined: StdMutex<HashSet<String>>,
    account: watch::Sender<Account>,
    /// The client of the current session; `None` while unlinked.
    client: RwLock<Option<Arc<Client>>>,
    session: Mutex<Option<Session>>,
    /// Bumped per session, so events still queued from an ended session are ignored.
    generation: AtomicU64,
    link: StdMutex<Option<PendingLink>>,
    /// Set while we sign out ourselves, so the resulting "logged out" event isn't mistaken for
    /// the phone unlinking us.
    signing_out: AtomicBool,
    /// Our own identity id, once linked.
    own_id: StdMutex<Option<String>>,
    /// Groups whose name we already tried to fetch in this session.
    named_groups: StdMutex<HashSet<String>>,
    /// The work done after connecting is running ([`Self::after_connect`]).
    after_connect_running: AtomicBool,
    /// Held while read receipts are sent ([`Self::send_due_receipts`]).
    sending_receipts: Mutex<()>,
    history: mpsc::UnboundedSender<Arc<Event>>,
    /// New messages to notify.
    incoming: tokio::sync::broadcast::Sender<estuary_base::api::types::IncomingMessage>,
    /// New reactions to the user's messages, to notify.
    reactions: tokio::sync::broadcast::Sender<estuary_base::api::types::IncomingReaction>,
    /// Messages deleted for everyone, for their notifications to go.
    removed: tokio::sync::broadcast::Sender<estuary_base::api::types::RemovedMessage>,
    /// The chats locked on WhatsApp (chat ids), for Estuary's locked chats to follow.
    locked_chats: watch::Sender<Vec<String>>,
    /// Who is typing where.
    typing: tokio::sync::broadcast::Sender<Typing>,
    /// Whether people are online or when they last were, by their direct chat's id: the latest
    /// heard (WhatsApp says it once on subscribing, then on changes), and the changes.
    presence: StdMutex<HashMap<String, estuary_base::api::types::PersonPresence>>,
    presence_changes: tokio::sync::broadcast::Sender<(String, estuary_base::api::types::PersonPresence)>,
    /// Messages starred or unstarred on the phone (see `sync_actions`).
    star_changes: tokio::sync::broadcast::Sender<estuary_base::networks::StarChange>,
    /// Avatars (`avatar_url`s) whose picture changed (see `Network::avatar_changes`).
    avatar_changes: tokio::sync::broadcast::Sender<String>,
    /// Status updates came, went or were seen (see `status`).
    status_changes: tokio::sync::broadcast::Sender<()>,
    /// Voice calls: offers ringing, and the call going on.
    calls: calls::Calls,
    /// Open chat screens: we show as online while there is one, like WhatsApp Web.
    open_chats: std::sync::atomic::AtomicUsize,
    /// Our messages being sent right now (see `outgoing`).
    sending: outgoing::Sending,
    /// Group members for mention search, by group: fetched at most every few minutes, as a big
    /// group's are slow to fetch and to match to identities (see `members`).
    group_members: StdMutex<HashMap<String, FetchedMembers>>,
    tasks: StdMutex<Vec<AbortOnDrop<()>>>,
}

/// A group's members, and when they were fetched.
type FetchedMembers = (std::time::Instant, Arc<Vec<GroupMember>>);

/// A group member as the group lists them, with their identity id and name (address book or push
/// name), if known.
struct GroupMember {
    wire: Jid,
    phone: Option<Jid>,
    id: String,
    name: Option<String>,
}

/// How long a group's members are reused for mention search.
const GROUP_MEMBERS_TTL: Duration = Duration::from_secs(5 * 60);

/// Someone started or stopped typing in a chat.
#[derive(Debug, Clone)]
pub(crate) struct Typing {
    pub(crate) chat: String,
    pub(crate) sender: String,
    pub(crate) name: String,
    pub(crate) composing: bool,
    /// Recording a voice message (while `composing`).
    pub(crate) recording: bool,
}

/// Hands every client event of one session to its event loop, in order. Runs inline on the
/// client's dispatch path, so it only enqueues.
struct Forwarder(mpsc::UnboundedSender<Arc<Event>>);

impl EventHandler for Forwarder {
    fn handle_event(&self, event: Arc<Event>) {
        let _ = self.0.send(event);
    }
}

fn locked<T>(mutex: &StdMutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

impl WhatsAppNetwork {
    /// The account without a session.
    async fn create(handle: AccountHandle) -> Result<Arc<Self>, CoreError> {
        let store = MessageStore::open(handle.dir().join(MESSAGES_DB)).await?;
        // Nothing is sending yet: whatever still says "being sent" was cut short.
        match store.fail_interrupted_sends(outgoing::INTERRUPTED).await {
            Ok(0) => {}
            Ok(chats) => info!(chats, "marked interrupted WhatsApp sends as failed"),
            Err(e) => warn!("cannot mark interrupted WhatsApp sends: {e}"),
        }
        let account = Account {
            id: handle.id().to_string(),
            network: NetworkKind::WhatsApp,
            user_id: store.meta(META_NUMBER).await?.unwrap_or_default(),
            display_name: store.meta(META_PUSH_NAME).await?,
            connection: ConnectionState::Connecting,
            details: AccountDetails::WhatsApp { device_id: 0 },
        };
        let (chats_tx, chats) = watch::channel(None);
        let (spaces_tx, spaces) = watch::channel(None);
        let (history_tx, history_rx) = mpsc::unbounded_channel();
        let network = Arc::new_cyclic(|me| Self {
            me: me.clone(),
            handle,
            store,
            chats,
            spaces,
            joined: StdMutex::new(HashSet::new()),
            account: watch::channel(account).0,
            client: RwLock::new(None),
            session: Mutex::new(None),
            generation: AtomicU64::new(0),
            link: StdMutex::new(None),
            signing_out: AtomicBool::new(false),
            own_id: StdMutex::new(None),
            named_groups: StdMutex::new(HashSet::new()),
            after_connect_running: AtomicBool::new(false),
            sending_receipts: Mutex::new(()),
            history: history_tx,
            incoming: tokio::sync::broadcast::channel(64).0,
            reactions: tokio::sync::broadcast::channel(32).0,
            removed: tokio::sync::broadcast::channel(32).0,
            locked_chats: watch::channel(Vec::new()).0,
            typing: tokio::sync::broadcast::channel(32).0,
            presence: StdMutex::new(HashMap::new()),
            presence_changes: tokio::sync::broadcast::channel(16).0,
            star_changes: tokio::sync::broadcast::channel(64).0,
            avatar_changes: tokio::sync::broadcast::channel(64).0,
            status_changes: tokio::sync::broadcast::channel(16).0,
            calls: calls::Calls::new(),
            open_chats: std::sync::atomic::AtomicUsize::new(0),
            sending: outgoing::Sending::default(),
            group_members: StdMutex::new(HashMap::new()),
            tasks: StdMutex::new(Vec::new()),
        });
        locked(&network.tasks).extend([
            runtime::spawn_guarded(mirror_chats(
                network.store.clone(),
                network.handle.id().clone(),
                chats_tx,
                spaces_tx,
            )),
            runtime::spawn_guarded(import_history(network.me.clone(), history_rx)),
            runtime::spawn_guarded(disappearing::sweep_expired(network.store.clone())),
            runtime::spawn_guarded({
                let network = Arc::downgrade(&network);
                async move {
                    if let Some(network) = network.upgrade() {
                        network.publish_locked_chats().await;
                    }
                }
            }),
        ]);
        Ok(network)
    }

    /// Starts a client on `whatsapp.db`: connects with the stored session, or (with no session)
    /// starts linking and reports to `link`.
    async fn start_session(self: &Arc<Self>, link: Option<PendingLink>) -> Result<(), CoreError> {
        let mut session = self.session.lock().await;
        if session.is_some() {
            return Err(CoreError::invalid_argument("WhatsApp is already running"));
        }
        let session_db = self.handle.dir().join(SESSION_DB);
        let backend = SqliteStore::open(&session_db.to_string_lossy())
            .await
            .map_err(|e| CoreError::storage(format!("cannot open the WhatsApp session: {e}")))?;
        let http = ReqwestHttpClient::new()
            .map_err(|e| CoreError::network(format!("cannot set up HTTP: {e}")))?;

        let generation = self.generation.fetch_add(1, Ordering::SeqCst) + 1;
        let (events_tx, events_rx) = mpsc::unbounded_channel();
        // Post-quantum (PQXDH) 1:1 sessions where WhatsApp turns them on, as WhatsApp Web does:
        // the server's A/B props decide, and the session store keeps the Kyber prekeys. Sessions
        // made before stay as they are. (whatsapp-rust 0.9 keeps it opt-in: live interop is new.)
        let mut options = whatsapp_rust::ClientOptions::default();
        options.pq_signal_policy = whatsapp_rust::PqSignalPolicy::FollowServer;
        let bot = Bot::builder()
            .with_backend(backend)
            .with_client_options(options)
            .with_http_client(http)
            // The name in the phone's Linked devices list is the OS name we register with; the
            // platform type only picks the icon (UNKNOWN: a generic one rather than a browser's).
            // Sent once, when linking.
            .with_device_props(
                DevicePropsOverride::new()
                    .with_os(DEVICE_NAME)
                    .with_platform_type(wa::device_props::PlatformType::UNKNOWN),
            )
            .with_event_handler(Forwarder(events_tx))
            .build()
            .await
            .map_err(|e| CoreError::network(format!("cannot start WhatsApp: {e}")))?;
        *self.client.write().unwrap_or_else(PoisonError::into_inner) = Some(bot.client());
        // Before connecting, so the first QR code reaches the listener.
        *locked(&self.link) = link;
        self.set_connection(ConnectionState::Connecting);
        let events = runtime::spawn_guarded(run_events(self.me.clone(), generation, events_rx));
        // Connects now, and reconnects by itself (with backoff) from now on.
        *session = Some(Session {
            bot: bot.spawn(),
            _events: events,
        });
        Ok(())
    }

    /// Stops the current session's client, if any.
    async fn end_session(&self) {
        let session = self.session.lock().await.take();
        *self.client.write().unwrap_or_else(PoisonError::into_inner) = None;
        self.generation.fetch_add(1, Ordering::SeqCst);
        if let Some(session) = session
            && tokio::time::timeout(Duration::from_secs(5), session.bot.shutdown())
                .await
                .is_err()
        {
            warn!("WhatsApp client did not stop in time");
        }
    }

    /// Ends the session for good: stops the client and deletes its keys, keeping stored chats.
    async fn drop_session(&self, message: &str) {
        self.end_session().await;
        delete_session_files(self.handle.dir()).await;
        self.set_connection(ConnectionState::SignedOut {
            message: message.to_owned(),
        });
    }

    fn client_opt(&self) -> Option<Arc<Client>> {
        self.client
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    fn client(&self) -> Result<Arc<Client>, CoreError> {
        self.client_opt()
            .ok_or_else(|| CoreError::not_signed_in("WhatsApp is unlinked; relink it in Settings"))
    }

    fn set_connection(&self, connection: ConnectionState) {
        self.account.send_if_modified(|account| {
            let changed = account.connection != connection;
            account.connection = connection;
            changed
        });
    }

    /// Updates the account from the client and remembers it for while we're unlinked.
    async fn refresh_account(&self) {
        let Some(client) = self.client_opt() else {
            return;
        };
        let Some(pn) = client.pn() else {
            return;
        };
        let number = phone_label(&pn.to_non_ad());
        let push_name = Some(client.push_name()).filter(|name| !name.is_empty());
        self.account.send_modify(|account| {
            account.user_id = number.clone();
            account.details = AccountDetails::WhatsApp {
                device_id: u32::from(pn.device),
            };
            if push_name.is_some() {
                account.display_name = push_name.clone();
            }
        });
        let _ = self.store.set_meta(META_NUMBER, number).await;
        if let Some(name) = push_name {
            let _ = self.store.set_meta(META_PUSH_NAME, name).await;
        }
    }

    /// A profile picture: `preview` is WhatsApp's small version.
    async fn profile_picture(
        &self,
        avatar: &str,
        preview: bool,
    ) -> Result<Option<Vec<u8>>, CoreError> {
        static LIMIT: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(3);
        let _permit = LIMIT
            .acquire()
            .await
            .map_err(|_| CoreError::network("shutting down"))?;
        let jid: Jid = avatar
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad avatar: {e}")))?;
        use whatsapp_rust::{ProfilePictureRequest, ProfilePictureTarget, ProfilePictureType};
        let target = if jid.is_group() {
            ProfilePictureTarget::Group(&jid)
        } else {
            ProfilePictureTarget::Contact(&jid)
        };
        let kind = if preview {
            ProfilePictureType::Preview
        } else {
            ProfilePictureType::Full
        };
        let picture = self
            .client()?
            .pictures()
            .lookup(ProfilePictureRequest::new(target, kind))
            .await
            .map_err(|e| CoreError::network(format!("cannot get the profile picture: {e}")))?
            .into_found();
        let Some(picture) = picture else {
            return Ok(None);
        };
        let response = http_client()
            .get(&picture.url)
            .send()
            .await
            .and_then(reqwest::Response::error_for_status)
            .map_err(|e| CoreError::network(format!("cannot download the profile picture: {e}")))?;
        let bytes = response
            .bytes()
            .await
            .map_err(|e| CoreError::network(format!("cannot download the profile picture: {e}")))?;
        Ok(Some(bytes.to_vec()))
    }

    /// Our own identity id (covering our phone number and LID).
    async fn own_id(&self) -> Result<String, CoreError> {
        if let Some(id) = locked(&self.own_id).clone() {
            return Ok(id);
        }
        let client = self.client()?;
        let pn = client
            .pn()
            .ok_or_else(|| CoreError::not_signed_in("WhatsApp isn't linked yet"))?;
        let mut forms = vec![pn.to_non_ad().to_string()];
        forms.extend(client.lid().map(|lid| lid.to_non_ad().to_string()));
        let id = self.store.resolve(forms).await?;
        *locked(&self.own_id) = Some(id.clone());
        Ok(id)
    }

    /// The stable id of the person (or group) `jid`, using `alt` (the other form WhatsApp sent
    /// along) or the client's LID↔phone-number mapping to tie both forms together.
    async fn identity(&self, jid: &Jid, alt: Option<&Jid>) -> Result<String, CoreError> {
        if !(jid.is_pn() || jid.is_lid()) {
            return Ok(jid.to_non_ad().to_string());
        }
        self.store.resolve(self.person_forms(jid, alt).await).await
    }

    /// [`Self::identity`] of many people (JID, and the other form WhatsApp sent along) with
    /// their names, in one call to the store: a big group has thousands. In the order asked.
    async fn identities(
        &self,
        people: &[(&Jid, Option<&Jid>)],
    ) -> Result<Vec<PersonRow>, CoreError> {
        let mut forms = Vec::with_capacity(people.len());
        for (jid, alt) in people {
            forms.push(self.person_forms(jid, *alt).await);
        }
        self.store.people(forms).await
    }

    /// The forms (phone number first, then LID) person `jid` is known by, see [`Self::identity`].
    async fn person_forms(&self, jid: &Jid, alt: Option<&Jid>) -> Vec<String> {
        let jid = jid.to_non_ad();
        let mut other = alt
            .map(Jid::to_non_ad)
            .filter(|alt| (alt.is_pn() || alt.is_lid()) && alt.is_pn() != jid.is_pn());
        if other.is_none()
            && let Some(client) = self.client_opt()
            && let Ok(Some(entry)) = client.get_lid_pn_entry(&jid).await
        {
            other = Some(if jid.is_lid() {
                Jid::pn(&*entry.phone_number)
            } else {
                Jid::lid(&*entry.lid)
            });
        }
        let mut forms = vec![jid];
        forms.extend(other);
        // Phone number first: it becomes the id of a new identity.
        forms.sort_by_key(|form| !form.is_pn());
        forms.iter().map(ToString::to_string).collect()
    }

    // --- Linking ---------------------------------------------------------------------------

    fn link_event(&self, event: WhatsAppLinkEvent) {
        if let Some(link) = locked(&self.link).as_ref() {
            link.listener.on_event(event);
        }
    }

    /// Ends an unfinished link: tells the listener, stops the client and cleans up.
    fn fail_link(&self, message: &str) {
        let Some(link) = locked(&self.link).take() else {
            return;
        };
        link.listener.on_event(WhatsAppLinkEvent::Failed {
            message: message.to_owned(),
        });
        let Some(this) = self.me.upgrade() else {
            return;
        };
        // Detached: ending the session stops the event loop this may be running on.
        runtime::handle().spawn(async move { this.abandon_link(link).await });
    }

    async fn abandon_link(&self, link: PendingLink) {
        if link.new.is_some() {
            // A new account: dropping `link` deletes its directory once the client stopped.
            self.end_session().await;
        } else {
            self.drop_session(UNLINKED).await;
        }
        drop(link);
    }

    /// Called when connected: if linking, the account is ready now.
    async fn finish_link(self: &Arc<Self>) {
        let linked = self.client_opt().and_then(|c| c.pn()).is_some();
        if !linked {
            return;
        }
        let Some(link) = locked(&self.link).take() else {
            return;
        };
        match link.new {
            Some(new) => {
                let network: Arc<dyn Network> = self.clone();
                match link.registry.add(new, network).await {
                    Ok(account) => {
                        info!("linked a WhatsApp account");
                        let _ = self
                            .store
                            .set_meta(
                                META_LINKED_AT,
                                chrono::Utc::now().timestamp_millis().to_string(),
                            )
                            .await;
                        // A new account has no names from 0.1 to repair.
                        let _ = self
                            .store
                            .set_meta(META_NAMES_REPAIRED, "1".to_owned())
                            .await;
                        link.listener
                            .on_event(WhatsAppLinkEvent::Linked { account });
                    }
                    Err(e) => link.listener.on_event(WhatsAppLinkEvent::Failed {
                        message: e.to_string(),
                    }),
                }
            }
            None => {
                // Relinked. A different phone number is a different account: start afresh.
                let current = self.account.borrow().user_id.clone();
                if link
                    .previous_number
                    .is_some_and(|previous| previous != current)
                    && let Err(e) = self.store.clear().await
                {
                    warn!("cannot clear the previous WhatsApp account's chats: {e}");
                }
                *locked(&self.own_id) = None;
                self.refresh_account().await;
                info!("relinked a WhatsApp account");
                let _ = self
                    .store
                    .set_meta(
                        META_LINKED_AT,
                        chrono::Utc::now().timestamp_millis().to_string(),
                    )
                    .await;
                link.listener.on_event(WhatsAppLinkEvent::Linked {
                    account: self.account.borrow().clone(),
                });
            }
        }
    }

    pub async fn request_pair_code(&self, phone_number: &str) -> Result<String, CoreError> {
        if locked(&self.link).is_none() {
            return Err(CoreError::invalid_argument("not linking a device"));
        }
        let digits = convert::parse_phone_number(phone_number).ok_or_else(|| {
            CoreError::invalid_argument("enter your phone number with its country code")
        })?;
        let client = self.client()?;
        // The request needs the connection that is being set up in the background.
        client
            .wait_for_socket_ready(Duration::from_secs(30))
            .await
            .map_err(|_| CoreError::network("can't reach WhatsApp; check your connection"))?;
        client
            .pair_with_code(PairCodeOptions {
                phone_number: digits,
                // The phone's "link this device?" prompt must name a browser and a real OS
                // ("Chrome (Android)"); WhatsApp rejects other names there.
                display_os: Some("Android".to_owned()),
                ..Default::default()
            })
            .await
            .map_err(|e| CoreError::network(format!("cannot get a pairing code: {e}")))
    }

    /// Abandons an unfinished link. Does nothing once linking has finished.
    /// The link screen closed. Before the phone confirmed, that cancels the link; after, the
    /// link finishes in the background (cancelling then would leave a dead device on the phone).
    pub async fn cancel_link(&self) {
        let link = {
            let mut link = locked(&self.link);
            if link.as_ref().is_some_and(|l| l.paired) {
                info!("link screen closed after pairing; finishing the link in the background");
                return;
            }
            link.take()
        };
        if let Some(link) = link {
            self.abandon_link(link).await;
        }
    }

    // --- Events ----------------------------------------------------------------------------

    async fn on_event(self: &Arc<Self>, event: &Arc<Event>) {
        match &**event {
            Event::Connected(_) => {
                self.set_connection(ConnectionState::Connected);
                // Our account (number) is only known after the first connect of a new link.
                self.refresh_account().await;
                // The client announces itself as online on every connect, which would show us
                // online to contacts and silence notifications on the phone. Estuary isn't
                // "using WhatsApp" just by running.
                if let Some(client) = self.client_opt()
                    && let Err(e) = client.presence().set_unavailable().await
                {
                    warn!("cannot set WhatsApp presence: {e}");
                }
                self.finish_link().await;
                // What was read while offline.
                self.send_receipts_later();
                self.after_connect();
            }
            Event::Disconnected(_) => self.set_connection(ConnectionState::Connecting),
            Event::PairingQrCode(qr) => {
                if let Some(qr_matrix) = estuary_base::util::qr_matrix(&qr.code) {
                    self.link_event(WhatsAppLinkEvent::QrCode {
                        qr: qr_matrix,
                        expires_in_ms: u64::try_from(qr.timeout.as_millis()).unwrap_or(u64::MAX),
                    });
                }
            }
            Event::PairSuccess(_) => {
                if let Some(link) = locked(&self.link).as_mut() {
                    link.paired = true;
                }
                self.link_event(WhatsAppLinkEvent::Pairing);
            }
            Event::PairError(e) => self.fail_link(&format!("linking failed: {}", e.error)),
            Event::PairingQrCodesExhausted(_) => {
                self.fail_link("the QR code expired before it was scanned");
            }
            Event::LoggedOut(logout) => {
                if locked(&self.link).is_some() {
                    self.fail_link("WhatsApp refused to link this device");
                } else if !self.signing_out.load(Ordering::SeqCst) {
                    warn!(reason = ?logout.reason, "WhatsApp unlinked this device");
                    let message = format!("{UNLINKED} (WhatsApp said: {:?})", logout.reason);
                    let this = self.clone();
                    runtime::handle().spawn(async move { this.drop_session(&message).await });
                }
            }
            Event::StreamReplaced(_) => self.set_connection(ConnectionState::Error {
                message: "this device's WhatsApp session was opened elsewhere".to_owned(),
            }),
            Event::TemporaryBan(ban) => self.set_connection(ConnectionState::Error {
                message: format!(
                    "WhatsApp temporarily banned this account ({:?}, {} hours left)",
                    ban.code,
                    ban.expire.as_secs() / 3600
                ),
            }),
            Event::ClientOutdated(_) => {
                let message = "WhatsApp no longer accepts this version of Estuary".to_owned();
                self.fail_link(&message);
                self.set_connection(ConnectionState::Error { message });
            }
            // Logged out while we were away (unlinked on the phone, account locked): like an
            // unlink, so the account shows Relink instead of a connection error forever.
            Event::ConnectFailure(failure)
                if failure.reason.is_logged_out() && locked(&self.link).is_none() =>
            {
                warn!(reason = ?failure.reason, "WhatsApp logged this device out");
                let message = format!("{UNLINKED} (WhatsApp said: {:?})", failure.reason);
                let this = self.clone();
                runtime::handle().spawn(async move { this.drop_session(&message).await });
            }
            Event::ConnectFailure(failure) if !failure.reason.should_reconnect() => {
                let message = format!("WhatsApp refused the connection ({:?})", failure.reason);
                self.fail_link(&message);
                self.set_connection(ConnectionState::Error { message });
            }
            Event::Messages(batch) => {
                for message in batch.iter() {
                    // A comment comes as the message in it: what it answers is beside it.
                    let post = message.comment_target.as_deref().and_then(comments::post_id);
                    self.on_message(&message.info, &message.message, post).await;
                }
            }
            Event::UndecryptableMessage(failed) => {
                // WhatsApp asks the sender's device to retry; the real message then replaces
                // this placeholder. "Hide" marks messages WhatsApp itself doesn't show.
                if !matches!(failed.decrypt_fail_mode, DecryptFailMode::Hide) {
                    let body = if failed.is_unavailable {
                        // View-once media never reaches linked devices: it opens on the phone.
                        if matches!(
                            failed.unavailable_type,
                            whatsapp_rust::types::events::UnavailableType::ViewOnce
                        ) {
                            view_once::withheld(failed.info.source.is_from_me)
                        } else {
                            StoredBody::Unsupported {
                                kind: "unavailable".to_owned(),
                            }
                        }
                    } else {
                        StoredBody::Pending
                    };
                    // An answer to an announcement waits under it, not in the chat.
                    let post = failed.info.meta().thread_message_id.as_ref();
                    if let Err(e) = self
                        .ingest(
                            &failed.info,
                            Incoming::New(body),
                            None,
                            None,
                            0,
                            false,
                            None,
                            post.map(ToString::to_string),
                        )
                        .await
                    {
                        warn!("cannot store a WhatsApp placeholder: {e}");
                    }
                }
            }
            Event::Receipt(receipt) if receipt.source.chat.is_status_broadcast() => {
                if let Err(e) = self.on_status_receipt(receipt).await {
                    warn!("cannot apply a WhatsApp status receipt: {e}");
                }
            }
            Event::Receipt(receipt) => {
                if let Err(e) = self.on_receipt(receipt).await {
                    warn!("cannot apply a WhatsApp receipt: {e}");
                }
            }
            // Reaction and vote counts of an open channel's posts.
            Event::NewsletterLiveUpdate(update) => self.on_channel_counts(update).await,
            // A person or group set, changed or removed their picture: it's shown again under
            // every avatar URL it has (the id, and a person's phone-number form).
            Event::PictureUpdate(update) => {
                let id = update.jid.to_non_ad().to_string();
                let mut avatars = vec![id.clone()];
                if !update.jid.is_group()
                    && let Ok(Some(digits)) = self.store.phone_of(&id).await
                {
                    let phone = format!("{digits}@s.whatsapp.net");
                    if phone != id {
                        avatars.push(phone);
                    }
                }
                for avatar in avatars {
                    let _ = self.avatar_changes.send(avatar);
                }
            }
            Event::ContactUpdate(update) => {
                // The other form of the person: the action names both, one of them usually the
                // same form as `update.jid`.
                let alt = [&update.action.pn_jid, &update.action.lid_jid]
                    .into_iter()
                    .flatten()
                    .filter_map(|jid| jid.parse::<Jid>().ok())
                    .find(|jid| jid.is_pn() != update.jid.is_pn());
                let full_name = [&update.action.full_name, &update.action.first_name]
                    .into_iter()
                    .flatten()
                    .map(|name| name.trim())
                    .find(|name| !name.is_empty())
                    .map(ToOwned::to_owned);
                let result = match self.identity(&update.jid, alt.as_ref()).await {
                    Ok(id) => self.store.set_contact(&id, full_name, None).await,
                    Err(e) => Err(e),
                };
                if let Err(e) = result {
                    warn!("cannot store a WhatsApp contact: {e}");
                }
            }
            Event::GroupUpdate(update) => {
                // People may have joined or left: mention search fetches the members again.
                self.forget_group_members(&update.group_jid.to_non_ad().to_string());
                // Shown in the chat (people joining, leaving, …; see `group_events`).
                self.record_group_event(update).await;
                self.follow_own_membership(update).await;
                match &*update.action {
                    GroupNotificationAction::Subject { subject, .. } => {
                        if let Err(e) = self
                            .store
                            .set_chat_name(&update.group_jid.to_non_ad().to_string(), subject)
                            .await
                        {
                            warn!("cannot store a WhatsApp group name: {e}");
                        }
                    }
                    // Communities gained or lost groups, or we were added to a new group.
                    GroupNotificationAction::Link { .. }
                    | GroupNotificationAction::Unlink { .. }
                    | GroupNotificationAction::Create { .. } => {
                        let this = self.clone();
                        runtime::handle().spawn(async move { this.sync_groups().await });
                    }
                    GroupNotificationAction::Ephemeral { expiration, .. } => {
                        let group = update.group_jid.to_non_ad().to_string();
                        self.note_timer(&group, *expiration, update.timestamp.as_millis())
                            .await;
                    }
                    _ => {}
                }
            }
            // Nobody shows who's typing: not worth looking up who it is.
            Event::ChatPresence(_) if self.typing.receiver_count() == 0 => {}
            Event::ChatPresence(update) => {
                let wire = update.source.chat.to_non_ad();
                let chat = if wire.is_group() {
                    Some(wire.to_string())
                } else {
                    self.identity(&wire, None).await.ok()
                };
                let sender = if wire.is_group() {
                    self.identity(
                        &update.source.sender.to_non_ad(),
                        update.source.sender_alt.as_ref(),
                    )
                    .await
                    .ok()
                } else {
                    chat.clone()
                };
                if let (Some(chat), Some(sender)) = (chat, sender) {
                    let name = match self.store.contact_name(&sender).await {
                        Ok(Some(name)) => name,
                        _ => person_label(None, &sender),
                    };
                    let _ = self.typing.send(Typing {
                        chat,
                        sender,
                        name,
                        // Typing, or recording a voice message.
                        composing: !matches!(
                            update.state,
                            whatsapp_rust::wacore::types::presence::ChatActivity::Idle
                        ),
                        recording: matches!(
                            update.state,
                            whatsapp_rust::wacore::types::presence::ChatActivity::RecordingAudio
                        ),
                    });
                }
            }
            // Online, or when last seen, of someone whose presence we follow (an open chat).
            Event::Presence(update) if !update.from.is_group() => {
                debug!(
                    lid = update.from.is_lid(),
                    available = matches!(
                        update.status,
                        whatsapp_rust::wacore::types::presence::PresenceStatus::Available
                    ),
                    last_seen = update.last_seen.is_some(),
                    "a WhatsApp contact's presence"
                );
                if let Ok(chat) = self.identity(&update.from.to_non_ad(), None).await {
                    let online = matches!(
                        update.status,
                        whatsapp_rust::wacore::types::presence::PresenceStatus::Available
                    );
                    let presence = estuary_base::api::types::PersonPresence {
                        online,
                        last_seen_ms: update
                            .last_seen
                            .filter(|_| !online)
                            .map(|t| t.as_millis()),
                    };
                    locked(&self.presence).insert(chat.clone(), presence);
                    let _ = self.presence_changes.send((chat, presence));
                }
            }
            Event::MuteUpdate(update) => {
                let until = update
                    .action
                    .muted
                    .unwrap_or(false)
                    .then(|| update.action.mute_end_timestamp.unwrap_or(-1));
                let chat = if update.jid.is_group() {
                    Ok(update.jid.to_non_ad().to_string())
                } else {
                    self.identity(&update.jid.to_non_ad(), None).await
                };
                let result = match chat {
                    Ok(chat) => self.store.set_muted(&chat, until).await,
                    Err(e) => Err(e),
                };
                if let Err(e) = result {
                    warn!("cannot store a WhatsApp mute change: {e}");
                }
            }
            // Read (or marked unread) on the phone without opening it: the chat list's action.
            Event::MarkChatAsReadUpdate(update) => {
                let chat = if update.jid.is_group() {
                    Ok(update.jid.to_non_ad().to_string())
                } else {
                    self.identity(&update.jid.to_non_ad(), None).await
                };
                let result = match (chat, update.action.read) {
                    (Ok(chat), Some(true)) => self.store.mark_read_elsewhere(&chat).await,
                    (Ok(chat), Some(false)) => self.store.set_marked_unread(&chat, true).await,
                    (Ok(_), None) => Ok(()),
                    (Err(e), _) => Err(e),
                };
                if let Err(e) = result {
                    warn!("cannot store a WhatsApp read change: {e}");
                }
            }
            // Locked or unlocked on the phone (WhatsApp's chat lock).
            Event::LockChatUpdate(update) if update.action.locked.is_some() => {
                let locked = update.action.locked.unwrap_or(false);
                let chat = if update.jid.is_group() {
                    Ok(update.jid.to_non_ad().to_string())
                } else {
                    self.identity(&update.jid.to_non_ad(), None).await
                };
                match chat {
                    Ok(chat) => match self.store.set_locked(&chat, locked).await {
                        Ok(true) => self.publish_locked_chats().await,
                        Ok(false) => {}
                        Err(e) => warn!("cannot store a WhatsApp chat lock: {e}"),
                    },
                    Err(e) => warn!("cannot store a WhatsApp chat lock: {e}"),
                }
            }
            // A chat put in or taken out of a list (here or on another device): the Chats list
            // is told, so a list filter shown there catches up.
            Event::LabelAssociationUpdate(update) => match self.chat_id_of(&update.chat_jid).await {
                Ok(chat) => self.store.touch(&chat),
                Err(e) => warn!("cannot place a chat of a WhatsApp list: {e}"),
            },
            // Done on the phone: starring, deleting for me, clearing or deleting a chat.
            Event::StarUpdate(update) => self.on_star_update(update).await,
            Event::DeleteMessageForMeUpdate(update) => self.on_delete_for_me_update(update).await,
            Event::ClearChatUpdate(update) => self.on_clear_chat_update(update).await,
            Event::DeleteChatUpdate(update) => self.on_delete_chat_update(update).await,
            Event::FullHistorySyncOnDemandResponse(answer) => self.on_full_history_answer(answer),
            Event::ScheduledMessageRevealed(revealed) => self.on_scheduled_revealed(revealed).await,
            Event::ScheduledMessagePosted(posted) => self.on_scheduled_posted(posted).await,
            Event::ChatThemeUpdate(update) => self.record_theme_change(update).await,
            Event::PinUpdate(update) => {
                let pinned = update.action.pinned.unwrap_or(false);
                self.apply_chat_flags(&update.jid, Some(pinned), None).await;
            }
            Event::ArchiveUpdate(update) => {
                let archived = update.action.archived.unwrap_or(false);
                self.apply_chat_flags(&update.jid, None, Some(archived))
                    .await;
            }
            // Large, and arrives in chunks over minutes: imported by its own task.
            Event::HistorySync(_) => {
                let _ = self.history.send(event.clone());
            }
            Event::SelfPushNameUpdated(_) => self.refresh_account().await,
            Event::IncomingCall(call) => self.on_call(call).await,
            // Calls taken on the phone, and the call history from linking: shown in their chats.
            Event::CallLogSync(sync) => {
                self.log_recorded_call(
                    &sync.record,
                    Some(&sync.call_id),
                    Some(&sync.call_creator_jid),
                    Some(sync.from_me),
                    None,
                )
                .await;
            }
            Event::CallLogHistory(history) => {
                self.log_recorded_call(
                    &history.record,
                    None,
                    history.call_creator_jid.as_ref(),
                    history.from_me,
                    history.timestamp.map(|t| t.as_millis()),
                )
                .await;
            }
            Event::MissedCall(missed) => {
                self.on_ring_over(
                    &missed.call_id,
                    None,
                    &missed.from,
                    missed.timestamp.as_millis(),
                )
                .await;
            }
            Event::CallEndedElsewhere(ended) => {
                self.on_ring_over(
                    &ended.call_id,
                    Some(matches!(
                        ended.outcome,
                        whatsapp_rust::types::call::ElsewhereOutcome::Accepted
                    )),
                    &ended.from,
                    ended.timestamp.as_millis(),
                )
                .await;
            }
            _ => {}
        }
    }

    /// One message that arrived (or a scheduled one, revealed): stored, or handed to what it is
    /// for (status updates, channel posts, shared group history). `post`: the announcement it
    /// answers (see `comments`).
    async fn on_message(
        self: &Arc<Self>,
        info: &MessageInfo,
        message: &wa::Message,
        post: Option<String>,
    ) {
        // Someone added the user to a group and shared its recent messages: they come
        // as a file to fetch, read and add to the group (in the background).
        use whatsapp_rust::prelude::MessageExt as _;
        if let Some(bundle) = message.get_base_message().message_history_bundle.as_option() {
            let (this, bundle) = (self.clone(), bundle.clone());
            let group = info.source.chat.to_non_ad();
            runtime::handle().spawn(async move {
                if let Err(e) = this.import_shared_history(&group, &bundle).await {
                    warn!("cannot read the messages shared with a WhatsApp group: {e}");
                }
            });
            return;
        }
        // A scheduled message, sealed until its time: kept out of sight until then.
        if self.keep_if_sealed(info, message).await {
            return;
        }
        // Status updates and channel posts aren't chat messages (see `status`,
        // `channels`).
        let chat = &info.source.chat;
        if chat.is_status_broadcast() {
            self.on_status(info, message).await;
            return;
        }
        if channels::is_channel(&chat.to_non_ad().to_string()) {
            self.on_channel_post(info, message).await;
            return;
        }
        // A comment that came in the open.
        let (message, post) = match comments::opened(message) {
            Some((post, answer)) => (answer, Some(post)),
            None => (message, post),
        };
        let content = incoming(message);
        // What it was, when Estuary shows nothing for it (its kind's field numbers, no content).
        match &content {
            Incoming::Ignore => debug!(
                fields = ?convert::field_numbers(message.get_base_message()),
                "a WhatsApp message with nothing to show"
            ),
            Incoming::New(StoredBody::Unsupported { kind }) => {
                debug!(kind = %kind, "a WhatsApp message Estuary can't show");
            }
            _ => {}
        }
        let media = match &content {
            Incoming::New(body) => media_reference(message, body),
            _ => None,
        };
        let quote = quote(message);
        let forwarded = message_info::forwarding_score(message);
        let mentions_me = self.mentions_me(message);
        // Disappearing messages carry their timer.
        let expiration = {
            use whatsapp_rust::prelude::MessageExt as _;
            message.get_ephemeral_expiration()
        };
        if let Err(e) = self
            .ingest(
                info,
                content,
                media,
                quote,
                forwarded,
                mentions_me,
                expiration,
                post,
            )
            .await
        {
            warn!("cannot store a WhatsApp message: {e}");
        }
    }

    /// Mutes were ignored before Estuary stored them: download the chat settings that hold them
    /// again, once, so mutes set on the phone earlier apply too (they arrive as mute updates).
    async fn sync_mutes_once(&self) {
        if matches!(self.store.meta(META_MUTES_SYNCED).await, Ok(Some(_))) {
            return;
        }
        let Some(client) = self.client_opt() else {
            return;
        };
        client
            .process_sync_task(whatsapp_rust::sync_task::MajorSyncTask::AppStateSync {
                name: whatsapp_rust::wacore::appstate::patch_decode::WAPatchName::RegularHigh,
                full_sync: true,
            })
            .await;
        if let Err(e) = self.store.set_meta(META_MUTES_SYNCED, "1".to_owned()).await {
            warn!("cannot store WhatsApp state: {e}");
        }
    }

    /// Estuary 0.1 stored the name history sync gives a direct chat as the address-book name,
    /// and that is often a (partly hidden) phone number, which then hid the real name. Once:
    /// forget address-book names that are only a number, and download the address book again so
    /// the real names return (they arrive as contact updates).
    async fn repair_names_once(&self) {
        if matches!(self.store.meta(META_NAMES_REPAIRED).await, Ok(Some(_))) {
            return;
        }
        let Some(client) = self.client_opt() else {
            return;
        };
        match self.store.forget_number_names().await {
            Ok(forgotten) => info!(forgotten, "repaired WhatsApp contact names"),
            Err(e) => {
                warn!("cannot repair WhatsApp contact names: {e}");
                return;
            }
        }
        client
            .process_sync_task(whatsapp_rust::sync_task::MajorSyncTask::AppStateSync {
                name:
                    whatsapp_rust::wacore::appstate::patch_decode::WAPatchName::CriticalUnblockLow,
                full_sync: true,
            })
            .await;
        if let Err(e) = self
            .store
            .set_meta(META_NAMES_REPAIRED, "1".to_owned())
            .await
        {
            warn!("cannot store WhatsApp state: {e}");
        }
    }

    /// Pin or archive changes from the phone (app state sync).
    async fn apply_chat_flags(&self, jid: &Jid, pinned: Option<bool>, archived: Option<bool>) {
        let chat = if jid.is_group() {
            Ok(jid.to_non_ad().to_string())
        } else {
            self.identity(&jid.to_non_ad(), None).await
        };
        let result = match chat {
            Ok(chat) => self.store.set_chat_flags(&chat, pinned, archived).await,
            Err(e) => Err(e),
        };
        if let Err(e) = result {
            warn!("cannot store a WhatsApp pin or archive change: {e}");
        }
    }

    /// A reply's quote as we store it (in `chat`), with the quoted sender resolved to an identity.
    async fn stored_reply(&self, quote: Quote, chat: &str) -> StoredReply {
        let sender = match quote
            .participant
            .as_deref()
            .and_then(|p| p.parse::<Jid>().ok())
        {
            Some(jid) => self.identity(&jid.to_non_ad(), None).await.ok(),
            None => None,
        };
        let own = self.own_id().await.ok();
        StoredReply {
            from_me: sender.is_some() && sender == own,
            id: quote.id,
            sender,
            body: quote.body,
            chat: quote.chat.filter(|group| group != chat),
        }
    }

    /// Stores (or applies) one message. `forwarded`: its forwarding score (0: not forwarded);
    /// `expiration`: its disappearing-messages timer; `post`: the announcement it answers.
    #[allow(clippy::too_many_arguments)]
    async fn ingest(
        self: &Arc<Self>,
        info: &MessageInfo,
        content: Incoming,
        media: Option<Vec<u8>>,
        quote: Option<Quote>,
        forwarded: u32,
        mentions_me: bool,
        expiration: Option<u32>,
        post: Option<String>,
    ) -> Result<(), CoreError> {
        let source = &info.source;
        if !is_supported_chat(&source.chat) {
            return Ok(());
        }
        let wire_chat = source.chat.to_non_ad();
        let is_group = wire_chat.is_group();
        let chat = if is_group {
            wire_chat.to_string()
        } else {
            let alt = if source.is_from_me {
                source.recipient_alt.as_ref()
            } else {
                source.sender_alt.as_ref()
            };
            self.identity(&wire_chat, alt).await?
        };

        // An edited event (or one called off) comes as the event again, without saying which:
        // it's the sender's latest.
        let content = match content {
            Incoming::New(body @ StoredBody::Event { .. })
                if !matches!(
                    info.edit,
                    whatsapp_rust::wacore::types::message::EditAttribute::Empty
                ) =>
            {
                let sender = if source.is_from_me {
                    self.own_id().await?
                } else if is_group {
                    self.identity(&source.sender, source.sender_alt.as_ref())
                        .await?
                } else {
                    chat.clone()
                };
                match self.store.latest_event_from(&chat, &sender).await? {
                    Some(target) => {
                        self.store.edit_event(&chat, &target, body).await?;
                        Incoming::Ignore
                    }
                    None => Incoming::New(body),
                }
            }
            other => other,
        };
        match content {
            Incoming::New(body) => {
                let body = view_once::mark_own(body, source.is_from_me);
                let sender = if source.is_from_me {
                    self.own_id().await?
                } else if is_group {
                    self.identity(&source.sender, source.sender_alt.as_ref())
                        .await?
                } else {
                    chat.clone()
                };
                let push_name = Some(info.push_name.to_string()).filter(|n| !n.is_empty());
                if !source.is_from_me {
                    self.store
                        .set_contact(&sender, None, push_name.clone())
                        .await?;
                }
                // Writing in a group from another device: the user is in it.
                if source.is_from_me
                    && is_group
                    && let Some(left) = self.store.left_ms(&chat).await?
                    && left <= info.timestamp.as_millis()
                {
                    self.note_joined(&chat).await;
                }
                self.learn_mentioned(&body).await;
                let post = post.filter(|_| is_group);
                let reply_to = match quote {
                    Some(quote) => Some(self.stored_reply(quote, &chat).await),
                    None => None,
                };
                // Mentions the user, or answers one of their messages.
                let is_mention = mentions_me || reply_to.as_ref().is_some_and(|r| r.from_me);
                // The chat list's @ mark, until the chat is read (answers don't show in the chat).
                if is_mention && !source.is_from_me && post.is_none() {
                    self.store.add_mention(&chat).await?;
                }
                // An answer to someone else's announcement is only told of if it's for the user.
                let is_mention = match &post {
                    Some(post) if !is_mention => {
                        let answered = self.store.quoted(&chat, post).await?;
                        answered.is_some_and(|post| post.from_me)
                    }
                    _ => is_mention,
                };
                let notify = (!source.is_from_me
                    && (post.is_none() || is_mention)
                    && !matches!(
                        body,
                        StoredBody::Pending
                            | StoredBody::Revoked
                            | StoredBody::Unsupported { .. }
                            | StoredBody::Scheduled { .. }
                    ))
                .then(|| (sender.clone(), push_name.clone(), body.clone()));
                self.store
                    .insert(
                        NewMessage {
                            chat: chat.clone(),
                            id: info.id.to_string(),
                            sender,
                            sender_name: push_name,
                            from_me: source.is_from_me,
                            timestamp_ms: info.timestamp.as_millis(),
                            body,
                            media,
                            status: if source.is_from_me {
                                Status::Sent
                            } else {
                                Status::Received
                            },
                            wire_chat: wire_chat.to_string(),
                            wire_sender: source.sender.to_non_ad().to_string(),
                            is_group,
                            reply_to,
                            forwarded,
                            thread_root: post,
                        },
                        !source.is_from_me,
                    )
                    .await?;
                if is_group {
                    self.name_group_later(&chat);
                }
                if let Some(seconds) = expiration {
                    self.note_expiration(&chat, &info.id, info.timestamp.as_millis(), seconds)
                        .await;
                }
                if let Some((sender, sender_name, body)) = notify {
                    self.notify(
                        &chat,
                        is_group,
                        info,
                        (sender, sender_name),
                        &body,
                        is_mention,
                    )
                    .await;
                }
            }
            // Message ids are random per message, so (chat, id) finds the edited message.
            Incoming::Edit { target, body } => {
                self.store.edit(&chat, &target, body).await?;
            }
            Incoming::MemberLabel { label, at_ms } if is_group => {
                let member = if source.is_from_me {
                    self.own_id().await?
                } else {
                    self.identity(&source.sender, source.sender_alt.as_ref())
                        .await?
                };
                let at_ms = if at_ms > 0 { at_ms } else { info.timestamp.as_millis() };
                self.store
                    .set_member_label(&chat, &member, &label, at_ms)
                    .await?;
            }
            Incoming::MemberLabel { .. } => {}
            Incoming::Revoke { target } => {
                self.store.edit(&chat, &target, StoredBody::Revoked).await?;
                if self.removed.receiver_count() > 0 {
                    let _ = self.removed.send(estuary_base::api::types::RemovedMessage {
                        chat: ChatRef {
                            account_id: self.handle.id().to_string(),
                            network: NetworkKind::WhatsApp,
                            id: chat.clone(),
                        },
                        event_id: target.clone(),
                    });
                }
            }
            Incoming::Pin { target, pinned } => {
                self.store
                    .set_pin(&chat, &target, pinned, info.timestamp.as_millis())
                    .await?;
            }
            Incoming::PollVote {
                poll,
                enc_payload,
                enc_iv,
            } => {
                let voter = if source.is_from_me {
                    self.own_id().await?
                } else if is_group {
                    self.identity(&source.sender, source.sender_alt.as_ref())
                        .await?
                } else {
                    chat.clone()
                };
                match self
                    .decrypt_vote(&chat, &poll, &source.sender, &enc_payload, &enc_iv)
                    .await
                {
                    Ok(options) => {
                        self.store
                            .set_poll_vote(
                                &chat,
                                &poll,
                                &voter,
                                options,
                                info.timestamp.as_millis(),
                            )
                            .await?;
                    }
                    Err(e) => warn!("cannot read a WhatsApp poll vote: {e}"),
                }
            }
            Incoming::EventResponse {
                event,
                enc_payload,
                enc_iv,
            } => {
                let responder = if source.is_from_me {
                    self.own_id().await?
                } else if is_group {
                    self.identity(&source.sender, source.sender_alt.as_ref())
                        .await?
                } else {
                    chat.clone()
                };
                let forms = [Some(&source.sender), source.sender_alt.as_ref()];
                match self
                    .decrypt_event_response(&chat, &event, &forms, &enc_payload, &enc_iv)
                    .await
                {
                    Ok(Some((response, at_ms))) => {
                        let at_ms = at_ms.unwrap_or_else(|| info.timestamp.as_millis());
                        self.store
                            .set_event_response(
                                &chat,
                                &event,
                                &responder,
                                StoredRsvp { response, at_ms },
                            )
                            .await?;
                    }
                    Ok(None) => {}
                    Err(e) => warn!("cannot read a WhatsApp event answer: {e}"),
                }
            }
            Incoming::PollOption { poll, option } => {
                self.store_added_answer(info, &chat, is_group, &poll, option)
                    .await?;
            }
            Incoming::SealedPollOption {
                poll,
                enc_payload,
                enc_iv,
            } => match self
                .open_added_answer(info, &chat, &poll, &enc_payload, &enc_iv)
                .await
            {
                Ok(option) => {
                    self.store_added_answer(info, &chat, is_group, &poll, option)
                        .await?;
                }
                Err(e) => warn!("cannot read an answer added to a WhatsApp poll: {e}"),
            },
            Incoming::React { target, emoji } => {
                let sender = if source.is_from_me {
                    self.own_id().await?
                } else if is_group {
                    self.identity(&source.sender, source.sender_alt.as_ref())
                        .await?
                } else {
                    chat.clone()
                };
                let notify = (!source.is_from_me && !emoji.is_empty())
                    .then(|| (sender.clone(), emoji.clone()));
                self.store
                    .set_reaction(
                        &chat,
                        &target,
                        &sender,
                        Some(emoji),
                        info.timestamp.as_millis(),
                    )
                    .await?;
                if let Some((sender, emoji)) = notify {
                    let push_name = Some(info.push_name.to_string()).filter(|n| !n.is_empty());
                    self.notify_reaction(
                        &chat,
                        is_group,
                        info,
                        (sender, push_name),
                        &target,
                        emoji,
                    )
                    .await;
                }
            }
            Incoming::Timer { seconds, at_ms } => {
                let at_ms = if at_ms > 0 {
                    at_ms
                } else {
                    info.timestamp.as_millis()
                };
                self.note_timer(&chat, seconds, at_ms).await;
            }
            Incoming::Ignore => {}
        }
        Ok(())
    }

    /// The JID to address `chat` with on the wire.
    async fn wire_chat(&self, chat: &str) -> Result<Jid, CoreError> {
        let wire = match self.store.oldest(chat).await? {
            Some((wire, ..)) => wire,
            None => chat.to_owned(),
        };
        wire.parse()
            .map_err(|e| CoreError::invalid_argument(format!("not a WhatsApp chat: {e}")))
    }

    /// Asks the phone for messages of `chat` older than the oldest one stored. They arrive as an
    /// on-demand history sync. `false` if there is nothing to ask about.
    pub(crate) async fn request_history(&self, chat: &str) -> Result<bool, CoreError> {
        let Some((wire, id, from_me, timestamp_ms)) = self.store.oldest(chat).await? else {
            return Ok(false);
        };
        let jid: Jid = wire
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("not a WhatsApp chat: {e}")))?;
        self.client()?
            .fetch_message_history(&jid, &id, from_me, timestamp_ms, HISTORY_PAGE)
            .await
            .map_err(|e| CoreError::network(format!("cannot ask the phone for history: {e}")))?;
        Ok(true)
    }

    /// Who and where a notification is from: `None` if it shouldn't be shown (history: older
    /// than a day or from before the device was linked; a muted chat; nobody listening).
    async fn notified_parties(
        &self,
        chat: &str,
        is_group: bool,
        timestamp_ms: i64,
        (sender, sender_name): (&str, Option<String>),
        listening: bool,
    ) -> Option<Parties> {
        let now_ms = chrono::Utc::now().timestamp_millis();
        // Offline messages are delivered on reconnect; anything older is history.
        // Not what arrived before the device was linked (the backlog right after linking).
        let linked_at = self
            .store
            .meta(META_LINKED_AT)
            .await
            .ok()
            .flatten()
            .and_then(|v| v.parse::<i64>().ok())
            .unwrap_or(0);
        if timestamp_ms < now_ms - 24 * 60 * 60 * 1000 || timestamp_ms < linked_at || !listening {
            return None;
        }
        match self.store.is_muted(chat, now_ms).await {
            Ok(false) => {}
            Ok(true) => return None,
            Err(e) => warn!("cannot read a WhatsApp mute: {e}"),
        }
        let known = self.chats.borrow().as_ref().and_then(|chats| {
            chats
                .iter()
                .find(|c| c.chat.id == chat)
                .map(|c| (c.name.clone(), c.avatar_url.clone()))
        });
        // The name the app shows (address book first), else the push name the message came with.
        let sender_name = self
            .store
            .contact_name(sender)
            .await
            .ok()
            .flatten()
            .or(sender_name);
        let sender_avatar = match self.store.phone_of(sender).await {
            Ok(Some(digits)) => format!("{digits}@s.whatsapp.net"),
            _ => sender.to_owned(),
        };
        let (known_name, known_avatar) = known.unzip();
        let chat_name = known_name
            .or_else(|| (!is_group).then(|| sender_name.clone()).flatten())
            .unwrap_or_else(|| person_label(None, chat));
        let chat_avatar = known_avatar
            .flatten()
            .or_else(|| (!is_group).then(|| sender_avatar.clone()));
        Some(Parties {
            chat: ChatRef {
                account_id: self.handle.id().to_string(),
                network: NetworkKind::WhatsApp,
                id: chat.to_owned(),
            },
            chat_name,
            chat_avatar,
            sender_name: sender_name.or_else(|| Some(person_label(None, sender))),
            sender_avatar,
        })
    }

    /// Reports a new incoming message for a notification, unless the chat is muted.
    /// `is_mention`: it mentions the user or replies to them.
    async fn notify(
        &self,
        chat: &str,
        is_group: bool,
        info: &MessageInfo,
        (sender, sender_name): (String, Option<String>),
        body: &StoredBody,
        is_mention: bool,
    ) {
        let timestamp_ms = info.timestamp.as_millis();
        let listening = self.incoming.receiver_count() > 0;
        let Some(parties) = self
            .notified_parties(
                chat,
                is_group,
                timestamp_ms,
                (&sender, sender_name),
                listening,
            )
            .await
        else {
            return;
        };
        // "@Name" for the people and groups it mentions.
        let names = mentions::names_for(&self.store, mentions::wanted([body])).await;
        let shown = mentions::shown_body(body, Some((chat, &info.id)), &names);
        let _ = self
            .incoming
            .send(estuary_base::api::types::IncomingMessage {
                chat: parties.chat,
                chat_name: parties.chat_name,
                chat_avatar: parties.chat_avatar,
                is_direct: !is_group,
                event_id: info.id.to_string(),
                sender_id: sender,
                sender_name: parties.sender_name,
                sender_avatar: Some(parties.sender_avatar),
                body: shown,
                timestamp_ms: u64::try_from(timestamp_ms).unwrap_or_default(),
                is_mention,
            });
    }

    /// Reports someone's new reaction `emoji` to message `target` for a notification, if
    /// `target` is the user's and the chat isn't muted.
    async fn notify_reaction(
        &self,
        chat: &str,
        is_group: bool,
        info: &MessageInfo,
        (sender, sender_name): (String, Option<String>),
        target: &str,
        emoji: String,
    ) {
        let timestamp_ms = info.timestamp.as_millis();
        if self.reactions.receiver_count() == 0 {
            return;
        }
        let quoted = match self.store.quoted(chat, target).await {
            Ok(Some(quoted)) if quoted.from_me => quoted,
            Ok(_) => return,
            Err(e) => {
                warn!("cannot read a reacted WhatsApp message: {e}");
                return;
            }
        };
        let Some(parties) = self
            .notified_parties(chat, is_group, timestamp_ms, (&sender, sender_name), true)
            .await
        else {
            return;
        };
        let body = match &quoted.body {
            StoredBody::Pending | StoredBody::Revoked => None,
            body => {
                let names = mentions::names_for(&self.store, mentions::wanted([body])).await;
                Some(mentions::shown_body(body, Some((chat, target)), &names))
            }
        };
        let _ = self
            .reactions
            .send(estuary_base::api::types::IncomingReaction {
                chat: parties.chat,
                chat_name: parties.chat_name,
                chat_avatar: parties.chat_avatar,
                is_direct: !is_group,
                reaction_id: format!("{target}/{sender}/{}", info.id),
                event_id: target.to_owned(),
                sender_id: sender,
                sender_name: parties.sender_name,
                sender_avatar: Some(parties.sender_avatar),
                key: emoji,
                body,
                timestamp_ms: u64::try_from(timestamp_ms).unwrap_or_default(),
            });
    }

    async fn on_receipt(&self, receipt: &Receipt) -> Result<(), CoreError> {
        let wire_chat = receipt.source.chat.to_non_ad();
        let chat = if wire_chat.is_group() {
            wire_chat.to_string()
        } else {
            self.identity(&wire_chat, receipt.source.sender_alt.as_ref())
                .await?
        };
        let ids = || receipt.message_ids.iter().map(ToString::to_string).collect();
        match receipt.r#type {
            ReceiptType::Delivered => {
                // Who it reached, for "Message info" (like readers below).
                let recipient = if wire_chat.is_group() {
                    self.identity(
                        &receipt.source.sender.to_non_ad(),
                        receipt.source.sender_alt.as_ref(),
                    )
                    .await?
                } else {
                    chat.clone()
                };
                self.store
                    .add_deliveries(&chat, ids(), recipient, receipt.timestamp.as_millis())
                    .await
            }
            ReceiptType::Read | ReceiptType::Played => {
                // In groups the receipt's sender is who read it; in direct chats, the other person.
                let reader = if wire_chat.is_group() {
                    self.identity(
                        &receipt.source.sender.to_non_ad(),
                        receipt.source.sender_alt.as_ref(),
                    )
                    .await?
                } else {
                    chat.clone()
                };
                self.store
                    .add_read_receipts(&chat, ids(), reader, receipt.timestamp.as_millis())
                    .await
            }
            // The user read the chat on another of their devices.
            ReceiptType::ReadSelf | ReceiptType::PlayedSelf => {
                self.store.mark_read_elsewhere(&chat).await
            }
            _ => Ok(()),
        }
    }

    /// What's done after each connect, in the background: one run at a time (a reconnect while
    /// it runs, as when the phone moves from Wi-Fi to mobile data, doesn't start another). The
    /// full lists of groups and channels are fetched again only every [`RESYNC_EVERY`]: changes
    /// to them arrive as they happen (while offline too, once connected), and each fetch is every
    /// group's details and members. Matching up people's numbers and reading the timer for new
    /// chats, which seldom find anything new, wait as long.
    fn after_connect(self: &Arc<Self>) {
        if self.after_connect_running.swap(true, Ordering::AcqRel) {
            return;
        }
        let this = self.clone();
        runtime::handle().spawn(async move {
            // Cleared however this ends.
            struct Running<'a>(&'a AtomicBool);
            impl Drop for Running<'_> {
                fn drop(&mut self) {
                    self.0.store(false, Ordering::Release);
                }
            }
            let _running = Running(&this.after_connect_running);
            // Messages deleted while being sent that went out while we were offline.
            this.revoke_pending().await;
            if this.due(META_GROUPS_SYNCED_MS).await && this.sync_groups().await {
                this.ran(META_GROUPS_SYNCED_MS).await;
            }
            if this.due(META_PEOPLE_SYNCED_MS).await {
                this.split_merged_people().await;
                // With nobody to look up yet (just linked, history still to come), not a run.
                if this.learn_phone_numbers().await {
                    this.ran(META_PEOPLE_SYNCED_MS).await;
                }
            }
            this.sync_mutes_once().await;
            this.repair_names_once().await;
            this.repair_media_flags_once().await;
            if this.due(META_DEFAULT_TIMER_SYNCED_MS).await && this.refresh_default_timer().await {
                this.ran(META_DEFAULT_TIMER_SYNCED_MS).await;
            }
            // Channels followed or unfollowed elsewhere (with WhatsApp Channels on).
            if this.due(META_CHANNELS_SYNCED_MS).await {
                match this.sync_channels().await {
                    Ok(()) => this.ran(META_CHANNELS_SYNCED_MS).await,
                    Err(e) => warn!("cannot sync WhatsApp channels: {e}"),
                }
            }
        });
    }

    /// Whether the work kept under `key` (when it last ran, in ms) last ran over
    /// [`RESYNC_EVERY`] ago, or never.
    async fn due(&self, key: &'static str) -> bool {
        let last = self.store.meta(key).await.ok().flatten().and_then(|v| v.parse::<i64>().ok());
        let every = i64::try_from(RESYNC_EVERY.as_millis()).unwrap_or(i64::MAX);
        last.is_none_or(|last| chrono::Utc::now().timestamp_millis().saturating_sub(last) >= every)
    }

    /// Notes that the work kept under `key` ran now.
    async fn ran(&self, key: &'static str) {
        let now = chrono::Utc::now().timestamp_millis();
        if let Err(e) = self.store.set_meta(key, now.to_string()).await {
            warn!("cannot store when WhatsApp's lists were fetched: {e}");
        }
    }

    /// Refreshes the groups we're in from the server: names, communities and which community
    /// each group belongs to (WhatsApp's list of them), then their members and timers (their
    /// details, in one batch). Groups we have that aren't in the list were left.
    async fn sync_groups(&self) -> bool {
        let Some(client) = self.client_opt() else {
            return false;
        };
        let asked_ms = chrono::Utc::now().timestamp_millis();
        let joined_before = self.joined_groups();
        let overviews = match client.groups().list_participating().await {
            Ok(overviews) => overviews,
            Err(e) => {
                warn!("cannot fetch WhatsApp groups: {e}");
                return false;
            }
        };
        let ids: Vec<Jid> = overviews.iter().map(|group| group.id.clone()).collect();
        let details: Vec<whatsapp_rust::GroupMetadata> =
            match client.groups().fetch_metadata_batch(&ids).await {
                Ok(results) => results
                    .into_iter()
                    .filter_map(|result| match result {
                        whatsapp_rust::GroupMetadataResult::Found(group) => Some(*group),
                        _ => None,
                    })
                    .collect(),
                Err(e) => {
                    warn!("cannot fetch WhatsApp group details: {e}");
                    Vec::new()
                }
            };
        // Group member lists pair people's phone numbers with their LIDs: link them, so
        // senders known only by LID get their address-book names.
        let people: Vec<Vec<String>> = details
            .iter()
            .flat_map(|group| &group.participants)
            .filter_map(|member| {
                let pn = member
                    .phone_number
                    .clone()
                    .or_else(|| member.jid.is_pn().then(|| member.jid.clone()))?;
                let lid = member
                    .lid
                    .clone()
                    .or_else(|| member.jid.is_lid().then(|| member.jid.clone()))?;
                Some(vec![
                    pn.to_non_ad().to_string(),
                    lid.to_non_ad().to_string(),
                ])
            })
            .collect();
        match self.store.link_identities(people).await {
            Ok(0) => {}
            Ok(n) => info!(people = n, "linked WhatsApp group members' numbers"),
            Err(e) => warn!("cannot link WhatsApp identities: {e}"),
        }
        // Each group's disappearing-messages timer, as it is now.
        let now = chrono::Utc::now().timestamp_millis();
        for group in &details {
            let seconds = group.ephemeral.as_ref().and_then(|e| e.expiration);
            let jid = group.id.to_non_ad().to_string();
            self.note_timer(&jid, seconds.unwrap_or(0), now).await;
        }
        // A community's own group lists only its admins; everyone in the community is in its
        // announcement group, so that one's size is the community's (as WhatsApp shows it).
        let announcement_sizes: HashMap<String, u32> = overviews
            .iter()
            .filter_map(|group| match &group.hierarchy {
                whatsapp_rust::GroupHierarchy::Subgroup {
                    parent,
                    kind: whatsapp_rust::SubgroupKind::Announcement,
                } => Some((parent.to_non_ad().to_string(), group.participant_count?)),
                _ => None,
            })
            .collect();
        // The listing often leaves sizes out: then the community's groups are counted (one
        // query per community), and the biggest, its announcement group, is everyone.
        let mut announcement_sizes = announcement_sizes;
        let without_size: Vec<Jid> = overviews
            .iter()
            .filter(|group| matches!(group.hierarchy, whatsapp_rust::GroupHierarchy::Community))
            .filter(|group| !announcement_sizes.contains_key(&group.id.to_non_ad().to_string()))
            .map(|group| group.id.to_non_ad())
            .collect();
        for community in without_size {
            match client
                .community()
                .get_subgroup_participant_counts(&community)
                .await
            {
                Ok(counts) => {
                    if let Some(most) = counts.iter().map(|(_, count)| *count).max() {
                        announcement_sizes.insert(community.to_string(), most);
                    }
                }
                Err(e) => warn!("cannot count a WhatsApp community's members: {e}"),
            }
        }
        let groups: Vec<GroupInfo> = overviews
            .into_iter()
            .map(|group| {
                use whatsapp_rust::GroupHierarchy;
                let jid = group.id.to_non_ad().to_string();
                let (parent, is_community) = match &group.hierarchy {
                    GroupHierarchy::Community => (None, true),
                    GroupHierarchy::Subgroup { parent, .. } => {
                        (Some(parent.to_non_ad().to_string()), false)
                    }
                    _ => (None, false),
                };
                let member_count = if is_community {
                    announcement_sizes
                        .get(&jid)
                        .copied()
                        .or(group.participant_count)
                } else {
                    group.participant_count
                };
                GroupInfo {
                    jid,
                    member_count,
                    name: group.subject.unwrap_or_default(),
                    parent,
                    is_community,
                }
            })
            .collect();
        {
            let mut named = locked(&self.named_groups);
            named.extend(groups.iter().map(|g| g.jid.clone()));
        }
        // Joined while the list was on its way: it may not have them.
        let joined_since: Vec<String> = {
            let mut joined = locked(&self.joined);
            let since: Vec<String> = joined.difference(&joined_before).cloned().collect();
            *joined = groups
                .iter()
                .filter(|g| !g.is_community)
                .map(|g| g.jid.clone())
                .chain(since.iter().cloned())
                .collect();
            since
        };
        if let Err(e) = self.store.set_groups(groups, asked_ms, joined_since).await {
            warn!("cannot store WhatsApp groups: {e}");
        }
        true
    }

    /// Looks up the phone number of everyone we only know by LID in whatsapp-rust's LID map
    /// (learned from messages, receipts and contact lookups) and links the two. Returns whether
    /// there was anyone to look up.
    async fn learn_phone_numbers(&self) -> bool {
        let (Some(client), Ok(ids)) = (self.client_opt(), self.store.lid_only_ids().await) else {
            return false;
        };
        let anyone = !ids.is_empty();
        let mut people = Vec::new();
        for id in ids {
            let Ok(lid) = id.parse::<Jid>() else {
                continue;
            };
            if let Ok(Some(entry)) = client.get_lid_pn_entry(&lid).await {
                people.push(vec![Jid::pn(&*entry.phone_number).to_string(), id]);
            }
        }
        match self.store.link_identities(people).await {
            Ok(0) => {}
            Ok(n) => info!(people = n, "linked WhatsApp LIDs to phone numbers"),
            Err(e) => warn!("cannot link WhatsApp identities: {e}"),
        }
        anyone
    }

    /// Splits people merged into one (an identity with several LIDs, which 0.8.0 made on group
    /// calls: see `messages::would_join_two_people`). whatsapp-rust's own LID↔phone-number
    /// mapping, learned from WhatsApp's servers, says whose each number is; one it can't place
    /// stays with whoever keeps the id. Then WhatsApp's contact names are synced again, as the
    /// merge kept only one person's.
    async fn split_merged_people(&self) {
        let (Some(client), Ok(merged)) = (self.client_opt(), self.store.merged_people().await) else {
            return;
        };
        let mut split = 0;
        for (id, forms) in merged {
            let mut people: Vec<Vec<String>> = forms
                .iter()
                .filter(|form| messages::is_lid_wire(form))
                .map(|lid| vec![lid.clone()])
                .collect();
            let mut unplaced = Vec::new();
            for number in forms.iter().filter(|form| !messages::is_lid_wire(form)) {
                let mut owner = None;
                if let Ok(jid) = number.parse::<Jid>()
                    && let Ok(Some(entry)) = client.get_lid_pn_entry(&jid).await
                {
                    owner = Some(Jid::lid(&*entry.lid).to_string());
                }
                if owner.is_none() {
                    for person in &people {
                        if let Ok(lid) = person[0].parse::<Jid>()
                            && let Ok(Some(entry)) = client.get_lid_pn_entry(&lid).await
                            && Jid::pn(&*entry.phone_number).to_string() == *number
                        {
                            owner = Some(person[0].clone());
                            break;
                        }
                    }
                }
                match owner.and_then(|owner| people.iter_mut().find(|person| person[0] == owner)) {
                    Some(person) => person.push(number.clone()),
                    None => unplaced.push(number.clone()),
                }
            }
            if !unplaced.is_empty() {
                match people.iter_mut().find(|person| person.contains(&id)) {
                    Some(person) => person.extend(unplaced),
                    None => people.push(unplaced),
                }
            }
            match self.store.split_identity(id, people).await {
                Ok(n) => split += n,
                Err(e) => warn!("cannot split WhatsApp people merged into one: {e}"),
            }
        }
        if split > 0 {
            info!(people = split, "split WhatsApp people that a group call had merged");
            client
                .process_sync_task(whatsapp_rust::sync_task::MajorSyncTask::AppStateSync {
                    name: whatsapp_rust::wacore::appstate::patch_decode::WAPatchName::CriticalUnblockLow,
                    full_sync: true,
                })
                .await;
        }
    }

    /// Groups the server last said we're in.
    pub(crate) fn joined_groups(&self) -> HashSet<String> {
        locked(&self.joined).clone()
    }

    /// Records a group we just joined or created.
    pub(crate) async fn joined_group(
        &self,
        jid: &str,
        name: &str,
        parent: Option<&str>,
    ) -> Result<(), CoreError> {
        locked(&self.joined).insert(jid.to_owned());
        self.store.add_group(jid, name, parent).await
    }

    /// The user isn't in group `chat` any more: they left (here or on another device) or were
    /// removed.
    pub(crate) async fn note_left(&self, chat: &str) {
        locked(&self.joined).remove(chat);
        let now = chrono::Utc::now().timestamp_millis();
        if let Err(e) = self.store.set_left(chat, Some(now)).await {
            warn!("cannot store that a WhatsApp group was left: {e}");
        }
    }

    /// The user is in group `chat` (again).
    async fn note_joined(&self, chat: &str) {
        locked(&self.joined).insert(chat.to_owned());
        if let Err(e) = self.store.set_left(chat, None).await {
            warn!("cannot store that a WhatsApp group was joined: {e}");
        }
    }

    /// Whether group notification `update` takes the user out of the group or puts them in it.
    async fn follow_own_membership(&self, update: &whatsapp_rust::types::events::GroupUpdate) {
        let (people, left) = match &*update.action {
            GroupNotificationAction::Remove { participants, .. } => (participants, true),
            GroupNotificationAction::Add { participants, .. } => (participants, false),
            _ => return,
        };
        let own = people.iter().any(|person| {
            self.is_own(&person.jid)
                || person.phone_number.as_ref().is_some_and(|pn| self.is_own(pn))
        });
        if !own {
            return;
        }
        let group = update.group_jid.to_non_ad().to_string();
        if left {
            self.note_left(&group).await;
        } else {
            self.note_joined(&group).await;
        }
    }

    /// Fetches the name of a group we just heard from, once per session.
    fn name_group_later(self: &Arc<Self>, jid: &str) {
        if !locked(&self.named_groups).insert(jid.to_owned()) {
            return;
        }
        let (this, jid) = (self.clone(), jid.to_owned());
        runtime::handle().spawn(async move {
            let (Ok(Some(chat)), Some(client), Ok(group)) = (
                this.store.chat(&jid).await,
                this.client_opt(),
                jid.parse::<Jid>(),
            ) else {
                return;
            };
            if chat.name.is_some() {
                return;
            }
            match client.groups().fetch_metadata(&group).await {
                Ok(metadata) if metadata.subject.as_deref().is_some_and(|s| !s.is_empty()) => {
                    let subject = metadata.subject.unwrap_or_default();
                    let _ = this.store.set_chat_name(&jid, &subject).await;
                }
                Ok(_) => {}
                Err(e) => warn!("cannot fetch a WhatsApp group's name: {e}"),
            }
        });
    }

    // --- Used by timelines -----------------------------------------------------------------

    /// Mention search in `group` fetches its members again next time.
    pub(crate) fn forget_group_members(&self, group: &str) {
        locked(&self.group_members).remove(group);
    }

    /// The members of `group`, as fetched at most [`GROUP_MEMBERS_TTL`] ago (or now).
    async fn group_members(&self, group: &Jid) -> Result<Arc<Vec<GroupMember>>, CoreError> {
        let key = group.to_string();
        if let Some((at, members)) = locked(&self.group_members).get(&key)
            && at.elapsed() < GROUP_MEMBERS_TTL
        {
            return Ok(members.clone());
        }
        let metadata = self
            .client()?
            .groups()
            .fetch_metadata(group)
            .await
            .map_err(|e| CoreError::network(format!("cannot load the members: {e}")))?;
        let asked: Vec<_> = metadata
            .participants
            .iter()
            .map(|participant| (&participant.jid, participant.phone_number.as_ref()))
            .collect();
        let people = self.identities(&asked).await?;
        let members: Vec<GroupMember> = metadata
            .participants
            .into_iter()
            .zip(people)
            .map(|(participant, person)| GroupMember {
                wire: participant.jid,
                phone: participant.phone_number,
                id: person.id,
                name: person.name,
            })
            .collect();
        let members = Arc::new(members);
        locked(&self.group_members).insert(key, (std::time::Instant::now(), members.clone()));
        Ok(members)
    }

    /// The address of `chat`, to send something to it. Fails for a group the user has left or
    /// was removed from: WhatsApp would refuse, without saying that this is why.
    pub(crate) async fn send_to(&self, chat: &str) -> Result<Jid, CoreError> {
        let to: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        if to.is_group() && self.store.left_ms(chat).await?.is_some() {
            return Err(CoreError::unsupported("you're no longer in this group"));
        }
        Ok(to)
    }

    /// The post a message sent to `chat` goes under, if any: `thread`, whose thread it's written
    /// in, or the one that `reply_to`, which it quotes, answers.
    pub(crate) async fn thread_for(
        &self,
        chat: &str,
        thread: Option<&str>,
        reply_to: Option<&str>,
    ) -> Result<Option<String>, CoreError> {
        match (thread, reply_to) {
            (Some(thread), _) => Ok(Some(thread.to_owned())),
            (None, Some(target)) => self.store.thread_root(chat, target).await,
            (None, None) => Ok(None),
        }
    }

    /// Fails if message `id` of `chat` is an answer to an announcement, which WhatsApp doesn't
    /// let `action` be done to.
    async fn not_an_answer(&self, chat: &str, id: &str, action: &str) -> Result<(), CoreError> {
        match self.store.thread_root(chat, id).await? {
            Some(_) => Err(CoreError::unsupported(format!(
                "answers to an announcement can't be {action}"
            ))),
            None => Ok(()),
        }
    }

    /// Sends `text`, as a reply to message `reply_to` of the chat if given. `thread`: as an
    /// answer to that announcement.
    pub(crate) async fn send_text(
        &self,
        chat: &str,
        thread: Option<&str>,
        text: String,
        reply_to: Option<&str>,
        mentions: &[estuary_base::api::types::Mention],
    ) -> Result<(), CoreError> {
        self.send_text_as(chat, thread, text, reply_to, mentions, false)
            .await
    }

    /// [`Self::send_text`], marked as forwarded if `forwarded`.
    pub(crate) async fn send_text_as(
        &self,
        chat: &str,
        thread: Option<&str>,
        text: String,
        reply_to: Option<&str>,
        mentions: &[estuary_base::api::types::Mention],
        forwarded: bool,
    ) -> Result<(), CoreError> {
        let client = self.client()?;
        let to = self.send_to(chat).await?;
        let thread_root = self.thread_for(chat, thread, reply_to).await?;
        // Mentions go out as "@<number>" in the text plus the mentioned JIDs; "@all" (groups) as
        // itself, with `nonJidMentions`.
        let (text, stored_mentions) = mentions::outgoing(text, mentions, to.is_group());
        let own = self.own_id().await?;
        let (message, stored_reply) = match reply_to {
            None if stored_mentions.is_empty() => (wa::Message::text(text.clone()), None),
            None => {
                let mut context = wa::ContextInfo::default();
                mentions::apply(&mut context, &stored_mentions);
                (wa::Message::text_with_context(text.clone(), context), None)
            }
            Some(target) => {
                let quoted = self
                    .store
                    .quoted(chat, target)
                    .await?
                    .ok_or_else(|| CoreError::not_found("the message to reply to"))?;
                let mut context = whatsapp_rust::wacore::proto_helpers::build_quote_context(
                    target,
                    quoted.wire_sender.clone(),
                    &wa::Message::text(quote_text(&quoted.body)),
                );
                mentions::apply(&mut context, &stored_mentions);
                (
                    wa::Message::text_with_context(text.clone(), context),
                    Some(StoredReply {
                        id: target.to_owned(),
                        sender: Some(quoted.sender),
                        from_me: quoted.from_me,
                        body: Some(quoted.body),
                        chat: None,
                    }),
                )
            }
        };
        let id = client.generate_message_id().into_string();
        self.store
            .insert(
                NewMessage {
                    chat: chat.to_owned(),
                    id: id.clone(),
                    sender: own.clone(),
                    sender_name: None,
                    from_me: true,
                    timestamp_ms: chrono::Utc::now().timestamp_millis(),
                    body: StoredBody::Text {
                        text: text.clone(),
                        preview: None,
                        mentions: stored_mentions,
                    },
                    media: None,
                    status: Status::Sending,
                    wire_chat: chat.to_owned(),
                    wire_sender: own,
                    is_group: to.is_group(),
                    reply_to: stored_reply,
                    forwarded: u32::from(forwarded),
                    thread_root,
                },
                false,
            )
            .await?;
        let outgoing = self.start_send(chat, &id);
        // WhatsApp expects the sender to attach the preview of a link (the bubble shows at once;
        // the preview takes a moment).
        let mut message = message;
        if estuary_base::og::sending_previews()
            && let Some(link) = estuary_base::og::first_link(&text)
            && let Some(page) = estuary_base::og::fetch(http_client(), link).await
        {
            let mut extended = message
                .extended_text_message
                .as_option()
                .cloned()
                .unwrap_or_else(|| {
                    whatsapp_rust::waproto::proto!(wa::message::ExtendedTextMessage {
                        text: Some(text.clone()),
                        ..Default::default()
                    })
                });
            extended.matched_text = Some(link.to_owned());
            extended.title = page.title.clone();
            extended.description = page.description.clone();
            message.conversation = None;
            message.extended_text_message = whatsapp_rust::prelude::MessageField::some(extended);
            let preview = self::messages::StoredLinkPreview {
                url: link.to_owned(),
                title: page.title,
                description: page.description,
                thumbnail: None,
            };
            if let Err(e) = self.store.set_preview(chat, &id, preview).await {
                warn!("cannot keep the link preview: {e}");
            }
        }
        if forwarded {
            message_info::mark_forwarded(&mut message);
        }
        let options = self.send_options(chat, &id).await;
        self.send_out(outgoing, &to, message, options, "message")
            .await
    }

    /// The poll's secret (votes are encrypted with it), answer names and creator's JID.
    async fn poll_parts(
        &self,
        chat: &str,
        poll: &str,
    ) -> Result<(Vec<u8>, Vec<String>, Jid), CoreError> {
        use whatsapp_rust::protobuf::Message as _;
        let blob = self.store.media_blob(chat, poll).await?.ok_or_else(|| {
            CoreError::not_found("that poll (it arrived before polls were supported)")
        })?;
        let message = wa::Message::decode_from_slice(&blob)
            .map_err(|e| CoreError::storage(format!("cannot read the stored poll: {e}")))?;
        // Wherever it sits: newer polls come wrapped, and the secret may be on any layer.
        let secret = convert::message_secret(&message)
            .ok_or_else(|| CoreError::not_found("the poll's key"))?;
        let quoted = self
            .store
            .quoted(chat, poll)
            .await?
            .ok_or_else(|| CoreError::not_found("that poll"))?;
        let options = match quoted.body {
            StoredBody::Poll { options, .. } => options,
            _ => return Err(CoreError::invalid_argument("not a poll")),
        };
        let creator: Jid = quoted
            .wire_sender
            .parse()
            .map_err(|e| CoreError::storage(format!("bad poll creator: {e}")))?;
        Ok((secret, options, creator))
    }

    /// An event's secret and creator (as WhatsApp addressed it), which answers are bound to.
    async fn event_parts(&self, chat: &str, event: &str) -> Result<(Vec<u8>, Jid), CoreError> {
        use whatsapp_rust::protobuf::Message as _;
        let blob = self
            .store
            .media_blob(chat, event)
            .await?
            .ok_or_else(|| CoreError::not_found("that event (it arrived before events were supported)"))?;
        let message = wa::Message::decode_from_slice(&blob)
            .map_err(|e| CoreError::storage(format!("cannot read the stored event: {e}")))?;
        let secret = convert::message_secret(&message)
            .ok_or_else(|| CoreError::not_found("the event's key"))?;
        let quoted = self
            .store
            .quoted(chat, event)
            .await?
            .ok_or_else(|| CoreError::not_found("that event"))?;
        if !matches!(quoted.body, StoredBody::Event { .. }) {
            return Err(CoreError::invalid_argument("not an event"));
        }
        let creator: Jid = quoted
            .wire_sender
            .parse()
            .map_err(|e| CoreError::storage(format!("bad event creator: {e}")))?;
        Ok((secret, creator))
    }

    /// An answer to an event and when it was given, from whichever of the responder's ids
    /// (`forms`: phone number, LID) it was encrypted for. `None`: no answer (unknown kind).
    async fn decrypt_event_response(
        &self,
        chat: &str,
        event: &str,
        forms: &[Option<&Jid>],
        enc_payload: &[u8],
        enc_iv: &[u8],
    ) -> Result<Option<(StoredResponse, Option<i64>)>, CoreError> {
        use whatsapp_rust::wacore::event::decrypt_event_response_with_secret;
        use whatsapp_rust::EventResponseType;
        let (secret, creator) = self.event_parts(chat, event).await?;
        let creator = creator.to_non_ad().to_string();
        let mut last = None;
        for responder in forms.iter().flatten() {
            match decrypt_event_response_with_secret(
                enc_payload,
                enc_iv,
                &secret,
                event,
                &creator,
                &responder.to_non_ad().to_string(),
            ) {
                Ok(answer) => {
                    let response = match answer.response {
                        Some(EventResponseType::GOING) => StoredResponse::Going,
                        Some(EventResponseType::MAYBE) => StoredResponse::Maybe,
                        Some(EventResponseType::NOT_GOING) => StoredResponse::NotGoing,
                        _ => return Ok(None),
                    };
                    return Ok(Some((response, answer.timestamp_ms.filter(|t| *t > 0))));
                }
                Err(e) => last = Some(e),
            }
        }
        Err(CoreError::network(format!(
            "cannot decrypt the answer: {}",
            last.map_or_else(|| "no sender".to_owned(), |e| e.to_string())
        )))
    }

    /// Answers event `event` in `chat`.
    pub(crate) async fn respond_to_event(
        &self,
        chat: &str,
        event: &str,
        response: estuary_base::api::types::EventResponse,
    ) -> Result<(), CoreError> {
        use estuary_base::api::types::EventResponse;
        use whatsapp_rust::EventResponseType;
        let (secret, creator) = self.event_parts(chat, event).await?;
        let to = self.send_to(chat).await?;
        let (wire, stored) = match response {
            EventResponse::Going => (EventResponseType::GOING, StoredResponse::Going),
            EventResponse::Maybe => (EventResponseType::MAYBE, StoredResponse::Maybe),
            EventResponse::NotGoing => (EventResponseType::NOT_GOING, StoredResponse::NotGoing),
        };
        self.client()?
            .events()
            .respond_raw(to, event, &creator, &secret, wire, None)
            .await
            .map_err(|e| CoreError::network(format!("cannot answer: {e}")))?;
        let own = self.own_id().await?;
        self.store
            .set_event_response(
                chat,
                event,
                &own,
                StoredRsvp {
                    response: stored,
                    at_ms: chrono::Utc::now().timestamp_millis(),
                },
            )
            .await
    }

    /// Sets up an event in `chat`.
    pub(crate) async fn send_event(
        &self,
        chat: &str,
        event: estuary_base::api::types::NewEvent,
    ) -> Result<(), CoreError> {
        use whatsapp_rust::{EventCreationParams, prelude::MessageField, protobuf::Message as _};
        let client = self.client()?;
        let own = self.own_id().await?;
        let to = self.send_to(chat).await?;
        let secs = |ms: u64| i64::try_from(ms / 1000).unwrap_or(i64::MAX);
        let location = event.place.clone().map(|name| {
            whatsapp_rust::waproto::proto!(wa::message::LocationMessage {
                name: Some(name),
                ..Default::default()
            })
        });
        let params = EventCreationParams::builder()
            .name(event.name.clone())
            .maybe_description(event.description.clone())
            .start_time(secs(event.starts_at_ms))
            .maybe_end_time(event.ends_at_ms.map(secs))
            .maybe_join_link(event.join_link.clone())
            .maybe_location(location)
            .build();
        let (sent, creator, secret) = client
            .events()
            .create(to.clone(), params)
            .await
            .map_err(|e| CoreError::network(format!("cannot set up the event: {e}")))?
            .into_parts();
        // Keep the secret, so answers can be read.
        let stored = whatsapp_rust::waproto::proto!(wa::Message {
            message_context_info: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::MessageContextInfo {
                    message_secret: Some(secret.into_bytes().to_vec()),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        let ms = |at: u64| i64::try_from(at).ok();
        self.store
            .insert(
                NewMessage {
                    chat: chat.to_owned(),
                    id: sent.message_id.into_string(),
                    sender: own,
                    sender_name: None,
                    from_me: true,
                    timestamp_ms: chrono::Utc::now().timestamp_millis(),
                    body: StoredBody::Event {
                        name: event.name,
                        description: event.description,
                        starts_at_ms: ms(event.starts_at_ms),
                        ends_at_ms: event.ends_at_ms.and_then(ms),
                        place: event.place,
                        latitude: None,
                        longitude: None,
                        join_link: event.join_link,
                        call: false,
                        canceled: false,
                        responses: Default::default(),
                        invite: false,
                    },
                    media: Some(stored.encode_to_vec()),
                    status: Status::Sent,
                    wire_chat: to.to_string(),
                    // As WhatsApp addressed it (answers are bound to it).
                    wire_sender: creator.to_non_ad().to_string(),
                    is_group: to.is_group(),
                    reply_to: None,
                    forwarded: 0,
                    thread_root: None,
                },
                false,
            )
            .await
            .map(drop)
    }

    /// The answer names a vote picked.
    async fn decrypt_vote(
        &self,
        chat: &str,
        poll: &str,
        voter: &Jid,
        enc_payload: &[u8],
        enc_iv: &[u8],
    ) -> Result<Vec<String>, CoreError> {
        use whatsapp_rust::wacore::poll::{PollVoteCiphertext, compute_option_hash};
        let (secret, options, creator) = self.poll_parts(chat, poll).await?;
        let hashes = self
            .client()?
            .polls()
            .decrypt_vote_raw(
                PollVoteCiphertext {
                    enc_payload,
                    enc_iv,
                },
                &secret,
                poll,
                &creator,
                voter,
            )
            .await
            .map_err(|e| CoreError::network(format!("cannot decrypt the vote: {e}")))?;
        Ok(options
            .into_iter()
            .filter(|o| {
                hashes
                    .iter()
                    .any(|h| h.as_slice() == compute_option_hash(o))
            })
            .collect())
    }

    /// Votes for `options` (answer names) in poll `poll`.
    pub(crate) async fn vote(
        &self,
        chat: &str,
        poll: &str,
        options: Vec<String>,
    ) -> Result<(), CoreError> {
        if channels::is_channel(chat) {
            return self.vote_in_channel(chat, poll, options).await;
        }
        let (secret, _, creator) = self.poll_parts(chat, poll).await?;
        let to = self.send_to(chat).await?;
        self.client()?
            .polls()
            .vote_raw(to, poll, &creator, &secret, &options)
            .await
            .map_err(|e| CoreError::network(format!("cannot vote: {e}")))?;
        let own = self.own_id().await?;
        self.store
            .set_poll_vote(
                chat,
                poll,
                &own,
                options,
                chrono::Utc::now().timestamp_millis(),
            )
            .await
    }

    /// The user's identity in `chat` as WhatsApp addresses their messages there: their LID in a
    /// group that uses LIDs (most do now) or a chat with a LID, else their phone number. A poll's
    /// secrets (votes, added answers) are bound to its creator in this form.
    async fn own_identity_in(&self, client: &Client, chat: &Jid) -> Result<Jid, CoreError> {
        use whatsapp_rust::wacore::types::message::AddressingMode;
        let pn = client
            .pn()
            .ok_or_else(|| CoreError::network("not linked to WhatsApp"))?
            .to_non_ad();
        let uses_lid = if chat.is_group() {
            client
                .groups()
                .routing_info(chat)
                .await
                .map(|info| info.addressing_mode == AddressingMode::Lid)
                .map_err(|e| CoreError::network(format!("cannot read the group: {e}")))?
        } else {
            chat.is_lid()
        };
        Ok(match client.lid() {
            Some(lid) if uses_lid => lid.to_non_ad(),
            _ => pn,
        })
    }

    /// Keeps answer `option`, which `info`'s sender added to poll `poll`.
    async fn store_added_answer(
        &self,
        info: &MessageInfo,
        chat: &str,
        is_group: bool,
        poll: &str,
        option: String,
    ) -> Result<(), CoreError> {
        let source = &info.source;
        let adder = if source.is_from_me {
            self.own_id().await?
        } else if is_group {
            self.identity(&source.sender, source.sender_alt.as_ref())
                .await?
        } else {
            chat.to_owned()
        };
        self.store.add_poll_option(chat, poll, option, &adder).await
    }

    /// The answer `info`'s sender added to poll `poll`, which whatsapp-rust couldn't open
    /// ([`poll_answers::open_added_answer`]): opened with the secret kept with the poll.
    async fn open_added_answer(
        &self,
        info: &MessageInfo,
        chat: &str,
        poll: &str,
        enc_payload: &[u8],
        enc_iv: &[u8],
    ) -> Result<String, CoreError> {
        let (secret, _, creator) = self.poll_parts(chat, poll).await?;
        let client = self.client()?;
        let own: Vec<Jid> = client
            .pn()
            .into_iter()
            .chain(client.lid())
            .map(|jid| jid.to_non_ad())
            .collect();
        let from_me = self
            .store
            .quoted(chat, poll)
            .await?
            .is_some_and(|quoted| quoted.from_me);
        let mut creators = vec![creator.to_non_ad()];
        creators.extend(self.other_form(&creator).await);
        if from_me {
            creators.extend(own.iter().cloned());
        }
        let source = &info.source;
        let mut adders = Vec::new();
        if source.is_from_me {
            adders.extend(own.iter().cloned());
        }
        adders.push(source.sender.to_non_ad());
        adders.extend(source.sender_alt.as_ref().map(Jid::to_non_ad));
        adders.extend(self.other_form(&source.sender).await);
        for list in [&mut creators, &mut adders] {
            let mut seen = HashSet::new();
            list.retain(|jid| seen.insert(jid.to_string()));
        }
        poll_answers::open_added_answer(enc_payload, enc_iv, &secret, poll, &creators, &adders)
    }

    /// `jid`'s other form (the LID of a phone number, or the other way round), if known.
    async fn other_form(&self, jid: &Jid) -> Option<Jid> {
        let jid = jid.to_non_ad();
        if !(jid.is_pn() || jid.is_lid()) {
            return None;
        }
        let entry = self.client_opt()?.get_lid_pn_entry(&jid).await.ok()??;
        Some(if jid.is_lid() {
            Jid::pn(&*entry.phone_number)
        } else {
            Jid::lid(&*entry.lid)
        })
    }

    /// Adds `answer` to poll `poll` (one whose creator lets everyone add answers, or the user's
    /// own), for everyone in the chat and here.
    pub(crate) async fn add_poll_answer(&self, chat: &str, poll: &str, answer: String) -> Result<(), CoreError> {
        let answer = answer.trim().to_owned();
        if answer.is_empty() {
            return Err(CoreError::invalid_argument("the answer is empty"));
        }
        let (secret, options, stored_creator) = self.poll_parts(chat, poll).await?;
        if options.contains(&answer) {
            return Err(CoreError::invalid_argument("the poll has that answer already"));
        }
        if options.len() >= convert::MAX_POLL_ANSWERS {
            return Err(CoreError::invalid_argument("the poll has as many answers as it can"));
        }
        let to = self.send_to(chat).await?;
        let client = self.client()?;
        let own_pn = client
            .pn()
            .ok_or_else(|| CoreError::network("not linked to WhatsApp"))?
            .to_non_ad();
        let from_me = self
            .store
            .quoted(chat, poll)
            .await?
            .is_some_and(|quoted| quoted.from_me);
        // The user's own poll: as WhatsApp addressed it (the store kept the phone number for
        // polls sent before 0.5.0, also where the chat uses LIDs).
        let creator = if from_me {
            self.own_identity_in(&client, &to).await?
        } else {
            stored_creator
        };
        // Who adds it, in the poll creator's namespace (as votes are).
        let adder = if creator.is_lid() {
            client.lid().map(|lid| lid.to_non_ad()).unwrap_or(own_pn.clone())
        } else {
            own_pn.clone()
        };
        let message = poll_answers::added_answer(&to, poll, &creator, &adder, from_me, &secret, &answer)?;
        // Labelled as phones label it (whatsapp-rust derives no label for it): without the
        // label, phones ignored the answer.
        let options = whatsapp_rust::SendOptions::default()
            .with_extra_stanza_nodes(vec![poll_answers::added_answer_meta()]);
        client
            .send(whatsapp_rust::SendRequest::new(&to, message).with_options(options))
            .await
            .map_err(|e| CoreError::network(format!("cannot add the answer: {e}")))?;
        let own = self.own_id().await?;
        self.store.add_poll_option(chat, poll, answer, &own).await
    }

    /// Sends a poll, with WhatsApp's newer options ([`PollExtras`]).
    pub(crate) async fn send_poll(
        &self,
        chat: &str,
        question: String,
        options: Vec<String>,
        max_selections: u32,
        extras: PollExtras,
    ) -> Result<(), CoreError> {
        let PollExtras {
            allow_add,
            ends_at_ms,
            anonymous,
            correct,
        } = extras;
        let ends_at_ms = ends_at_ms
            .and_then(|at| i64::try_from(at).ok())
            .filter(|at| *at > chrono::Utc::now().timestamp_millis());
        use whatsapp_rust::{prelude::MessageField, protobuf::Message as _};
        let to = self.send_to(chat).await?;
        let own = self.own_id().await?;
        let client = self.client()?;
        // The poll's creator as WhatsApp addresses it (votes and added answers are bound to it).
        let (message_id, secret, creator) = if let (Some(right), false, None, false) =
            (&correct, allow_add, ends_at_ms, anonymous)
        {
            // A plain quiz: whatsapp-rust's own.
            let index = options.iter().position(|o| o == right).unwrap_or(0);
            let (sent, creator, secret) = client
                .polls()
                .create_quiz(to.clone(), &question, &options, index)
                .await
                .map_err(|e| CoreError::network(format!("cannot send the quiz: {e}")))?
                .into_parts();
            (sent.message_id.into_string(), secret.into_bytes().to_vec(), creator.to_non_ad())
        } else if allow_add || ends_at_ms.is_some() || anonymous || correct.is_some() {
            // whatsapp-rust doesn't offer these options: the poll as WhatsApp's phone app sends
            // one with them.
            let creator = self.own_identity_in(&client, &to).await?;
            let secret = poll_answers::new_secret()?;
            let message = poll_answers::poll_with_options(
                &question,
                &options,
                max_selections,
                &secret,
                PollExtras {
                    allow_add,
                    ends_at_ms: ends_at_ms.and_then(|at| u64::try_from(at).ok()),
                    anonymous,
                    correct: correct.clone(),
                },
            );
            let sent = client
                .send(whatsapp_rust::SendRequest::new(&to, message))
                .await
                .map_err(|e| CoreError::network(format!("cannot send the poll: {e}")))?;
            (sent.message_id.into_string(), secret.to_vec(), creator)
        } else {
            let (sent, creator, secret) = client
                .polls()
                .create(to.clone(), &question, &options, max_selections)
                .await
                .map_err(|e| CoreError::network(format!("cannot send the poll: {e}")))?
                .into_parts();
            (sent.message_id.into_string(), secret.into_bytes().to_vec(), creator.to_non_ad())
        };
        // Keep the secret, so votes can be read.
        let stored = whatsapp_rust::waproto::proto!(wa::Message {
            message_context_info: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::MessageContextInfo {
                    message_secret: Some(secret),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        self.store
            .insert(
                NewMessage {
                    chat: chat.to_owned(),
                    id: message_id,
                    sender: own.clone(),
                    sender_name: None,
                    from_me: true,
                    timestamp_ms: chrono::Utc::now().timestamp_millis(),
                    body: StoredBody::Poll {
                        question,
                        options,
                        max_selections,
                        anonymous,
                        allow_add,
                        added_by: Default::default(),
                        quiz: correct.is_some(),
                        correct,
                        ends_at_ms,
                    },
                    media: Some(stored.encode_to_vec()),
                    status: Status::Sent,
                    wire_chat: chat.to_owned(),
                    // As WhatsApp addressed it (votes and added answers are bound to it).
                    wire_sender: creator.to_string(),
                    is_group: to.is_group(),
                    reply_to: None,
                    forwarded: 0,
                    thread_root: None,
                },
                false,
            )
            .await
            .map(drop)
    }

    /// Shares a place.
    pub(crate) async fn send_location(
        &self,
        chat: &str,
        latitude: f64,
        longitude: f64,
        description: Option<String>,
    ) -> Result<(), CoreError> {
        use whatsapp_rust::prelude::MessageField;
        let message = whatsapp_rust::waproto::proto!(wa::Message {
            location_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::LocationMessage {
                    degrees_latitude: Some(latitude),
                    degrees_longitude: Some(longitude),
                    name: description.clone(),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        let body = StoredBody::Location {
            latitude,
            longitude,
            name: description,
            address: None,
            live: false,
        };
        self.send_built(chat, message, body).await
    }

    /// Shares a contact card.
    pub(crate) async fn send_contact(
        &self,
        chat: &str,
        name: String,
        vcard: String,
    ) -> Result<(), CoreError> {
        use whatsapp_rust::prelude::MessageField;
        let message = whatsapp_rust::waproto::proto!(wa::Message {
            contact_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::ContactMessage {
                    display_name: Some(name.clone()),
                    vcard: Some(vcard.clone()),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        let body = StoredBody::Contacts {
            contacts: vec![self::messages::StoredContact {
                name: Some(name),
                vcard,
            }],
        };
        self.send_built(chat, message, body).await
    }

    /// Replies in direct chat `chat` to message `target` of group `from_chat` ("Reply
    /// privately").
    pub(crate) async fn send_private_reply(
        &self,
        chat: &str,
        text: String,
        from_chat: &str,
        target: &str,
    ) -> Result<(), CoreError> {
        let quoted = self
            .store
            .quoted(from_chat, target)
            .await?
            .ok_or_else(|| CoreError::not_found("the message to reply to"))?;
        let mut context = whatsapp_rust::wacore::proto_helpers::build_quote_context(
            target,
            quoted.wire_sender.clone(),
            &wa::Message::text(quote_text(&quoted.body)),
        );
        context.remote_jid = Some(from_chat.to_owned());
        let message = wa::Message::text_with_context(text.clone(), context);
        let reply = StoredReply {
            id: target.to_owned(),
            sender: Some(quoted.sender),
            from_me: quoted.from_me,
            body: Some(quoted.body),
            chat: Some(from_chat.to_owned()),
        };
        let body = StoredBody::Text {
            text,
            preview: None,
            mentions: Default::default(),
        };
        self.send_built_reply(chat, message, body, Some(reply))
            .await
    }

    /// Sends `message`, shown at once (as `body`) while it goes out.
    async fn send_built(
        &self,
        chat: &str,
        message: wa::Message,
        body: StoredBody,
    ) -> Result<(), CoreError> {
        self.send_built_reply(chat, message, body, None).await
    }

    async fn send_built_reply(
        &self,
        chat: &str,
        message: wa::Message,
        body: StoredBody,
        reply_to: Option<StoredReply>,
    ) -> Result<(), CoreError> {
        let client = self.client()?;
        let to = self.send_to(chat).await?;
        let own = self.own_id().await?;
        let id = client.generate_message_id().into_string();
        self.store
            .insert(
                NewMessage {
                    chat: chat.to_owned(),
                    id: id.clone(),
                    sender: own.clone(),
                    sender_name: None,
                    from_me: true,
                    timestamp_ms: chrono::Utc::now().timestamp_millis(),
                    body,
                    media: None,
                    status: Status::Sending,
                    wire_chat: chat.to_owned(),
                    wire_sender: own,
                    is_group: to.is_group(),
                    reply_to,
                    forwarded: 0,
                    thread_root: None,
                },
                false,
            )
            .await?;
        let outgoing = self.start_send(chat, &id);
        let options = self.send_options(chat, &id).await;
        self.send_out(outgoing, &to, message, options, "message")
            .await
    }

    /// Sends a file: shown at once as being sent, then uploaded (encrypted) and sent. `gif`: a
    /// video that plays like a GIF (looping, muted).
    pub async fn send_media_with(
        &self,
        chat: &str,
        upload: estuary_base::api::types::MediaUpload,
        gif: bool,
    ) -> Result<(), CoreError> {
        self.send_media_in(chat, None, upload, gif).await
    }

    /// [`Self::send_media_with`]; `thread`: as an answer to that announcement.
    pub async fn send_media_in(
        &self,
        chat: &str,
        thread: Option<&str>,
        upload: estuary_base::api::types::MediaUpload,
        gif: bool,
    ) -> Result<(), CoreError> {
        use whatsapp_rust::{download::MediaType, prelude::MessageField, protobuf::Message as _};

        use self::messages::{StoredMedia, StoredMediaInfo};
        use estuary_base::api::types::MediaKind;

        let client = self.client()?;
        let to = self.send_to(chat).await?;
        // A private reply quotes a message of another chat: that one's post isn't this chat's.
        let quoted_here = upload.reply_to.as_deref().filter(|_| {
            upload.reply_from_chat.as_deref().is_none_or(|from| from == chat)
        });
        let thread_root = self.thread_for(chat, thread, quoted_here).await?;
        let own = self.own_id().await?;
        let read = |e: std::io::Error| CoreError::storage(format!("cannot read the file: {e}"));
        let bytes = tokio::fs::read(&upload.path).await.map_err(read)?;
        // An animated WebP (a sticker from a pack): WhatsApp plays it only when told.
        let animated = bytes.len() > 20 && bytes.starts_with(b"RIFF") && &bytes[8..16] == b"WEBPVP8X" && bytes[20] & 0x02 != 0;
        let thumbnail = match &upload.thumbnail_path {
            Some(path) => Some(tokio::fs::read(path).await.map_err(read)?),
            None => None,
        };
        let (media_type, kind) = match upload.kind {
            MediaKind::Image => (MediaType::Image, StoredMedia::Image),
            MediaKind::Video => (MediaType::Video, StoredMedia::Video),
            MediaKind::Audio => (MediaType::Audio, StoredMedia::Audio),
            MediaKind::Sticker => (MediaType::Sticker, StoredMedia::Sticker),
            MediaKind::File | MediaKind::Location => (MediaType::Document, StoredMedia::Document),
        };
        let (caption, caption_mentions) =
            match upload.caption.clone().filter(|c| !c.trim().is_empty()) {
                Some(caption) => {
                    let (text, mentions) =
                        mentions::outgoing(caption, &upload.caption_mentions, to.is_group());
                    (Some(text), mentions)
                }
                None => (None, Default::default()),
            };
        let seconds = upload
            .duration_ms
            .map(|ms| u32::try_from(ms.div_ceil(1000)).unwrap_or(u32::MAX));
        // WhatsApp's voice note waveform: 0..100 per sample.
        let waveform: Vec<u8> = upload
            .waveform
            .iter()
            .map(|v| (v.clamp(0.0, 1.0) * 100.0).round() as u8)
            .collect();
        let mut info = StoredMediaInfo {
            mimetype: Some(upload.mimetype.clone()),
            file_name: (kind == StoredMedia::Document).then(|| upload.filename.clone()),
            size: Some(bytes.len() as u64),
            width: upload.width,
            height: upload.height,
            seconds,
            voice: upload.is_voice,
            waveform: if upload.is_voice {
                waveform.clone()
            } else {
                Vec::new()
            },
            thumbnail: false,
            round: false,
            gif: gif && kind == StoredMedia::Video,
        };
        let (context, stored_reply) = match upload.reply_to.as_deref() {
            Some(target) => {
                // A private reply quotes a message of the group it's in (as for text).
                let from_chat = upload.reply_from_chat.as_deref().filter(|from| *from != chat);
                let quoted = self
                    .store
                    .quoted(from_chat.unwrap_or(chat), target)
                    .await?
                    .ok_or_else(|| CoreError::not_found("the message to reply to"))?;
                let mut context = whatsapp_rust::wacore::proto_helpers::build_quote_context(
                    target,
                    quoted.wire_sender.clone(),
                    &wa::Message::text(quote_text(&quoted.body)),
                );
                if let Some(from) = from_chat {
                    context.remote_jid = Some(from.to_owned());
                }
                (
                    MessageField::some(context),
                    Some(StoredReply {
                        id: target.to_owned(),
                        sender: Some(quoted.sender),
                        from_me: quoted.from_me,
                        body: Some(quoted.body),
                        chat: from_chat.map(str::to_owned),
                    }),
                )
            }
            None => (MessageField::default(), None),
        };
        // The people tagged in the caption.
        let context = if caption_mentions.is_empty() {
            context
        } else {
            let mut context = context.as_option().cloned().unwrap_or_default();
            mentions::apply(&mut context, &caption_mentions);
            MessageField::some(context)
        };

        let id = client.generate_message_id().into_string();
        self.store
            .insert(
                NewMessage {
                    chat: chat.to_owned(),
                    id: id.clone(),
                    sender: own.clone(),
                    sender_name: None,
                    from_me: true,
                    timestamp_ms: chrono::Utc::now().timestamp_millis(),
                    body: view_once::sent(
                        upload.view_once,
                        StoredBody::Media {
                            kind,
                            caption: caption.clone(),
                            info: Some(info.clone()),
                            mentions: caption_mentions,
                        },
                    ),
                    media: None,
                    status: Status::Sending,
                    wire_chat: chat.to_owned(),
                    wire_sender: own,
                    is_group: to.is_group(),
                    reply_to: stored_reply,
                    forwarded: u32::from(upload.forwarded),
                    thread_root,
                },
                false,
            )
            .await?;
        let outgoing = self.start_send(chat, &id);

        let uploaded = match client
            .upload(bytes, media_type, whatsapp_rust::UploadOptions::default())
            .await
        {
            Ok(uploaded) => uploaded,
            Err(e) => return self.finish_send(outgoing, Err(e.to_string()), "file").await,
        };
        let url = Some(uploaded.url.clone());
        let direct_path = Some(uploaded.direct_path.clone());
        let media_key = Some(uploaded.media_key.to_vec());
        let file_enc_sha256 = Some(uploaded.file_enc_sha256.to_vec());
        let file_sha256 = Some(uploaded.file_sha256.to_vec());
        let file_length = Some(uploaded.file_length);
        let media_key_timestamp = Some(uploaded.media_key_timestamp);
        let mimetype = Some(upload.mimetype.clone());
        let mut message = match kind {
            StoredMedia::Image => whatsapp_rust::waproto::proto!(wa::Message {
                image_message: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::message::ImageMessage {
                        url: url,
                        direct_path: direct_path,
                        media_key: media_key,
                        file_enc_sha256: file_enc_sha256,
                        file_sha256: file_sha256,
                        file_length: file_length,
                        media_key_timestamp: media_key_timestamp,
                        mimetype: mimetype,
                        caption: caption.clone(),
                        width: upload.width,
                        height: upload.height,
                        jpeg_thumbnail: thumbnail,
                        context_info: context,
                        ..Default::default()
                    }
                )),
                ..Default::default()
            }),
            StoredMedia::Video => whatsapp_rust::waproto::proto!(wa::Message {
                video_message: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::message::VideoMessage {
                        url: url,
                        direct_path: direct_path,
                        media_key: media_key,
                        file_enc_sha256: file_enc_sha256,
                        file_sha256: file_sha256,
                        file_length: file_length,
                        media_key_timestamp: media_key_timestamp,
                        mimetype: mimetype,
                        caption: caption.clone(),
                        width: upload.width,
                        height: upload.height,
                        seconds: seconds,
                        jpeg_thumbnail: thumbnail,
                        streaming_sidecar: uploaded.streaming_sidecar.clone(),
                        gif_playback: gif.then_some(true),
                        context_info: context,
                        ..Default::default()
                    }
                )),
                ..Default::default()
            }),
            StoredMedia::Audio => whatsapp_rust::waproto::proto!(wa::Message {
                audio_message: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::message::AudioMessage {
                        url: url,
                        direct_path: direct_path,
                        media_key: media_key,
                        file_enc_sha256: file_enc_sha256,
                        file_sha256: file_sha256,
                        file_length: file_length,
                        media_key_timestamp: media_key_timestamp,
                        mimetype: mimetype,
                        seconds: seconds,
                        ptt: Some(upload.is_voice),
                        waveform: upload.is_voice.then_some(waveform),
                        streaming_sidecar: uploaded.streaming_sidecar.clone(),
                        context_info: context,
                        ..Default::default()
                    }
                )),
                ..Default::default()
            }),
            // An animated (Lottie) sticker from a WhatsApp pack: its `.was` file as it came (it
            // carries WhatsApp's signature), flagged as Lottie and wrapped the way phones send
            // them.
            StoredMedia::Sticker if upload.mimetype.eq_ignore_ascii_case(convert::LOTTIE_TYPE) => {
                let sticker = whatsapp_rust::waproto::proto!(wa::message::StickerMessage {
                    url: url,
                    direct_path: direct_path,
                    media_key: media_key,
                    file_enc_sha256: file_enc_sha256,
                    file_sha256: file_sha256,
                    file_length: file_length,
                    media_key_timestamp: media_key_timestamp,
                    mimetype: mimetype,
                    width: upload.width,
                    height: upload.height,
                    is_lottie: Some(true),
                    context_info: context,
                    ..Default::default()
                });
                whatsapp_rust::waproto::proto!(wa::Message {
                    lottie_sticker_message: MessageField::some(whatsapp_rust::waproto::proto!(
                        wa::message::FutureProofMessage {
                            message: MessageField::some(whatsapp_rust::waproto::proto!(wa::Message {
                                sticker_message: MessageField::some(sticker),
                                ..Default::default()
                            })),
                        }
                    )),
                    ..Default::default()
                })
            }
            StoredMedia::Sticker => whatsapp_rust::waproto::proto!(wa::Message {
                sticker_message: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::message::StickerMessage {
                        url: url,
                        direct_path: direct_path,
                        media_key: media_key,
                        file_enc_sha256: file_enc_sha256,
                        file_sha256: file_sha256,
                        file_length: file_length,
                        media_key_timestamp: media_key_timestamp,
                        mimetype: mimetype,
                        width: upload.width,
                        height: upload.height,
                        is_animated: Some(animated),
                        context_info: context,
                        ..Default::default()
                    }
                )),
                ..Default::default()
            }),
            _ => whatsapp_rust::waproto::proto!(wa::Message {
                document_message: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::message::DocumentMessage {
                        url: url,
                        direct_path: direct_path,
                        media_key: media_key,
                        file_enc_sha256: file_enc_sha256,
                        file_sha256: file_sha256,
                        file_length: file_length,
                        media_key_timestamp: media_key_timestamp,
                        mimetype: mimetype,
                        caption: caption.clone(),
                        file_name: Some(upload.filename.clone()),
                        title: Some(upload.filename.clone()),
                        jpeg_thumbnail: thumbnail,
                        context_info: context,
                        ..Default::default()
                    }
                )),
                ..Default::default()
            }),
        };
        if upload.forwarded {
            message_info::mark_forwarded(&mut message);
        }
        if upload.view_once {
            view_once::make_view_once(&mut message);
        }
        // Now downloadable like any received file (and shows its thumbnail).
        info.thumbnail = convert::media_info(&message).is_some_and(|i| i.thumbnail);
        self.store
            .set_media(chat, &id, message.encode_to_vec())
            .await?;
        self.store.set_media_info(chat, &id, info).await?;
        let options = self.send_options(chat, &id).await;
        self.send_out(outgoing, &to, message, options, "file").await
    }

    /// The key WhatsApp addresses one of the chat's messages by.
    async fn message_key(&self, chat: &str, id: &str) -> Result<(Jid, wa::MessageKey), CoreError> {
        let quoted = self
            .store
            .quoted(chat, id)
            .await?
            .ok_or_else(|| CoreError::not_found("that message"))?;
        let to: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        let key = whatsapp_rust::waproto::proto!(wa::MessageKey {
            remote_jid: Some(chat.to_owned()),
            from_me: Some(quoted.from_me),
            id: Some(id.to_owned()),
            participant: (to.is_group() && !quoted.from_me).then(|| quoted.wire_sender.clone()),
        });
        Ok((to, key))
    }

    /// Pins (for a week, WhatsApp's default) or unpins a message for everyone.
    pub(crate) async fn pin(&self, chat: &str, id: &str, pinned: bool) -> Result<(), CoreError> {
        let duration = pinned.then_some(whatsapp_rust::send::PinDuration::Days7);
        self.pin_message(chat, id, duration).await
    }

    /// Pins a message for everyone for `seconds` (a day, a week or 30 days; other lengths the
    /// nearest of those), or (`None`) until it is unpinned.
    pub(crate) async fn pin_for(&self, chat: &str, id: &str, seconds: Option<u64>) -> Result<(), CoreError> {
        use whatsapp_rust::send::PinDuration;
        let duration = match seconds {
            None => PinDuration::Always,
            Some(s) if s <= 2 * 86_400 => PinDuration::Hours24,
            Some(s) if s <= 14 * 86_400 => PinDuration::Days7,
            Some(_) => PinDuration::Days30,
        };
        self.pin_message(chat, id, Some(duration)).await
    }

    /// Pins a message for `duration`, or unpins it (`None`).
    async fn pin_message(
        &self,
        chat: &str,
        id: &str,
        duration: Option<whatsapp_rust::send::PinDuration>,
    ) -> Result<(), CoreError> {
        let pinned = duration.is_some();
        self.send_to(chat).await?;
        self.not_an_answer(chat, id, "pinned").await?;
        let (to, key) = self.message_key(chat, id).await?;
        let client = self.client()?;
        let result = match duration {
            Some(duration) => client.pin_message_raw(to, key, duration).await,
            None => client.unpin_message_raw(to, key).await,
        };
        result.map_err(|e| CoreError::network(format!("cannot change the pins: {e}")))?;
        self.store
            .set_pin(chat, id, pinned, chrono::Utc::now().timestamp_millis())
            .await
    }

    pub(crate) async fn pinned(
        &self,
        chat: &str,
    ) -> Result<Vec<estuary_base::api::types::PinnedMessage>, CoreError> {
        let mut pinned = Vec::new();
        for id in self.store.pins(chat).await? {
            let found = self.store.message_body(chat, &id).await?;
            let sender_name = match &found {
                Some((_, _, sender)) => self.store.contact_name(sender).await.ok().flatten(),
                None => None,
            };
            let names = match &found {
                Some((body, ..)) => {
                    mentions::names_for(&self.store, mentions::wanted([body])).await
                }
                None => mentions::MentionNames::default(),
            };
            pinned.push(estuary_base::api::types::PinnedMessage {
                body: found
                    .as_ref()
                    .map(|(body, ..)| mentions::shown_body(body, Some((chat, &id)), &names)),
                timestamp_ms: found
                    .as_ref()
                    .and_then(|(_, ts, _)| u64::try_from(*ts).ok()),
                sender_name,
                event_id: id,
            });
        }
        Ok(pinned)
    }

    /// Every version of message `id`, oldest first.
    pub(crate) async fn edit_history(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<Vec<estuary_base::api::types::EditVersion>, CoreError> {
        let Some((current, sent_ms, _)) = self.store.message_body(chat, id).await? else {
            return Ok(Vec::new());
        };
        let earlier = self.store.edits(chat, id).await?;
        // Version i was replaced at edits[i].1, so version i+1 dates from then.
        let mut times = vec![sent_ms];
        times.extend(earlier.iter().map(|(_, at)| *at));
        let bodies: Vec<StoredBody> = earlier
            .into_iter()
            .map(|(body, _)| body)
            .chain(std::iter::once(current))
            .collect();
        let names = mentions::names_for(&self.store, mentions::wanted(&bodies)).await;
        Ok(bodies
            .iter()
            .zip(times)
            .map(|(body, at)| estuary_base::api::types::EditVersion {
                body: mentions::shown_body(body, None, &names),
                timestamp_ms: u64::try_from(at).unwrap_or_default(),
            })
            .collect())
    }

    /// Sends a message that failed again (with the same id, so it isn't duplicated).
    pub(crate) async fn retry_send(&self, chat: &str, id: &str) -> Result<(), CoreError> {
        use whatsapp_rust::protobuf::Message as _;
        self.client()?;
        let to = self.send_to(chat).await?;
        let (body, ..) = self
            .store
            .message_body(chat, id)
            .await?
            .ok_or_else(|| CoreError::not_found("that message"))?;
        let message = match body {
            StoredBody::Text { text, mentions, .. } if !mentions.is_empty() => {
                wa::Message::text_with_context(
                    text,
                    whatsapp_rust::waproto::proto!(wa::ContextInfo {
                        non_jid_mentions: mentions.everyone.then_some(1),
                        mentioned_jid: mentions.people,
                        group_mentions: mentions
                            .groups
                            .into_iter()
                            .map(|group| whatsapp_rust::waproto::proto!(wa::GroupMention {
                                group_jid: Some(group.jid),
                                group_subject: group.subject,
                            }))
                            .collect::<Vec<_>>(),
                        ..Default::default()
                    }),
                )
            }
            StoredBody::Text { text, .. } => wa::Message::text(text),
            _ => {
                let blob = self.store.media_blob(chat, id).await?.ok_or_else(|| {
                    CoreError::unsupported("this file must be sent again from the start")
                })?;
                wa::Message::decode_from_slice(&blob).map_err(|e| {
                    CoreError::storage(format!("cannot read the stored message: {e}"))
                })?
            }
        };
        self.store
            .set_status(chat, id, Status::Sending, None)
            .await?;
        let outgoing = self.start_send(chat, id);
        let options = self.send_options(chat, id).await;
        self.send_out(outgoing, &to, message, options, "message")
            .await
    }

    /// Group members matching `query` (direct chats: the other person).
    pub(crate) async fn members(
        &self,
        chat: &str,
        query: &str,
        limit: usize,
    ) -> Result<Vec<estuary_base::api::types::Member>, CoreError> {
        let jid: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        let query = query.trim().trim_start_matches('@').to_lowercase();
        let own = self.own_id().await.ok();
        // Asked on every keystroke of a mention: a group's members are fetched (and matched to
        // identities) once for a few minutes, not each time.
        let people = if jid.is_group() {
            self.group_members(&jid).await?
        } else {
            let person = self.identities(&[(&jid, None)]).await?.pop().unwrap_or_default();
            Arc::new(vec![GroupMember {
                wire: jid,
                phone: None,
                id: person.id,
                name: person.name,
            }])
        };
        let mut members = Vec::new();
        for GroupMember { wire, phone, id, name } in people.iter() {
            if Some(id) == own.as_ref() {
                continue;
            }
            let name = name.clone().unwrap_or_else(|| {
                person_label(
                    phone.as_ref().map(ToString::to_string).as_deref(),
                    &wire.to_string(),
                )
            });
            let digits = wire.user.to_string();
            if !query.is_empty()
                && !name.to_lowercase().contains(&query)
                && !digits.contains(&query)
            {
                continue;
            }
            members.push(estuary_base::api::types::Member {
                user_id: wire.to_string(),
                name,
                avatar_url: Some(
                    phone
                        .as_ref()
                        .map_or_else(|| wire.to_string(), ToString::to_string),
                ),
            });
            if members.len() >= limit {
                break;
            }
        }
        Ok(members)
    }

    /// Reacts to message `target` with `key`, or takes the reaction back if it is the same.
    pub(crate) async fn toggle_reaction(
        &self,
        chat: &str,
        target: &str,
        key: &str,
    ) -> Result<(), CoreError> {
        if channels::is_channel(chat) {
            return self.react_in_channel(chat, target, key).await;
        }
        let client = self.client()?;
        let to = self.send_to(chat).await?;
        let own = self.own_id().await?;
        let current = self.store.reaction_of(chat, target, &own).await?;
        let emoji = if current.as_deref() == Some(key) {
            ""
        } else {
            key
        };
        let quoted = self
            .store
            .quoted(chat, target)
            .await?
            .ok_or_else(|| CoreError::not_found("that message"))?;
        let message_key = whatsapp_rust::waproto::proto!(wa::MessageKey {
            remote_jid: Some(chat.to_owned()),
            from_me: Some(quoted.from_me),
            id: Some(target.to_owned()),
            participant: (to.is_group() && !quoted.from_me).then(|| quoted.wire_sender.clone()),
        });
        client
            .send_reaction_raw(to, message_key, emoji)
            .await
            .map_err(|e| CoreError::network(format!("cannot react: {e}")))?;
        self.store
            .set_reaction(
                chat,
                target,
                &own,
                Some(emoji.to_owned()),
                chrono::Utc::now().timestamp_millis(),
            )
            .await
    }

    /// Replaces the text of our message `id`.
    pub(crate) async fn edit_text(
        &self,
        chat: &str,
        id: &str,
        text: String,
    ) -> Result<(), CoreError> {
        let client = self.client()?;
        let to = self.send_to(chat).await?;
        self.not_an_answer(chat, id, "edited").await?;
        client
            .edit_message_raw(
                to,
                id,
                wa::Message::text(text.clone()),
                whatsapp_rust::EditOptions::default(),
            )
            .await
            .map_err(|e| CoreError::network(format!("cannot edit the message: {e}")))?;
        self.store
            .edit(
                chat,
                id,
                StoredBody::Text {
                    text,
                    preview: None,
                    mentions: Default::default(),
                },
            )
            .await
            .map(drop)
    }

    /// Fetches the recent messages someone shared when adding the user to `group` (a history
    /// bundle: a zlib-compressed `GroupHistory`) and adds them to the group's chat.
    async fn import_shared_history(
        &self,
        group: &Jid,
        bundle: &wa::message::MessageHistoryBundle,
    ) -> Result<(), CoreError> {
        use std::io::Read as _;
        use whatsapp_rust::protobuf::Message as _;
        if !group.is_group() {
            return Ok(());
        }
        let client = self.client()?;
        let compressed = client
            .download(bundle, whatsapp_rust::download::DownloadLimits::default())
            .await
            .map_err(|e| CoreError::network(format!("cannot download the shared messages: {e}")))?;
        let history = tokio::task::spawn_blocking(move || {
            let mut raw = Vec::new();
            flate2::read::ZlibDecoder::new(compressed.as_slice())
                .take(MAX_SHARED_HISTORY_BYTES)
                .read_to_end(&mut raw)
                .map_err(|e| CoreError::network(format!("the shared messages are damaged: {e}")))?;
            wa::GroupHistory::decode_from_slice(raw.as_slice())
                .map_err(|e| CoreError::network(format!("the shared messages are damaged: {e}")))
        })
        .await
        .map_err(|e| CoreError::storage(format!("reading the shared messages failed: {e}")))??;
        let own = self.own_id().await?;
        let count =
            history::import_shared(&self.store, &group.to_string(), &history.messages, &own).await?;
        info!(messages = count, "added the messages shared with a WhatsApp group");
        Ok(())
    }

    /// Tells Estuary's locked chats which chats are locked on WhatsApp (from the store).
    async fn publish_locked_chats(&self) {
        match self.store.locked_chats().await {
            Ok(chats) => {
                self.locked_chats.send_if_modified(|current| {
                    let changed = *current != chats;
                    if changed {
                        current.clone_from(&chats);
                    }
                    changed
                });
            }
            Err(e) => warn!("cannot read the locked WhatsApp chats: {e}"),
        }
    }

    /// Deletes message `id` for everyone.
    pub(crate) async fn revoke(&self, chat: &str, id: &str) -> Result<(), CoreError> {
        self.revoke_on_wire(chat, id).await?;
        self.store
            .edit(chat, id, StoredBody::Revoked)
            .await
            .map(drop)
    }

    /// Tells everyone in `chat` that message `id` is deleted: ours, or (a group admin)
    /// someone else's.
    pub(crate) async fn revoke_on_wire(&self, chat: &str, id: &str) -> Result<(), CoreError> {
        let client = self.client()?;
        let to: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        let kind = match self.store.quoted(chat, id).await? {
            Some(quoted) if !quoted.from_me && to.is_group() => {
                let original_sender = quoted.wire_sender.parse().map_err(|e| {
                    CoreError::invalid_argument(format!("bad sender of that message: {e}"))
                })?;
                whatsapp_rust::send::RevokeType::Admin { original_sender }
            }
            _ => whatsapp_rust::send::RevokeType::Sender,
        };
        client
            .revoke_message_raw(to, id, kind)
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot delete the message: {e}")))
    }

    /// Tells the chat we are typing (or stopped).
    pub(crate) async fn send_typing(&self, chat: &str, typing: bool) -> Result<(), CoreError> {
        self.send_activity(chat, typing, false).await
    }

    /// Tells the chat we are recording a voice message (or stopped).
    pub(crate) async fn send_recording(&self, chat: &str, recording: bool) -> Result<(), CoreError> {
        self.send_activity(chat, recording, true).await
    }

    /// Typing or recording (`recording`) when `active`, else stopped. Like WhatsApp, not at all
    /// when the user turned typing notifications off (the stop still goes out).
    async fn send_activity(&self, chat: &str, active: bool, recording: bool) -> Result<(), CoreError> {
        if active && !self.sends_typing().await {
            return Ok(());
        }
        let client = self.client()?;
        let to: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        let chatstate = client.chatstate();
        let result = match (active, recording) {
            (true, true) => chatstate.send_recording(&to).await,
            (true, false) => chatstate.send_composing(&to).await,
            (false, _) => chatstate.send_paused(&to).await,
        };
        result.map_err(|e| CoreError::network(format!("cannot send typing: {e}")))
    }

    /// The latest presence heard of the person of direct chat `chat`, and its changes.
    pub(crate) fn presence_of(
        &self,
        chat: &str,
    ) -> (
        Option<estuary_base::api::types::PersonPresence>,
        tokio::sync::broadcast::Receiver<(String, estuary_base::api::types::PersonPresence)>,
    ) {
        // Subscribed first, so nothing falls between the two.
        let changes = self.presence_changes.subscribe();
        (locked(&self.presence).get(chat).copied(), changes)
    }

    /// A chat screen opened: show as online (only then do contacts send typing updates) and
    /// follow the contact's presence.
    pub(crate) fn chat_opened(self: &Arc<Self>, chat: &str) {
        let first = self.open_chats.fetch_add(1, Ordering::SeqCst) == 0;
        let (this, chat) = (self.clone(), chat.to_owned());
        runtime::handle().spawn(async move {
            let Some(client) = this.client_opt() else {
                return;
            };
            if first && let Err(e) = client.presence().set_available().await {
                warn!("cannot set WhatsApp presence: {e}");
            }
            let Ok(jid) = chat.parse::<Jid>() else {
                return;
            };
            if jid.is_group() {
                // What sending to the group needs (its members, how they are addressed), so the
                // first message doesn't wait for it. Free when the library has it already.
                if let Err(e) = client.groups().routing_info(&jid).await {
                    warn!("cannot load a WhatsApp group's members: {e}");
                }
            } else {
                let lid = jid.is_lid();
                match client.presence().subscribe(jid).await {
                    Ok(()) => debug!(lid, "following a WhatsApp contact's presence"),
                    Err(e) => warn!("cannot follow WhatsApp presence: {e}"),
                }
            }
        });
    }

    /// The last chat screen closed: back to not online.
    pub(crate) fn chat_closed(self: &Arc<Self>) {
        if self.open_chats.fetch_sub(1, Ordering::SeqCst) != 1 {
            return;
        }
        let this = self.clone();
        runtime::handle().spawn(async move {
            if let Some(client) = this.client_opt()
                && let Err(e) = client.presence().set_unavailable().await
            {
                warn!("cannot set WhatsApp presence: {e}");
            }
        });
    }

    pub(crate) fn typing_updates(&self) -> tokio::sync::broadcast::Receiver<Typing> {
        self.typing.subscribe()
    }

    /// Status or Channels were turned on or off ([`set_updates`]): the chat list shows channels
    /// or not, and channels just turned on (`channels_on`) are fetched.
    pub fn updates_changed(&self, channels_on: bool) {
        // Any change makes the chat list read the store again.
        self.store.touch("");
        self.statuses_changed();
        if channels_on && let Some(this) = self.me.upgrade() {
            runtime::handle().spawn(async move {
                if let Err(e) = this.sync_channels().await {
                    warn!("cannot fetch the WhatsApp channels followed: {e}");
                }
            });
        }
    }

    /// Fires whenever status updates come, go or are seen (see [`Self::statuses`]).
    pub fn status_changes(&self) -> BoxStream<'static, ()> {
        estuary_base::util::broadcast_stream(self.status_changes.subscribe())
    }

    /// Marks the chat read here and sends read receipts for what arrived since. The chat counts as
    /// read at once; the receipts go out in the background, now or after the next connect.
    /// (Channels: read here only, whatsapp-rust has no receipt for posts seen.)
    pub(crate) async fn mark_read(&self, chat: &str) -> Result<(), CoreError> {
        self.store.mark_read(chat).await?;
        self.send_receipts_later();
        Ok(())
    }

    /// Sends the read receipts waiting in the store, in the background.
    pub(crate) fn send_receipts_later(&self) {
        if let Some(this) = self.me.upgrade() {
            runtime::handle().spawn(async move { this.send_due_receipts().await });
        }
    }

    /// Sends the read receipts waiting in the store. One that can't be sent stays there, for the
    /// next time this runs: a chat read, a message sent, a connect.
    async fn send_due_receipts(&self) {
        // One at a time: two would send the same ones.
        let _sending = self.sending_receipts.lock().await;
        if !matches!(self.account.borrow().connection, ConnectionState::Connected) {
            return;
        }
        let Some(client) = self.client_opt() else {
            return;
        };
        let due = match self.store.due_receipts().await {
            Ok(due) => due,
            Err(e) => {
                warn!("cannot read the WhatsApp read receipts to send: {e}");
                return;
            }
        };
        // One receipt per (chat, sender) as WhatsApp addressed them; senders only matter in groups.
        let mut grouped: HashMap<(String, String), Vec<DueReceipt>> = HashMap::new();
        for receipt in due {
            grouped
                .entry((receipt.wire_chat.clone(), receipt.wire_sender.clone()))
                .or_default()
                .push(receipt);
        }
        for ((wire_chat, wire_sender), receipts) in grouped {
            // An address that can't be read never will be: those are done with too.
            if let (Ok(chat), Ok(sender)) = (wire_chat.parse::<Jid>(), wire_sender.parse::<Jid>()) {
                let sender = chat.is_group().then_some(&sender);
                let ids: Vec<&str> = receipts.iter().map(|receipt| receipt.id.as_str()).collect();
                if let Err(e) = client.mark_as_read(&chat, sender, &ids).await {
                    warn!("cannot send WhatsApp read receipts yet, retrying later: {e}");
                    continue;
                }
            }
            if let Err(e) = self.store.receipts_sent(receipts).await {
                warn!("cannot store that WhatsApp read receipts were sent: {e}");
            }
        }
    }
}

#[async_trait]
impl Network for WhatsAppNetwork {
    fn id(&self) -> &Arc<str> {
        self.handle.id()
    }

    fn kind(&self) -> NetworkKind {
        NetworkKind::WhatsApp
    }

    fn as_any(&self) -> &dyn Any {
        self
    }

    fn account(&self) -> watch::Receiver<Account> {
        self.account.subscribe()
    }

    fn incoming(&self) -> BoxStream<'static, estuary_base::api::types::IncomingMessage> {
        estuary_base::util::broadcast_stream(self.incoming.subscribe())
    }

    /// Voice calls offered to the user (see [`calls`]).
    fn incoming_calls(&self) -> BoxStream<'static, estuary_base::api::types::IncomingCall> {
        estuary_base::util::broadcast_stream(self.calls.offers())
    }

    /// The groups (not communities themselves) both are in: WhatsApp's list of the user's groups
    /// with their members, in one request.
    async fn common_chats(&self, user_id: &str) -> Result<Vec<String>, CoreError> {
        let client = self.client()?;
        let mut forms = self.store.forms_of(user_id).await.unwrap_or_default();
        forms.push(user_id.to_owned());
        let groups = participating_groups(&client)
            .await
            .map_err(|e| CoreError::network(format!("cannot load your groups: {e}")))?;
        let mut found: Vec<String> = groups
            .iter()
            .filter(|group| !group.is_parent_group)
            .filter(|group| {
                group.participants.iter().any(|member| {
                    [
                        Some(&member.jid),
                        member.phone_number.as_ref(),
                        member.lid.as_ref(),
                    ]
                    .into_iter()
                    .flatten()
                    .any(|jid| forms.contains(&jid.to_non_ad().to_string()))
                })
            })
            .map(|group| group.id.to_non_ad().to_string())
            .collect();
        found.sort();
        Ok(found)
    }

    fn avatar_changes(&self) -> BoxStream<'static, String> {
        estuary_base::util::broadcast_stream(self.avatar_changes.subscribe())
    }

    /// Who's typing in each chat WhatsApp tells this device about (a chat's typing states, one
    /// per person, gathered here).
    fn chat_typing(&self) -> BoxStream<'static, (String, Vec<String>)> {
        use std::collections::HashMap;
        let updates = estuary_base::util::broadcast_stream(self.typing.subscribe());
        let mut typing: HashMap<String, Vec<(String, String)>> = HashMap::new();
        updates
            .map(move |update: Typing| {
                let people = typing.entry(update.chat.clone()).or_default();
                people.retain(|(sender, _)| *sender != update.sender);
                if update.composing {
                    people.push((update.sender, update.name));
                }
                let names = people.iter().map(|(_, name)| name.clone()).collect();
                if people.is_empty() {
                    typing.remove(&update.chat);
                }
                (update.chat, names)
            })
            .boxed()
    }

    fn incoming_reactions(&self) -> BoxStream<'static, estuary_base::api::types::IncomingReaction> {
        estuary_base::util::broadcast_stream(self.reactions.subscribe())
    }

    fn removed_messages(&self) -> BoxStream<'static, estuary_base::api::types::RemovedMessage> {
        estuary_base::util::broadcast_stream(self.removed.subscribe())
    }

    fn locked_chats(&self) -> BoxStream<'static, Vec<String>> {
        estuary_base::util::watch_stream(self.locked_chats.subscribe())
    }

    async fn invite_sharing_history(
        &self,
        chat_id: &str,
        user_ids: Vec<String>,
    ) -> Result<estuary_base::api::types::HistoryShare, CoreError> {
        self.invite_sharing_history_impl(chat_id, user_ids).await
    }

    async fn set_member_label(&self, chat_id: &str, label: &str) -> Result<(), CoreError> {
        let jid = self.wire_chat(chat_id).await?;
        let label = label.trim();
        // WhatsApp keeps tags short (30 characters on phones).
        let label: String = label.chars().take(MAX_MEMBER_LABEL_CHARS).collect();
        self.client()?
            .groups()
            .update_member_label(jid, label.clone())
            .await
            .map_err(|e| CoreError::network(format!("cannot set your tag: {e}")))?;
        let own = self.own_id().await?;
        self.store
            .set_member_label(chat_id, &own, &label, chrono::Utc::now().timestamp_millis())
            .await
            .map(drop)
    }

    async fn set_chat_locked(&self, chat_id: &str, locked: bool) -> Result<(), CoreError> {
        let jid = self.wire_chat(chat_id).await?;
        let client = self.client()?;
        let actions = client.chat_actions();
        let result = if locked {
            actions.lock_chat(&jid).await
        } else {
            actions.unlock_chat(&jid).await
        };
        result.map_err(|e| CoreError::network(format!("cannot lock the chat on WhatsApp: {e}")))?;
        if self.store.set_locked(chat_id, locked).await? {
            self.publish_locked_chats().await;
        }
        Ok(())
    }

    async fn load_media(&self, source: &str) -> Result<Vec<u8>, CoreError> {
        use whatsapp_rust::{prelude::MessageExt as _, protobuf::Message as _};
        let (thumbnail, chat, id) = convert::parse_media_source(source)
            .ok_or_else(|| CoreError::invalid_argument("bad media source"))?;
        let blob = if chat == status::STATUS_CHAT {
            // A status update's: by its author and id.
            let (author, id) = status::parse_media_id(id)
                .ok_or_else(|| CoreError::invalid_argument("bad media source"))?;
            self.store.status_media(author, id).await?
        } else {
            self.store.media_blob(chat, id).await?
        }
        .ok_or_else(|| CoreError::not_found("that file"))?;
        let message = wa::Message::decode_from_slice(&blob)
            .map_err(|e| CoreError::storage(format!("cannot read the stored message: {e}")))?;
        let base = message.get_base_message();
        if thumbnail {
            return [
                base.image_message
                    .as_option()
                    .and_then(|m| m.jpeg_thumbnail.clone()),
                base.video_message
                    .as_option()
                    .and_then(|m| m.jpeg_thumbnail.clone()),
                base.ptv_message
                    .as_option()
                    .and_then(|m| m.jpeg_thumbnail.clone()),
                base.document_message
                    .as_option()
                    .and_then(|m| m.jpeg_thumbnail.clone()),
                // An animated sticker's still picture.
                base.sticker_message
                    .as_option()
                    .and_then(convert::lottie_still)
                    .map(<[u8]>::to_vec),
            ]
            .into_iter()
            .flatten()
            .find(|t| !t.is_empty())
            .ok_or_else(|| CoreError::not_found("that preview"));
        }
        let client = self.client()?;
        let media: &dyn whatsapp_rust::download::Downloadable =
            if let Some(m) = base.image_message.as_option() {
                m
            } else if let Some(m) = base.video_message.as_option().or(base.ptv_message.as_option()) {
                m
            } else if let Some(m) = base.audio_message.as_option() {
                m
            } else if let Some(m) = base.sticker_pack_message.as_option() {
                m
            } else if let Some(m) = base.document_message.as_option() {
                m
            } else if let Some(m) = base.sticker_message.as_option() {
                m
            } else {
                return Err(CoreError::not_found("a file in that message"));
            };
        let own_chat = chat != status::STATUS_CHAT;
        // Uploaded again by its sender's phone before (it had expired): from there.
        if own_chat
            && let Ok(Some(bytes)) = self
                .download_reuploaded(&client, chat, id, media, false)
                .await
        {
            return Ok(bytes);
        }
        let error = match client
            .download(media, whatsapp_rust::download::DownloadLimits::default())
            .await
        {
            Ok(bytes) => return Ok(bytes),
            Err(e) => e,
        };
        // An animated (Lottie) sticker whose animation is gone: its still picture.
        if let Some(still) = base.sticker_message.as_option().and_then(convert::lottie_still) {
            return Ok(still.to_vec());
        }
        // Expired on WhatsApp's servers: the sender's phone may still have it and upload it
        // again (not status updates: they last a day).
        if own_chat {
            match self
                .download_reuploaded(&client, chat, id, media, true)
                .await
            {
                Ok(Some(bytes)) => return Ok(bytes),
                Ok(None) => {}
                Err(e) => warn!("cannot get an expired WhatsApp file again: {e}"),
            }
        }
        Err(CoreError::network(format!(
            "cannot download the file (it may have expired): {error}"
        )))
    }

    async fn load_avatar(&self, avatar: &str) -> Result<Option<Vec<u8>>, CoreError> {
        if channels::is_channel(avatar) {
            return self.channel_picture(avatar, true).await;
        }
        self.profile_picture(avatar, true).await
    }

    async fn load_full_avatar(&self, avatar: &str) -> Result<Option<Vec<u8>>, CoreError> {
        if channels::is_channel(avatar) {
            return self.channel_picture(avatar, false).await;
        }
        self.profile_picture(avatar, false).await
    }

    async fn chat_details(
        &self,
        chat_id: &str,
    ) -> Result<estuary_base::api::types::ChatDetails, CoreError> {
        self.chat_details_impl(chat_id).await
    }

    async fn chat_members(
        &self,
        chat_id: &str,
    ) -> Result<Vec<estuary_base::api::types::ChatMember>, CoreError> {
        self.chat_members_impl(chat_id).await
    }

    async fn change_chat(
        &self,
        chat_id: &str,
        change: estuary_base::api::types::ChatChange,
    ) -> Result<(), CoreError> {
        let this = self
            .me
            .upgrade()
            .ok_or_else(|| CoreError::not_signed_in("account removed"))?;
        this.change_chat_impl(chat_id, change).await
    }

    async fn member_action(
        &self,
        chat_id: &str,
        user_id: &str,
        action: estuary_base::api::types::MemberAction,
    ) -> Result<(), CoreError> {
        self.member_action_impl(chat_id, user_id, action).await
    }

    async fn invite(&self, chat_id: &str, user_ids: Vec<String>) -> Result<(), CoreError> {
        self.invite_impl(chat_id, user_ids).await
    }

    async fn leave(&self, chat_id: &str) -> Result<(), CoreError> {
        self.leave_impl(chat_id).await
    }

    async fn invite_link(&self, chat_id: &str, reset: bool) -> Result<String, CoreError> {
        self.invite_link_impl(chat_id, reset).await
    }

    async fn block(&self, user_id: &str, blocked: bool) -> Result<(), CoreError> {
        self.block_impl(user_id, blocked).await
    }

    async fn blocked(&self) -> Result<Vec<estuary_base::api::types::BlockedPerson>, CoreError> {
        self.blocked_impl().await
    }

    async fn user_info(
        &self,
        chat_id: &str,
        user_id: &str,
    ) -> Result<estuary_base::api::types::UserInfo, CoreError> {
        self.user_info_impl(chat_id, user_id).await
    }

    async fn open_direct(&self, user_id: &str) -> Result<ChatSummary, CoreError> {
        self.open_direct_impl(user_id).await
    }

    async fn mark_chat_read(&self, chat_id: &str) -> Result<(), CoreError> {
        self.mark_read(chat_id).await
    }

    async fn set_marked_unread(&self, chat_id: &str, unread: bool) -> Result<(), CoreError> {
        self.set_marked_unread_impl(chat_id, unread).await
    }

    async fn prefs(&self) -> Result<estuary_base::api::types::AccountPrefs, CoreError> {
        self.prefs_impl().await
    }

    async fn set_prefs(
        &self,
        prefs: estuary_base::api::types::AccountPrefs,
    ) -> Result<(), CoreError> {
        self.set_prefs_impl(prefs).await
    }

    async fn privacy(&self) -> Result<Vec<estuary_base::api::types::PrivacySetting>, CoreError> {
        self.privacy_impl().await
    }

    async fn set_privacy(
        &self,
        key: estuary_base::api::types::PrivacyKey,
        value: estuary_base::api::types::PrivacyChoice,
    ) -> Result<(), CoreError> {
        self.set_privacy_impl(key, value).await
    }

    async fn star(&self, chat_id: &str, event_id: &str, starred: bool) -> Result<(), CoreError> {
        self.star_impl(chat_id, event_id, starred).await
    }

    async fn delete_for_me(&self, chat_id: &str, event_id: &str) -> Result<bool, CoreError> {
        self.delete_for_me_impl(chat_id, event_id).await
    }

    /// WhatsApp groups that allow it: reports a message to the group's admins (not to
    /// WhatsApp). Whole chats are reported from the phone.
    async fn report(
        &self,
        chat_id: &str,
        event_id: Option<String>,
        _reason: String,
    ) -> Result<(), CoreError> {
        let jid: Jid = chat_id
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        let Some(id) = event_id.filter(|_| jid.is_group()) else {
            return Err(CoreError::unsupported(
                "only messages in groups can be reported here, to the group's admins",
            ));
        };
        self.client()?
            .groups()
            .report_messages_to_admins(jid, &[id])
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot report it to the admins: {e}")))
    }

    fn star_changes(&self) -> BoxStream<'static, estuary_base::networks::StarChange> {
        estuary_base::util::broadcast_stream(self.star_changes.subscribe())
    }

    async fn clear_chat(&self, chat_id: &str, delete_chat: bool) -> Result<(), CoreError> {
        self.clear_chat_impl(chat_id, delete_chat).await
    }

    async fn media_sources(&self) -> Vec<(String, String)> {
        let ids = self.store.media_ids().await.unwrap_or_default();
        let mut sources = Vec::with_capacity(ids.len() * 2);
        for (chat, id) in ids {
            sources.push((chat.clone(), format!("t{}{chat}{}{id}", convert::SEP, convert::SEP)));
            sources.push((chat.clone(), convert::media_source(&chat, &id)));
        }
        sources
    }

    async fn gallery(
        &self,
        chat_id: &str,
        kind: estuary_base::api::types::GalleryKind,
        from: Option<String>,
        limit: u32,
    ) -> Result<estuary_base::api::types::GalleryPage, CoreError> {
        self.gallery_impl(chat_id, kind, from, limit).await
    }

    async fn own_profile(&self) -> Result<estuary_base::api::types::OwnProfile, CoreError> {
        self.own_profile_impl().await
    }

    async fn set_own_profile(
        &self,
        name: Option<String>,
        avatar: Option<String>,
        about: Option<String>,
    ) -> Result<(), CoreError> {
        self.set_own_profile_impl(name, avatar, about).await
    }

    async fn is_muted(&self, chat_id: &str) -> Result<bool, CoreError> {
        self.store
            .is_muted(chat_id, chrono::Utc::now().timestamp_millis())
            .await
    }

    async fn set_muted(&self, chat_id: &str, muted: bool) -> Result<(), CoreError> {
        if muted && !channels::is_channel(chat_id) {
            return self.mute_until(chat_id, None).await;
        }
        if channels::is_channel(chat_id) {
            return self.mute_channel(chat_id, muted).await;
        }
        let jid = self.wire_chat(chat_id).await?;
        let client = self.client()?;
        let actions = client.chat_actions();
        let result = if muted {
            actions.mute_chat(&jid).await
        } else {
            actions.unmute_chat(&jid).await
        };
        result.map_err(|e| CoreError::network(format!("cannot change notifications: {e}")))?;
        self.store.set_muted(chat_id, muted.then_some(-1)).await
    }

    async fn reconnect(&self) {
        let client = self
            .client
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone();
        if let Some(client) = client {
            client.reconnect_immediately().await;
        }
    }

    async fn sign_out(&self) {
        self.signing_out.store(true, Ordering::SeqCst);
        if let Some(client) = self.client_opt()
            && tokio::time::timeout(Duration::from_secs(10), client.logout())
                .await
                .is_err()
        {
            // Removing the device from the phone's list is best effort when offline.
            warn!("WhatsApp unlink timed out; deleting local data anyway");
        }
        self.shutdown().await;
    }

    async fn shutdown(&self) {
        self.end_session().await;
        locked(&self.tasks).clear();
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

    async fn open_timeline(&self, chat_id: &str) -> Result<Arc<dyn NetworkTimeline>, CoreError> {
        let (network, store) = (self.me.clone(), self.store.clone());
        Ok(timeline::WhatsAppTimeline::open(network, store, chat_id, None).await?)
    }

    /// The answers to a post in a community's announcement group.
    async fn open_thread(
        &self,
        chat_id: &str,
        root_event_id: &str,
    ) -> Result<Arc<dyn NetworkTimeline>, CoreError> {
        // Stored answers can be read whatever the group is now, and while that can't be told.
        if !self.store.has_answers(chat_id, root_event_id).await?
            && self.answers_in_threads(chat_id).await == Some(false)
        {
            return Err(CoreError::unsupported(
                "only a community's announcements are answered in threads",
            ));
        }
        let (network, store) = (self.me.clone(), self.store.clone());
        let root = Some(root_event_id.to_owned());
        Ok(timeline::WhatsAppTimeline::open(network, store, chat_id, root).await?)
    }

    async fn start_chat(&self, address: &str) -> Result<ChatSummary, CoreError> {
        let client = self.client()?;
        let lower = address.trim().to_lowercase();
        // Contact QR codes and business message links: WhatsApp says who they lead to.
        if let Some(opened) = self.open_coded_link(address).await? {
            return Ok(opened.chat);
        }
        if lower.contains("chat.whatsapp.com/") || lower.starts_with("whatsapp://chat") {
            return self.join_with_invite(address.trim()).await;
        }
        if let Some((username, key)) = convert::parse_username(address) {
            return self.start_chat_by_username(&username, key.as_deref()).await;
        }
        let digits = convert::parse_phone_number(address).ok_or_else(|| {
            CoreError::invalid_argument("enter a phone number with its country code")
        })?;
        let jid = Jid::pn(digits.as_str());
        if client.pn().is_some_and(|own| own.user == jid.user) {
            return Err(CoreError::invalid_argument("that's your own number"));
        }
        let results = client
            .contacts()
            .is_on_whatsapp(std::slice::from_ref(&jid))
            .await
            .map_err(|e| {
                CoreError::network(format!("cannot look up {}: {e}", phone_label(&jid)))
            })?;
        let Some(found) = results.into_iter().find(|r| r.is_registered) else {
            return Err(CoreError::not_found(format!(
                "{} isn't on WhatsApp",
                phone_label(&jid)
            )));
        };
        let id = self.identity(&jid, found.lid.as_ref()).await?;
        self.store.ensure_chat(&id, false).await?;
        let row = self
            .store
            .chat(&id)
            .await?
            .ok_or_else(|| CoreError::storage("the new chat disappeared"))?;
        Ok(chat_summary(self.handle.id(), row))
    }

    async fn respond_to_invite(&self, _chat_id: &str, _accept: bool) -> Result<(), CoreError> {
        Err(CoreError::unsupported("WhatsApp has no invitations"))
    }

    async fn set_favourite(&self, chat_id: &str, favourite: bool) -> Result<(), CoreError> {
        let client = self.client()?;
        let jid = parse_chat(chat_id)?;
        let actions = client.chat_actions();
        let result = if favourite {
            actions.pin_chat(&jid).await
        } else {
            actions.unpin_chat(&jid).await
        };
        result.map_err(|e| CoreError::network(format!("cannot pin the chat: {e}")))?;
        self.store
            .set_chat_flags(chat_id, Some(favourite), None)
            .await
    }

    async fn chat_lists(&self) -> Result<Vec<estuary_base::api::types::ChatList>, CoreError> {
        self.chat_lists_impl().await
    }

    async fn import_sticker_pack(
        &self,
        link: &str,
        dir: &str,
    ) -> Result<estuary_base::api::types::ImportedStickerPack, CoreError> {
        self.import_sticker_pack_impl(link, dir).await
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

    async fn set_low_priority(&self, chat_id: &str, low: bool) -> Result<(), CoreError> {
        let client = self.client()?;
        let jid = parse_chat(chat_id)?;
        let actions = client.chat_actions();
        let result = if low {
            actions.archive_chat(&jid, None).await
        } else {
            actions.unarchive_chat(&jid, None).await
        };
        result.map_err(|e| CoreError::network(format!("cannot archive the chat: {e}")))?;
        self.store.set_chat_flags(chat_id, None, Some(low)).await
    }

    async fn open_space(&self, space_id: &str) -> Result<Arc<dyn NetworkSpaceView>, CoreError> {
        let network = self
            .me
            .upgrade()
            .ok_or_else(|| CoreError::not_signed_in("the WhatsApp account is gone"))?;
        let view = community::CommunityView::open(&network, parse_chat(space_id)?).await?;
        Ok(view)
    }

    async fn set_phonebook(
        &self,
        entries: &[estuary_base::api::types::PhonebookEntry],
    ) -> Result<(), CoreError> {
        let entries = entries
            .iter()
            .filter_map(|entry| {
                let digits = entry.number.strip_prefix('+')?;
                let name = entry.name.trim();
                (!name.is_empty()
                    && (7..=15).contains(&digits.len())
                    && digits.bytes().all(|b| b.is_ascii_digit()))
                .then(|| (format!("{digits}@s.whatsapp.net"), name.to_owned()))
            })
            .collect();
        if self.store.set_phonebook(entries).await? {
            info!("updated names from the phone's contacts");
        }
        Ok(())
    }

    async fn search_people(&self, query: &str) -> Result<Vec<PersonResult>, CoreError> {
        let contacts = self.store.search_contacts(query, 20).await?;
        Ok(contacts
            .into_iter()
            .filter_map(|contact| {
                // Only people with a known number can be messaged from here.
                let phone = contact
                    .phone
                    .as_deref()
                    .unwrap_or(&contact.jid)
                    .parse::<Jid>()
                    .ok()
                    .filter(Jid::is_pn)?;
                Some(PersonResult {
                    account_id: self.handle.id().to_string(),
                    network: NetworkKind::WhatsApp,
                    address: phone_label(&phone),
                    display_name: contact.name,
                    avatar_url: Some(phone.to_string()),
                })
            })
            .collect())
    }

    async fn create_room(&self, new: NewRoom) -> Result<ChatSummary, CoreError> {
        use whatsapp_rust::{CreateCommunityOptions, GroupCreateOptions, GroupParticipantOptions};
        let client = self.client()?;
        let name = new.name.trim().to_owned();
        if new.is_space {
            let created = client
                .community()
                .create(
                    CreateCommunityOptions::new(name.clone())
                        .map_err(|e| CoreError::invalid_argument(e.to_string()))?,
                )
                .await
                .map_err(|e| CoreError::network(format!("cannot create the community: {e}")))?;
            let jid = created.metadata.id.to_non_ad().to_string();
            self.sync_groups().await;
            return Ok(bare_summary(self.handle.id(), &jid, &name));
        }
        let mut participants = Vec::new();
        for invitee in new
            .invite
            .iter()
            .map(|i| i.trim())
            .filter(|i| !i.is_empty())
        {
            let digits = convert::parse_phone_number(invitee).ok_or_else(|| {
                CoreError::invalid_argument(format!("{invitee} isn't a phone number"))
            })?;
            participants.push(GroupParticipantOptions::new(Jid::pn(digits.as_str())));
        }
        let jid = if let Some(parent) = new.parent.as_deref() {
            // A group of a community.
            let parent: Jid = parent
                .parse()
                .map_err(|e| CoreError::invalid_argument(format!("bad community id: {e}")))?;
            let people: Vec<Jid> = participants.iter().map(|p| p.jid.clone()).collect();
            let created = client
                .community()
                .create_subgroup(name.clone(), &people, parent)
                .await
                .map_err(|e| CoreError::network(format!("cannot create the group: {e}")))?;
            created.metadata.id.to_non_ad().to_string()
        } else {
            let created = client
                .groups()
                .create_group(GroupCreateOptions::new(name.clone()).with_participants(participants))
                .await
                .map_err(|e| CoreError::network(format!("cannot create the group: {e}")))?;
            created.metadata.id.to_non_ad().to_string()
        };
        self.joined_group(&jid, &name, None).await?;
        let row = self
            .store
            .chat(&jid)
            .await?
            .ok_or_else(|| CoreError::storage("the new group disappeared"))?;
        Ok(chat_summary(self.handle.id(), row))
    }

    async fn upcoming_events(
        &self,
        after_ms: u64,
    ) -> Result<Vec<estuary_base::api::types::ChatEvent>, CoreError> {
        let found = self
            .store
            .events_after(i64::try_from(after_ms).unwrap_or(i64::MAX))
            .await?;
        let names =
            mentions::names_for(&self.store, mentions::wanted(found.iter().map(|e| &e.body))).await;
        let own = self.own_id().await.ok();
        Ok(found
            .into_iter()
            .filter_map(|found| {
                let estuary_base::api::types::MessageBody::Event { mut event } =
                    mentions::shown_body(&found.body, Some((&found.chat, &found.id)), &names)
                else {
                    return None;
                };
                event.own_response = own.as_deref().and_then(|own| timeline::own_answer(&event, own));
                Some(estuary_base::api::types::ChatEvent {
                    chat: ChatRef {
                        account_id: self.handle.id().to_string(),
                        network: NetworkKind::WhatsApp,
                        id: found.chat.clone(),
                    },
                    chat_name: found
                        .chat_name
                        .unwrap_or_else(|| person_label(None, &found.chat)),
                    event_id: found.id,
                    sender_name: if found.from_me {
                        String::new()
                    } else {
                        found.sender_name.unwrap_or_else(|| {
                            person_label(found.sender_phone.as_deref(), &found.sender)
                        })
                    },
                    is_own: found.from_me,
                    event,
                })
            })
            .collect())
    }

    async fn search_messages(&self, query: &MessageQuery) -> Result<Vec<MessageMatch>, CoreError> {
        let found = self.store.search(query.clone()).await?;
        // Mentions by name, as in the chat.
        let names = mentions::names_for(
            &self.store,
            mentions::wanted_in_snippets(found.iter().map(|m| (m.snippet.as_str(), &m.mentions))),
        )
        .await;
        Ok(found
            .into_iter()
            .map(|m| MessageMatch {
                snippet: estuary_base::search::snippet_spans(&mentions::name_snippet(
                    &m.snippet,
                    &m.mentions,
                    &names,
                )),
                sender_name: (!m.from_me).then(|| {
                    m.sender_name
                        .unwrap_or_else(|| person_label(m.sender_phone.as_deref(), &m.sender))
                }),
                chat_id: m.chat,
                event_id: m.id,
                sender_id: m.sender,
                is_own: m.from_me,
                timestamp_ms: m.timestamp_ms,
            })
            .collect())
    }
}

impl WhatsAppNetwork {
    /// Opens the direct chat with whoever has the WhatsApp `username` (with its `key`, if their
    /// account asks for one).
    async fn start_chat_by_username(
        &self,
        username: &str,
        key: Option<&str>,
    ) -> Result<ChatSummary, CoreError> {
        use whatsapp_rust::UsernameLookup;
        let client = self.client()?;
        let lookup = client
            .contacts()
            .find_by_username(username, key)
            .await
            .map_err(|e| CoreError::network(format!("cannot look up @{username}: {e}")))?;
        let user = match lookup {
            UsernameLookup::Found(user) => user,
            UsernameLookup::KeyRequired { .. } if key.is_some() => {
                return Err(CoreError::invalid_argument(format!(
                    "that isn't @{username}'s username key"
                )));
            }
            UsernameLookup::KeyRequired { .. } => {
                return Err(CoreError::invalid_argument(format!(
                    "@{username} can only be found with their username key: type it after the username, like @{username} 1234"
                )));
            }
            _ => {
                return Err(CoreError::not_found(format!(
                    "nobody on WhatsApp has the username @{username}"
                )));
            }
        };
        if self.is_own(&user.jid) || user.pn_jid.as_ref().is_some_and(|pn| self.is_own(pn)) {
            return Err(CoreError::invalid_argument("that's your own username"));
        }
        let id = self.identity(&user.jid, user.pn_jid.as_ref()).await?;
        self.store.ensure_chat(&id, false).await?;
        // Someone new: named by the username they were found by, until they write.
        if self.store.contact_name(&id).await?.is_none() {
            let shown = user.username.as_deref().unwrap_or(username);
            self.store
                .set_contact(&id, None, Some(format!("@{shown}")))
                .await?;
        }
        let row = self
            .store
            .chat(&id)
            .await?
            .ok_or_else(|| CoreError::storage("the new chat disappeared"))?;
        Ok(chat_summary(self.handle.id(), row))
    }

    /// Joins a group from a `chat.whatsapp.com` invite link.
    async fn join_with_invite(&self, link: &str) -> Result<ChatSummary, CoreError> {
        use whatsapp_rust::JoinGroupResult;
        let client = self.client()?;
        let info = client
            .groups()
            .get_invite_info(link)
            .await
            .map_err(|e| CoreError::not_found(format!("this invite link doesn't work: {e}")))?;
        let jid = match client
            .groups()
            .join_with_invite_code(link)
            .await
            .map_err(|e| CoreError::network(format!("cannot join the group: {e}")))?
        {
            JoinGroupResult::Joined(jid) => jid,
            JoinGroupResult::PendingApproval(_) => {
                return Err(CoreError::not_found(
                    "asked to join: an admin of the group has to approve you",
                ));
            }
        };
        let jid = jid.to_non_ad().to_string();
        let parent = info.parent_group_jid.map(|p| p.to_non_ad().to_string());
        self.joined_group(
            &jid,
            info.subject.as_deref().unwrap_or(""),
            parent.as_deref(),
        )
        .await?;
        let row = self
            .store
            .chat(&jid)
            .await?
            .ok_or_else(|| CoreError::storage("the joined group disappeared"))?;
        Ok(chat_summary(self.handle.id(), row))
    }
}

fn parse_chat(chat_id: &str) -> Result<Jid, CoreError> {
    chat_id
        .parse()
        .map_err(|e| CoreError::invalid_argument(format!("bad chat id {chat_id}: {e}")))
}

/// A chat row for something we know only by id and name (a community just created).
fn bare_summary(account_id: &Arc<str>, jid: &str, name: &str) -> ChatSummary {
    ChatSummary {
        chat: ChatRef {
            account_id: account_id.to_string(),
            network: NetworkKind::WhatsApp,
            id: jid.to_owned(),
        },
        name: name.to_owned(),
        avatar_url: None,
        is_direct: false,
        last_activity_ms: None,
        unread_count: 0,
        mention_count: 0,
        is_marked_unread: false,
        is_favourite: false,
        is_low_priority: false,
        is_muted: false,
        preview: None,
        invite: None,
        is_channel: false,
    }
}

async fn delete_session_files(dir: &Path) {
    for name in [
        SESSION_DB.to_owned(),
        format!("{SESSION_DB}-wal"),
        format!("{SESSION_DB}-shm"),
    ] {
        if let Err(e) = tokio::fs::remove_file(dir.join(&name)).await
            && e.kind() != std::io::ErrorKind::NotFound
        {
            warn!("cannot delete the WhatsApp session file {name}: {e}");
        }
    }
}

/// A label for a person without a name: their phone number, or a generic one for LID-only.
/// A plain HTTPS client (profile pictures), shared.
fn http_client() -> &'static reqwest::Client {
    static CLIENT: std::sync::OnceLock<reqwest::Client> = std::sync::OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(20))
            .timeout(Duration::from_secs(60))
            .build()
            .unwrap_or_default()
    })
}

/// Who and where a notification is from (see `notified_parties`).
struct Parties {
    chat: ChatRef,
    chat_name: String,
    chat_avatar: Option<String>,
    sender_name: Option<String>,
    sender_avatar: String,
}

/// Messages asked from the phone per on-demand history request.
const HISTORY_PAGE: i32 = 50;

/// A stored message id as whatsapp-rust's type.
pub(crate) fn message_id(id: &str) -> Result<whatsapp_rust::MessageId, CoreError> {
    whatsapp_rust::MessageId::new(id)
        .map_err(|e| CoreError::invalid_argument(format!("bad message id: {e}")))
}

/// The groups we're in, with their members: WhatsApp's list of them, then their details in one
/// batch. Very large groups come back without their members and are left out.
async fn participating_groups(
    client: &Client,
) -> Result<Vec<whatsapp_rust::GroupMetadata>, whatsapp_rust::GroupError> {
    let ids: Vec<Jid> = client
        .groups()
        .list_participating()
        .await?
        .into_iter()
        .map(|group| group.id)
        .collect();
    Ok(client
        .groups()
        .fetch_metadata_batch(&ids)
        .await?
        .into_iter()
        .filter_map(|result| match result {
            whatsapp_rust::GroupMetadataResult::Found(group) => Some(*group),
            _ => None,
        })
        .collect())
}

pub(crate) fn person_label(phone: Option<&str>, id: &str) -> String {
    phone
        .or(Some(id))
        .and_then(|jid| jid.parse::<Jid>().ok())
        .filter(Jid::is_pn)
        .map_or_else(|| "WhatsApp user".to_owned(), |jid| phone_label(&jid))
}

pub(crate) fn chat_summary(account_id: &Arc<str>, row: ChatRow) -> ChatSummary {
    chat_summary_named(account_id, row, &mentions::MentionNames::default())
}

/// [`chat_summary`], with the preview's mentions shown by name (`names`).
fn chat_summary_named(
    account_id: &Arc<str>,
    row: ChatRow,
    names: &mentions::MentionNames,
) -> ChatSummary {
    let id = row.jid.clone();
    let name = row
        .name
        .clone()
        .unwrap_or_else(|| person_label(row.phone.as_deref(), &row.jid));
    let preview = row.latest.as_ref().map(|message| ChatPreview {
        // A channel's posts are all the channel's.
        sender_name: (!message.from_me && !row.is_channel).then(|| {
            message
                .sender_name
                .clone()
                .unwrap_or_else(|| person_label(message.sender_phone.as_deref(), &message.sender))
        }),
        is_own: message.from_me,
        content: match call_log::state_change(&message.body) {
            Some(change) => EventContent::State { change },
            None => EventContent::Message {
                body: mentions::shown_body(&message.body, Some((&row.jid, &message.id)), names),
            },
        },
        is_sending: message.from_me && message.status == Status::Sending,
    });
    ChatSummary {
        chat: ChatRef {
            account_id: account_id.to_string(),
            network: NetworkKind::WhatsApp,
            id: id.clone(),
        },
        name,
        avatar_url: Some(row.phone.clone().unwrap_or_else(|| id.clone())),
        is_direct: !row.is_group && !row.is_channel,
        last_activity_ms: row.last_activity_ms.and_then(|ms| u64::try_from(ms).ok()),
        unread_count: row.unread_count,
        mention_count: row.mentions,
        is_marked_unread: row.marked_unread,
        is_favourite: row.pinned,
        is_low_priority: row.archived,
        is_muted: row
            .muted_until_ms
            .is_some_and(|until| until < 0 || until > chrono::Utc::now().timestamp_millis()),
        preview,
        invite: None,
        is_channel: row.is_channel,
    }
}

// --- Background tasks ---------------------------------------------------------------------------

async fn run_events(
    network: Weak<WhatsAppNetwork>,
    generation: u64,
    mut events: mpsc::UnboundedReceiver<Arc<Event>>,
) {
    while let Some(event) = events.recv().await {
        let Some(network) = network.upgrade() else {
            return;
        };
        if network.generation.load(Ordering::SeqCst) != generation {
            return;
        }
        network.on_event(&event).await;
    }
}

/// Imports history sync notifications one at a time, so live messages never wait behind them.
async fn import_history(
    network: Weak<WhatsAppNetwork>,
    mut events: mpsc::UnboundedReceiver<Arc<Event>>,
) {
    while let Some(event) = events.recv().await {
        let Some(network) = network.upgrade() else {
            return;
        };
        let Ok(own_id) = network.own_id().await else {
            continue;
        };
        if let Err(e) = history::import(&network.store, event, own_id).await {
            warn!("cannot import WhatsApp history: {e}");
        }
        // History brings senders known only by LID; link those whose number we know.
        if events.is_empty() {
            network.learn_phone_numbers().await;
        }
    }
}

/// Keeps `tx` equal to the stored chat list. It's read whole at first, after a change that may
/// touch every chat (`""`: groups, names, the phonebook, Channels turned on or off) and after missed
/// changes; otherwise only the chats that changed are read again. One message in a big group
/// brings hundreds of receipts, each a change of that chat: reading every chat for each made such
/// a burst cost seconds of work. A list that didn't change isn't sent again.
async fn mirror_chats(
    store: MessageStore,
    account_id: Arc<str>,
    tx: watch::Sender<Option<Vec<ChatSummary>>>,
    spaces_tx: watch::Sender<Option<Vec<NetworkSpace>>>,
) {
    use tokio::sync::broadcast::error::{RecvError, TryRecvError};

    let mut changes = store.changes();
    // The chats as last sent, by id; `None`: read them all.
    let mut known: Option<HashMap<String, ChatSummary>> = None;
    let mut changed: HashSet<Arc<str>> = HashSet::new();
    loop {
        // Communities aren't chats; their list (a few) is read each time.
        let mut communities = HashSet::new();
        match store.communities().await {
            Ok(rows) => {
                communities = rows.iter().map(|community| community.jid.clone()).collect();
                let spaces: Vec<NetworkSpace> = rows
                    .into_iter()
                    .map(|community| NetworkSpace {
                        id: community.jid,
                        name: community
                            .name
                            .unwrap_or_else(|| "WhatsApp community".to_owned()),
                        avatar_url: None,
                        member_count: community.member_count.map_or(0, u64::from),
                        children: community.groups,
                        is_top_level: true,
                    })
                    .collect();
                // Read after every change of any chat, and seldom different.
                spaces_tx.send_if_modified(|current| {
                    let changed = current.as_ref() != Some(&spaces);
                    if changed {
                        *current = Some(spaces);
                    }
                    changed
                });
            }
            Err(e) => warn!("cannot load WhatsApp communities: {e}"),
        }
        if changed.contains("") {
            known = None;
        }
        match known.as_mut() {
            None => match store.chats(usize::MAX).await {
                // All chats: the inbox index pages them for the UI.
                Ok(rows) => {
                    let summaries = summaries_named(&store, &account_id, rows).await;
                    known = Some(
                        summaries
                            .iter()
                            .map(|summary| (summary.chat.id.clone(), summary.clone()))
                            .collect(),
                    );
                    tx.send_replace(Some(summaries));
                }
                Err(e) => warn!("cannot load WhatsApp chats: {e}"),
            },
            Some(chats) => {
                let mut rows = Vec::new();
                let mut gone = Vec::new();
                let mut failed = false;
                for jid in changed.drain() {
                    match store.chat(&jid).await {
                        // As `MessageStore::chats` lists them.
                        Ok(Some(row))
                            if !communities.contains(&row.jid)
                                && (!row.is_channel || updates::channels_on()) =>
                        {
                            rows.push(row);
                        }
                        Ok(_) => gone.push(jid),
                        Err(e) => {
                            warn!("cannot load a WhatsApp chat: {e}");
                            failed = true;
                        }
                    }
                }
                let mut updated = false;
                for summary in summaries_named(&store, &account_id, rows).await {
                    if chats.get(&summary.chat.id) != Some(&summary) {
                        chats.insert(summary.chat.id.clone(), summary);
                        updated = true;
                    }
                }
                for jid in gone {
                    updated |= chats.remove(&*jid).is_some();
                }
                if updated {
                    let mut list: Vec<ChatSummary> = chats.values().cloned().collect();
                    // Most recently active first, as the store lists them.
                    list.sort_by(|a, b| {
                        b.last_activity_ms
                            .cmp(&a.last_activity_ms)
                            .then_with(|| a.chat.id.cmp(&b.chat.id))
                    });
                    tx.send_replace(Some(list));
                }
                if failed {
                    known = None;
                }
            }
        }
        changed.clear();
        match changes.recv().await {
            Ok(chat) => {
                changed.insert(chat);
            }
            Err(RecvError::Lagged(_)) => {
                changed.insert(Arc::from(""));
            }
            Err(RecvError::Closed) => return,
        }
        tokio::time::sleep(CHAT_LIST_DEBOUNCE).await;
        loop {
            match changes.try_recv() {
                Ok(chat) => {
                    changed.insert(chat);
                }
                Err(TryRecvError::Lagged(_)) => {
                    changed.insert(Arc::from(""));
                }
                Err(TryRecvError::Empty | TryRecvError::Closed) => break,
            }
        }
    }
}

/// The chat list's rows for `rows`, the previews' mentions shown by name.
async fn summaries_named(
    store: &MessageStore,
    account_id: &Arc<str>,
    rows: Vec<ChatRow>,
) -> Vec<ChatSummary> {
    let wanted = mentions::wanted(
        rows.iter()
            .filter_map(|row| row.latest.as_ref().map(|m| &m.body)),
    );
    let names = mentions::names_for(store, wanted).await;
    rows.into_iter()
        .map(|row| chat_summary_named(account_id, row, &names))
        .collect()
}
