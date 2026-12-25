//! Room widgets: web pages added to a room
//! (`im.vector.modular.widgets` state, or `m.widget`), which talk to the client through the widget
//! API (postMessage between the page's frame and the app's page around it).
//!
//! - **Listing:** sliding sync doesn't fetch widget state (it isn't among matrix-sdk-ui's
//!   required state), so the room's state is fetched when its chat opens (not in rooms of more
//!   than [`MAX_FETCH_MEMBERS`] members; again after [`REFETCH_AFTER`]), and the widget events of
//!   live syncs, in every room, are kept ([`SEEN`], [`keep_live`]); anything the store does have
//!   counts too. Empty content is a removed widget. Element Call widgets are marked (the app joins
//!   calls natively and leaves them out); Jitsi ones get the meeting's own page, which the app
//!   opens outside.
//! - **Opening:** the URL's placeholders are filled in as Element Web fills them (the widget's
//!   `data`, then the user, room and client values, URL-encoded), and `widgetId`/`parentUrl` are
//!   added for widgets in a frame. The SDK's widget driver then answers the page.
//! - **Asking the user:** capabilities go to the app ([`WidgetEvents::capabilities`]) and only what
//!   the user grants (and the widget asked for) is given. The SDK hands out OpenID tokens without
//!   asking, so the widget's OpenID requests are held here until the user answers
//!   ([`WidgetEvents::identity`]); refused ones get a "blocked" reply from here.
//! - **What the driver lacks**, answered here ([`WidgetRun::from_widget`]): renegotiating
//!   capabilities (MSC2974), relations (MSC3869) and events in encrypted rooms (`history`), and
//!   dialogs (MSC2790's modal widgets: the app shows the page, which runs as a widget of its own).
//!
//! Message contents and tokens are never logged.

