//! Calls (MatrixRTC), compatible with Element Call and Element X, without Element Call itself:
//! the app plays the media with LiveKit; this side does the Matrix part.
//!
//! - **Who's in a call:** each device in it has a `org.matrix.msc3401.call.member` state event
//!   (state key `_@user:server_DEVICE_m.call`) naming the LiveKit servers it prefers; it expires
//!   (4 hours) and is emptied on leaving. Where the homeserver supports delayed events (MSC4140),
//!   an empty one is also scheduled a few seconds ahead and kept back while the call runs, so a
//!   device that dies leaves the call by itself.
//! - **Media server:** the one the oldest member prefers (`focus_selection: oldest_membership`);
//!   the first to join uses the homeserver's own (MSC4143 transports, else the well-known
//!   `rtc_foci`). Its access token comes from the server's token service (`/sfu/get`) for an
//!   OpenID token of the user's homeserver.
//! - **Ringing:** starting a call sends an `org.matrix.msc4075.rtc.notification` (ring in direct
//!   chats, a notification elsewhere). Others' notifications are reported as [`IncomingCall`]s.
//! - **Encryption** (rooms with encryption): each device encrypts its media with its own random
//!   key and sends it to the other devices in the call, Olm-encrypted, as an
//!   `io.element.call.encryption_keys` to-device event; keys of others arrive the same way. Keys
//!   are taken from Olm-encrypted events only, and with or without the `session` field (Element X
//!   leaves it out).
//!
//! Nothing here contacts servers other than the homeserver and the LiveKit servers it (or a
//! call's members) name. Keys are never logged.

