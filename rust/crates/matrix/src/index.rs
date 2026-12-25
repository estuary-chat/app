//! A full-text index of the account's Matrix messages: `search.db` in the account directory.
//!
//! matrix-sdk keeps events in its own encrypted store. This index holds a plaintext copy of what is
//! worth searching (message text, media captions, file names) so FTS5 can search it. It is fed
//! from the SDK's event cache: whenever a room's cached events change (new messages from sync,
//! older ones loaded by scrolling back, messages decrypted once their keys arrive, edits,
//! redactions), the room's loaded events are indexed again. Rows that didn't change aren't
//! rewritten. Message text is never logged.
//!
//! Only messages that reached the event cache are indexed: everything received since this index
//! exists, plus the history that was loaded (the latest messages of every room at first start,
//! older ones as they are scrolled back to).

use std::{
    collections::{HashMap, HashSet},
    path::PathBuf,
    time::Duration,
};

use matrix_sdk::{
    Client, Room,
    deserialized_responses::TimelineEvent,
    ruma::{
        OwnedEventId, OwnedRoomId, OwnedUserId, UserId,
        events::{
            AnySyncMessageLikeEvent, AnySyncTimelineEvent, SyncMessageLikeEvent,
            room::message::{MessageType, Relation, sanitize::remove_plain_reply_fallback},
        },
    },
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Deserialize;
use tokio::sync::broadcast::error::{RecvError, TryRecvError};
use tracing::{info, warn};

use estuary_base::{
    error::CoreError,
    search::{self, MessageMatch, MessageQuery},
    store::Database,
};

pub(super) const SEARCH_DB: &str = "search.db";

const MIGRATIONS: &[&str] = &[r"
    CREATE TABLE messages (
        id INTEGER PRIMARY KEY,
        room_id TEXT NOT NULL,
        event_id TEXT NOT NULL,
        sender TEXT NOT NULL,
        sender_name TEXT,
        is_own INTEGER NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        -- The searchable text; an edit's text once edited.
        body TEXT NOT NULL,
        -- When the edit whose text `body` holds was sent; NULL if not edited.
        edited_ms INTEGER,
        UNIQUE (room_id, event_id)
    );
    CREATE INDEX messages_by_time ON messages (timestamp_ms);
    -- The tokenizer must match `search::TOKENIZER`.
    CREATE VIRTUAL TABLE messages_fts USING fts5(
        body, content = 'messages', content_rowid = 'id',
        tokenize = 'unicode61 remove_diacritics 2'
    );
    CREATE TRIGGER messages_fts_insert AFTER INSERT ON messages BEGIN
        INSERT INTO messages_fts (rowid, body) VALUES (new.id, new.body);
    END;
    CREATE TRIGGER messages_fts_delete AFTER DELETE ON messages BEGIN
        INSERT INTO messages_fts (messages_fts, rowid, body) VALUES ('delete', old.id, old.body);
    END;
    CREATE TRIGGER messages_fts_update AFTER UPDATE OF body ON messages BEGIN
        INSERT INTO messages_fts (messages_fts, rowid, body) VALUES ('delete', old.id, old.body);
        INSERT INTO messages_fts (rowid, body) VALUES (new.id, new.body);
    END;
    CREATE TABLE meta (
        key TEXT PRIMARY KEY NOT NULL,
        value TEXT NOT NULL
    );
"];

/// Set once every room's cached events have been indexed after the index was created.
const META_BACKFILLED: &str = "backfilled";
const META_NOTIFIED: &str = "notified_until";

/// Collects event cache updates for a moment, so a busy room is indexed once per batch.
const BATCH_DELAY: Duration = Duration::from_secs(1);

/// What one cached event means for the index.
#[derive(Debug, Clone, PartialEq)]
enum Change {
    /// A message with searchable text.
    Message {
        event_id: OwnedEventId,
        sender: OwnedUserId,
        timestamp_ms: i64,
        body: String,
    },
    /// An edit giving `target` a new text.
    Edit {
        target: OwnedEventId,
        sender: OwnedUserId,
        timestamp_ms: i64,
        body: String,
    },
    /// `target` was redacted (or the redaction itself).
    Remove { target: OwnedEventId },
}

impl Change {
    fn sender(&self) -> Option<&OwnedUserId> {
        match self {
            Self::Message { sender, .. } | Self::Edit { sender, .. } => Some(sender),
            Self::Remove { .. } => None,
        }
    }
}

#[derive(Clone)]
pub(super) struct MessageIndex {
    db: Database,
}

impl MessageIndex {
    pub(super) async fn open(path: PathBuf) -> Result<Self, CoreError> {
        Ok(Self {
            db: Database::open(path, MIGRATIONS).await?,
        })
    }

    pub(super) async fn search(&self, query: MessageQuery) -> Result<Vec<MessageMatch>, CoreError> {
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(&format!(
                    "SELECT m.room_id, m.event_id, m.sender, m.sender_name, m.is_own,
                            m.timestamp_ms, {}
                     FROM messages_fts JOIN messages m ON m.id = messages_fts.rowid
                     WHERE messages_fts MATCH ?1 AND m.timestamp_ms < ?2
                       AND (?4 IS NULL OR m.room_id = ?4)
                     ORDER BY m.timestamp_ms DESC, m.id DESC LIMIT ?3",
                    search::snippet_sql("messages_fts")
                ))?;
                stmt.query_map(
                    params![
                        query.expression,
                        query.before_ms.unwrap_or(i64::MAX),
                        query.limit,
                        query.chat_id
                    ],
                    |row| {
                        let sender: String = row.get(2)?;
                        let is_own: bool = row.get(4)?;
                        let sender_name = (!is_own).then(|| {
                            row.get::<_, Option<String>>(3)
                                .ok()
                                .flatten()
                                .unwrap_or_else(|| localpart(&sender))
                        });
                        Ok(MessageMatch {
                            chat_id: row.get(0)?,
                            event_id: row.get(1)?,
                            sender_id: sender,
                            sender_name,
                            is_own,
                            timestamp_ms: row.get(5)?,
                            snippet: search::snippet_spans(&row.get::<_, String>(6)?),
                        })
                    },
                )?
                .collect()
            })
            .await
    }

    /// Indexes the events of `room` that the event cache holds.
    async fn index_room(&self, client: &Client, room: &Room) -> Result<(), CoreError> {
        let Some(event_cache) = client.event_cache() else {
            return Ok(());
        };
        let (cache, _drop_handles) = event_cache
            .room(room.room_id())
            .await
            .map_err(|e| CoreError::storage(format!("event cache unavailable: {e}")))?;
        let events = cache
            .events()
            .await
            .map_err(|e| CoreError::storage(format!("event cache unavailable: {e}")))?;
        let changes = changes(&events);
        if changes.is_empty() {
            return Ok(());
        }

        // Skip what is already indexed as it is, so a busy room costs one read per batch.
        let room_id = room.room_id().to_owned();
        let changes = self.unindexed(room_id.clone(), changes).await?;
        if changes.is_empty() {
            return Ok(());
        }
        let mut names: HashMap<OwnedUserId, Option<String>> = HashMap::new();
        for sender in changes.iter().filter_map(Change::sender) {
            if !names.contains_key(sender) {
                let name = match room.get_member_no_sync(sender).await {
                    Ok(Some(member)) => member.display_name().map(ToOwned::to_owned),
                    _ => None,
                };
                names.insert(sender.clone(), name);
            }
        }
        let own = room.own_user_id().to_owned();
        self.db
            .call(move |conn| apply(conn, &room_id, &own, &changes, &names))
            .await
    }

    /// Drops the changes the index already reflects.
    async fn unindexed(
        &self,
        room_id: OwnedRoomId,
        changes: Vec<Change>,
    ) -> Result<Vec<Change>, CoreError> {
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT timestamp_ms, body, edited_ms FROM messages
                     WHERE room_id = ?1 AND event_id = ?2",
                )?;
                let mut keep = Vec::with_capacity(changes.len());
                for change in changes {
                    let target = match &change {
                        Change::Message { event_id, .. } => event_id,
                        Change::Edit { target, .. } | Change::Remove { target } => target,
                    };
                    let row: Option<(i64, String, Option<i64>)> = stmt
                        .query_row(params![room_id.as_str(), target.as_str()], |r| {
                            Ok((r.get(0)?, r.get(1)?, r.get(2)?))
                        })
                        .optional()?;
                    let indexed = match (&change, row) {
                        (Change::Remove { .. }, row) => row.is_none(),
                        (Change::Message { .. } | Change::Edit { .. }, None) => false,
                        (
                            Change::Message {
                                timestamp_ms, body, ..
                            },
                            Some((ts, text, edited)),
                        ) => ts == *timestamp_ms && (edited.is_some() || text == *body),
                        (Change::Edit { timestamp_ms, .. }, Some((_, _, edited))) => {
                            edited.is_some_and(|edited| edited >= *timestamp_ms)
                        }
                    };
                    if !indexed {
                        keep.push(change);
                    }
                }
                Ok(keep)
            })
            .await
    }

    /// The newest message looked at for notifications (see `notify`).
    pub(super) async fn notified_until(&self) -> Result<Option<u64>, CoreError> {
        self.db
            .call(|conn| {
                conn.query_row(
                    "SELECT value FROM meta WHERE key = ?1",
                    [META_NOTIFIED],
                    |row| row.get::<_, String>(0),
                )
                .optional()
            })
            .await
            .map(|value| value.and_then(|v| v.parse().ok()))
    }

    pub(super) async fn set_notified_until(&self, ms: u64) -> Result<(), CoreError> {
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT OR REPLACE INTO meta (key, value) VALUES (?1, ?2)",
                    params![META_NOTIFIED, ms.to_string()],
                )
            })
            .await
            .map(drop)
    }

    async fn backfilled(&self) -> Result<bool, CoreError> {
        self.db
            .call(|conn| {
                conn.query_row(
                    "SELECT 1 FROM meta WHERE key = ?1",
                    [META_BACKFILLED],
                    |_| Ok(()),
                )
                .optional()
            })
            .await
            .map(|row| row.is_some())
    }

    /// A setting kept with the index (e.g. the account's privacy choices).
    pub(super) async fn meta(&self, key: &'static str) -> Result<Option<String>, CoreError> {
        self.db
            .call(move |conn| {
                conn.query_row("SELECT value FROM meta WHERE key = ?1", [key], |row| {
                    row.get::<_, String>(0)
                })
                .optional()
            })
            .await
    }

    pub(super) async fn set_meta(&self, key: &'static str, value: String) -> Result<(), CoreError> {
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT OR REPLACE INTO meta (key, value) VALUES (?1, ?2)",
                    params![key, value],
                )
            })
            .await
            .map(drop)
    }

    async fn set_backfilled(&self) -> Result<(), CoreError> {
        self.db
            .call(|conn| {
                conn.execute(
                    "INSERT OR REPLACE INTO meta (key, value) VALUES (?1, '1')",
                    [META_BACKFILLED],
                )
            })
            .await
            .map(drop)
    }
}