use std::{
    collections::{HashMap, HashSet},
    sync::{
        Arc, LazyLock, Mutex, PoisonError,
        atomic::{AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};

use futures_util::{
    StreamExt,
    stream::{self, BoxStream},
};
use matrix_sdk::{
    Room, SendOutsideWasm,
    deserialized_responses::RawAnySyncOrStrippedState,
    ruma::{
        api::client::state::get_state_events,
        events::{AnySyncStateEvent, StateEventType},
        serde::Raw,
    },
    widget::{Capabilities, CapabilitiesProvider, WidgetDriver, WidgetDriverHandle, WidgetSettings},
};
use reqwest::Url;
use serde_json::{Value, json};
use tokio::sync::{mpsc, oneshot};
use tracing::info;

use super::MatrixNetwork;

mod framing;
mod full_state;
mod history;
mod integrations;
use estuary_base::{
    api::types::{RoomWidget, WidgetClient, WidgetKind},
    error::CoreError,
    runtime::{self, AbortOnDrop},
};

const LEGACY_TYPE: &str = "im.vector.modular.widgets";
const STABLE_TYPE: &str = "m.widget";
/// Rooms bigger than this aren't fetched whole for their widgets (their state is mostly members).
const MAX_FETCH_MEMBERS: u64 = 2_000;
/// How long a room's fetched state counts as current. The sync can miss widget events of a room
/// that isn't open (it may bring only the newest event), so the next open after this fetches again.
const REFETCH_AFTER: Duration = Duration::from_secs(30 * 60);

type WidgetKey = (String, String);

/// Widget state events seen this session, per account and room: by (type, widget id), the
/// newest.
#[derive(Default)]
struct Seen {
    /// When the room's state was last fetched.
    fetched: Option<Instant>,
    /// Those from the live sync since that fetch began (newer than what it brings).
    live: HashSet<WidgetKey>,
    events: HashMap<WidgetKey, Value>,
}

static SEEN: LazyLock<Mutex<HashMap<String, Seen>>> = LazyLock::new(|| Mutex::new(HashMap::new()));

fn seen_key(client: &matrix_sdk::Client, room: &Room) -> String {
    let own = client.user_id().map(ToString::to_string).unwrap_or_default();
    format!("{own}|{}", room.room_id())
}

/// The (type, widget id) of a widget state event; `None` for other events.
fn widget_key(event: &Value) -> Option<WidgetKey> {
    let kind = event.get("type").and_then(Value::as_str)?;
    let id = event.get("state_key").and_then(Value::as_str)?;
    (kind == LEGACY_TYPE || kind == STABLE_TYPE).then(|| (kind.to_owned(), id.to_owned()))
}

/// Whether a state event is a widget's, without reading the rest of it.
fn is_widget_event<T>(raw: &Raw<T>) -> bool {
    raw.get_field::<String>("type")
        .ok()
        .flatten()
        .is_some_and(|kind| kind == LEGACY_TYPE || kind == STABLE_TYPE)
}

/// Keeps a widget state event from the live sync (a whole event: type, state_key, content,
/// sender).
fn remember(key: &str, event: Value) {
    let Some(id) = widget_key(&event) else {
        return;
    };
    let mut seen = SEEN.lock().unwrap_or_else(PoisonError::into_inner);
    let entry = seen.entry(key.to_owned()).or_default();
    entry.live.insert(id.clone());
    entry.events.insert(id, event);
}

/// Keeps the widget events the sync brings for every room, so a chat opened later lists them.
pub(super) fn keep_live(client: &matrix_sdk::Client) {
    client.add_event_handler(|raw: Raw<AnySyncStateEvent>, room: Room, client: matrix_sdk::Client| async move {
        if is_widget_event(&raw)
            && let Ok(event) = raw.deserialize_as_unchecked::<Value>()
        {
            remember(&seen_key(&client, &room), event);
        }
    });
}

/// What a widget asked for and the user granted, in the widget API's own names. The driver parses
/// capabilities into what it models and drops the rest (an upload of a file, for one): it would
/// neither ask about those nor ever report them approved, and widgets that check for them (the
/// Nordeck ones) would stay "missing capabilities". So the widget's own list is taken from its
/// answer on the way to the driver, the user is asked about all of it, and the driver's
/// `notify_capabilities` is completed with everything granted.
#[derive(Default)]
struct Approvals {
    requested: Mutex<Option<Vec<String>>>,
    granted: Mutex<Vec<String>>,
    /// Requests of our own to the widget (their replies aren't the driver's).
    sent: AtomicU64,
}

/// Our own requests' ids, so their replies stay here.
const OWN_REQUEST: &str = "estuary-";

impl Approvals {
    /// The widget's answer to the driver's `capabilities` request: its own list.
    fn take_requested(&self, message: &str) {
        let Ok(reply) = serde_json::from_str::<Value>(message) else {
            return;
        };
        if reply.get("api").and_then(Value::as_str) == Some("toWidget")
            && reply.get("action").and_then(Value::as_str) == Some("capabilities")
            && let Some(names) = reply.pointer("/response/capabilities").and_then(Value::as_array)
        {
            let names: Vec<String> = names.iter().filter_map(Value::as_str).map(str::to_owned).collect();
            // Names only, without state keys (which can be people's IDs).
            let kinds: Vec<&str> = names.iter().map(|name| name.split('#').next().unwrap_or_default()).collect();
            info!(?kinds, "widget asks for capabilities");
            *self.requested.lock().unwrap_or_else(PoisonError::into_inner) = Some(names);
        }
    }

    /// The driver's `notify_capabilities` with the widget's own lists.
    fn complete(&self, message: String) -> String {
        let Ok(mut request) = serde_json::from_str::<Value>(&message) else {
            return message;
        };
        if request.get("api").and_then(Value::as_str) != Some("toWidget")
            || request.get("action").and_then(Value::as_str) != Some("notify_capabilities")
            || request.get("response").is_some()
        {
            return message;
        }
        let granted = self.granted.lock().unwrap_or_else(PoisonError::into_inner).clone();
        let requested = self.requested.lock().unwrap_or_else(PoisonError::into_inner).clone();
        merge_names(request.pointer_mut("/data/approved"), &granted);
        if let Some(requested) = requested {
            merge_names(request.pointer_mut("/data/requested"), &requested);
        }
        request.to_string()
    }
}

/// Logs the driver's refusals of a widget's requests (the action and why; never contents), which
/// say what a widget that doesn't work is missing.
fn log_refusal(message: &str) {
    let Ok(reply) = serde_json::from_str::<Value>(message) else {
        return;
    };
    if reply.get("api").and_then(Value::as_str) == Some("fromWidget")
        && let Some(error) = reply.pointer("/response/error/message").and_then(Value::as_str)
    {
        let action = reply.get("action").and_then(Value::as_str).unwrap_or_default();
        info!(action, error, "widget request refused");
    }
}

/// Adds `names` to the list at `list`, those it hasn't.
fn merge_names(list: Option<&mut Value>, names: &[String]) {
    if let Some(list) = list.and_then(Value::as_array_mut) {
        for name in names {
            if !list.iter().any(|v| v.as_str() == Some(name)) {
                list.push(json!(name));
            }
        }
    }
}

/// Of `names`, those the driver models (it drops the others).
fn known_to_driver(names: &[String]) -> Vec<String> {
    serde_json::from_value::<Capabilities>(json!(names))
        .ok()
        .and_then(|parsed| serde_json::to_value(parsed).ok())
        .and_then(|value| serde_json::from_value(value).ok())
        .unwrap_or_default()
}

/// What a running widget needs from the app. Called on core threads: return quickly.
pub trait WidgetEvents: Send + Sync {
    /// A message for the widget (JSON): post it into the widget's frame.
    fn message(&self, message: String);
    /// The widget asks for these capabilities (the widget API's names); answer with
    /// [`WidgetRun::grant`].
    fn capabilities(&self, requested: Vec<String>);
    /// The widget, running, asks for more capabilities (MSC2974). The driver can't add any to a
    /// running widget, so the app asks the user and, if they agree, starts it again, granting
    /// them from the start.
    fn more_capabilities(&self, requested: Vec<String>);
    /// The widget asks for an OpenID token, which proves the user's Matrix ID to its server;
    /// answer with [`WidgetRun::answer_identity`].
    fn identity(&self);
    /// The widget asks to show another page of its own in a dialog over the app (MSC2790's
    /// `open_modal`; `definition` is its request's data, JSON: `type`, `url`, `name`, `buttons`,
    /// `data`): start it with [`MatrixNetwork::open_modal_widget`], and when it closes tell this
    /// one with [`WidgetRun::modal_closed`].
    fn open_modal(&self, definition: String);
    /// The dialog's widget turns one of the dialog's buttons on or off.
    fn modal_button(&self, button: String, enabled: bool);
    /// The dialog's widget is done, with `data` (JSON) for the widget that opened it.
    fn close_modal(&self, data: String);
}

/// A widget shown in a dialog for another (MSC2790): what that one asked for.
struct Modal {
    /// The request's data, sent to the dialog's widget once it's running (`widget_config`).
    definition: Value,
    /// The ids of the dialog's buttons.
    buttons: Vec<String>,
    configured: std::sync::atomic::AtomicBool,
}

/// MSC2790's button that only closes the dialog (never turned off).
const CLOSE_BUTTON: &str = "m.close";

/// The user's answer to a widget's OpenID requests, for as long as it runs.
enum Identity {
    Unasked,
    /// Requests held until the user answers.
    Asking(Vec<String>),
    Allowed,
    Refused,
}

/// A widget being shown. Pass the page's messages to [`Self::from_widget`]; drop it when the page
/// goes (the driver stops).
pub struct WidgetRun {
    /// The page to load in the frame.
    pub url: String,
    /// The app's page around it (where the widget posts its messages).
    parent_url: String,
    handle: Arc<WidgetDriverHandle>,
    events: Arc<dyn WidgetEvents>,
    grants: Arc<Mutex<Option<oneshot::Sender<Vec<String>>>>>,
    approvals: Arc<Approvals>,
    widget_id: String,
    identity: Mutex<Identity>,
    room: Room,
    /// Whether the room is encrypted (reads of its events are answered here, see `history`).
    encrypted: bool,
    /// What it was opened with, if it's a dialog's widget.
    modal: Option<Arc<Modal>>,
    _tasks: Vec<AbortOnDrop<()>>,
    /// Keeps [`full_state::FullState`] current from the live sync while the widget runs.
    _state_updates: matrix_sdk::event_handler::EventHandlerDropGuard,
}

impl WidgetRun {
    /// Whether the widget's site lets the app show it in its frame (many sites refuse to be shown
    /// inside other pages); true if that can't be told. Reads the page's headers (not its body).
    /// The future owns what it needs, to run on the core's runtime.
    pub fn framing_allowed(&self) -> impl Future<Output = bool> + Send + 'static {
        let (url, parent) = (self.url.clone(), self.parent_url.clone());
        async move { framing::allowed(&url, &parent).await }
    }

    /// A message the widget posted (JSON).
    pub fn from_widget(&self, message: String) {
        // The widget's replies to our own requests stay here.
        if serde_json::from_str::<Value>(&message).is_ok_and(|reply| {
            reply.get("api").and_then(Value::as_str) == Some("toWidget")
                && reply.get("requestId").and_then(Value::as_str).is_some_and(|id| id.starts_with(OWN_REQUEST))
        }) {
            return;
        }
        self.approvals.take_requested(&message);
        let message = fitted(message);
        if self.answered_here(&message) {
            return;
        }
        if let Some(requested) = more_capabilities_requested(&message) {
            // Answered here (the driver doesn't know the action): received, the rest to follow.
            self.events.message(acknowledged(&message));
            self.events.more_capabilities(requested);
            return;
        }
        if is_openid_request(&message) {
            let mut identity = self.identity.lock().unwrap_or_else(PoisonError::into_inner);
            match &mut *identity {
                Identity::Allowed => {}
                Identity::Refused => {
                    drop(identity);
                    self.events.message(blocked(&message));
                    return;
                }
                Identity::Asking(held) => {
                    held.push(message);
                    return;
                }
                Identity::Unasked => {
                    *identity = Identity::Asking(vec![message]);
                    drop(identity);
                    self.events.identity();
                    return;
                }
            }
        }
        let _ = self.handle.send(message);
    }

    /// Answers the widget's requests that the driver can't (it lacks the actions, or reads events
    /// in a way that finds none in encrypted rooms); `true` if `message` was one.
    fn answered_here(&self, message: &str) -> bool {
        let Ok(request) = serde_json::from_str::<Value>(message) else {
            return false;
        };
        if request.get("api").and_then(Value::as_str) != Some("fromWidget") || request.get("response").is_some() {
            return false;
        }
        let data = request.get("data").cloned().unwrap_or_else(|| json!({}));
        let text = |key: &str| data.get(key).and_then(Value::as_str).map(str::to_owned);
        match request.get("action").and_then(Value::as_str).unwrap_or_default() {
            history::READ_RELATIONS => {
                let (room, granted, encrypted) = (self.room.clone(), self.granted(), self.encrypted);
                self.answer_later(request, async move { history::read_relations(&room, &granted, encrypted, &data).await });
            }
            "org.matrix.msc2876.read_events" if self.encrypted && history::reads_events(&data) => {
                let (room, granted) = (self.room.clone(), self.granted());
                self.answer_later(request, async move { history::read_encrypted_events(&room, &granted, &data).await });
            }
            "open_modal" if self.modal.is_some() => {
                self.events.message(replied(request, Err("Modal widgets can't open other modals".to_owned())));
            }
            "open_modal" => {
                if !text("url").is_some_and(|url| url.starts_with("https://") || url.starts_with("http://")) {
                    self.events.message(replied(request, Err("Invalid request - missing a web address".to_owned())));
                } else {
                    self.events.message(replied(request, Ok(json!({}))));
                    self.events.open_modal(data.to_string());
                }
            }
            "set_button_enabled" if let Some(modal) = &self.modal => {
                let button = text("button").unwrap_or_default();
                if button == CLOSE_BUTTON || !modal.buttons.contains(&button) {
                    self.events.message(replied(request, Err("Invalid button".to_owned())));
                } else {
                    let enabled = data.get("enabled").and_then(Value::as_bool).unwrap_or(true);
                    self.events.message(replied(request, Ok(json!({}))));
                    self.events.modal_button(button, enabled);
                }
            }
            "close_modal" if self.modal.is_some() => {
                self.events.message(replied(request, Ok(json!({}))));
                self.events.close_modal(data.to_string());
            }
            _ => return false,
        }
        true
    }

    /// What the user granted the widget, in the widget API's names.
    fn granted(&self) -> Vec<String> {
        self.approvals.granted.lock().unwrap_or_else(PoisonError::into_inner).clone()
    }

    /// Replies to `request` once `answer` is ready (on the core's runtime).
    fn answer_later(&self, request: Value, answer: impl Future<Output = history::Answer> + Send + 'static) {
        let events = self.events.clone();
        drop(runtime::handle().spawn(async move { events.message(replied(request, answer.await)) }));
    }

    /// Sends the widget a request of our own (its reply stays here).
    fn tell(&self, action: &str, data: Value) {
        self.events.message(own_request(&self.approvals, &self.widget_id, action, data));
    }

    /// The dialog this widget opened ([`WidgetEvents::open_modal`]) has closed: with the data its
    /// widget gave, or `{"m.exited": true}` when the user closed it.
    pub fn modal_closed(&self, data: String) {
        let data: Value = serde_json::from_str(&data).unwrap_or_else(|_| json!({}));
        self.tell("close_modal", data);
    }

    /// The user pressed the dialog's button `id` (this widget being the dialog's).
    pub fn button_clicked(&self, id: String) {
        self.tell("button_clicked", json!({ "id": id }));
    }

    /// The app's looks changed: `theme` and `colors` as in [`WidgetClient`]. Always both, as our
    /// widgets go back to their own colours when told of a theme without any.
    pub fn theme_changed(&self, theme: String, colors: String) {
        self.tell("theme_change", json!({ "name": theme, "chat.estuary.client_colors": colors }));
    }

    /// The capabilities the user grants (of those last asked for).
    pub fn grant(&self, granted: Vec<String>) {
        if let Some(answer) = self.grants.lock().unwrap_or_else(PoisonError::into_inner).take() {
            let _ = answer.send(granted);
        }
    }

    /// Grants more capabilities the widget asked for while running (MSC2974). Those the driver
    /// doesn't model are given at once (it doesn't handle them anyway); `true` if some it does are
    /// among them: the widget must then start again to have them (the driver can't add any).
    pub fn grant_more(&self, granted: Vec<String>) -> bool {
        if granted.is_empty() {
            return false;
        }
        if !known_to_driver(&granted).is_empty() {
            return true;
        }
        let approved = {
            let mut all = self.approvals.granted.lock().unwrap_or_else(PoisonError::into_inner);
            for name in &granted {
                if !all.contains(name) {
                    all.push(name.clone());
                }
            }
            all.clone()
        };
        let requested = {
            let mut asked = self.approvals.requested.lock().unwrap_or_else(PoisonError::into_inner);
            let asked = asked.get_or_insert_with(Vec::new);
            for name in &granted {
                if !asked.contains(name) {
                    asked.push(name.clone());
                }
            }
            asked.clone()
        };
        self.tell("notify_capabilities", json!({ "requested": requested, "approved": approved }));
        info!(granted = granted.len(), "widget capabilities granted while running");
        false
    }

    /// Whether the widget may have OpenID tokens; held requests go on or are refused.
    pub fn answer_identity(&self, allowed: bool) {
        let held = {
            let mut identity = self.identity.lock().unwrap_or_else(PoisonError::into_inner);
            let answer = if allowed { Identity::Allowed } else { Identity::Refused };
            match std::mem::replace(&mut *identity, answer) {
                Identity::Asking(held) => held,
                _ => Vec::new(),
            }
        };
        for message in held {
            if allowed {
                let _ = self.handle.send(message);
            } else {
                self.events.message(blocked(&message));
            }
        }
    }
}

/// Hands the widget only what the user grants.
struct AskUser {
    events: Arc<dyn WidgetEvents>,
    grants: Arc<Mutex<Option<oneshot::Sender<Vec<String>>>>>,
    full: Arc<full_state::FullState>,
    approvals: Arc<Approvals>,
}

impl CapabilitiesProvider for AskUser {
    fn acquire_capabilities(
        &self,
        capabilities: Capabilities,
    ) -> impl Future<Output = Capabilities> + SendOutsideWasm {
        // The widget's own list (taken from its answer), not the driver's parse of it, which drops
        // what it doesn't model.
        let parsed: Vec<String> = serde_json::to_value(&capabilities)
            .ok()
            .and_then(|names| serde_json::from_value(names).ok())
            .unwrap_or_default();
        let requested = self.approvals.requested.lock().unwrap_or_else(PoisonError::into_inner).clone().unwrap_or(parsed);
        let (answer, answered) = oneshot::channel();
        *self.grants.lock().unwrap_or_else(PoisonError::into_inner) = Some(answer);
        self.events.capabilities(requested.clone());
        let full = self.full.clone();
        let approvals = self.approvals.clone();
        async move {
            // What the app grants: of those asked for now, and any it asked for earlier while
            // running (MSC2974) that the user allowed.
            let granted: Vec<String> = answered.await.unwrap_or_default().into_iter().filter(|name| !name.is_empty()).collect();
            info!(asked = requested.len(), granted = granted.len(), "widget capabilities answered");
            full.negotiated(&granted);
            *approvals.granted.lock().unwrap_or_else(PoisonError::into_inner) = granted.clone();
            serde_json::from_value(json!(granted)).unwrap_or_default()
        }
    }
}

/// MSC2974's action: a running widget asking for more capabilities.
const MORE_CAPABILITIES: &str = "org.matrix.msc2974.request_capabilities";

/// The capabilities a widget asks for more of (MSC2974), if `message` is that request.
fn more_capabilities_requested(message: &str) -> Option<Vec<String>> {
    let request: Value = serde_json::from_str(message).ok()?;
    if request.get("api").and_then(Value::as_str) != Some("fromWidget")
        || request.get("action").and_then(Value::as_str) != Some(MORE_CAPABILITIES)
        || request.get("response").is_some()
    {
        return None;
    }
    let names = request.pointer("/data/capabilities").and_then(Value::as_array)?;
    Some(names.iter().filter_map(Value::as_str).map(str::to_owned).collect())
}

/// The reply that a widget's request was received (an empty response).
fn acknowledged(request: &str) -> String {
    let mut reply: Value = serde_json::from_str(request).unwrap_or_default();
    reply["response"] = json!({});
    reply.to_string()
}

/// The versions answered here, not by the driver (see [`WidgetRun::from_widget`]): MSC2974's
/// renegotiation and MSC3869's relations.
const OUR_VERSIONS: [&str; 2] = ["org.matrix.msc2974", "org.matrix.msc3869"];

/// The driver's reply to `supported_api_versions`, with [`OUR_VERSIONS`] added; anything else as
/// it is.
fn with_renegotiation(message: String) -> String {
    let Ok(mut reply) = serde_json::from_str::<Value>(&message) else {
        return message;
    };
    if reply.get("action").and_then(Value::as_str) != Some("supported_api_versions") {
        return message;
    }
    let Some(versions) = reply.pointer_mut("/response/supported_versions").and_then(Value::as_array_mut) else {
        return message;
    };
    for version in OUR_VERSIONS {
        if !versions.iter().any(|v| v.as_str() == Some(version)) {
            versions.push(json!(version));
        }
    }
    reply.to_string()
}

/// Whether `message` is the driver's `notify_capabilities` request to the widget.
fn is_notify_capabilities(message: &str) -> bool {
    serde_json::from_str::<Value>(message).is_ok_and(|request| {
        request.get("api").and_then(Value::as_str) == Some("toWidget")
            && request.get("action").and_then(Value::as_str) == Some("notify_capabilities")
            && request.get("response").is_none()
    })
}

/// `request` with its reply: `response` as the response's data, or an error with that message.
fn replied(mut request: Value, response: history::Answer) -> String {
    request["response"] = match response {
        Ok(data) => data,
        Err(message) => json!({ "error": { "message": message } }),
    };
    request.to_string()
}

/// A request of our own to the widget `widget_id` (its reply is kept from the driver).
fn own_request(approvals: &Approvals, widget_id: &str, action: &str, data: Value) -> String {
    let id = approvals.sent.fetch_add(1, Ordering::Relaxed);
    json!({
        "api": "toWidget",
        "widgetId": widget_id,
        "requestId": format!("{OWN_REQUEST}{id}"),
        "action": action,
        "data": data,
    })
    .to_string()
}

/// A widget's request as the driver takes it: `data` it may leave out (`content_loaded` without
/// one is refused otherwise), and a `read_events` limit that fits ([`with_fitting_limit`]).
fn fitted(message: String) -> String {
    let message = with_fitting_limit(message);
    let Ok(mut request) = serde_json::from_str::<Value>(&message) else {
        return message;
    };
    if request.get("api").and_then(Value::as_str) != Some("fromWidget")
        || request.get("response").is_some()
        || request.get("data").is_some()
    {
        return message;
    }
    request["data"] = json!({});
    request.to_string()
}

/// The most events one `read_events` request asks the server for (a page of `/messages`; state
/// reads come from the store and don't use it).
const READ_LIMIT: u64 = 1000;

/// A widget's `read_events` request with a `limit` the driver accepts. Widgets built on
/// Nordeck's toolkit ask for `Number.MAX_SAFE_INTEGER` events, meaning all of them, which the
/// driver can't read (it takes a 32-bit count) and refuses, so they can't load at all; Element
/// reads what it has for those. A missing, zero or negative limit stays for the driver to decide.
fn with_fitting_limit(message: String) -> String {
    let Ok(mut request) = serde_json::from_str::<Value>(&message) else {
        return message;
    };
    if request.get("api").and_then(Value::as_str) != Some("fromWidget")
        || request.get("action").and_then(Value::as_str) != Some("org.matrix.msc2876.read_events")
        || request.get("response").is_some()
    {
        return message;
    }
    let Some(limit) = request.pointer_mut("/data/limit") else {
        return message;
    };
    if limit.as_u64().is_some_and(|n| n <= READ_LIMIT) {
        return message;
    }
    match limit.as_f64() {
        Some(n) if n >= 1.0 => *limit = json!((n.floor() as u64).min(READ_LIMIT)),
        _ => {
            if let Some(data) = request.get_mut("data").and_then(Value::as_object_mut) {
                data.remove("limit");
            }
        }
    }
    request.to_string()
}

/// Whether `message` is a widget's request for an OpenID token (not a reply to one).
fn is_openid_request(message: &str) -> bool {
    serde_json::from_str::<Value>(message).is_ok_and(|request| {
        request.get("api").and_then(Value::as_str) == Some("fromWidget")
            && request.get("action").and_then(Value::as_str) == Some("get_openid")
            && request.get("response").is_none()
    })
}

/// The reply to an OpenID request the user refused.
fn blocked(request: &str) -> String {
    let mut reply = serde_json::from_str::<Value>(request).unwrap_or_else(|_| json!({}));
    if let Some(object) = reply.as_object_mut() {
        object.insert("response".to_owned(), json!({ "state": "blocked" }));
    }
    reply.to_string()
}

/// A widget's state event, as stored.
struct WidgetState {
    widget: RoomWidget,
    content: Value,
    /// Emptied: it was there and was removed (only to hide other events with its id).
    removed: bool,
}

impl WidgetState {
    fn removed(id: &str) -> Self {
        WidgetState {
            widget: RoomWidget {
                id: id.to_owned(),
                name: None,
                kind: WidgetKind::Custom,
                widget_type: String::new(),
                url: String::new(),
                sender_id: None,
                external_url: None,
                integration_manager: None,
            },
            content: Value::Null,
            removed: true,
        }
    }
}

/// The widget in one state event (`None` for a removed widget or one without a web address).
fn widget_of(event: &Value) -> Option<WidgetState> {
    let id = event.get("state_key")?.as_str()?.to_owned();
    let content = event.get("content")?.clone();
    let url = content.get("url")?.as_str()?.trim().to_owned();
    let lower = url.to_ascii_lowercase();
    if !(lower.starts_with("https://") || lower.starts_with("http://")) {
        return None;
    }
    let widget_type = content
        .get("type")
        .and_then(Value::as_str)
        .unwrap_or("m.custom")
        .to_owned();
    let data = content.get("data");
    let text = |key: &str| data.and_then(|d| d.get(key)).and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty());
    let kind = match widget_type.as_str() {
        "m.call" | "io.element.call" => WidgetKind::Call,
        "m.jitsi" | "jitsi" => WidgetKind::Jitsi,
        _ => WidgetKind::Custom,
    };
    let external_url = match kind {
        WidgetKind::Jitsi => match (text("domain"), text("conferenceId")) {
            (Some(domain), Some(conference)) => Some(format!("https://{domain}/{conference}")),
            _ => None,
        },
        _ => None,
    };
    let name = content
        .get("name")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .or_else(|| text("title").map(str::to_owned));
    Some(WidgetState {
        widget: RoomWidget {
            id,
            name,
            kind,
            widget_type,
            sender_id: event.get("sender").and_then(Value::as_str).map(str::to_owned),
            external_url,
            integration_manager: integrations::manager_of(&url),
            url,
        },
        content,
        removed: false,
    })
}

