//! The room's whole state, for a running widget. The SDK's widget driver reads state from the
//! store, and with sliding sync the store holds only the few types matrix-sdk-ui asks for (name,
//! topic, power levels and the like, members lazily): a widget's own state (a whiteboard's, a
//! poll board's) and most members are missing, and widgets that wait for theirs never start.
//!
//! So when a widget opens, the room's state is fetched from the server (not in rooms of more than
//! [`super::MAX_FETCH_MEMBERS`] members) and kept current from the live sync while it runs, and
//! two of the driver's messages are completed from it on their way to the widget: the first
//! `update_state` after capabilities are negotiated (the state the widget may read), and replies
//! to its state reads (`read_events` with a `state_key`). Only events the widget's granted
//! capabilities cover are added, and only those the driver's own answer lacks.

use std::{
    collections::HashMap,
    sync::{
        Mutex, PoisonError,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

use serde_json::Value;
use tokio::sync::watch;

/// (type, state key).
type StateKey = (String, String);

/// How long the first answers wait for the fetch (it starts when the widget opens, well before).
const WAIT: Duration = Duration::from_secs(8);

pub(super) struct FullState {
    room_id: String,
    /// `None` until fetched, and if it couldn't be (the driver's answers then stand).
    events: Mutex<Option<HashMap<StateKey, Value>>>,
    /// Live events that came while the fetch was on its way (newer than what it brings).
    early: Mutex<Vec<Value>>,
    fetched: watch::Sender<bool>,
    /// The capabilities granted at the last negotiation.
    granted: Mutex<Vec<String>>,
    /// Whether the next `update_state` is the first after a negotiation.
    initial: AtomicBool,
}

impl FullState {
    pub(super) fn new(room_id: String) -> Self {
        Self {
            room_id,
            events: Mutex::new(None),
            early: Mutex::new(Vec::new()),
            fetched: watch::channel(false).0,
            granted: Mutex::new(Vec::new()),
            initial: AtomicBool::new(false),
        }
    }

    /// The fetch's result (`None`: not fetched, the driver's answers stand).
    pub(super) fn set_fetched(&self, events: Option<Vec<Value>>) {
        // Held throughout (as `update` holds it), so no live event slips in between.
        let mut slot = self.events.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(events) = events {
            let mut map = HashMap::new();
            let early = std::mem::take(&mut *self.early.lock().unwrap_or_else(PoisonError::into_inner));
            for event in events.into_iter().chain(early) {
                if let Some(key) = key_of(&event) {
                    map.insert(key, self.with_room(event));
                }
            }
            *slot = Some(map);
        }
        self.fetched.send_replace(true);
    }

    /// A state event from the live sync.
    pub(super) fn update(&self, event: Value) {
        let Some(key) = key_of(&event) else {
            return;
        };
        let mut events = self.events.lock().unwrap_or_else(PoisonError::into_inner);
        match events.as_mut() {
            Some(events) => {
                events.insert(key, self.with_room(event));
            }
            None if !*self.fetched.borrow() => self.early.lock().unwrap_or_else(PoisonError::into_inner).push(event),
            None => {}
        }
    }

    /// What the user granted at a negotiation: its state follows in the next `update_state`.
    pub(super) fn negotiated(&self, granted: &[String]) {
        *self.granted.lock().unwrap_or_else(PoisonError::into_inner) = granted.to_vec();
        self.initial.store(true, Ordering::SeqCst);
    }

    /// The driver's `message` for the widget, completed if it's one of the two this is for.
    pub(super) async fn complete(&self, message: String) -> String {
        let Ok(value) = serde_json::from_str::<Value>(&message) else {
            return message;
        };
        let kind = match kind_of(&value) {
            Some(Kind::Update) if self.initial.swap(false, Ordering::SeqCst) => Kind::Update,
            Some(Kind::Read) => Kind::Read,
            _ => return message,
        };
        let mut ready = self.fetched.subscribe();
        let _ = tokio::time::timeout(WAIT, ready.wait_for(|fetched| *fetched)).await;
        let granted = self.granted.lock().unwrap_or_else(PoisonError::into_inner).clone();
        let events = self.events.lock().unwrap_or_else(PoisonError::into_inner);
        let Some(events) = events.as_ref() else {
            return message;
        };
        filled(value, kind, events, &granted).unwrap_or(message)
    }

    fn with_room(&self, mut event: Value) -> Value {
        if let Value::Object(fields) = &mut event {
            fields.entry("room_id").or_insert_with(|| Value::String(self.room_id.clone()));
        }
        event
    }
}

#[derive(Clone, Copy, PartialEq, Debug)]
enum Kind {
    /// The driver pushing state (`update_state`, toWidget).
    Update,
    /// The driver's reply to a state read (`read_events` with a `state_key`).
    Read,
}

fn kind_of(message: &Value) -> Option<Kind> {
    let api = message.get("api").and_then(Value::as_str)?;
    let action = message.get("action").and_then(Value::as_str)?;
    match (api, action) {
        ("toWidget", "update_state") if message.get("response").is_none() => Some(Kind::Update),
        ("fromWidget", "org.matrix.msc2876.read_events")
            if message.pointer("/data/state_key").is_some() && message.pointer("/response/events").is_some() =>
        {
            Some(Kind::Read)
        }
        _ => None,
    }
}

fn key_of(event: &Value) -> Option<StateKey> {
    Some((
        event.get("type").and_then(Value::as_str)?.to_owned(),
        event.get("state_key").and_then(Value::as_str)?.to_owned(),
    ))
}

/// A granted capability to read state: its type, and its state key if it's for one only.
fn state_filter(capability: &str) -> Option<(&str, Option<&str>)> {
    let rest = capability.strip_prefix("org.matrix.msc2762.receive.state_event:")?;
    Some(match rest.split_once('#') {
        Some((kind, key)) => (kind, Some(key)),
        None => (rest, None),
    })
}

pub(super) fn granted_covers(granted: &[String], (kind, key): &StateKey) -> bool {
    granted
        .iter()
        .filter_map(|capability| state_filter(capability))
        .any(|(granted_kind, granted_key)| granted_kind == kind && granted_key.is_none_or(|k| k == key))
}

/// `message` with the events it lacks added; `None` if it's not as expected.
fn filled(mut message: Value, kind: Kind, events: &HashMap<StateKey, Value>, granted: &[String]) -> Option<String> {
    let wanted: Box<dyn Fn(&StateKey) -> bool + '_> = match kind {
        Kind::Update => Box::new(|key| granted_covers(granted, key)),
        Kind::Read => {
            let kind = message.pointer("/data/type").and_then(Value::as_str)?.to_owned();
            let state_key = message.pointer("/data/state_key")?.clone();
            Box::new(move |key: &StateKey| {
                key.0 == kind
                    && match &state_key {
                        Value::Bool(true) => true,
                        Value::String(wanted) => &key.1 == wanted,
                        _ => false,
                    }
                    && granted_covers(granted, key)
            })
        }
    };
    let list = match kind {
        Kind::Update => message.pointer_mut("/data/state")?,
        Kind::Read => message.pointer_mut("/response/events")?,
    }
    .as_array_mut()?;
    let present: Vec<StateKey> = list.iter().filter_map(key_of).collect();
    let mut missing: Vec<(&StateKey, &Value)> =
        events.iter().filter(|(key, _)| !present.contains(key) && wanted(key)).collect();
    // A stable order (by type, then state key).
    missing.sort_by(|a, b| a.0.cmp(b.0));
    list.extend(missing.into_iter().map(|(_, event)| event.clone()));
    Some(message.to_string())
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    fn server() -> HashMap<StateKey, Value> {
        let mut events = HashMap::new();
        for (kind, key) in [("net.nordeck.whiteboard", "board"), ("m.room.member", "@a:x"), ("m.room.member", "@b:x"), ("m.room.topic", "")] {
            events.insert((kind.to_owned(), key.to_owned()), json!({ "type": kind, "state_key": key, "content": {} }));
        }
        events
    }

    #[test]
    fn the_first_update_gets_what_the_widget_may_read() {
        let granted = vec![
            "org.matrix.msc2762.receive.state_event:net.nordeck.whiteboard".to_owned(),
            "org.matrix.msc2762.receive.state_event:m.room.member#@a:x".to_owned(),
        ];
        // The store had one member already.
        let update = json!({ "api": "toWidget", "action": "update_state", "requestId": "1", "widgetId": "w",
            "data": { "state": [ { "type": "m.room.member", "state_key": "@a:x", "content": { "store": true } } ] } });
        assert_eq!(kind_of(&update), Some(Kind::Update));
        let out: Value = serde_json::from_str(&filled(update, Kind::Update, &server(), &granted).unwrap()).unwrap();
        let state = out["data"]["state"].as_array().unwrap();
        let keys: Vec<(&str, &str)> = state.iter().map(|e| (e["type"].as_str().unwrap(), e["state_key"].as_str().unwrap())).collect();
        // The store's own kept; the whiteboard added; @b and the topic weren't granted.
        assert_eq!(keys, vec![("m.room.member", "@a:x"), ("net.nordeck.whiteboard", "board")]);
        assert_eq!(state[0]["content"]["store"], true);
    }

    #[test]
    fn state_reads_get_what_they_asked_for_and_may_have() {
        let granted = vec!["org.matrix.msc2762.receive.state_event:m.room.member".to_owned()];
        let read = json!({ "api": "fromWidget", "action": "org.matrix.msc2876.read_events", "requestId": "2", "widgetId": "w",
            "data": { "type": "m.room.member", "state_key": true }, "response": { "events": [] } });
        assert_eq!(kind_of(&read), Some(Kind::Read));
        let out: Value = serde_json::from_str(&filled(read, Kind::Read, &server(), &granted).unwrap()).unwrap();
        assert_eq!(out["response"]["events"].as_array().unwrap().len(), 2);
        // One key only.
        let one = json!({ "api": "fromWidget", "action": "org.matrix.msc2876.read_events",
            "data": { "type": "m.room.member", "state_key": "@b:x" }, "response": { "events": [] } });
        let out: Value = serde_json::from_str(&filled(one, Kind::Read, &server(), &granted).unwrap()).unwrap();
        assert_eq!(out["response"]["events"][0]["state_key"], "@b:x");
        // Not granted: nothing added. A refused read (an error, no events) isn't touched.
        let topic = json!({ "api": "fromWidget", "action": "org.matrix.msc2876.read_events",
            "data": { "type": "m.room.topic", "state_key": "" }, "response": { "events": [] } });
        let out: Value = serde_json::from_str(&filled(topic, Kind::Read, &server(), &granted).unwrap()).unwrap();
        assert!(out["response"]["events"].as_array().unwrap().is_empty());
        let refused = json!({ "api": "fromWidget", "action": "org.matrix.msc2876.read_events",
            "data": { "type": "m.room.topic", "state_key": "" }, "response": { "error": { "message": "no" } } });
        assert_eq!(kind_of(&refused), None);
    }
}
