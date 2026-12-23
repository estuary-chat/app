//! Reading a room's history for widgets where matrix-sdk's driver can't:
//!
//! - **Relations** (MSC3869, `read_relations`): the driver lacks the action, and Neoboard loads its
//!   boards with it (a board's snapshots relate to the board, their pieces to the snapshot).
//! - **Events in encrypted rooms** (`read_events` without a state key): the driver asks the server
//!   for events of the type, which in an encrypted room sees only `m.room.encrypted`, so it finds
//!   none. Here encrypted events are fetched and filtered once decrypted, as Element Web's client
//!   does.
//!
//! Widgets get only what they were granted to receive. Contents are never logged.

use matrix_sdk::{
    Room,
    deserialized_responses::TimelineEvent,
    room::{IncludeRelations, MessagesOptions, RelationsOptions},
    ruma::{OwnedEventId, UInt, api::Direction},
};
use serde_json::{Value, json};

use super::{READ_LIMIT, full_state::granted_covers};

/// MSC3869's action.
pub(super) const READ_RELATIONS: &str = "org.matrix.msc3869.read_relations";

/// The type of an encrypted event, all the server sees of one.
const ENCRYPTED: &str = "m.room.encrypted";

/// As many events as the driver reads when a widget gives no limit.
const DEFAULT_LIMIT: u64 = 50;

/// A response's `data`, or the error message for the widget.
pub(super) type Answer = Result<Value, String>;

/// Answers a `read_relations` request (its `data`).
pub(super) async fn read_relations(room: &Room, granted: &[String], encrypted: bool, data: &Value) -> Answer {
    let event_id = data
        .get("event_id")
        .and_then(Value::as_str)
        .ok_or_else(|| "Invalid request - missing event ID".to_owned())?;
    let event_id = OwnedEventId::try_from(event_id).map_err(|_| "Invalid request - invalid event ID".to_owned())?;
    if let Some(other) = data.get("room_id").and_then(Value::as_str)
        && other != room.room_id().as_str()
    {
        return Err(format!("Unable to access room timeline: {other}"));
    }
    let limit = match data.get("limit") {
        None | Some(Value::Null) => None,
        Some(limit) => match limit.as_f64() {
            Some(n) if n >= 0.0 => UInt::new(n.min(READ_LIMIT as f64) as u64),
            _ => return Err("Invalid request - limit out of range".to_owned()),
        },
    };
    let rel_type = data.get("rel_type").and_then(Value::as_str);
    let event_type = data.get("event_type").and_then(Value::as_str);
    // In an encrypted room the server knows the events' outer type only: filtered once decrypted.
    let fetched_type = event_type.map(|kind| if encrypted { ENCRYPTED } else { kind });
    let options = RelationsOptions {
        from: data.get("from").and_then(Value::as_str).map(str::to_owned),
        dir: match data.get("direction").and_then(Value::as_str) {
            Some("f") => Direction::Forward,
            _ => Direction::Backward,
        },
        limit,
        include_relations: match (rel_type, fetched_type) {
            (Some(relation), Some(kind)) => IncludeRelations::RelationsOfTypeAndEventType(relation.into(), kind.into()),
            (Some(relation), None) => IncludeRelations::RelationsOfType(relation.into()),
            (None, _) => IncludeRelations::AllRelations,
        },
        recurse: false,
    };
    let relations = room
        .relations(event_id, options)
        .await
        .map_err(|_| "Unexpected error while reading relations".to_owned())?;
    let chunk: Vec<Value> = relations
        .chunk
        .iter()
        .filter_map(|event| readable(room, event, granted))
        .filter(|event| event_type.is_none_or(|kind| type_of(event) == Some(kind)))
        .collect();
    let mut response = json!({ "chunk": chunk });
    if let Some(next) = relations.next_batch_token {
        response["next_batch"] = json!(next);
    }
    if let Some(previous) = relations.prev_batch_token {
        response["prev_batch"] = json!(previous);
    }
    Ok(response)
}

