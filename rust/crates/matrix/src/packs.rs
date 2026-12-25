//! Managing image packs (custom emoji and stickers, MSC2545 as clients use it today): the
//! user's own (account data `im.ponies.user_emotes`), a room's (state `im.ponies.room_emotes`,
//! key ""), and which rooms' packs the user uses in every chat (`im.ponies.emote_rooms`). Fields
//! other clients put in them are kept as they are.

use matrix_sdk::{
    Client, Room,
    ruma::{
        RoomId,
        api::client::state::get_state_event_for_key,
        events::{GlobalAccountDataEventType, StateEventType},
    },
};
use serde_json::{Map, Value};

use estuary_base::{
    api::types::{EditablePack, ImagePack},
    error::CoreError,
};

pub(super) const USER_PACK: &str = "im.ponies.user_emotes";
const ROOM_PACK: &str = "im.ponies.room_emotes";
const PACK_ROOMS: &str = "im.ponies.emote_rooms";

/// Whose pack.
#[derive(Clone, Copy)]
pub(super) enum Target<'a> {
    Own,
    Room(&'a Room),
}

fn failed(action: &'static str) -> impl FnOnce(matrix_sdk::Error) -> CoreError {
    move |e| CoreError::network(format!("{action}: {e}"))
}

/// The pack as stored (an empty one if there's none yet).
async fn load(client: &Client, target: Target<'_>) -> Result<Map<String, Value>, CoreError> {
    let json = match target {
        Target::Own => client
            .account()
            .fetch_account_data(GlobalAccountDataEventType::from(USER_PACK))
            .await
            .map_err(failed("cannot load your pack"))?
            .map(|raw| raw.json().get().to_owned()),
        Target::Room(room) => {
            let request = get_state_event_for_key::v3::Request::new(
                room.room_id().to_owned(),
                StateEventType::from(ROOM_PACK),
                String::new(),
            );
            // Not found: the room has no pack yet.
            client.send(request).await.ok().map(|r| r.event_or_content.get().to_owned())
        }
    };
    Ok(json
        .and_then(|json| serde_json::from_str(&json).ok())
        .unwrap_or_default())
}

async fn save(client: &Client, target: Target<'_>, pack: Map<String, Value>) -> Result<(), CoreError> {
    match target {
        Target::Own => {
            let raw = serde_json::value::to_raw_value(&pack)
                .map_err(|e| CoreError::storage(format!("cannot save your pack: {e}")))?;
            client
                .account()
                .set_account_data_raw(
                    GlobalAccountDataEventType::from(USER_PACK),
                    matrix_sdk::ruma::serde::Raw::from_json(raw),
                )
                .await
                .map_err(failed("cannot save your pack"))?;
        }
        Target::Room(room) => {
            room.send_state_event_raw(ROOM_PACK, "", Value::Object(pack))
                .await
                .map_err(failed("cannot save the room's pack"))?;
        }
    }
    super::extras::forget_packs();
    Ok(())
}

/// The pack's pictures, by shortcode (made if missing).
fn images(pack: &mut Map<String, Value>) -> Result<&mut Map<String, Value>, CoreError> {
    match pack
        .entry("images")
        .or_insert_with(|| Value::Object(Map::new()))
    {
        Value::Object(images) => Ok(images),
        _ => Err(CoreError::storage("the pack can't be read")),
    }
}

/// `name` as a shortcode (letters, digits, "-" and "_"), unique among `images` (but for `own`,
/// the picture's current one).
fn shortcode(images: &Map<String, Value>, name: &str, own: Option<&str>) -> String {
    let base: String = name
        .trim()
        .trim_matches(':')
        .chars()
        .map(|c| if c.is_alphanumeric() || c == '-' { c } else { '_' })
        .collect::<String>()
        .trim_matches('_')
        .chars()
        .take(32)
        .collect();
    let base = if base.is_empty() { "image".to_owned() } else { base };
    let taken = |code: &str| images.contains_key(code) && Some(code) != own;
    let mut code = base.clone();
    let mut n = 2;
    while taken(&code) {
        code = format!("{base}_{n}");
        n += 1;
    }
    code
}