use std::{
    collections::{HashMap, HashSet},
    sync::{
        Arc, Mutex, PoisonError,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use futures_util::{
    StreamExt,
    stream::{self, BoxStream},
};
use matrix_sdk::{
    Client, Room,
    event_handler::EventHandlerHandle,
    ruma::{
        EventId, OwnedDeviceId, OwnedUserId, UserId,
        api::client::{
            account::request_openid_token, delayed_events::update_delayed_event::UpdateAction,
            voip::get_turn_server_info,
        },
        events::{
            AnySyncStateEvent, AnyToDeviceEvent, AnyToDeviceEventContent,
            OriginalSyncMessageLikeEvent, StateEventType,
            rtc::notification::{CallIntent, NotificationType, RtcNotificationEventContent},
        },
        serde::{Base64, Raw},
    },
};
use matrix_sdk_base::{crypto::CollectStrategy, deserialized_responses::EncryptionInfo};
use serde_json::{Value, json};
use tokio::sync::watch;
use tracing::{info, warn};

use super::MatrixNetwork;
use estuary_base::{
    api::types::{CallConnection, CallParticipant, ChatRef, IceServer, IncomingCall, NetworkKind},
    error::CoreError,
    runtime::{self, AbortOnDrop},
};

const MEMBER_TYPE: &str = "org.matrix.msc3401.call.member";
const NOTIFICATION_TYPE: &str = "org.matrix.msc4075.rtc.notification";
const KEYS_TYPE: &str = "io.element.call.encryption_keys";
/// How long a membership lasts unless renewed (Element Call's default).
const MEMBERSHIP_EXPIRES: Duration = Duration::from_secs(4 * 60 * 60);
/// Memberships are sent again this often while the call runs.
const MEMBERSHIP_RENEW: Duration = Duration::from_secs(60 * 60);
/// The scheduled leave fires this long after the app stops keeping it back.
const LEAVE_DELAY: Duration = Duration::from_secs(20);
const LEAVE_RESTART: Duration = Duration::from_secs(5);
/// How long a call rings for the others.
const RING_LIFETIME: Duration = Duration::from_secs(30);

/// What a call tells the app while it runs.
pub trait CallEvents: Send + Sync {
    /// Another device's media key (`participant_id` is `@user:server:DEVICE`).
    fn key(&self, participant_id: String, index: u32, key: Vec<u8>);
    /// The devices in the call, whenever they change.
    fn participants(&self, participants: Vec<CallParticipant>);
}

/// A device's membership in a call, read from its state event.
#[derive(Debug, Clone, PartialEq)]
struct Member {
    user_id: OwnedUserId,
    device_id: String,
    /// When it joined (Unix ms), to find the oldest.
    since_ms: u64,
    /// The LiveKit token service it prefers.
    service_url: Option<String>,
}

impl Member {
    fn participant_id(&self) -> String {
        format!("{}:{}", self.user_id, self.device_id)
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX))
        .unwrap_or(0)
}

/// The LiveKit token service of a focus (`foci_preferred` entry or RTC transport) as JSON:
/// `livekit_service_url` (older form, what Element Call sends) or `url` (MSC4195).
fn service_url_of(focus: &Value) -> Option<String> {
    let kind = focus
        .get("type")
        .and_then(Value::as_str)
        .unwrap_or_default();
    if kind != "livekit" && kind != "m.livekit" {
        return None;
    }
    focus
        .get("livekit_service_url")
        .or_else(|| focus.get("url"))
        .and_then(Value::as_str)
        .map(|url| url.trim_end_matches('/').to_owned())
        .filter(|url| url.starts_with("https://"))
}

/// A call member state event (as JSON) as a member, if it's a live membership in a room call.
fn member_of(event: &Value, now: u64) -> Option<Member> {
    let content = event.get("content")?;
    if content.get("application").and_then(Value::as_str) != Some("m.call") {
        return None;
    }
    if content
        .get("scope")
        .and_then(Value::as_str)
        .is_some_and(|s| s != "m.room")
    {
        return None;
    }
    let device_id = content.get("device_id").and_then(Value::as_str)?.to_owned();
    let user_id: OwnedUserId = event.get("sender").and_then(Value::as_str)?.parse().ok()?;
    let origin = event
        .get("origin_server_ts")
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let since_ms = content
        .get("created_ts")
        .and_then(Value::as_u64)
        .unwrap_or(origin);
    let expires = content
        .get("expires")
        .and_then(Value::as_u64)
        .unwrap_or(MEMBERSHIP_EXPIRES.as_millis() as u64);
    if since_ms.saturating_add(expires) < now {
        return None;
    }
    let service_url = content
        .get("foci_preferred")
        .and_then(Value::as_array)
        .and_then(|foci| foci.iter().find_map(service_url_of));
    Some(Member {
        user_id,
        device_id,
        since_ms,
        service_url,
    })
}

/// The devices in the room's call now, oldest first.
async fn members(room: &Room) -> Vec<Member> {
    let Ok(events) = room
        .get_state_events(StateEventType::from(MEMBER_TYPE))
        .await
    else {
        return Vec::new();
    };
    let now = now_ms();
    let mut list: Vec<Member> = events
        .into_iter()
        .filter_map(|raw| match raw {
            matrix_sdk::deserialized_responses::RawAnySyncOrStrippedState::Sync(raw) => {
                raw.deserialize_as_unchecked::<Value>().ok()
            }
            matrix_sdk::deserialized_responses::RawAnySyncOrStrippedState::Stripped(_) => None,
        })
        .filter_map(|event| member_of(&event, now))
        .collect();
    list.sort_by_key(|m| m.since_ms);
    list
}

/// The state key of this device's membership (Element Call's current form).
fn state_key(user_id: &UserId, device_id: &str) -> String {
    format!("_{user_id}_{device_id}_m.call")
}

/// The keys in an `io.element.call.encryption_keys` event: `keys` as one `{index, key}` object
/// (to-device form) or a list of them (older room-event form).
fn keys_of(content: &Value) -> Vec<(u32, Vec<u8>)> {
    let entries: Vec<&Value> = match content.get("keys") {
        Some(Value::Array(list)) => list.iter().collect(),
        Some(one @ Value::Object(_)) => vec![one],
        _ => Vec::new(),
    };
    entries
        .into_iter()
        .filter_map(|entry| {
            let index = u32::try_from(entry.get("index")?.as_u64()?).ok()?;
            let text = entry.get("key")?.as_str()?;
            let bytes = Base64::<matrix_sdk::ruma::serde::base64::Standard>::parse(text)
                .ok()?
                .into_inner();
            (!bytes.is_empty() && index < 256).then_some((index, bytes))
        })
        .collect()
}

/// A call this device is in (from [`MatrixNetwork::join_call`]); [`Self::leave`] ends it.
pub struct CallSession {
    client: Client,
    room: Room,
    state_key: String,
    /// The scheduled leave, if the homeserver supports delayed events (replaced when it has to
    /// be scheduled again).
    delayed_leave: Arc<Mutex<Option<String>>>,
    left: AtomicBool,
    key_handler: Mutex<Option<EventHandlerHandle>>,
    tasks: Mutex<Vec<AbortOnDrop<()>>>,
}

impl CallSession {
    /// Leaves the call: empties the membership (others see the device go) and stops listening.
    pub async fn leave(&self) {
        if self.left.swap(true, Ordering::SeqCst) {
            return;
        }
        self.tasks
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clear();
        if let Some(handle) = self
            .key_handler
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take()
        {
            self.client.remove_event_handler(handle);
        }
        let delayed = self
            .delayed_leave
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take();
        // The scheduled leave goes out now; without one, an empty membership.
        let sent = match delayed {
            Some(id) => self
                .client
                .update_delayed_event(id, UpdateAction::Send, None)
                .await
                .is_ok(),
            None => false,
        };
        if !sent
            && let Err(e) = self
                .room
                .send_state_event_raw(MEMBER_TYPE, &self.state_key, json!({}))
                .await
        {
            warn!("cannot leave the call: {e}");
        }
        info!(room_id = %self.room.room_id(), "left the call");
    }
}

impl Drop for CallSession {
    fn drop(&mut self) {
        if !self.left.load(Ordering::SeqCst) {
            let (room, key) = (self.room.clone(), self.state_key.clone());
            let delayed = self
                .delayed_leave
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .take();
            let client = self.client.clone();
            if let Some(handle) = self
                .key_handler
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .take()
            {
                client.remove_event_handler(handle);
            }
            runtime::handle().spawn(async move {
                let sent = match delayed {
                    Some(id) => client
                        .update_delayed_event(id, UpdateAction::Send, None)
                        .await
                        .is_ok(),
                    None => false,
                };
                if !sent {
                    let _ = room
                        .send_state_event_raw(MEMBER_TYPE, &key, json!({}))
                        .await;
                }
            });
        }
    }
}

impl MatrixNetwork {
    /// Whether a call is going on in the room: now, then again whenever the room changes
    /// (repeated values included; the caller drops repeats).
    pub fn call_states(&self, chat_id: &str) -> Result<BoxStream<'static, bool>, CoreError> {
        let room = self.room(chat_id)?;
        let now = room.has_active_room_call();
        let changes = room
            .subscribe_info()
            .map(|info| info.has_active_room_call());
        Ok(stream::once(async move { now }).chain(changes).boxed())
    }

    /// Whether the user is in the room's call on any of their devices, now and whenever that
    /// changes (from the room's state): ringing stops when they answer elsewhere.
    pub fn own_call_states(&self, chat_id: &str) -> Result<BoxStream<'static, bool>, CoreError> {
        let room = self.room(chat_id)?;
        let own = self
            .client
            .user_id()
            .ok_or_else(|| CoreError::not_signed_in("not signed in"))?
            .to_owned();
        let now = room.active_room_call_participants().contains(&own);
        let changes = room
            .subscribe_info()
            .map(move |info| info.active_room_call_participants().contains(&own));
        Ok(stream::once(async move { now }).chain(changes).boxed())
    }

    /// Joins the room's call (starting it if nobody is in it, which rings in a direct chat):
    /// returns the session and how to connect to its media. `events` hears others' keys and
    /// who's in the call.
    pub async fn join_call(
        &self,
        chat_id: &str,
        video: bool,
        events: Arc<dyn CallEvents>,
    ) -> Result<(Arc<CallSession>, CallConnection), CoreError> {
        let room = self.room(chat_id)?;
        let client = self.client.clone();
        let user_id = client
            .user_id()
            .ok_or_else(|| CoreError::not_signed_in("not signed in"))?
            .to_owned();
        let device_id = client
            .device_id()
            .ok_or_else(|| CoreError::not_signed_in("no device"))?
            .to_string();
        // The room's permissions decide who may join its calls (Element sets "Start or join
        // calls" to everyone in rooms made for calls; other rooms often need a moderator).
        if let Ok(levels) = room.power_levels().await
            && !levels.user_can_send_state(&user_id, StateEventType::from(MEMBER_TYPE))
        {
            return Err(CoreError::authentication(
                "this room's permissions don't let you start or join calls (a room admin can change \"Start or join calls\" in its permissions)",
            ));
        }
        let current = members(&room).await;
        let others: Vec<&Member> = current
            .iter()
            .filter(|m| !(m.user_id == user_id && m.device_id == device_id))
            .collect();

        // The homeserver's own LiveKit service: preferred in our membership, used when we're
        // first.
        let own_service = own_service_url(&client).await;
        let service = others
            .first()
            .and_then(|oldest| oldest.service_url.clone())
            .or_else(|| own_service.clone())
            .ok_or_else(|| {
                CoreError::unsupported(
                    "your homeserver doesn't offer calls (it names no LiveKit server)",
                )
            })?;
        let (server_url, token) =
            livekit_token(&client, &room, &user_id, &device_id, &service).await?;
        let ice_servers = turn_servers(&client).await;

        let encrypted = room
            .latest_encryption_state()
            .await
            .map(|state| state.is_encrypted())
            .unwrap_or(false);
        let own_key = if encrypted {
            let mut key = vec![0u8; 16];
            getrandom::fill(&mut key).map_err(|e| CoreError::Task {
                reason: format!("no randomness for the call key: {e}"),
            })?;
            Some(key)
        } else {
            None
        };

        let key = state_key(&user_id, &device_id);
        let preferred = own_service.clone().unwrap_or_else(|| service.clone());
        let membership = json!({
            "application": "m.call",
            "call_id": "",
            "scope": "m.room",
            "device_id": device_id,
            "expires": MEMBERSHIP_EXPIRES.as_millis() as u64,
            "focus_active": { "type": "livekit", "focus_selection": "oldest_membership" },
            "foci_preferred": [{
                "type": "livekit",
                "livekit_service_url": preferred,
                "livekit_alias": room.room_id().as_str(),
            }],
            "m.call.intent": if video { "video" } else { "audio" },
        });

        // A leave scheduled first, so a device that dies leaves anyway; kept back from now on
        // (sending the membership and the ring can take a while).
        let joined_at = now_ms();
        let mut renewed = membership.clone();
        renewed["created_ts"] = json!(joined_at);
        let delayed_leave = Arc::new(Mutex::new(schedule_leave(&room, &key).await));
        let mut tasks = Vec::new();
        if delayed_leave
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .is_some()
        {
            tasks.push(runtime::spawn_guarded(keep_leave_back(
                client.clone(),
                room.clone(),
                key.clone(),
                renewed.clone(),
                delayed_leave.clone(),
            )));
        }
        let joined = room
            .send_state_event_raw(MEMBER_TYPE, &key, membership.clone())
            .await
            .map_err(|e| CoreError::network(format!("cannot join the call: {e}")))?;
        info!(room_id = %room.room_id(), encrypted, "joined a call");

        if others.is_empty() {
            // Rooms of two ring like direct chats.
            let direct =
                room.is_direct().await.unwrap_or(false) || room.joined_members_count() <= 2;
            let notification = json!({
                "m.mentions": { "user_ids": [], "room": true },
                "notification_type": if direct { "ring" } else { "notification" },
                "m.relates_to": { "rel_type": "m.reference", "event_id": joined.event_id },
                "sender_ts": now_ms(),
                "lifetime": RING_LIFETIME.as_millis() as u64,
                "m.call.intent": if video { "video" } else { "audio" },
            });
            if let Err(e) = room.send_raw(NOTIFICATION_TYPE, notification).await {
                warn!("cannot ring the others: {e}");
            }
        }

        let session = Arc::new(CallSession {
            client: client.clone(),
            room: room.clone(),
            state_key: key.clone(),
            delayed_leave,
            left: AtomicBool::new(false),
            key_handler: Mutex::new(None),
            tasks: Mutex::new(Vec::new()),
        });

        // Keys of others, from Olm-encrypted to-device events for this room.
        if own_key.is_some() {
            let room_id = room.room_id().to_owned();
            let events = events.clone();
            let handle = client.add_event_handler(
                move |raw: Raw<AnyToDeviceEvent>, info: Option<EncryptionInfo>| {
                    let (room_id, events) = (room_id.clone(), events.clone());
                    async move {
                        let Some(info) = info else { return };
                        let Ok(event) = raw.deserialize_as_unchecked::<Value>() else {
                            return;
                        };
                        if event.get("type").and_then(Value::as_str) != Some(KEYS_TYPE) {
                            return;
                        }
                        let Some(content) = event.get("content") else {
                            return;
                        };
                        if content.get("room_id").and_then(Value::as_str) != Some(room_id.as_str())
                        {
                            return;
                        }
                        let device =
                            info.sender_device
                                .as_ref()
                                .map(|d| d.to_string())
                                .or_else(|| {
                                    content
                                        .pointer("/member/claimed_device_id")
                                        .and_then(Value::as_str)
                                        .map(ToOwned::to_owned)
                                });
                        let Some(device) = device else { return };
                        let participant = format!("{}:{device}", info.sender);
                        for (index, key) in keys_of(content) {
                            events.key(participant.clone(), index, key);
                        }
                    }
                },
            );
            *session
                .key_handler
                .lock()
                .unwrap_or_else(PoisonError::into_inner) = Some(handle);
        }

        // Renew the membership before it expires, keeping when the device joined (so the
        // oldest member, whose media server everyone uses, stays the same).
        {
            let membership = renewed;
            let (room, key) = (room.clone(), key.clone());
            tasks.push(runtime::spawn_guarded(async move {
                loop {
                    tokio::time::sleep(MEMBERSHIP_RENEW).await;
                    if let Err(e) = room
                        .send_state_event_raw(MEMBER_TYPE, &key, membership.clone())
                        .await
                    {
                        warn!("cannot renew the call membership: {e}");
                    }
                }
            }));
        }
        // Who's in the call; new devices get this device's key.
        tasks.push(runtime::spawn_guarded(follow_members(
            client.clone(),
            room.clone(),
            user_id.clone(),
            device_id.clone(),
            own_key.clone(),
            events,
        )));
        *session.tasks.lock().unwrap_or_else(PoisonError::into_inner) = tasks;

        let connection = CallConnection {
            server_url,
            token,
            participant_id: format!("{user_id}:{device_id}"),
            own_key,
            ice_servers,
        };
        Ok((session, connection))
    }

    /// Declines a call that rings (its notification `event_id`): the caller stops ringing.
    pub async fn decline_call(&self, chat_id: &str, event_id: &str) -> Result<(), CoreError> {
        let room = self.room(chat_id)?;
        let event_id = EventId::parse(event_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
        let content = room
            .make_decline_call_event(&event_id)
            .await
            .map_err(|e| CoreError::invalid_argument(format!("cannot decline: {e}")))?;
        room.send(content)
            .await
            .map_err(|e| CoreError::network(format!("cannot decline: {e}")))?;
        Ok(())
    }
}