/// The room's widgets: `im.vector.modular.widgets` first, then `m.widget` ones with other ids;
/// what this session has seen over what the store has.
async fn widget_states(key: &str, room: &Room) -> Vec<WidgetState> {
    let mut events: HashMap<(String, String), Value> = HashMap::new();
    for kind in [LEGACY_TYPE, STABLE_TYPE] {
        let Ok(stored) = room.get_state_events(StateEventType::from(kind)).await else {
            continue;
        };
        for raw in stored {
            let RawAnySyncOrStrippedState::Sync(raw) = raw else {
                continue;
            };
            if let Ok(event) = raw.deserialize_as_unchecked::<Value>()
                && let Some(id) = event.get("state_key").and_then(Value::as_str)
            {
                events.insert((kind.to_owned(), id.to_owned()), event);
            }
        }
    }
    if let Some(seen) = SEEN.lock().unwrap_or_else(PoisonError::into_inner).get(key) {
        events.extend(seen.events.iter().map(|(k, v)| (k.clone(), v.clone())));
    }
    let mut found: Vec<WidgetState> = Vec::new();
    for kind in [LEGACY_TYPE, STABLE_TYPE] {
        let mut ids: Vec<&(String, String)> = events.keys().filter(|(k, _)| k == kind).collect();
        ids.sort();
        for id in ids {
            // An emptied (removed) one hides an older `m.widget` of the same id too.
            if found.iter().any(|known| known.widget.id == id.1) {
                continue;
            }
            match widget_of(&events[id]) {
                Some(state) => found.push(state),
                None if kind == LEGACY_TYPE => found.push(WidgetState::removed(&id.1)),
                None => {}
            }
        }
    }
    found.retain(|state| !state.removed);
    found.sort_by(|a, b| {
        let key = |w: &RoomWidget| w.name.clone().unwrap_or_default().to_lowercase();
        key(&a.widget).cmp(&key(&b.widget)).then_with(|| a.widget.id.cmp(&b.widget.id))
    });
    found
}