fn apply(
    conn: &mut Connection,
    room_id: &OwnedRoomId,
    own: &UserId,
    changes: &[Change],
    names: &HashMap<OwnedUserId, Option<String>>,
) -> rusqlite::Result<()> {
    let tx = conn.transaction()?;
    {
        // An edit can arrive before the message it edits (e.g. when scrolling back): it then
        // creates the row, which the message fills in later without undoing the edit.
        let mut message = tx.prepare_cached(
            "INSERT INTO messages (room_id, event_id, sender, sender_name, is_own, timestamp_ms,
                 body)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT (room_id, event_id) DO UPDATE SET
                 sender_name = COALESCE(excluded.sender_name, messages.sender_name),
                 timestamp_ms = excluded.timestamp_ms,
                 body = CASE WHEN messages.edited_ms IS NULL THEN excluded.body
                             ELSE messages.body END
             WHERE messages.timestamp_ms != excluded.timestamp_ms
                OR (messages.edited_ms IS NULL AND messages.body != excluded.body)",
        )?;
        let mut edit = tx.prepare_cached(
            "INSERT INTO messages (room_id, event_id, sender, sender_name, is_own, timestamp_ms,
                 body, edited_ms)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?6)
             ON CONFLICT (room_id, event_id) DO UPDATE SET
                 body = excluded.body,
                 edited_ms = excluded.edited_ms
             WHERE messages.sender = excluded.sender
               AND (messages.edited_ms IS NULL OR messages.edited_ms < excluded.edited_ms)",
        )?;
        let mut remove =
            tx.prepare_cached("DELETE FROM messages WHERE room_id = ?1 AND event_id = ?2")?;
        for change in changes {
            match change {
                Change::Message {
                    event_id,
                    sender,
                    timestamp_ms,
                    body,
                } => {
                    message.execute(params![
                        room_id.as_str(),
                        event_id.as_str(),
                        sender.as_str(),
                        names.get(sender).cloned().flatten(),
                        **sender == *own,
                        timestamp_ms,
                        body,
                    ])?;
                }
                Change::Edit {
                    target,
                    sender,
                    timestamp_ms,
                    body,
                } => {
                    edit.execute(params![
                        room_id.as_str(),
                        target.as_str(),
                        sender.as_str(),
                        names.get(sender).cloned().flatten(),
                        **sender == *own,
                        timestamp_ms,
                        body,
                    ])?;
                }
                Change::Remove { target } => {
                    remove.execute(params![room_id.as_str(), target.as_str()])?;
                }
            }
        }
    }
    tx.commit()
}