/// Schedules an empty membership (leaving the call) [`LEAVE_DELAY`] ahead; its delay id, or
/// `None` if the homeserver has no delayed events.
async fn schedule_leave(room: &Room, key: &str) -> Option<String> {
    match room
        .send_state_event_raw(MEMBER_TYPE, key, json!({}))
        .into_delayed(LEAVE_DELAY)
        .await
    {
        Ok(response) => Some(response.delay_id),
        Err(e) => {
            info!("no delayed leave (the homeserver may not support it): {e}");
            None
        }
    }
}

/// Keeps the scheduled leave back while the call runs. If it went out anyway (the app was
/// paused, the network dropped), schedules a new one and joins again.
async fn keep_leave_back(
    client: Client,
    room: Room,
    key: String,
    membership: Value,
    delayed: Arc<Mutex<Option<String>>>,
) {
    loop {
        tokio::time::sleep(LEAVE_RESTART).await;
        let Some(id) = delayed
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
        else {
            return;
        };
        let Err(e) = client
            .update_delayed_event(id, UpdateAction::Restart, None)
            .await
        else {
            continue;
        };
        // 404: unknown (sent or cancelled); 409: already sent. Other errors (offline): try again.
        let gone = e
            .as_client_api_error()
            .is_some_and(|api| matches!(api.status_code.as_u16(), 404 | 409));
        if !gone {
            warn!("cannot keep the call's scheduled leave back: {e}");
            continue;
        }
        warn!("the call's scheduled leave went out; joining again");
        let next = schedule_leave(&room, &key).await;
        let stop = next.is_none();
        *delayed.lock().unwrap_or_else(PoisonError::into_inner) = next;
        if let Err(e) = room
            .send_state_event_raw(MEMBER_TYPE, &key, membership.clone())
            .await
        {
            warn!("cannot join the call again: {e}");
        }
        if stop {
            return;
        }
    }
}

