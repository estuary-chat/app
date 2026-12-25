//! A room's gallery and list of threads, link previews, the ignore list, live location sharing
//! and image packs (MSC2545 custom stickers and emoji).

use std::{
    collections::{BTreeMap, HashMap},
    sync::{LazyLock, Mutex, PoisonError},
    time::{Duration, Instant},
};

use matrix_sdk::{
    Client, Room,
    ruma::{
        OwnedRoomId, OwnedUserId, UInt,
        events::{
            AnySyncMessageLikeEvent, AnySyncTimelineEvent, GlobalAccountDataEventType,
            StateEventType,
            room::message::{MessageType, Relation, RoomMessageEventContent},
        },
    },
};
use serde::Deserialize;

use super::convert;
use estuary_base::{
    api::types::{
        BlockedPerson, GalleryItem, GalleryKind, GalleryPage, ImagePack, LinkPreview, MessageBody,
        PackImage, ThreadPage, ThreadSummary,
    },
    error::CoreError,
};

fn failed<E: std::fmt::Display>(action: &'static str) -> impl Fn(E) -> CoreError {
    move |e| CoreError::network(format!("{action}: {e}"))
}

/// Names of senders, looked up once each.
struct Senders<'a> {
    room: &'a Room,
    own: Option<OwnedUserId>,
    names: HashMap<OwnedUserId, Option<String>>,
}

impl<'a> Senders<'a> {
    fn new(room: &'a Room) -> Self {
        Self {
            room,
            own: room.client().user_id().map(ToOwned::to_owned),
            names: HashMap::new(),
        }
    }

    fn is_own(&self, user: &OwnedUserId) -> bool {
        self.own.as_ref() == Some(user)
    }

    async fn name(&mut self, user: &OwnedUserId) -> Option<String> {
        if self.is_own(user) {
            return None;
        }
        if let Some(name) = self.names.get(user) {
            return name.clone();
        }
        let name = match self.room.get_member_no_sync(user).await {
            Ok(Some(member)) => member.display_name().map(str::to_owned),
            _ => None,
        }
        .or_else(|| Some(user.to_string()));
        self.names.insert(user.clone(), name.clone());
        name
    }
}

/// The room's pictures and videos, files or links, newest first, from the server's history
/// (encrypted ones are decrypted on the way).
pub(super) async fn gallery(
    room: &Room,
    kind: GalleryKind,
    from: Option<String>,
    limit: u32,
) -> Result<GalleryPage, CoreError> {
    use matrix_sdk::{room::MessagesOptions, ruma::api::client::filter::RoomEventFilter};
    let mut senders = Senders::new(room);
    let mut items = Vec::new();
    let mut token = from;
    // A few requests at most per page: the rest of the history comes with the next one.
    for _ in 0..6 {
        let mut options = MessagesOptions::backward();
        options.from = token.clone();
        options.limit = UInt::from(100u32);
        let mut filter = RoomEventFilter::default();
        filter.types = Some(vec![
            "m.room.message".to_owned(),
            "m.room.encrypted".to_owned(),
        ]);
        options.filter = filter;
        let page = room
            .messages(options)
            .await
            .map_err(failed("cannot load the chat's history"))?;
        for event in &page.chunk {
            let Ok(AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::RoomMessage(m))) =
                event.raw().deserialize()
            else {
                continue;
            };
            let Some(original) = m.as_original() else {
                continue;
            };
            // Edits repeat the message; only originals are listed.
            if matches!(original.content.relates_to, Some(Relation::Replacement(_))) {
                continue;
            }
            let keep = match (kind, &original.content.msgtype) {
                (GalleryKind::Media, MessageType::Image(_) | MessageType::Video(_)) => true,
                (GalleryKind::Files, MessageType::File(_) | MessageType::Audio(_)) => true,
                (GalleryKind::Links, msgtype @ (MessageType::Text(_) | MessageType::Notice(_))) => {
                    let body = msgtype.body();
                    body.contains("https://") || body.contains("http://")
                }
                _ => false,
            };
            if !keep {
                continue;
            }
            items.push(GalleryItem {
                event_id: original.event_id.to_string(),
                sender_name: senders.name(&original.sender).await,
                is_own: senders.is_own(&original.sender),
                timestamp_ms: original.origin_server_ts.0.into(),
                body: convert::msgtype_body(&original.content.msgtype),
            });
        }
        token = page.end;
        if items.len() >= limit as usize || token.is_none() {
            break;
        }
    }
    Ok(GalleryPage { items, next: token })
}