/// Answers a `read_events` request (its `data`) for events, not state, in an encrypted room: the
/// newest page of encrypted events (and any sent in the clear), those of the type once decrypted.
pub(super) async fn read_encrypted_events(room: &Room, granted: &[String], data: &Value) -> Answer {
    let kind = data
        .get("type")
        .and_then(Value::as_str)
        .ok_or_else(|| "Invalid request - missing event type".to_owned())?;
    if !may_receive_some(granted, kind) {
        return Err("Not allowed to read message like event".to_owned());
    }
    let msgtype = data.get("msgtype").and_then(Value::as_str);
    let limit = data.get("limit").and_then(Value::as_u64).unwrap_or(DEFAULT_LIMIT);
    let mut options = MessagesOptions::backward();
    options.limit = UInt::new(READ_LIMIT).unwrap_or_default();
    options.filter.types = Some(vec![ENCRYPTED.to_owned(), kind.to_owned()]);
    let messages = room
        .messages(options)
        .await
        .map_err(|_| "Unexpected error while reading events".to_owned())?;
    let events: Vec<Value> = messages
        .chunk
        .iter()
        .filter_map(|event| readable(room, event, granted))
        .filter(|event| {
            type_of(event) == Some(kind)
                && msgtype.is_none_or(|wanted| event.pointer("/content/msgtype").and_then(Value::as_str) == Some(wanted))
        })
        .take(usize::try_from(limit).unwrap_or(usize::MAX))
        .collect();
    Ok(json!({ "events": events }))
}

/// Whether a `read_events` request (its `data`) is for events rather than state.
pub(super) fn reads_events(data: &Value) -> bool {
    data.get("state_key").is_none_or(Value::is_null)
}

fn type_of(event: &Value) -> Option<&str> {
    event.get("type").and_then(Value::as_str)
}

/// The event as the widget gets it (decrypted, with its room), if it may receive it.
fn readable(room: &Room, event: &TimelineEvent, granted: &[String]) -> Option<Value> {
    let mut event: Value = event.raw().deserialize_as_unchecked().ok()?;
    if event.get("room_id").is_none() {
        event["room_id"] = json!(room.room_id().as_str());
    }
    may_receive(granted, &event).then_some(event)
}

/// Whether a widget granted `granted` may receive `event` (the widget API's capabilities:
/// `…receive.event:<type>`, or for messages `…:m.room.message#<msgtype>`; state by type and key).
fn may_receive(granted: &[String], event: &Value) -> bool {
    let Some(kind) = type_of(event) else {
        return false;
    };
    if let Some(key) = event.get("state_key").and_then(Value::as_str) {
        return granted_covers(granted, &(kind.to_owned(), key.to_owned()));
    }
    let msgtype = event.pointer("/content/msgtype").and_then(Value::as_str);
    event_filters(granted).any(|filter| match filter.split_once('#') {
        Some((granted_kind, granted_msgtype)) => {
            granted_kind == kind && kind == "m.room.message" && msgtype == Some(granted_msgtype)
        }
        None => filter == kind,
    })
}

/// Whether some events of type `kind` may be received (any message type).
fn may_receive_some(granted: &[String], kind: &str) -> bool {
    event_filters(granted).any(|filter| filter.split('#').next() == Some(kind))
}

/// The granted capabilities to receive events (not state): what follows the prefix.
fn event_filters(granted: &[String]) -> impl Iterator<Item = &str> {
    granted
        .iter()
        .filter_map(|capability| capability.strip_prefix("org.matrix.msc2762.receive.event:"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_granted_events_are_read() {
        let granted = vec![
            "org.matrix.msc2762.receive.event:net.nordeck.whiteboard.document.chunk".to_owned(),
            "org.matrix.msc2762.receive.event:m.room.message#m.text".to_owned(),
            "org.matrix.msc2762.receive.state_event:net.nordeck.whiteboard".to_owned(),
        ];
        let event = |kind: &str, extra: Value| {
            let mut event = json!({ "type": kind, "content": {} });
            if let (Value::Object(event), Value::Object(extra)) = (&mut event, extra) {
                event.extend(extra);
            }
            event
        };
        assert!(may_receive(&granted, &event("net.nordeck.whiteboard.document.chunk", json!({}))));
        assert!(!may_receive(&granted, &event("net.nordeck.whiteboard.document.snapshot", json!({}))));
        assert!(may_receive(&granted, &event("m.room.message", json!({ "content": { "msgtype": "m.text" } }))));
        assert!(!may_receive(&granted, &event("m.room.message", json!({ "content": { "msgtype": "m.image" } }))));
        assert!(may_receive(&granted, &event("net.nordeck.whiteboard", json!({ "state_key": "board" }))));
        // A state event is not an event the widget may receive, nor the other way round.
        assert!(!may_receive(&granted, &event("net.nordeck.whiteboard.document.chunk", json!({ "state_key": "" }))));
        assert!(may_receive_some(&granted, "m.room.message"));
        assert!(!may_receive_some(&granted, "net.nordeck.whiteboard"));
        assert!(reads_events(&json!({ "type": "x" })));
        assert!(!reads_events(&json!({ "type": "x", "state_key": true })));
    }
}