/// What `events` mean for the index. A redaction wins over everything else about its target, so
/// an edit seen next to it doesn't bring the message back.
fn changes(events: &[TimelineEvent]) -> Vec<Change> {
    let mut changes: Vec<Change> = events.iter().filter_map(change).collect();
    let removed: HashSet<OwnedEventId> = changes
        .iter()
        .filter_map(|c| match c {
            Change::Remove { target } => Some(target.clone()),
            _ => None,
        })
        .collect();
    changes.retain(|c| match c {
        Change::Message { event_id, .. } => !removed.contains(event_id),
        Change::Edit { target, .. } => !removed.contains(target),
        Change::Remove { .. } => true,
    });
    changes
}

/// What `event` means for the index, if anything.
fn change(event: &TimelineEvent) -> Option<Change> {
    let raw = event.raw();
    // Most events are neither; skip them without deserializing everything.
    let kind: String = raw.get_field("type").ok()??;
    match kind.as_str() {
        "m.room.message" => {}
        "m.room.redaction" => {
            return redaction_target(event).map(|target| Change::Remove { target });
        }
        _ => return None,
    }
    let AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::RoomMessage(message)) =
        raw.deserialize().ok()?
    else {
        return None;
    };
    let message = match message {
        SyncMessageLikeEvent::Original(message) => message,
        SyncMessageLikeEvent::Redacted(redacted) => {
            return Some(Change::Remove {
                target: redacted.event_id,
            });
        }
    };
    let timestamp_ms = i64::from(message.origin_server_ts.get());
    match message.content.relates_to {
        Some(Relation::Replacement(replacement)) => Some(Change::Edit {
            target: replacement.event_id,
            sender: message.sender,
            timestamp_ms,
            body: searchable_text(&replacement.new_content.msgtype)?,
        }),
        _ => Some(Change::Message {
            event_id: message.event_id,
            sender: message.sender,
            timestamp_ms,
            body: searchable_text(&message.content.msgtype)?,
        }),
    }
}