#[derive(Deserialize, Default)]
struct ThreadAggregation {
    #[serde(default)]
    count: u64,
    latest_event: Option<serde_json::Value>,
}

/// The room's threads, most recently active first.
pub(super) async fn thread_list(
    room: &Room,
    from: Option<String>,
) -> Result<ThreadPage, CoreError> {
    use matrix_sdk::room::ListThreadsOptions;
    let options = ListThreadsOptions {
        from,
        limit: Some(UInt::from(25u32)),
        ..Default::default()
    };
    let roots = room
        .list_threads(options)
        .await
        .map_err(failed("cannot load the threads"))?;
    let mut senders = Senders::new(room);
    let mut threads = Vec::new();
    for root in roots.chunk {
        let json: serde_json::Value =
            serde_json::from_str(root.raw().json().get()).unwrap_or_default();
        let Some(event_id) = json["event_id"].as_str().map(str::to_owned) else {
            continue;
        };
        let aggregation: ThreadAggregation =
            serde_json::from_value(json["unsigned"]["m.relations"]["m.thread"].clone())
                .unwrap_or_default();
        let (root_sender_name, root_body, root_ms) =
            describe(&mut senders, &root_event(&root)).await;
        let latest = match aggregation.latest_event {
            Some(latest) => Some(describe(&mut senders, &latest).await),
            None => None,
        };
        threads.push(ThreadSummary {
            root_event_id: event_id,
            root_sender_name,
            root_body,
            root_ms: root_ms.unwrap_or(0),
            reply_count: aggregation.count,
            latest_sender_name: latest.as_ref().and_then(|l| l.0.clone()),
            latest_body: latest.as_ref().and_then(|l| l.1.clone()),
            latest_ms: latest.and_then(|l| l.2),
        });
    }
    Ok(ThreadPage {
        threads,
        next: roots.prev_batch_token,
    })
}

/// The root as decrypted JSON (thread roots of encrypted rooms come decrypted).
fn root_event(root: &matrix_sdk::deserialized_responses::TimelineEvent) -> serde_json::Value {
    serde_json::from_str(root.raw().json().get()).unwrap_or_default()
}

/// Sender name, body (when it's a readable message) and time of an event's JSON.
async fn describe(
    senders: &mut Senders<'_>,
    event: &serde_json::Value,
) -> (Option<String>, Option<MessageBody>, Option<u64>) {
    let sender = event["sender"]
        .as_str()
        .and_then(|s| OwnedUserId::try_from(s).ok());
    let name = match &sender {
        Some(sender) => senders.name(sender).await,
        None => None,
    };
    let body = (event["type"] == "m.room.message")
        .then(|| serde_json::from_value::<RoomMessageEventContent>(event["content"].clone()).ok())
        .flatten()
        .map(|content| convert::msgtype_body(&content.msgtype));
    (name, body, event["origin_server_ts"].as_u64())
}

/// A preview of `url` made by the homeserver. In encrypted rooms only when the user allows it:
/// the server would see the links of an encrypted conversation.
pub(super) async fn link_preview(
    room: &Room,
    url: &str,
    allow_encrypted: bool,
) -> Result<Option<LinkPreview>, CoreError> {
    use matrix_sdk::ruma::api::client::authenticated_media::get_media_preview;
    let encrypted = room
        .latest_encryption_state()
        .await
        .map_or(true, |s| s.is_encrypted());
    if encrypted && !allow_encrypted {
        return Ok(None);
    }
    let response = room
        .client()
        .send(get_media_preview::v1::Request::new(url.to_owned()))
        .await
        .map_err(failed("no preview"))?;
    let Some(data) = response.data else {
        return Ok(None);
    };
    let json: serde_json::Value = serde_json::from_str(data.get()).unwrap_or_default();
    let get = |key: &str| {
        json[key]
            .as_str()
            .map(|s| s.trim().to_owned())
            .filter(|s| !s.is_empty())
    };
    let (title, description) = (get("og:title"), get("og:description"));
    if title.is_none() && description.is_none() {
        return Ok(None);
    }
    Ok(Some(LinkPreview {
        url: url.to_owned(),
        title,
        description,
        site_name: get("og:site_name"),
        image_url: get("og:image").filter(|u| u.starts_with("mxc://")),
        image: None,
    }))
}