/// The homeserver's LiveKit token service (MSC4143 transports, else the well-known `rtc_foci`).
async fn own_service_url(client: &Client) -> Option<String> {
    match client.discover_rtc_transports().await {
        Ok(Some(transports)) => transports
            .iter()
            .filter_map(|t| serde_json::to_value(t).ok())
            .find_map(|t| service_url_of(&t)),
        Ok(None) => None,
        Err(e) => {
            warn!("cannot ask the homeserver for its call servers: {e}");
            None
        }
    }
}

/// A LiveKit server and access token for the call, from the token service `service` (the
/// `/sfu/get` endpoint every MatrixRTC LiveKit setup offers), for an OpenID token proving who
/// the user is.
async fn livekit_token(
    client: &Client,
    room: &Room,
    user_id: &UserId,
    device_id: &str,
    service: &str,
) -> Result<(String, String), CoreError> {
    let openid = client
        .send(request_openid_token::v3::Request::new(user_id.to_owned()))
        .await
        .map_err(|e| {
            CoreError::network(format!("cannot prove who you are to the call server: {e}"))
        })?;
    let body = json!({
        "room": room.room_id().as_str(),
        "openid_token": {
            "access_token": openid.access_token,
            "token_type": openid.token_type.as_str(),
            "matrix_server_name": openid.matrix_server_name.as_str(),
            "expires_in": openid.expires_in.as_secs(),
        },
        "device_id": device_id,
    });
    let http = reqwest::Client::builder()
        .timeout(Duration::from_secs(20))
        .build()
        .map_err(|e| CoreError::network(format!("no HTTP client: {e}")))?;
    let response = http
        .post(format!("{service}/sfu/get"))
        .header(reqwest::header::CONTENT_TYPE, "application/json")
        .body(body.to_string())
        .send()
        .await
        .map_err(|e| {
            CoreError::network(format!(
                "cannot reach the call server: {}",
                estuary_base::error::error_chain(&e)
            ))
        })?;
    let status = response.status();
    if !status.is_success() {
        return Err(CoreError::network(format!(
            "the call server refused (HTTP {})",
            status.as_u16()
        )));
    }
    let bytes = response
        .bytes()
        .await
        .map_err(|e| CoreError::network(format!("odd answer from the call server: {e}")))?;
    let answer: Value = serde_json::from_slice(&bytes)
        .map_err(|e| CoreError::network(format!("odd answer from the call server: {e}")))?;
    let url = answer.get("url").and_then(Value::as_str);
    let jwt = answer.get("jwt").and_then(Value::as_str);
    match (url, jwt) {
        (Some(url), Some(jwt)) if url.starts_with("wss://") || url.starts_with("https://") => {
            Ok((url.to_owned(), jwt.to_owned()))
        }
        _ => Err(CoreError::network(
            "the call server gave no server or token",
        )),
    }
}