/// The event a redaction redacts: `content.redacts` since room version 11, top-level before.
fn redaction_target(event: &TimelineEvent) -> Option<OwnedEventId> {
    #[derive(Deserialize)]
    struct Redaction {
        redacts: Option<OwnedEventId>,
        #[serde(default)]
        content: RedactionContent,
    }
    #[derive(Default, Deserialize)]
    struct RedactionContent {
        redacts: Option<OwnedEventId>,
    }
    let redaction: Redaction = event.raw().deserialize_as_unchecked().ok()?;
    redaction.content.redacts.or(redaction.redacts)
}

/// The text worth searching in a message: its body, a media caption, a file's name.
fn searchable_text(msgtype: &MessageType) -> Option<String> {
    let text = match msgtype {
        MessageType::Text(c) => &c.body,
        MessageType::Emote(c) => &c.body,
        MessageType::Notice(c) => &c.body,
        MessageType::ServerNotice(c) => &c.body,
        MessageType::Image(c) => c.caption()?,
        MessageType::Video(c) => c.caption()?,
        MessageType::Audio(c) => c.caption()?,
        MessageType::File(c) => c.caption().unwrap_or(c.filename()),
        _ => return None,
    };
    // Replies from older clients quote the message they answer; don't index the quote.
    let text = remove_plain_reply_fallback(text).trim();
    (!text.is_empty()).then(|| text.to_owned())
}