/// A member's profile as seen in `room`.
pub(super) async fn user_info(
    room: &Room,
    user_id: &str,
) -> Result<estuary_base::api::types::UserInfo, CoreError> {
    use matrix_sdk::ruma::api::client::presence::get_presence;
    let user = OwnedUserId::try_from(user_id)
        .map_err(|e| CoreError::invalid_argument(format!("not a Matrix ID: {e}")))?;
    let client = room.client();
    let member = room.get_member_no_sync(&user).await.ok().flatten();
    let status = client
        .send(get_presence::v3::Request::new(user.clone()))
        .await
        .ok()
        .and_then(|r| r.status_msg)
        .filter(|s| !s.trim().is_empty());
    let level = member
        .as_ref()
        .map(|m| super::settings::level_of(m.power_level()));
    Ok(estuary_base::api::types::UserInfo {
        user_id: user.to_string(),
        name: member
            .as_ref()
            .and_then(|m| m.display_name().map(str::to_owned)),
        avatar_url: member
            .as_ref()
            .and_then(|m| m.avatar_url().map(ToString::to_string)),
        about: status,
        phone: None,
        username: None,
        role: level.map(super::settings::role_of),
        level,
        is_blocked: client.is_user_ignored(&user).await,
        business: None,
        is_contact: false,
    })
}

/// The people the user ignores.
pub(super) async fn blocked(client: &Client) -> Result<Vec<BlockedPerson>, CoreError> {
    use matrix_sdk::ruma::events::ignored_user_list::IgnoredUserListEventContent;
    let content = client
        .account()
        .account_data::<IgnoredUserListEventContent>()
        .await
        .map_err(failed("cannot read the ignore list"))?
        .and_then(|raw| raw.deserialize().ok());
    Ok(content
        .map(|c| {
            c.ignored_users
                .keys()
                .map(|user| BlockedPerson {
                    user_id: user.to_string(),
                    name: None,
                })
                .collect()
        })
        .unwrap_or_default())
}

/// The share each room's live location updates belong to (`(user, room)` → its `beacon_info`
/// event), from when it was started here. The SDK finds it in the room's state instead, which
/// holds an older share of ours until the new one is back from the server: updates then went to
/// the old share, and the new one showed no place.
static SHARES: std::sync::LazyLock<
    std::sync::Mutex<HashMap<(OwnedUserId, OwnedRoomId), matrix_sdk::ruma::OwnedEventId>>,
> = std::sync::LazyLock::new(Default::default);

fn shares() -> std::sync::MutexGuard<
    'static,
    HashMap<(OwnedUserId, OwnedRoomId), matrix_sdk::ruma::OwnedEventId>,