/// The homeserver's TURN servers (none if it has none or doesn't say).
async fn turn_servers(client: &Client) -> Vec<IceServer> {
    match client.send(get_turn_server_info::v3::Request::new()).await {
        Ok(turn) if !turn.uris.is_empty() => vec![IceServer {
            urls: turn.uris,
            username: Some(turn.username).filter(|u| !u.is_empty()),
            credential: Some(turn.password).filter(|p| !p.is_empty()),
        }],
        Ok(_) => Vec::new(),
        Err(e) => {
            info!("no TURN servers from the homeserver: {e}");
            Vec::new()
        }
    }
}

/// Follows who's in the call: tells `events`, and sends this device's key to each new device.
async fn follow_members(
    client: Client,
    room: Room,
    user_id: OwnedUserId,
    device_id: String,
    own_key: Option<Vec<u8>>,
    events: Arc<dyn CallEvents>,
) {
    let mut changes = room.subscribe_info();
    let mut keyed: HashSet<String> = HashSet::new();
    let mut last: Option<Vec<Member>> = None;
    loop {
        let current = members(&room).await;
        if last.as_ref() != Some(&current) {
            let mut names: HashMap<OwnedUserId, (Option<String>, Option<String>)> = HashMap::new();
            for member in &current {
                if !names.contains_key(&member.user_id) {
                    let found = room
                        .get_member_no_sync(&member.user_id)
                        .await
                        .ok()
                        .flatten();
                    names.insert(
                        member.user_id.clone(),
                        (
                            found
                                .as_ref()
                                .and_then(|m| m.display_name().map(ToOwned::to_owned)),
                            found
                                .as_ref()
                                .and_then(|m| m.avatar_url().map(|u| u.to_string())),
                        ),
                    );
                }
            }
            let participants = current
                .iter()
                .map(|member| {
                    let (name, avatar) = names.get(&member.user_id).cloned().unwrap_or_default();
                    CallParticipant {
                        participant_id: member.participant_id(),
                        user_id: member.user_id.to_string(),
                        name,
                        avatar_url: avatar,
                        is_own: member.user_id == user_id && member.device_id == device_id,
                    }
                })
                .collect();
            events.participants(participants);
            if let Some(key) = &own_key {
                let fresh: Vec<&Member> = current
                    .iter()
                    .filter(|m| !(m.user_id == user_id && m.device_id == device_id))
                    .filter(|m| !keyed.contains(&m.participant_id()))
                    .collect();
                if !fresh.is_empty() {
                    send_key(&client, &room, &device_id, key, &fresh).await;
                    keyed.extend(fresh.iter().map(|m| m.participant_id()));
                }
                // Devices that left get the key again if they come back.
                let present: HashSet<String> = current.iter().map(Member::participant_id).collect();
                keyed.retain(|id| present.contains(id));
            }
            last = Some(current);
        }
        if changes.next().await.is_none() {
            return;
        }
    }
}