fn localpart(user_id: &str) -> String {
    UserId::parse(user_id).map_or_else(|_| user_id.to_owned(), |id| id.localpart().to_owned())
}

/// Keeps the index up to date with the event cache until the client is dropped. On first run,
/// indexes what every joined room has cached.
pub(super) async fn run(client: Client, index: MessageIndex) {
    let Some(event_cache) = client.event_cache() else {
        warn!("no event cache; Matrix messages won't be searchable");
        return;
    };
    let mut updates = event_cache.subscribe_to_room_generic_updates();

    let mut dirty: HashSet<OwnedRoomId> = HashSet::new();
    match index.backfilled().await {
        Ok(false) => {
            dirty.extend(client.joined_rooms().iter().map(|r| r.room_id().to_owned()));
            info!(
                rooms = dirty.len(),
                "indexing cached Matrix messages for search"
            );
            index_rooms(&client, &index, &mut dirty).await;
            if let Err(e) = index.set_backfilled().await {
                warn!("cannot update the message index: {e}");
            }
        }
        Ok(true) => {}
        Err(e) => warn!("cannot read the message index: {e}"),
    }

    loop {
        match updates.recv().await {
            Ok(update) => {
                dirty.insert(update.room_id);
            }
            Err(RecvError::Lagged(_)) => all_rooms(&client, &mut dirty),
            Err(RecvError::Closed) => return,
        }
        tokio::time::sleep(BATCH_DELAY).await;
        loop {
            match updates.try_recv() {
                Ok(update) => {
                    dirty.insert(update.room_id);
                }
                Err(TryRecvError::Lagged(_)) => all_rooms(&client, &mut dirty),
                Err(TryRecvError::Empty) => break,
                Err(TryRecvError::Closed) => return,
            }
        }
        index_rooms(&client, &index, &mut dirty).await;
    }
}

/// Updates were missed: go through every room.
pub(super) fn all_rooms(client: &Client, dirty: &mut HashSet<OwnedRoomId>) {
    dirty.extend(client.joined_rooms().iter().map(|r| r.room_id().to_owned()));
}

async fn index_rooms(client: &Client, index: &MessageIndex, dirty: &mut HashSet<OwnedRoomId>) {
    for room_id in dirty.drain() {
        let Some(room) = client.get_room(&room_id) else {
            continue;
        };
        if let Err(e) = index.index_room(client, &room).await {
            warn!(%room_id, "cannot index messages: {e}");
        }
    }
}

#[cfg(test)]
mod tests {
    use matrix_sdk::ruma::{
        events::AnySyncTimelineEvent, owned_event_id, owned_room_id, owned_user_id, serde::Raw,
    };
    use serde_json::json;

    use super::*;

    fn event(json: serde_json::Value) -> TimelineEvent {
        TimelineEvent::from_plaintext(Raw::<AnySyncTimelineEvent>::from_json(
            serde_json::value::to_raw_value(&json).unwrap(),
        ))
    }

    fn message(id: &str, ts: u64, content: serde_json::Value) -> TimelineEvent {
        event(json!({
            "type": "m.room.message",
            "event_id": id,
            "sender": "@alice:example.org",
            "origin_server_ts": ts,
            "content": content,
        }))
    }