> {
    SHARES.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn share_key(room: &Room) -> (OwnedUserId, OwnedRoomId) {
    (room.own_user_id().to_owned(), room.room_id().to_owned())
}

pub(super) async fn start_live_location(
    room: &Room,
    duration_ms: u64,
    description: Option<String>,
) -> Result<(), CoreError> {
    let response = room
        .start_live_location_share(duration_ms, description)
        .await
        .map_err(failed("cannot start sharing your location"))?;
    shares().insert(share_key(room), response.event_id);
    Ok(())
}

pub(super) async fn update_live_location(
    room: &Room,
    latitude: f64,
    longitude: f64,
) -> Result<(), CoreError> {
    use matrix_sdk::{config::RequestConfig, ruma::events::beacon::BeaconEventContent};
    let geo = format!("geo:{latitude},{longitude}");
    let share = shares().get(&share_key(room)).cloned();
    if let Some(share) = share {
        return room
            .send(BeaconEventContent::new(share, geo, None))
            .with_request_config(RequestConfig::new().retry_limit(6))
            .await
            .map(drop)
            .map_err(failed("cannot send your location"));
    }
    // A share from before the app restarted: the SDK's, from the room's state.
    room.send_location_beacon(geo)
        .await
        .map(drop)
        .map_err(failed("cannot send your location"))
}

pub(super) async fn stop_live_location(room: &Room) -> Result<(), CoreError> {
    shares().remove(&share_key(room));
    room.stop_live_location_share()
        .await
        .map(drop)
        .map_err(failed("cannot stop sharing your location"))
}

// --- Image packs -------------------------------------------------------------------------------

/// An image of a pack without a usage is an emoji up to this size (pixels), else a sticker.
const MAX_EMOJI_SIDE: u32 = 128;

/// The user's own image pack (account data), where "Save as sticker" adds images.
const USER_PACK: &str = "im.ponies.user_emotes";

/// Adds a sticker to the user's own pack (`im.ponies.user_emotes`, as Extera and FluffyChat
/// keep it): `url` is an `mxc://` image, `name` its shortcode (made unique in the pack). Returns
/// the shortcode it got. Other fields of the pack, from other clients, are kept as they are.
pub(super) async fn add_sticker(
    client: &Client,
    url: &str,
    name: &str,
    info: Option<serde_json::Value>,
) -> Result<String, CoreError> {
    if !url.starts_with("mxc://") {
        return Err(CoreError::invalid_argument("not a Matrix image"));
    }
    let kind = GlobalAccountDataEventType::from(USER_PACK);
    let current = client
        .account()
        .fetch_account_data(kind.clone())
        .await
        .map_err(failed("cannot load your stickers"))?;
    let mut pack: serde_json::Map<String, serde_json::Value> = current
        .and_then(|raw| serde_json::from_str(raw.json().get()).ok())
        .unwrap_or_default();
    let images = pack
        .entry("images")
        .or_insert_with(|| serde_json::Value::Object(Default::default()));
    let serde_json::Value::Object(images) = images else {
        return Err(CoreError::storage("your sticker pack can't be read"));
    };
    // A shortcode of letters, digits, "-" and "_", unique in the pack.
    let base: String = name
        .trim()
        .chars()
        .map(|c| if c.is_alphanumeric() || c == '-' { c } else { '_' })
        .collect::<String>()
        .trim_matches('_')
        .chars()
        .take(32)
        .collect();
    let base = if base.is_empty() { "sticker".to_owned() } else { base };
    let mut shortcode = base.clone();
    let mut n = 2;
    while images.contains_key(&shortcode) {
        shortcode = format!("{base}_{n}");
        n += 1;
    }
    let mut image = serde_json::Map::new();
    image.insert("url".into(), url.into());
    image.insert("body".into(), name.trim().into());
    image.insert("usage".into(), serde_json::json!(["sticker"]));
    if let Some(info) = info {
        image.insert("info".into(), info);
    }
    images.insert(shortcode.clone(), serde_json::Value::Object(image));
    let raw = serde_json::value::to_raw_value(&pack)
        .map_err(|e| CoreError::storage(format!("cannot save your stickers: {e}")))?;
    client
        .account()
        .set_account_data_raw(kind, matrix_sdk::ruma::serde::Raw::from_json(raw))
        .await
        .map_err(failed("cannot save your stickers"))?;
    forget_packs();
    Ok(shortcode)
}

#[derive(Deserialize, Default)]
pub(super) struct RawPack {
    #[serde(default)]
    images: BTreeMap<String, RawImage>,
    #[serde(default)]
    pack: RawMeta,
}

#[derive(Deserialize, Default)]
struct RawMeta {
    display_name: Option<String>,
    avatar_url: Option<String>,
    #[serde(default)]
    usage: Vec<String>,
}

#[derive(Deserialize)]
struct RawImage {
    url: String,
    body: Option<String>,
    info: Option<RawInfo>,
    #[serde(default)]
    usage: Vec<String>,
}

#[derive(Deserialize)]
struct RawInfo {
    mimetype: Option<String>,
    w: Option<u32>,
    h: Option<u32>,
    size: Option<u64>,
}

#[derive(Deserialize, Default)]
struct RawPackRooms {
    #[serde(default)]
    rooms: BTreeMap<OwnedRoomId, BTreeMap<String, serde_json::Value>>,
}

/// How long a room's packs are kept before they're asked for again: one changed on another
/// device shows after that at the latest, one changed here at once ([`forget_packs`]).
const PACKS_FRESH: Duration = Duration::from_secs(10 * 60);

/// Packs by own user and room, and when they were fetched.
type KnownPacks = HashMap<(OwnedUserId, OwnedRoomId), (Instant, Vec<ImagePack>)>;
static PACKS: LazyLock<Mutex<KnownPacks>> = LazyLock::new(Mutex::default);

/// The packs are asked for again next time: the user changed one.
pub(super) fn forget_packs() {
    PACKS.lock().unwrap_or_else(PoisonError::into_inner).clear();
}

/// Packs usable in `room`: the user's own, the room's, and those of rooms the user enabled
/// everywhere. Both the `im.ponies.*` event types clients use today and the spec's `m.` ones.
/// Kept for a while ([`PACKS_FRESH`]): it's a request or two per pack, and the emoji panel,
/// ":" suggestions and custom reactions all want them.
pub(super) async fn image_packs(room: &Room) -> Result<Vec<ImagePack>, CoreError> {
    let key = (room.own_user_id().to_owned(), room.room_id().to_owned());
    if let Some((at, packs)) = PACKS.lock().unwrap_or_else(PoisonError::into_inner).get(&key)
        && at.elapsed() < PACKS_FRESH
    {
        return Ok(packs.clone());
    }
    let (packs, complete) = fetch_packs(room).await;
    // Not with some missing (offline): those are tried again next time.
    if complete {
        PACKS
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(key, (Instant::now(), packs.clone()));
    }
    Ok(packs)
}

/// [`image_packs`] from the server, all requests at once, and whether every one was answered.
async fn fetch_packs(room: &Room) -> (Vec<ImagePack>, bool) {
    use futures_util::future::join_all;
    let client = &room.client();
    let own = join_all(
        ["im.ponies.user_emotes", "m.image_pack"]
            .map(|kind| async move { (kind, account_data::<RawPack>(client, kind).await) }),
    );
    let rooms = join_all(
        ["im.ponies.emote_rooms", "m.image_pack.rooms"]
            .map(|kind| account_data::<RawPackRooms>(client, kind)),
    );
    let here = join_all(["im.ponies.room_emotes", "m.room.image_pack"].map(|kind| async move {
        (kind, room_state::<RawPack>(client, room.room_id(), kind, "").await)
    }));
    let (own, here, rooms) = tokio::join!(own, here, rooms);
    let mut complete = true;
    let mut packs = Vec::new();
    for (kind, pack) in own {
        complete &= pack.is_ok();
        if let Ok(Some(pack)) = pack {
            packs.push(to_pack(format!("user:{kind}"), "Your pack".to_owned(), pack));
        }
    }
    let room_name = room.cached_display_name().map(|n| n.to_string());
    for (kind, pack) in here {
        complete &= pack.is_ok();
        if let Ok(Some(pack)) = pack {
            let name = room_name.clone().unwrap_or_else(|| "This room".to_owned());
            packs.push(to_pack(format!("{}:{kind}", room.room_id()), name, pack));
        }
    }
    let mut enabled = Vec::new();
    for found in rooms {
        complete &= found.is_ok();
        if let Ok(Some(found)) = found {
            for (room_id, keys) in found.rooms {
                enabled.extend(keys.into_keys().map(|key| (room_id.clone(), key)));
            }
        }
    }
    enabled.retain(|(room_id, key)| room_id != room.room_id() || !key.is_empty());
    enabled.truncate(30);
    let elsewhere = join_all(enabled.iter().map(|(room_id, key)| async move {
        // The type clients use today first; the spec's only where there's none.
        for kind in ["im.ponies.room_emotes", "m.room.image_pack"] {
            match room_state::<RawPack>(client, room_id, kind, key).await {
                Ok(Some(pack)) => {
                    let name = client
                        .get_room(room_id)
                        .and_then(|r| r.cached_display_name())
                        .map_or_else(|| room_id.to_string(), |n| n.to_string());
                    return Ok(Some(to_pack(format!("{room_id}:{kind}:{key}"), name, pack)));
                }
                Ok(None) => {}
                Err(()) => return Err(()),
            }
        }
        Ok(None)
    }))
    .await;
    for pack in elsewhere {
        complete &= pack.is_ok();
        packs.extend(pack.ok().flatten());
    }
    packs.retain(|p| !p.images.is_empty());
    (packs, complete)
}

pub(super) fn to_pack(id: String, fallback_name: String, raw: RawPack) -> ImagePack {
    let pack_usage = raw.pack.usage;
    let images: Vec<PackImage> = raw
        .images
        .into_iter()
        .filter(|(_, image)| image.url.starts_with("mxc://"))
        .map(|(shortcode, image)| {
            let usage = if image.usage.is_empty() {
                &pack_usage
            } else {
                &image.usage
            };
            let info = image.info;
            // Without a usage the spec says "both", which showed every such image twice (stickers
            // and custom emoji): small ones count as emoji, the rest as stickers.
            let small = info
                .as_ref()
                .and_then(|i| i.w.max(i.h))
                .is_some_and(|side| side <= MAX_EMOJI_SIDE);
            let (is_sticker, is_emoticon) = if usage.is_empty() {
                (!small, small)
            } else {
                (
                    usage.iter().any(|u| u == "sticker"),
                    usage.iter().any(|u| u == "emoticon"),
                )
            };
            PackImage {
                shortcode,
                url: image.url,
                body: image.body,
                mimetype: info.as_ref().and_then(|i| i.mimetype.clone()),
                width: info.as_ref().and_then(|i| i.w),
                height: info.as_ref().and_then(|i| i.h),
                size: info.as_ref().and_then(|i| i.size),
                is_sticker,
                is_emoticon,
            }
        })
        .collect();
    ImagePack {
        id,
        name: raw.pack.display_name.unwrap_or(fallback_name),
        avatar_url: raw
            .pack
            .avatar_url
            .or_else(|| images.first().map(|i| i.url.clone())),
        images,
    }
}

/// An account data event's content: `None` if there's none (or it's unreadable), `Err` if the
/// server couldn't be asked.
async fn account_data<T: serde::de::DeserializeOwned>(client: &Client, kind: &str) -> Result<Option<T>, ()> {
    let raw = client
        .account()
        .fetch_account_data(GlobalAccountDataEventType::from(kind))
        .await
        .map_err(drop)?;
    Ok(raw.and_then(|raw| serde_json::from_str(raw.json().get()).ok()))
}

/// A state event's content, like [`account_data`]. Rooms the user can't see have none.
async fn room_state<T: serde::de::DeserializeOwned>(
    client: &Client,
    room_id: &matrix_sdk::ruma::RoomId,
    kind: &str,
    key: &str,
) -> Result<Option<T>, ()> {
    use matrix_sdk::ruma::api::client::state::get_state_event_for_key;
    let request = get_state_event_for_key::v3::Request::new(
        room_id.to_owned(),
        StateEventType::from(kind),
        key.to_owned(),
    );
    match client.send(request).await {
        Ok(response) => Ok(serde_json::from_str(response.event_or_content.get()).ok()),
        Err(e) if e.client_api_error_kind().is_some() => Ok(None),
        Err(_) => Err(()),
    }
}

/// Sends a pack's sticker.
pub(super) async fn send_sticker(
    timeline: &matrix_sdk_ui::timeline::Timeline,
    image: PackImage,
) -> Result<(), CoreError> {
    use matrix_sdk::ruma::{
        OwnedMxcUri,
        events::{AnyMessageLikeEventContent, room::ImageInfo, sticker::StickerEventContent},
    };
    let mut info = ImageInfo::new();
    info.mimetype = image.mimetype.clone();
    info.width = image.width.map(UInt::from);
    info.height = image.height.map(UInt::from);
    info.size = image.size.and_then(UInt::new);
    let body = image
        .body
        .clone()
        .unwrap_or_else(|| image.shortcode.clone());
    let content = StickerEventContent::new(body, info, OwnedMxcUri::from(image.url));
    timeline
        .send(AnyMessageLikeEventContent::Sticker(content))
        .await
        .map(drop)
        .map_err(failed("cannot send the sticker"))
}