/// Sends this device's media key to `members`' devices, Olm-encrypted.
async fn send_key(client: &Client, room: &Room, device_id: &str, key: &[u8], members: &[&Member]) {
    let encryption = client.encryption();
    let mut devices = Vec::new();
    for member in members {
        let device = OwnedDeviceId::from(member.device_id.as_str());
        match encryption.get_device(&member.user_id, &device).await {
            Ok(Some(found)) => devices.push(found),
            Ok(None) => warn!("a device in the call is unknown; it can't get the key yet"),
            Err(e) => warn!("cannot look up a device in the call: {e}"),
        }
    }
    if devices.is_empty() {
        return;
    }
    let content = json!({
        "keys": { "index": 0, "key": Base64::<matrix_sdk::ruma::serde::base64::Standard>::new(key.to_vec()).encode() },
        "member": { "claimed_device_id": device_id },
        "room_id": room.room_id().as_str(),
        "session": { "application": "m.call", "call_id": "", "scope": "m.room" },
        "sent_ts": now_ms(),
    });
    let Ok(raw) = serde_json::value::to_raw_value(&content) else {
        return;
    };
    let raw = Raw::<AnyToDeviceEventContent>::from_json(raw);
    if let Err(e) = encryption
        .encrypt_and_send_raw_to_device(
            devices.iter().collect(),
            KEYS_TYPE,
            raw,
            CollectStrategy::AllDevices,
        )
        .await
    {
        warn!("cannot send the call key: {e}");
    }
}