/// Placeholders the client fills in; a widget's `data` can't stand in for them.
fn is_reserved(key: &str) -> bool {
    key.starts_with("matrix_") || key.starts_with("org.matrix.")
}

/// `template` with each `$name` replaced by its value, URL-encoded: the widget's `data` first,
/// then `values` (Element Web's order).
fn fill_template(template: &str, data: Option<&Value>, values: &[(&str, String)]) -> String {
    let mut url = template.to_owned();
    if let Some(Value::Object(data)) = data {
        // Longest names first (`$conferenceId` before `$conference`); never one that starts a
        // client placeholder's name (`$matrix` would break `$matrix_user_id`).
        let mut data: Vec<(&String, &Value)> = data.iter().collect();
        data.sort_by_key(|(key, _)| std::cmp::Reverse(key.len()));
        for (key, value) in data {
            if key.is_empty() || is_reserved(key) || values.iter().any(|(name, _)| name.starts_with(key.as_str())) {
                continue;
            }
            let text = match value {
                Value::String(s) => s.clone(),
                Value::Number(n) => n.to_string(),
                Value::Bool(b) => b.to_string(),
                _ => continue,
            };
            url = url.replace(&format!("${key}"), &urlencoding_encode(&text));
        }
    }
    // Longest names first, so `$matrix_user_id` isn't taken for a shorter name it starts with.
    let mut values: Vec<&(&str, String)> = values.iter().collect();
    values.sort_by_key(|(name, _)| std::cmp::Reverse(name.len()));
    for (name, value) in values {
        url = url.replace(&format!("${name}"), &urlencoding_encode(value));
    }
    url
}