fn usage(emoji: bool, sticker: bool) -> Value {
    let mut usage = Vec::new();
    if emoji {
        usage.push("emoticon");
    }
    if sticker {
        usage.push("sticker");
    }
    serde_json::json!(usage)
}

/// Adds the `mxc://` picture `url` as `name` (made a unique shortcode), used as an emoji and/or
/// a sticker. Returns its shortcode.
pub(super) async fn add(
    client: &Client,
    target: Target<'_>,
    url: &str,
    name: &str,
    info: Option<Value>,
    emoji: bool,
    sticker: bool,
) -> Result<String, CoreError> {
    if !url.starts_with("mxc://") {
        return Err(CoreError::invalid_argument("not a Matrix image"));
    }
    let mut pack = load(client, target).await?;
    let images = images(&mut pack)?;
    let code = shortcode(images, name, None);
    let mut image = Map::new();
    image.insert("url".into(), url.into());
    image.insert("body".into(), name.trim().into());
    image.insert("usage".into(), usage(emoji, sticker));
    if let Some(info) = info {
        image.insert("info".into(), info);
    }
    images.insert(code.clone(), Value::Object(image));
    save(client, target, pack).await?;
    Ok(code)
}

/// Renames picture `code` to `name` and sets what it's used as.
pub(super) async fn edit(
    client: &Client,
    target: Target<'_>,
    code: &str,
    name: &str,
    emoji: bool,
    sticker: bool,
) -> Result<(), CoreError> {
    if !emoji && !sticker {
        return Err(CoreError::invalid_argument("use it as an emoji, a sticker or both"));
    }
    let mut pack = load(client, target).await?;
    let images = images(&mut pack)?;
    let new_code = shortcode(images, name, Some(code));
    let mut image = images
        .remove(code)
        .ok_or_else(|| CoreError::not_found("that picture"))?;
    if let Value::Object(fields) = &mut image {
        fields.insert("usage".into(), usage(emoji, sticker));
    }
    images.insert(new_code, image);
    save(client, target, pack).await
}

/// Takes picture `code` out of the pack.
pub(super) async fn remove(client: &Client, target: Target<'_>, code: &str) -> Result<(), CoreError> {
    let mut pack = load(client, target).await?;
    if images(&mut pack)?.remove(code).is_none() {
        return Ok(());
    }
    save(client, target, pack).await
}

/// Names the pack.
pub(super) async fn rename(client: &Client, target: Target<'_>, name: &str) -> Result<(), CoreError> {
    let mut pack = load(client, target).await?;
    let meta = pack
        .entry("pack")
        .or_insert_with(|| Value::Object(Map::new()));
    if let Value::Object(meta) = meta {
        meta.insert("display_name".into(), name.trim().into());
    }
    save(client, target, pack).await
}

/// The rooms whose packs (key "") the user uses in every chat.
async fn rooms_used(client: &Client) -> Result<Map<String, Value>, CoreError> {
    Ok(client
        .account()
        .fetch_account_data(GlobalAccountDataEventType::from(PACK_ROOMS))
        .await
        .map_err(failed("cannot load your packs"))?
        .and_then(|raw| serde_json::from_str(raw.json().get()).ok())
        .unwrap_or_default())
}

fn uses(rooms_used: &Map<String, Value>, room: &RoomId) -> bool {
    rooms_used
        .get("rooms")
        .and_then(|rooms| rooms.get(room.as_str()))
        .and_then(|keys| keys.get(""))
        .is_some()
}