/// The call a notification event (decrypted, from the event cache: see `notify`) announces, if
/// it's someone else's and still current. Rings in direct chats and in rooms of two, whatever the
/// caller asked for (a call there is a call to the user); elsewhere it's a quiet notification.
pub(super) async fn incoming_call(
    client: &Client,
    room: &Room,
    account_id: &str,
    event: &OriginalSyncMessageLikeEvent<RtcNotificationEventContent>,
) -> Option<IncomingCall> {
    if client.user_id() == Some(&*event.sender) {
        return None;
    }
    let expires = u64::from(
        event
            .content
            .expiration_ts(event.origin_server_ts, None)
            .get(),
    );
    if expires <= now_ms() {
        return None;
    }
    let is_direct = room.is_direct().await.unwrap_or(false);
    let caller = room.get_member_no_sync(&event.sender).await.ok().flatten();
    let caller_name = caller
        .as_ref()
        .and_then(|m| m.display_name().map(ToOwned::to_owned));
    let caller_avatar = caller
        .as_ref()
        .and_then(|m| m.avatar_url().map(|u| u.to_string()));
    let small = is_direct || room.joined_members_count() <= 2;
    let chat_avatar =
        room.avatar_url()
            .map(|u| u.to_string())
            .or(if small { caller_avatar } else { None });
    let chat_name = room
        .cached_display_name()
        .map(|n| n.to_string())
        .unwrap_or_else(|| room.room_id().to_string());
    Some(IncomingCall {
        chat: ChatRef {
            account_id: account_id.to_owned(),
            network: NetworkKind::Matrix,
            id: room.room_id().to_string(),
        },
        chat_name,
        chat_avatar,
        is_direct: small,
        caller_id: event.sender.to_string(),
        caller_name,
        event_id: event.event_id.to_string(),
        ring: small || matches!(event.content.notification_type, NotificationType::Ring),
        video: matches!(event.content.call_intent, Some(CallIntent::Video)),
        expires_ms: expires,
    })
}