/// JavaScript's `encodeURIComponent`.
fn urlencoding_encode(text: &str) -> String {
    let mut encoded = String::with_capacity(text.len());
    for byte in text.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'!' | b'~' | b'*' | b'\'' | b'(' | b')' => {
                encoded.push(byte as char)
            }
            _ => encoded.push_str(&format!("%{byte:02X}")),
        }
    }
    encoded
}

impl MatrixNetwork {
    /// The room's widgets now, then again whenever one is added, changed or removed.
    pub fn widget_updates(&self, chat_id: &str) -> Result<BoxStream<'static, Vec<RoomWidget>>, CoreError> {
        let room = self.room(chat_id)?;
        let key = seen_key(&self.client, &room);
        let (changed, changes) = mpsc::unbounded_channel::<()>();
        let handler_key = key.clone();
        let handler = self.client.add_room_event_handler(room.room_id(), move |raw: Raw<AnySyncStateEvent>| {
            let changed = changed.clone();
            let key = handler_key.clone();
            async move {
                if is_widget_event(&raw) {
                    // `keep_live` keeps it too; whichever runs first, the listing has it.
                    if let Ok(event) = raw.deserialize_as_unchecked::<Value>() {
                        remember(&key, event);
                    }
                    let _ = changed.send(());
                }
            }
        });
        // Removed with the stream.
        let guard = self.client.event_handler_drop_guard(handler);
        let client = self.client.clone();
        let first = {
            let room = room.clone();
            let key = key.clone();
            stream::once(async move {
                fetch_if_stale(&client, &key, &room).await;
                listed(&key, &room).await
            })
        };
        let later = stream::unfold((changes, room, guard, key), |(mut changes, room, guard, key)| async move {
            changes.recv().await?;
            // Several changes in one sync: one listing.
            while changes.try_recv().is_ok() {}
            let widgets = listed(&key, &room).await;
            Some((widgets, (changes, room, guard, key)))
        });
        Ok(first.chain(later).boxed())
    }

    /// The policies of integration manager `manager` the user accepts by signing in there.
    pub async fn integration_policies(&self, manager: &str) -> Result<Vec<(String, String)>, CoreError> {
        integrations::policies(manager).await
    }

    /// Whether the user is signed in at integration manager `manager` (this session).
    pub fn integration_signed_in(&self, manager: &str) -> bool {
        self.client.user_id().is_some_and(|user| integrations::token(user.as_str(), manager).is_some())
    }

    /// Signs the user in at integration manager `manager`, accepting the policies at `accepted`.
    pub async fn integration_sign_in(&self, manager: &str, accepted: &[String]) -> Result<(), CoreError> {
        integrations::sign_in(&self.client, manager, accepted).await
    }

    /// Whether the user may add and remove the room's widgets.
    pub async fn can_manage_widgets(&self, chat_id: &str) -> Result<bool, CoreError> {
        let room = self.room(chat_id)?;
        let Some(own) = self.client.user_id().map(ToOwned::to_owned) else {
            return Ok(false);
        };
        Ok(room
            .power_levels()
            .await
            .is_ok_and(|levels| levels.user_can_send_state(&own, StateEventType::from(LEGACY_TYPE))))
    }

    /// Adds a web page to the room as a widget (as Element's `/addwidget` does); returns its id.
    pub async fn add_widget(&self, chat_id: &str, url: &str, name: &str) -> Result<String, CoreError> {
        let room = self.room(chat_id)?;
        let url = url.trim();
        let lower = url.to_ascii_lowercase();
        if !(lower.starts_with("https://") || lower.starts_with("http://")) || Url::parse(url).is_err() {
            return Err(CoreError::invalid_argument("not a web address"));
        }
        let own = self
            .client
            .user_id()
            .ok_or_else(|| CoreError::not_signed_in("not signed in"))?
            .to_string();
        let mut random = [0u8; 8];
        getrandom::fill(&mut random).map_err(|e| CoreError::Task { reason: e.to_string() })?;
        let id = format!("estuary_{}", random.iter().map(|b| format!("{b:02x}")).collect::<String>());
        let name = name.trim();
        let content = json!({
            "type": "m.custom",
            "url": url,
            "name": if name.is_empty() { Url::parse(url).ok().and_then(|u| u.host_str().map(str::to_owned)).unwrap_or_default() } else { name.to_owned() },
            "data": {},
            "id": id,
            "creatorUserId": own,
            "waitForIframeLoad": true,
        });
        room.send_state_event_raw(LEGACY_TYPE, &id, content.clone())
            .await
            .map_err(|e| super::room_error("add widget", e))?;
        // Shown at once, not only when the sync brings it back.
        remember(
            &seen_key(&self.client, &room),
            json!({ "type": LEGACY_TYPE, "state_key": id, "sender": own, "content": content }),
        );
        Ok(id)
    }

    /// Removes the room's widget `widget_id` (its state emptied).
    pub async fn remove_widget(&self, chat_id: &str, widget_id: &str) -> Result<(), CoreError> {
        let room = self.room(chat_id)?;
        room.send_state_event_raw(LEGACY_TYPE, widget_id, json!({}))
            .await
            .map_err(|e| super::room_error("remove widget", e))?;
        let own = self.client.user_id().map(ToString::to_string).unwrap_or_default();
        remember(
            &seen_key(&self.client, &room),
            json!({ "type": LEGACY_TYPE, "state_key": widget_id, "sender": own, "content": {} }),
        );
        Ok(())
    }

    /// Starts the widget `widget_id` of the room: returns its page's URL and the running driver.
    pub async fn open_widget(
        &self,
        chat_id: &str,
        widget_id: &str,
        client: WidgetClient,
        events: Arc<dyn WidgetEvents>,
    ) -> Result<WidgetRun, CoreError> {
        let room = self.room(chat_id)?;
        let state = widget_states(&seen_key(&self.client, &room), &room)
            .await
            .into_iter()
            .find(|state| state.widget.id == widget_id)
            .ok_or_else(|| CoreError::not_found(format!("widget {widget_id}")))?;
        if state.widget.kind != WidgetKind::Custom {
            return Err(CoreError::invalid_argument("not a widget the app shows"));
        }
        let mut url = self.widget_url(&room, widget_id, &state.widget.url, state.content.get("data"), &client).await?;
        // Element's integration manager's widgets: the user's token there, once they've signed in.
        if let Some(token) = state
            .widget
            .integration_manager
            .as_deref()
            .and_then(|manager| integrations::token(room.own_user_id().as_str(), manager))
        {
            url.query_pairs_mut().append_pair("scalar_token", &token);
        }
        // A widget that waits for its frame to load is started once the page says it has (the
        // app holds messages until then); one that doesn't sends `content_loaded` itself.
        let waits = state.content.get("waitForIframeLoad").and_then(Value::as_bool).unwrap_or(true);
        info!(kind = %state.widget.widget_type, waits, "widget opened");
        self.run_widget(room, widget_id, url, waits, &client, events, None).await
    }

    /// Starts the page a running widget of the room asked to show in a dialog (MSC2790's
    /// `open_modal`, [`WidgetEvents::open_modal`]): `definition` is its request's data, JSON.
    /// It runs as a widget of its own (`modal_<opener's id>`, as in Element Web), asking for its
    /// own capabilities, and is sent `definition` once it has them (`widget_config`).
    pub async fn open_modal_widget(
        &self,
        chat_id: &str,
        opener_id: &str,
        definition: &str,
        client: WidgetClient,
        events: Arc<dyn WidgetEvents>,
    ) -> Result<WidgetRun, CoreError> {
        let room = self.room(chat_id)?;
        let definition: Value =
            serde_json::from_str(definition).map_err(|e| CoreError::invalid_argument(format!("dialog: {e}")))?;
        let template = definition
            .get("url")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|url| url.starts_with("https://") || url.starts_with("http://"))
            .ok_or_else(|| CoreError::invalid_argument("dialog without a web address"))?;
        let widget_id = format!("modal_{opener_id}");
        let url = self.widget_url(&room, &widget_id, template, definition.get("data"), &client).await?;
        let waits = definition.get("waitForIframeLoad").and_then(Value::as_bool).unwrap_or(true);
        let buttons = definition
            .get("buttons")
            .and_then(Value::as_array)
            .map(|buttons| buttons.iter().filter_map(|b| b.get("id")?.as_str().map(str::to_owned)).collect())
            .unwrap_or_default();
        let modal = Modal { definition, buttons, configured: std::sync::atomic::AtomicBool::new(false) };
        info!(waits, "widget dialog opened");
        self.run_widget(room, &widget_id, url, waits, &client, events, Some(modal)).await
    }

    /// The page of widget `widget_id` at `template`: its placeholders filled in as Element Web
    /// fills them (`data` first, then the user's, room's and client's values), and `widgetId` and
    /// `parentUrl` added.
    async fn widget_url(
        &self,
        room: &Room,
        widget_id: &str,
        template: &str,
        data: Option<&Value>,
        client: &WidgetClient,
    ) -> Result<Url, CoreError> {
        let own = room.own_user_id().to_owned();
        let member = room.get_member_no_sync(&own).await.ok().flatten();
        let display_name = member
            .as_ref()
            .and_then(|m| m.display_name().map(str::to_owned))
            .unwrap_or_else(|| own.to_string());
        let avatar = member
            .as_ref()
            .and_then(|m| m.avatar_url().map(|url| url.to_string()))
            .unwrap_or_default();
        let device = self.client.device_id().map(|d| d.to_string()).unwrap_or_default();
        let values = [
            ("matrix_user_id", own.to_string()),
            ("matrix_room_id", room.room_id().to_string()),
            ("matrix_display_name", display_name),
            ("matrix_avatar_url", avatar),
            ("matrix_widget_id", widget_id.to_owned()),
            ("org.matrix.msc2873.client_id", client.client_id.clone()),
            ("org.matrix.msc2873.client_theme", client.theme.clone()),
            ("chat.estuary.client_colors", client.colors.clone()),
            ("org.matrix.msc2873.client_language", client.language.clone()),
            ("org.matrix.msc3819.matrix_device_id", device.clone()),
            ("org.matrix.msc2873.matrix_device_id", device),
            ("org.matrix.msc4039.matrix_base_url", self.client.homeserver().to_string()),
        ];
        let filled = fill_template(template, data, &values);
        let mut url = Url::parse(&filled).map_err(|e| CoreError::invalid_argument(format!("widget address: {e}")))?;
        // As Element Web does for widgets in a frame: who they are, and where to post messages.
        let kept: Vec<(String, String)> = url
            .query_pairs()
            .filter(|(key, _)| key != "widgetId" && key != "parentUrl")
            .map(|(k, v)| (k.into_owned(), v.into_owned()))
            .collect();
        url.query_pairs_mut()
            .clear()
            .extend_pairs(kept)
            .append_pair("widgetId", widget_id)
            .append_pair("parentUrl", &client.parent_url);
        Ok(url)
    }

    /// Runs the widget `widget_id` at `url` in `room`: the SDK's driver, the room's state for it,
    /// and what's answered here.
    #[allow(clippy::too_many_arguments)]
    async fn run_widget(
        &self,
        room: Room,
        widget_id: &str,
        url: Url,
        waits: bool,
        client: &WidgetClient,
        events: Arc<dyn WidgetEvents>,
        modal: Option<Modal>,
    ) -> Result<WidgetRun, CoreError> {
        let settings = WidgetSettings::new(widget_id.to_owned(), !waits, url.as_str())
            .map_err(|e| CoreError::invalid_argument(format!("widget address: {e}")))?;
        let (driver, handle) = WidgetDriver::new(settings);
        let handle = Arc::new(handle);
        let grants = Arc::new(Mutex::new(None));
        // The room's whole state, which the store lacks with sliding sync (see `full_state`).
        let full = Arc::new(full_state::FullState::new(room.room_id().to_string()));
        let state_updates = {
            let full = full.clone();
            let handler = self.client.add_room_event_handler(room.room_id(), move |raw: Raw<AnySyncStateEvent>| {
                let full = full.clone();
                async move {
                    if let Ok(event) = raw.deserialize_as_unchecked::<Value>() {
                        full.update(event);
                    }
                }
            });
            self.client.event_handler_drop_guard(handler)
        };
        let fetching = {
            let (full, client, room) = (full.clone(), self.client.clone(), room.clone());
            runtime::spawn_guarded(async move {
                let events = if room.joined_members_count() > MAX_FETCH_MEMBERS {
                    None
                } else {
                    match client.send(get_state_events::v3::Request::new(room.room_id().to_owned())).await {
                        Ok(response) => Some(
                            response.room_state.into_iter().filter_map(|raw| raw.deserialize_as_unchecked::<Value>().ok()).collect(),
                        ),
                        Err(error) => {
                            info!(?error, "fetching the room's state for a widget failed");
                            None
                        }
                    }
                };
                full.set_fetched(events);
            })
        };
        let approvals = Arc::new(Approvals::default());
        let provider = AskUser { events: events.clone(), grants: grants.clone(), full: full.clone(), approvals: approvals.clone() };
        let encrypted = room.latest_encryption_state().await.is_ok_and(|state| state.is_encrypted());
        let modal = modal.map(Arc::new);
        let driving = {
            let room = room.clone();
            runtime::spawn_guarded(async move {
                let _ = driver.run(room, provider).await;
            })
        };
        let forwarding = {
            let handle = handle.clone();
            let events = events.clone();
            let approvals = approvals.clone();
            let modal = modal.clone();
            let widget_id = widget_id.to_owned();
            runtime::spawn_guarded(async move {
                while let Some(message) = handle.recv().await {
                    log_refusal(&message);
                    let message = approvals.complete(full.complete(with_renegotiation(message)).await);
                    let negotiated = is_notify_capabilities(&message);
                    events.message(message);
                    // A dialog's widget gets what it was opened with once it has its capabilities
                    // (as Element Web sends it, when the widget is ready).
                    if negotiated
                        && let Some(modal) = &modal
                        && !modal.configured.swap(true, Ordering::Relaxed)
                    {
                        events.message(own_request(&approvals, &widget_id, "widget_config", modal.definition.clone()));
                    }
                }
            })
        };
        Ok(WidgetRun {
            url: url.to_string(),
            parent_url: client.parent_url.clone(),
            handle,
            events,
            grants,
            approvals,
            widget_id: widget_id.to_owned(),
            identity: Mutex::new(Identity::Unasked),
            room,
            encrypted,
            modal,
            _tasks: vec![driving, forwarding, fetching],
            _state_updates: state_updates,
        })
    }
}