/// Uses (or stops using) `room`'s pack in every chat.
pub(super) async fn use_everywhere(client: &Client, room: &RoomId, on: bool) -> Result<(), CoreError> {
    let mut data = rooms_used(client).await?;
    let rooms = data
        .entry("rooms")
        .or_insert_with(|| Value::Object(Map::new()));
    let Value::Object(rooms) = rooms else {
        return Err(CoreError::storage("your packs can't be read"));
    };
    if on {
        let keys = rooms
            .entry(room.as_str())
            .or_insert_with(|| Value::Object(Map::new()));
        if let Value::Object(keys) = keys {
            keys.insert(String::new(), Value::Object(Map::new()));
        }
    } else if let Some(Value::Object(keys)) = rooms.get_mut(room.as_str()) {
        keys.remove("");
        if keys.is_empty() {
            rooms.remove(room.as_str());
        }
    }
    let raw = serde_json::value::to_raw_value(&data)
        .map_err(|e| CoreError::storage(format!("cannot save your packs: {e}")))?;
    client
        .account()
        .set_account_data_raw(
            GlobalAccountDataEventType::from(PACK_ROOMS),
            matrix_sdk::ruma::serde::Raw::from_json(raw),
        )
        .await
        .map_err(failed("cannot save your packs"))?;
    super::extras::forget_packs();
    Ok(())
}

/// The pack of `target`, with what the user may do with it.
pub(super) async fn editable(client: &Client, target: Target<'_>) -> Result<EditablePack, CoreError> {
    let pack = load(client, target).await?;
    let raw: super::extras::RawPack = serde_json::from_value(Value::Object(pack)).unwrap_or_default();
    match target {
        Target::Own => Ok(EditablePack {
            pack: super::extras::to_pack("user:im.ponies.user_emotes".to_owned(), "Your pack".to_owned(), raw),
            can_edit: true,
            used_everywhere: false,
        }),
        Target::Room(room) => {
            let own = client.user_id().map(ToOwned::to_owned);
            let can_edit = match (own, room.power_levels().await) {
                (Some(own), Ok(levels)) => levels.user_can_send_state(&own, StateEventType::from(ROOM_PACK)),
                _ => false,
            };
            let name = room
                .cached_display_name()
                .map_or_else(|| "This room".to_owned(), |n| n.to_string());
            Ok(EditablePack {
                pack: super::extras::to_pack(format!("{}:{ROOM_PACK}", room.room_id()), name, raw),
                can_edit,
                used_everywhere: uses(&rooms_used(client).await?, room.room_id()),
            })
        }
    }
}

/// The packs of rooms the user uses in every chat, with their room's id as the pack id.
pub(super) async fn used_everywhere(client: &Client) -> Result<Vec<ImagePack>, CoreError> {
    let data = rooms_used(client).await?;
    let rooms: Vec<String> = data
        .get("rooms")
        .and_then(Value::as_object)
        .map(|rooms| {
            rooms
                .iter()
                .filter(|(_, keys)| keys.get("").is_some())
                .map(|(room, _)| room.clone())
                .collect()
        })
        .unwrap_or_default();
    let mut packs = Vec::new();
    for room_id in rooms.into_iter().take(30) {
        let Ok(room_id) = RoomId::parse(&room_id) else {
            continue;
        };
        let Some(room) = client.get_room(&room_id) else {
            continue;
        };
        let mut pack = editable(client, Target::Room(&room)).await?.pack;
        pack.id = room_id.to_string();
        packs.push(pack);
    }
    Ok(packs)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shortcodes_are_clean_and_unique() {
        let mut images = Map::new();
        images.insert("party".into(), Value::Null);
        assert_eq!(shortcode(&images, ":party:", None), "party_2");
        assert_eq!(shortcode(&images, "party", Some("party")), "party");
        assert_eq!(shortcode(&images, "big wave!", None), "big_wave");
        assert_eq!(shortcode(&images, "  ", None), "image");
        assert_eq!(usage(true, false), serde_json::json!(["emoticon"]));
    }
}