/// Keeps `tx` equal to the rooms (IDs) with a call going on, from their call memberships, without
/// asking the server: looked at again when a call membership changes in a room the sync covers,
/// and every [`CALLS_RECHECK`] while a call is going on (a membership lapses without an event).
/// Not after every sync: following every room update copied each whole sync response for it.
pub(super) async fn watch_active_calls(client: Client, tx: watch::Sender<Vec<String>>) {
    let changed = Arc::new(tokio::sync::Notify::new());
    let notify = changed.clone();
    let handler = client.add_event_handler(move |raw: Raw<AnySyncStateEvent>| {
        let notify = notify.clone();
        async move {
            if raw
                .get_field::<String>("type")
                .ok()
                .flatten()
                .is_some_and(|kind| kind == MEMBER_TYPE)
            {
                notify.notify_one();
            }
        }
    });
    // Removed with this task (it's aborted when the account goes).
    let _handler = client.event_handler_drop_guard(handler);
    loop {
        let mut active: Vec<String> = client
            .joined_rooms()
            .iter()
            .filter(|room| room.has_active_room_call())
            .map(|room| room.room_id().to_string())
            .collect();
        active.sort();
        let calls = !active.is_empty();
        tx.send_if_modified(|current| {
            let modified = *current != active;
            if modified {
                *current = active;
            }
            modified
        });
        if calls {
            tokio::select! {
                () = changed.notified() => {}
                () = tokio::time::sleep(CALLS_RECHECK) => {}
            }
        } else {
            changed.notified().await;
        }
        // Handlers run while the sync response is being applied: let it finish.
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
}

/// How often the rooms with a call going on are looked at again while there are any.
const CALLS_RECHECK: Duration = Duration::from_secs(60);

#[cfg(test)]
mod tests {
    use super::*;

    fn event(content: Value, ts: u64) -> Value {
        json!({
            "type": MEMBER_TYPE,
            "state_key": "_@a:x.org_DEV_m.call",
            "sender": "@a:x.org",
            "origin_server_ts": ts,
            "content": content,
        })
    }

    #[test]
    fn reads_memberships() {
        let now = 1_000_000;
        let live = event(
            json!({
                "application": "m.call", "call_id": "", "scope": "m.room", "device_id": "DEV",
                "expires": 14_400_000,
                "focus_active": {"type": "livekit", "focus_selection": "oldest_membership"},
                "foci_preferred": [{"type": "livekit", "livekit_service_url": "https://lk.x.org/", "livekit_alias": "!r:x.org"}],
            }),
            now - 10,
        );
        let member = member_of(&live, now).unwrap();
        assert_eq!(member.participant_id(), "@a:x.org:DEV");
        assert_eq!(member.service_url.as_deref(), Some("https://lk.x.org"));
        // Left (empty), expired, or not a room call: not members.
        assert_eq!(member_of(&event(json!({}), now), now), None);
        let expired = event(
            json!({"application": "m.call", "scope": "m.room", "device_id": "DEV", "expires": 5}),
            now - 10,
        );
        assert_eq!(member_of(&expired, now), None);
        let other = event(json!({"application": "m.other", "device_id": "DEV"}), now);
        assert_eq!(member_of(&other, now), None);
        // MSC4195's newer focus form.
        assert_eq!(
            service_url_of(&json!({"type": "m.livekit", "url": "https://lk.y.org"})).as_deref(),
            Some("https://lk.y.org")
        );
        assert_eq!(
            service_url_of(&json!({"type": "livekit", "livekit_service_url": "http://plain"})),
            None
        );
    }

    #[test]
    fn reads_keys_in_both_forms() {
        let one = json!({"keys": {"index": 2, "key": "AAECAwQFBgcICQoLDA0ODw"}});
        assert_eq!(keys_of(&one), vec![(2, (0u8..16).collect::<Vec<_>>())]);
        let list = json!({"keys": [{"index": 0, "key": "AAECAwQFBgcICQoLDA0ODw=="}]});
        assert_eq!(keys_of(&list), vec![(0, (0u8..16).collect::<Vec<_>>())]);
        assert!(keys_of(&json!({"keys": [{"index": 300, "key": "AA"}]})).is_empty());
        assert!(keys_of(&json!({})).is_empty());
    }
}