    async fn index(name: &str) -> MessageIndex {
        let path =
            std::env::temp_dir().join(format!("estuary-mx-{name}-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        MessageIndex::open(path).await.unwrap()
    }

    async fn find(index: &MessageIndex, text: &str) -> Vec<(String, String)> {
        index
            .search(MessageQuery {
                chat_id: None,
                expression: search::match_expression(text).unwrap(),
                before_ms: None,
                limit: 10,
                words: Vec::new(),
            })
            .await
            .unwrap()
            .into_iter()
            .map(|m| {
                let text: String = m.snippet.into_iter().map(|s| s.text).collect();
                (m.event_id, text)
            })
            .collect()
    }

    /// What indexing a room does with these events.
    async fn feed(index: &MessageIndex, events: &[TimelineEvent]) {
        let room_id = owned_room_id!("!room:example.org");
        let changes = index
            .unindexed(room_id.clone(), changes(events))
            .await
            .unwrap();
        let names = HashMap::from([(owned_user_id!("@alice:example.org"), Some("Alice".into()))]);
        let own = owned_user_id!("@me:example.org");
        index
            .db
            .call(move |conn| apply(conn, &room_id, &own, &changes, &names))
            .await
            .unwrap();
    }

    #[test]
    fn reads_text_captions_and_file_names() {
        let text = |content| {
            change(&message("$a", 1, content)).map(|c| match c {
                Change::Message { body, .. } => body,
                other => panic!("{other:?}"),
            })
        };
        assert_eq!(
            text(json!({"msgtype": "m.text", "body": "> <@bob:x> quoted\n\nreply"})),
            Some("reply".into())
        );
        assert_eq!(
            text(json!({"msgtype": "m.image", "body": "IMG_1.jpg", "url": "mxc://x/y"})),
            None
        );
        assert_eq!(
            text(
                json!({"msgtype": "m.image", "body": "sunset!", "filename": "IMG_1.jpg",
                        "url": "mxc://x/y"})
            ),
            Some("sunset!".into())
        );
        assert_eq!(
            text(json!({"msgtype": "m.file", "body": "report.pdf", "url": "mxc://x/y"})),
            Some("report.pdf".into())
        );
        let redaction = event(json!({
            "type": "m.room.redaction", "event_id": "$r", "sender": "@alice:example.org",
            "origin_server_ts": 5, "content": {"redacts": "$a"},
        }));
        assert_eq!(
            change(&redaction),
            Some(Change::Remove {
                target: owned_event_id!("$a")
            })
        );
    }

    #[tokio::test]
    async fn indexes_edits_and_redactions() {
        let index = index("edits").await;
        let original = message(
            "$a",
            10,
            json!({"msgtype": "m.text", "body": "lunch at noon"}),
        );
        let edit = message(
            "$e",
            20,
            json!({
                "msgtype": "m.text",
                "body": "* lunch at one",
                "m.new_content": {"msgtype": "m.text", "body": "lunch at one"},
                "m.relates_to": {"rel_type": "m.replace", "event_id": "$a"},
            }),
        );
        // The edit is seen before the message it edits; then both, again and again.
        feed(&index, std::slice::from_ref(&edit)).await;
        feed(&index, &[original.clone(), edit.clone()]).await;
        feed(&index, &[original.clone(), edit.clone()]).await;
        assert_eq!(
            find(&index, "lunch").await,
            [("$a".into(), "lunch at one".into())]
        );
        assert!(find(&index, "noon").await.is_empty());
        let hit = index
            .search(MessageQuery {
                chat_id: None,
                expression: search::match_expression("one").unwrap(),
                before_ms: None,
                limit: 10,
                words: Vec::new(),
            })
            .await
            .unwrap()
            .remove(0);
        assert_eq!(hit.timestamp_ms, 10);
        assert_eq!(hit.sender_name.as_deref(), Some("Alice"));

        let redaction = event(json!({
            "type": "m.room.redaction", "event_id": "$r", "sender": "@alice:example.org",
            "origin_server_ts": 30, "redacts": "$a", "content": {},
        }));
        feed(&index, &[original, edit.clone(), redaction.clone()]).await;
        assert!(find(&index, "lunch").await.is_empty());
        // Later the cache holds the redacted message; the edit must not bring it back.
        let redacted = event(json!({
            "type": "m.room.message", "event_id": "$a", "sender": "@alice:example.org",
            "origin_server_ts": 10, "content": {},
            "unsigned": {"redacted_because": {
                "type": "m.room.redaction", "event_id": "$r", "sender": "@alice:example.org",
                "origin_server_ts": 30, "redacts": "$a", "content": {},
            }},
        }));
        feed(&index, &[redacted, edit, redaction]).await;
        assert!(find(&index, "lunch").await.is_empty());
    }
}