/// The widgets the app lists.
async fn listed(key: &str, room: &Room) -> Vec<RoomWidget> {
    widget_states(key, room).await.into_iter().map(|state| state.widget).collect()
}

/// The room's widget events from the server (sliding sync leaves them out), unless fetched less
/// than [`REFETCH_AFTER`] ago. Tried again next time if it fails.
async fn fetch_if_stale(client: &matrix_sdk::Client, key: &str, room: &Room) {
    {
        let mut seen = SEEN.lock().unwrap_or_else(PoisonError::into_inner);
        let entry = seen.entry(key.to_owned()).or_default();
        if entry.fetched.is_some_and(|at| at.elapsed() < REFETCH_AFTER) {
            return;
        }
        entry.fetched = Some(Instant::now());
        entry.live.clear();
    }
    if room.joined_members_count() > MAX_FETCH_MEMBERS {
        return;
    }
    match client.send(get_state_events::v3::Request::new(room.room_id().to_owned())).await {
        Ok(response) => {
            let fetched: Vec<(WidgetKey, Value)> = response
                .room_state
                .into_iter()
                .filter(is_widget_event)
                .filter_map(|raw| raw.deserialize_as_unchecked::<Value>().ok())
                .filter_map(|event| widget_key(&event).map(|id| (id, event)))
                .collect();
            let mut seen = SEEN.lock().unwrap_or_else(PoisonError::into_inner);
            let entry = seen.entry(key.to_owned()).or_default();
            for (id, event) in fetched {
                // Not over one the live sync brought while the fetch was on its way.
                if !entry.live.contains(&id) {
                    entry.events.insert(id, event);
                }
            }
        }
        Err(error) => {
            info!(?error, "fetching the room's state for its widgets failed");
            if let Some(seen) = SEEN.lock().unwrap_or_else(PoisonError::into_inner).get_mut(key) {
                seen.fetched = None;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fills_data_then_client_values() {
        let data = json!({ "conferenceId": "Team Room", "matrix_user_id": "@liar:example.org" });
        let url = fill_template(
            "https://pad.example.org/p/$conferenceId?user=$matrix_user_id&name=$matrix_display_name",
            Some(&data),
            &[("matrix_user_id", "@me:example.org".to_owned()), ("matrix_display_name", "Me & you".to_owned())],
        );
        assert_eq!(url, "https://pad.example.org/p/Team%20Room?user=%40me%3Aexample.org&name=Me%20%26%20you");
    }

    #[test]
    fn reads_widgets_and_skips_removed_ones() {
        let custom = json!({
            "type": "im.vector.modular.widgets", "state_key": "notes", "sender": "@a:example.org",
            "content": { "type": "m.custom", "url": "https://notes.example.org/?room=$matrix_room_id", "name": "Shared notes" }
        });
        let widget = widget_of(&custom).unwrap().widget;
        assert_eq!(widget.kind, WidgetKind::Custom);
        assert_eq!(widget.name.as_deref(), Some("Shared notes"));
        let removed = json!({ "type": "im.vector.modular.widgets", "state_key": "old", "content": {} });
        assert!(widget_of(&removed).is_none());
        let script = json!({ "state_key": "x", "content": { "url": "javascript:alert(1)" } });
        assert!(widget_of(&script).is_none());
        let jitsi = json!({
            "state_key": "j", "content": { "type": "jitsi", "url": "https://app.example/jitsi.html",
            "data": { "domain": "meet.example.org", "conferenceId": "Abc" } }
        });
        let widget = widget_of(&jitsi).unwrap().widget;
        assert_eq!(widget.kind, WidgetKind::Jitsi);
        assert_eq!(widget.external_url.as_deref(), Some("https://meet.example.org/Abc"));
    }

    #[test]
    fn keeps_only_widget_events_and_marks_them_live() {
        let key = "@test:example.org|!keeps:example.org";
        remember(key, json!({ "type": "m.room.topic", "state_key": "", "content": { "topic": "t" } }));
        remember(key, json!({ "type": LEGACY_TYPE, "state_key": "notes", "content": {} }));
        remember(key, json!({ "type": STABLE_TYPE, "content": {} }));
        let seen = SEEN.lock().unwrap_or_else(PoisonError::into_inner);
        let seen = seen.get(key).unwrap();
        let id = (LEGACY_TYPE.to_owned(), "notes".to_owned());
        assert_eq!(seen.events.keys().collect::<Vec<_>>(), vec![&id]);
        assert!(seen.live.contains(&id));
    }

    #[test]
    fn everything_granted_is_reported_approved() {
        let approvals = Approvals::default();
        // The widget's own list, from its answer to the driver.
        approvals.take_requested(r#"{"api":"toWidget","action":"capabilities","requestId":"1","widgetId":"w","data":{},"response":{"capabilities":["org.matrix.msc4039.upload_file","org.matrix.msc2762.receive.state_event:m.room.name"]}}"#);
        *approvals.granted.lock().unwrap() = vec!["org.matrix.msc4039.upload_file".into(), "org.matrix.msc2762.receive.state_event:m.room.name".into()];
        // The driver reports what it modelled only.
        let notify = r#"{"api":"toWidget","action":"notify_capabilities","requestId":"2","widgetId":"w","data":{"requested":["org.matrix.msc2762.receive.state_event:m.room.name"],"approved":["org.matrix.msc2762.receive.state_event:m.room.name"]}}"#;
        let out: Value = serde_json::from_str(&approvals.complete(notify.to_owned())).unwrap();
        assert_eq!(out["data"]["approved"].as_array().unwrap().len(), 2);
        assert!(out["data"]["approved"].as_array().unwrap().contains(&json!("org.matrix.msc4039.upload_file")));
        assert_eq!(out["data"]["requested"].as_array().unwrap().len(), 2);
        // Which the driver models: the upload isn't, a state read is.
        assert!(known_to_driver(&["org.matrix.msc4039.upload_file".into()]).is_empty());
        assert_eq!(known_to_driver(&["org.matrix.msc2762.receive.state_event:m.room.name".into()]).len(), 1);
    }

    #[test]
    fn more_capabilities_are_taken_and_offered() {
        let request = r#"{"api":"fromWidget","widgetId":"w","requestId":"9","action":"org.matrix.msc2974.request_capabilities","data":{"capabilities":["org.matrix.msc2762.receive.state_event:m.room.name"]}}"#;
        assert_eq!(more_capabilities_requested(request), Some(vec!["org.matrix.msc2762.receive.state_event:m.room.name".to_owned()]));
        let reply: Value = serde_json::from_str(&acknowledged(request)).unwrap();
        assert_eq!(reply["response"], json!({}));
        assert_eq!(reply["requestId"], "9");
        assert_eq!(more_capabilities_requested(&acknowledged(request)), None);
        let versions = r#"{"api":"fromWidget","action":"supported_api_versions","requestId":"1","widgetId":"w","data":{},"response":{"supported_versions":["0.0.1"]}}"#;
        let advertised: Value = serde_json::from_str(&with_renegotiation(versions.to_owned())).unwrap();
        assert_eq!(
            advertised["response"]["supported_versions"],
            json!(["0.0.1", "org.matrix.msc2974", "org.matrix.msc3869"])
        );
        assert_eq!(with_renegotiation("not json".to_owned()), "not json");
    }

    #[test]
    fn requests_fit_the_driver_and_replies_keep_their_request() {
        let loaded = r#"{"api":"fromWidget","widgetId":"w","requestId":"2","action":"content_loaded"}"#;
        let fitted: Value = serde_json::from_str(&fitted(loaded.to_owned())).unwrap();
        assert_eq!(fitted["data"], json!({}));
        let with_data = r#"{"api":"fromWidget","widgetId":"w","requestId":"2","action":"content_loaded","data":{"a":1}}"#;
        assert_eq!(fitted_text(with_data), with_data);
        let reply = r#"{"api":"toWidget","widgetId":"w","requestId":"3","action":"capabilities","response":{}}"#;
        assert_eq!(fitted_text(reply), reply);
        let request: Value = serde_json::from_str(loaded).unwrap();
        let ok: Value = serde_json::from_str(&replied(request.clone(), Ok(json!({ "chunk": [] })))).unwrap();
        assert_eq!(ok["response"], json!({ "chunk": [] }));
        assert_eq!(ok["requestId"], "2");
        let refused: Value = serde_json::from_str(&replied(request, Err("Invalid button".to_owned()))).unwrap();
        assert_eq!(refused["response"]["error"]["message"], "Invalid button");
        let approvals = Approvals::default();
        let config: Value = serde_json::from_str(&own_request(&approvals, "modal_w", "widget_config", json!({ "name": "n" }))).unwrap();
        assert_eq!(config["api"], "toWidget");
        assert_eq!(config["widgetId"], "modal_w");
        assert!(config["requestId"].as_str().unwrap().starts_with(OWN_REQUEST));
        assert!(is_notify_capabilities(r#"{"api":"toWidget","action":"notify_capabilities","data":{}}"#));
        assert!(!is_notify_capabilities(r#"{"api":"toWidget","action":"notify_capabilities","response":{}}"#));
    }

    fn fitted_text(message: &str) -> String {
        fitted(message.to_owned())
    }

    #[test]
    fn reading_everything_fits_the_driver() {
        let read = |limit: &str| {
            format!(r#"{{"api":"fromWidget","widgetId":"w","requestId":"1","action":"org.matrix.msc2876.read_events","data":{{"type":"net.nordeck.poll","state_key":true{limit}}}}}"#)
        };
        let limit_of = |message: String| serde_json::from_str::<Value>(&message).unwrap()["data"].get("limit").cloned();
        assert_eq!(limit_of(with_fitting_limit(read(r#","limit":9007199254740991"#))), Some(json!(READ_LIMIT)));
        assert_eq!(limit_of(with_fitting_limit(read(r#","limit":25.5"#))), Some(json!(25)));
        assert_eq!(limit_of(with_fitting_limit(read(r#","limit":-1"#))), None);
        let fine = read(r#","limit":50"#);
        assert_eq!(with_fitting_limit(fine.clone()), fine);
        assert_eq!(with_fitting_limit(read("")), read(""));
        // What the driver reads after the change.
        let fitted: Value = serde_json::from_str(&with_fitting_limit(read(r#","limit":9007199254740991"#))).unwrap();
        assert!(u32::try_from(fitted["data"]["limit"].as_u64().unwrap()).is_ok());
        let other = r#"{"api":"fromWidget","action":"send_event","data":{"limit":9007199254740991}}"#;
        assert_eq!(with_fitting_limit(other.to_owned()), other);
    }

    #[test]
    fn openid_requests_are_recognised_and_refused() {
        let request = r#"{"api":"fromWidget","widgetId":"w","requestId":"1","action":"get_openid","data":{}}"#;
        assert!(is_openid_request(request));
        assert!(!is_openid_request(r#"{"api":"fromWidget","action":"get_openid","response":{}}"#));
        assert!(!is_openid_request(r#"{"api":"toWidget","action":"get_openid"}"#));
        let reply: Value = serde_json::from_str(&blocked(request)).unwrap();
        assert_eq!(reply["response"]["state"], "blocked");
        assert_eq!(reply["requestId"], "1");
    }
}
