//! WhatsApp message persistence. whatsapp-rust keeps only session and crypto state (no message
//! history), so chats, messages and contact names live in our own database, `messages.db` in the
//! account directory.
//!
//! **Identities.** WhatsApp addresses a person by phone number (`…@s.whatsapp.net`) or by LID
//! (`…@lid`), and the same person shows up under both. Every form we see is recorded in
//! `identities` and mapped to one stable id: the first form we saw, the phone number when known.
//! Chats with a person, message senders and contacts all use that id, so one person is one chat.
//! If two ids turn out to be the same person (a mapping learned late), they are merged.
//!
//! Every write notifies [`MessageStore::changes`] with the affected chat, which drives the chat
//! list and open timelines.

use std::sync::Arc;

use rusqlite::{Connection, OptionalExtension, Row, Transaction, params};
use serde::{Deserialize, Serialize};
use tokio::sync::broadcast;

use estuary_base::{
    error::CoreError,
    search::{self, MessageQuery},
    store::Database,
};

// One schema for a fresh 0.1 install. From here on migrations are append-only: add a new entry
// at the end, never edit or insert before an existing one (stores past it would skip it).
const MIGRATIONS: &[&str] = &[
    r"
    CREATE TABLE identities (
        -- A JID form (phone number or LID, no device).
        wire TEXT PRIMARY KEY NOT NULL,
        -- The stable id it maps to.
        id TEXT NOT NULL
    );
    CREATE INDEX identities_by_id ON identities (id);
    CREATE TABLE chats (
        -- An identity id (direct chats) or a group JID.
        jid TEXT PRIMARY KEY NOT NULL,
        -- Group subject; direct chats take their name from contacts.
        name TEXT,
        is_group INTEGER NOT NULL,
        last_activity_ms INTEGER,
        unread_count INTEGER NOT NULL DEFAULT 0,
        -- Pinned (favourite) and archived (low priority), as on the phone.
        pinned INTEGER NOT NULL DEFAULT 0,
        archived INTEGER NOT NULL DEFAULT 0,
        -- The community a group belongs to.
        parent TEXT,
        -- Marked unread by the user (here or on the phone).
        marked_unread INTEGER NOT NULL DEFAULT 0
    );
    CREATE TABLE communities (
        jid TEXT PRIMARY KEY NOT NULL,
        name TEXT,
        member_count INTEGER
    );
    CREATE TABLE messages (
        chat TEXT NOT NULL,
        id TEXT NOT NULL,
        -- Identity id of the sender (our own for our messages).
        sender TEXT NOT NULL,
        -- Push name the sender had when the message arrived.
        sender_name TEXT,
        from_me INTEGER NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        -- JSON of StoredBody.
        body TEXT NOT NULL,
        edited INTEGER NOT NULL DEFAULT 0,
        status INTEGER NOT NULL,
        error TEXT,
        -- Chat and sender exactly as WhatsApp addressed them, for receipts.
        wire_chat TEXT NOT NULL,
        wire_sender TEXT NOT NULL,
        -- Incoming message whose read receipt has not been sent yet.
        receipt_pending INTEGER NOT NULL DEFAULT 0,
        -- For media: the encoded message carrying media key, direct path and hashes, so the file
        -- can be downloaded later (or re-requested once its URL expired). For polls: the poll
        -- with the secret its votes are encrypted with.
        media BLOB,
        -- The searchable text, indexed by messages_fts.
        search_text TEXT GENERATED ALWAYS AS (
            CASE json_extract(body, '$.type')
                WHEN 'text' THEN json_extract(body, '$.text')
                WHEN 'media' THEN json_extract(body, '$.caption')
                WHEN 'poll' THEN json_extract(body, '$.question')
            END
        ) VIRTUAL,
        -- JSON of StoredReply: the message this one quotes.
        reply_to TEXT,
        -- Message ids are unique per chat and sender.
        UNIQUE (chat, sender, id)
    );
    CREATE INDEX messages_by_time ON messages (chat, timestamp_ms);
    -- Full-text search, kept in step by triggers. The tokenizer must match `search::TOKENIZER`.
    CREATE VIRTUAL TABLE messages_fts USING fts5(
        search_text, content = 'messages', content_rowid = 'rowid',
        tokenize = 'unicode61 remove_diacritics 2'
    );
    CREATE TRIGGER messages_fts_insert AFTER INSERT ON messages BEGIN
        INSERT INTO messages_fts (rowid, search_text) VALUES (new.rowid, new.search_text);
    END;
    CREATE TRIGGER messages_fts_delete AFTER DELETE ON messages BEGIN
        INSERT INTO messages_fts (messages_fts, rowid, search_text)
            VALUES ('delete', old.rowid, old.search_text);
    END;
    CREATE TRIGGER messages_fts_update AFTER UPDATE OF body ON messages BEGIN
        INSERT INTO messages_fts (messages_fts, rowid, search_text)
            VALUES ('delete', old.rowid, old.search_text);
        INSERT INTO messages_fts (rowid, search_text) VALUES (new.rowid, new.search_text);
    END;
    CREATE TABLE contacts (
        -- Identity id.
        jid TEXT PRIMARY KEY NOT NULL,
        -- Name in the user's address book (app state sync, history sync).
        full_name TEXT,
        -- Name the contact chose for themselves.
        push_name TEXT
    );
    CREATE TABLE meta (
        key TEXT PRIMARY KEY NOT NULL,
        value TEXT NOT NULL
    );
    -- Who read our messages, and when.
    CREATE TABLE receipts (
        chat TEXT NOT NULL,
        id TEXT NOT NULL,
        -- Identity id of the reader.
        reader TEXT NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        PRIMARY KEY (chat, id, reader)
    ) WITHOUT ROWID;
    -- Muted chats (from the phone): no notifications until `until_ms`, or ever if -1.
    CREATE TABLE mutes (
        chat TEXT PRIMARY KEY,
        until_ms INTEGER NOT NULL
    ) WITHOUT ROWID;
    -- Poll votes, decrypted: each voter's current choice (answer names, JSON).
    CREATE TABLE poll_votes (
        chat TEXT NOT NULL,
        poll TEXT NOT NULL,
        voter TEXT NOT NULL,
        options TEXT NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        PRIMARY KEY (chat, poll, voter)
    ) WITHOUT ROWID;
    CREATE TABLE pins (
        chat TEXT NOT NULL,
        id TEXT NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        PRIMARY KEY (chat, id)
    ) WITHOUT ROWID;
    -- Earlier versions of edited messages.
    CREATE TABLE edits (
        chat TEXT NOT NULL,
        id TEXT NOT NULL,
        body TEXT NOT NULL,
        timestamp_ms INTEGER NOT NULL
    );
    CREATE INDEX edits_message ON edits (chat, id);
    -- Reactions: one per sender and message.
    CREATE TABLE reactions (
        chat TEXT NOT NULL,
        target TEXT NOT NULL,
        sender TEXT NOT NULL,
        emoji TEXT NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        PRIMARY KEY (chat, target, sender)
    ) WITHOUT ROWID;
",
    r"
    -- 0.1.1: names from the phone's own contacts (only with the contacts permission).
    CREATE TABLE phonebook (
        -- A phone-number JID (digits@s.whatsapp.net).
        wire TEXT PRIMARY KEY NOT NULL,
        name TEXT NOT NULL
    ) WITHOUT ROWID;
    -- The person's name in `phonebook`, kept in step with it and `identities`.
    ALTER TABLE contacts ADD COLUMN phonebook_name TEXT;
",
    r"
    -- 0.1.1: who our messages reached, and when (`receipts` keeps who read them).
    CREATE TABLE deliveries (
        chat TEXT NOT NULL,
        id TEXT NOT NULL,
        -- Identity id of the person it reached.
        recipient TEXT NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        PRIMARY KEY (chat, id, recipient)
    ) WITHOUT ROWID;
    -- Forwarded messages: WhatsApp's forwarding score (how often it was forwarded), 0 if not.
    ALTER TABLE messages ADD COLUMN forwarded INTEGER NOT NULL DEFAULT 0;
",
    r"
    -- 0.2.0: unread messages that mention the user (or answer them), for the chat list's @ mark.
    ALTER TABLE chats ADD COLUMN unread_mentions INTEGER NOT NULL DEFAULT 0;
",
    r"
    -- 0.5.0: our messages the user deleted while they were still being sent, but which went out
    -- anyway: deleted for everyone once WhatsApp can be reached (see `outgoing`). `chat` is the
    -- chat as the message was sent to it.
    CREATE TABLE pending_revokes (
        chat TEXT NOT NULL,
        id TEXT NOT NULL,
        -- When the user deleted it (WhatsApp lets senders delete for everyone only for a while).
        at_ms INTEGER NOT NULL,
        PRIMARY KEY (chat, id)
    ) WITHOUT ROWID;
",
    r"
    -- 0.5.1: chats locked on WhatsApp (its chat lock), kept in step with Estuary's locked chats.
    ALTER TABLE chats ADD COLUMN locked INTEGER NOT NULL DEFAULT 0;
    -- 0.5.1: member tags: the label each member gave themselves in a group.
    CREATE TABLE member_labels (
        chat TEXT NOT NULL,
        -- Identity id of the member.
        member TEXT NOT NULL,
        label TEXT NOT NULL,
        -- When they set it: an older change never replaces a newer one.
        at_ms INTEGER NOT NULL,
        PRIMARY KEY (chat, member)
    ) WITHOUT ROWID;
",
    r"
    -- 0.7.0: WhatsApp channels the user follows (kept only with Preferences â€º WhatsApp Channels
    -- on): chats of their own kind, posts from the channel's admins.
    ALTER TABLE chats ADD COLUMN is_channel INTEGER NOT NULL DEFAULT 0;
    CREATE TABLE channels (
        jid TEXT PRIMARY KEY NOT NULL,
        description TEXT,
        followers INTEGER,
        verified INTEGER NOT NULL DEFAULT 0,
        -- The code of its link (`https://whatsapp.com/channel/<code>`).
        invite_code TEXT,
        -- Its picture and a small one, to fetch (plain HTTPS).
        picture_url TEXT,
        preview_url TEXT
    ) WITHOUT ROWID;
    -- A post's id on WhatsApp's server (reactions, votes and older posts go by it) and what the
    -- server last said about it. Counts are WhatsApp's: who reacted or voted isn't known.
    CREATE TABLE channel_posts (
        chat TEXT NOT NULL,
        -- The post's message id, as in `messages`.
        id TEXT NOT NULL,
        server_id INTEGER NOT NULL,
        views INTEGER,
        -- JSON: [[emoji, count], â€¦] and [[option hash (hex), count], â€¦].
        reactions TEXT,
        votes TEXT,
        -- The user's reaction and poll answers, as sent from here.
        own_reaction TEXT,
        own_votes TEXT,
        PRIMARY KEY (chat, id)
    ) WITHOUT ROWID;
    CREATE INDEX channel_posts_by_server ON channel_posts (chat, server_id);
    -- WhatsApp Status (kept only with Preferences â€º WhatsApp Status on): updates from the last
    -- 24 hours, the user's own and their contacts'.
    CREATE TABLE statuses (
        -- Identity id of who posted it (the user's own id for theirs).
        author TEXT NOT NULL,
        id TEXT NOT NULL,
        from_me INTEGER NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        -- JSON of StoredBody.
        body TEXT NOT NULL,
        -- A text update's look: background colour (0xAARRGGBB) and font.
        background INTEGER,
        font INTEGER,
        -- As for messages: what's needed to download its file later.
        media BLOB,
        -- The author as WhatsApp addressed them, for the seen receipt.
        wire_sender TEXT NOT NULL,
        seen INTEGER NOT NULL DEFAULT 0,
        -- The user's own: who it was sent to (JSON list of JIDs), to delete it from them all.
        recipients TEXT,
        PRIMARY KEY (author, id)
    ) WITHOUT ROWID;
    CREATE INDEX statuses_by_time ON statuses (timestamp_ms);
    -- Who saw the user's own updates, and their reaction if they sent one.
    CREATE TABLE status_views (
        id TEXT NOT NULL,
        -- Identity id of the viewer.
        viewer TEXT NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        reaction TEXT,
        PRIMARY KEY (id, viewer)
    ) WITHOUT ROWID;
",
    r"
    -- 0.7.2: when each disappearing message goes, indexed. The sweep that deletes them (every few
    -- minutes) read every message's body to find them. Queries must use this same expression.
    CREATE INDEX messages_by_expiry ON messages (json_extract(body, '$.expires_ms'))
        WHERE json_extract(body, '$.expires_ms') IS NOT NULL;
",
    r"
    -- 0.8.1: files that had expired on WhatsApp's servers and that the sender's phone uploaded
    -- again (whatsapp-rust's media reupload): where they are now.
    CREATE TABLE reuploads (
        chat TEXT NOT NULL,
        id TEXT NOT NULL,
        direct_path TEXT NOT NULL,
        PRIMARY KEY (chat, id)
    ) WITHOUT ROWID;
    -- The user's own messages WhatsApp holds until the time chosen (scheduled here or on the
    -- phone): to list and call off, and to store as sent once they go out.
    CREATE TABLE scheduled_out (
        chat TEXT NOT NULL,
        id TEXT NOT NULL,
        reveal_key_id TEXT NOT NULL,
        at_ms INTEGER NOT NULL,
        text TEXT NOT NULL,
        message BLOB NOT NULL,
        PRIMARY KEY (chat, id)
    ) WITHOUT ROWID;
    -- Scheduled messages others sent: sealed until WhatsApp sends their key at the time chosen
    -- (then opened and stored like any message). Who sent them, to where, and the message.
    CREATE TABLE sealed (
        reveal_key_id TEXT PRIMARY KEY NOT NULL,
        chat TEXT NOT NULL,
        sender TEXT NOT NULL,
        sender_alt TEXT,
        from_me INTEGER NOT NULL,
        id TEXT NOT NULL,
        push_name TEXT NOT NULL,
        timestamp_ms INTEGER NOT NULL,
        message BLOB NOT NULL
    ) WITHOUT ROWID;
",
    r"
    -- 0.10.0: when the user left a group or was removed from it (Unix ms); null while they're in
    -- it.
    ALTER TABLE chats ADD COLUMN left_ms INTEGER;
    -- The post (a community announcement's id) a message answers. Such a message shows under the
    -- post, not in the chat.
    ALTER TABLE messages ADD COLUMN thread_root TEXT;
    CREATE INDEX messages_by_thread ON messages (chat, thread_root, timestamp_ms)
        WHERE thread_root IS NOT NULL;
    -- Most lookups go by a message's chat and id alone.
    CREATE INDEX messages_by_id ON messages (chat, id);
    -- receipt_pending: 1 = unread, 2 = read here with its receipt still to send, 0 = nothing to
    -- send. Queries must use this same expression.
    CREATE INDEX messages_by_receipt ON messages (chat) WHERE receipt_pending <> 0;
    -- The user's messages on their way.
    CREATE INDEX messages_sending ON messages (chat) WHERE from_me = 1 AND status = 0;
    -- Groups left before are found by fetching the list of groups again.
    DELETE FROM meta WHERE key = 'groups_synced_ms';
",
];

/// The link preview a text message came with.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub(crate) struct StoredLinkPreview {
    pub(crate) url: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) description: Option<String>,
    /// A small JPEG of the page.
    #[serde(default, skip_serializing_if = "Option::is_none", with = "base64_bytes")]
    pub(crate) thumbnail: Option<Vec<u8>>,
}

/// Bytes in a message's JSON, as base64. serde writes them as a list of numbers, about three
/// times as long, which is what Estuary stored before 0.10.0 and is still read.
mod base64_bytes {
    use serde::{Deserialize, Deserializer, Serializer};

    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    #[derive(Deserialize)]
    #[serde(untagged)]
    enum Stored {
        Base64(String),
        Numbers(Vec<u8>),
    }

    #[allow(clippy::ref_option)] // The signature serde's `with` calls.
    pub(super) fn serialize<S: Serializer>(
        bytes: &Option<Vec<u8>>,
        serializer: S,
    ) -> Result<S::Ok, S::Error> {
        match bytes {
            Some(bytes) => serializer.serialize_some(&encode(bytes)),
            None => serializer.serialize_none(),
        }
    }

    /// Text that isn't base64 gives no bytes, rather than a message that can't be read.
    pub(super) fn deserialize<'de, D: Deserializer<'de>>(
        deserializer: D,
    ) -> Result<Option<Vec<u8>>, D::Error> {
        Ok(match Option::<Stored>::deserialize(deserializer)? {
            Some(Stored::Base64(text)) => decode(&text),
            Some(Stored::Numbers(bytes)) => Some(bytes),
            None => None,
        })
    }

    fn encode(bytes: &[u8]) -> String {
        let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
        for chunk in bytes.chunks(3) {
            // Up to three bytes, at the top of 24 bits: four characters of 6 bits each.
            let bits = (0..3).fold(0_u32, |bits, i| {
                (bits << 8) | u32::from(chunk.get(i).copied().unwrap_or(0))
            });
            for (i, shift) in [18, 12, 6, 0].into_iter().enumerate() {
                out.push(if i <= chunk.len() {
                    char::from(ALPHABET[(bits >> shift) as usize & 63])
                } else {
                    '='
                });
            }
        }
        out
    }

    fn decode(text: &str) -> Option<Vec<u8>> {
        let text = text.trim_end_matches('=');
        let mut out = Vec::with_capacity(text.len() * 3 / 4);
        let (mut bits, mut held) = (0_u32, 0_u32);
        for byte in text.bytes() {
            let value = ALPHABET.iter().position(|c| *c == byte)?;
            bits = (bits << 6) | u32::try_from(value).ok()?;
            held += 6;
            if held >= 8 {
                held -= 8;
                out.push((bits >> held).to_le_bytes()[0]);
            }
        }
        Some(out)
    }
}

/// A shared contact card as stored.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub(crate) struct StoredContact {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) name: Option<String>,
    pub(crate) vcard: String,
}

/// Who a message's text mentions, as WhatsApp sent it (see `mentions`). Messages stored before
/// 0.2.x have none: their mentions are found in the text.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub(crate) struct StoredMentions {
    /// People, by JID (phone number or LID, no device): `@<its user part>` in the text.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub(crate) people: Vec<String>,
    /// Groups (community announcements mention the community's groups).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub(crate) groups: Vec<StoredGroupMention>,
    /// Everyone in the group ("@all": the context's `nonJidMentions`).
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub(crate) everyone: bool,
}

impl StoredMentions {
    pub(crate) fn is_empty(&self) -> bool {
        self.people.is_empty() && self.groups.is_empty() && !self.everyone
    }
}

/// A group a message mentions, with the subject the sender's phone gave it.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub(crate) struct StoredGroupMention {
    pub(crate) jid: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) subject: Option<String>,
}

/// An answer to an event, and when it was given (a later answer replaces it).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub(crate) struct StoredRsvp {
    pub(crate) response: StoredResponse,
    pub(crate) at_ms: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum StoredResponse {
    Going,
    Maybe,
    NotGoing,
}

/// An event found by [`MessageStore::events_after`].
#[derive(Debug, Clone)]
pub(crate) struct FoundEvent {
    pub(crate) chat: String,
    pub(crate) chat_name: Option<String>,
    pub(crate) id: String,
    pub(crate) sender: String,
    pub(crate) sender_name: Option<String>,
    pub(crate) sender_phone: Option<String>,
    pub(crate) from_me: bool,
    pub(crate) body: StoredBody,
}

/// Message content as stored. Kept independent of both the wire format and the UniFFI types.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub(crate) enum StoredBody {
    Text {
        text: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        preview: Option<StoredLinkPreview>,
        #[serde(default, skip_serializing_if = "StoredMentions::is_empty")]
        mentions: StoredMentions,
    },
    Media {
        kind: StoredMedia,
        caption: Option<String>,
        /// File details, when the message had them.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        info: Option<StoredMediaInfo>,
        /// Who the caption mentions.
        #[serde(default, skip_serializing_if = "StoredMentions::is_empty")]
        mentions: StoredMentions,
    },
    Poll {
        question: String,
        /// Answer names (WhatsApp votes refer to them).
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        options: Vec<String>,
        #[serde(default)]
        max_selections: u32,
        /// The creator hid who voted: only counts are shown.
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        anonymous: bool,
        /// Everyone may add answers (see `MAX_POLL_ANSWERS`).
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        allow_add: bool,
        /// Who added which answer (answer → their id), for answers added after the poll was sent.
        #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
        added_by: std::collections::BTreeMap<String, String>,
        /// A quiz: `correct` is the right answer (if WhatsApp said).
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        quiz: bool,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        correct: Option<String>,
        /// When voting closes (Unix ms), if it closes on its own.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        ends_at_ms: Option<i64>,
    },
    /// An event set up in the chat, and who answered what.
    Event {
        name: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        description: Option<String>,
        /// Unix ms.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        starts_at_ms: Option<i64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        ends_at_ms: Option<i64>,
        /// Where: a name or address, and coordinates if given.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        place: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        latitude: Option<f64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        longitude: Option<f64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        join_link: Option<String>,
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        call: bool,
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        canceled: bool,
        /// Answers, by who gave them (their id).
        #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
        responses: std::collections::BTreeMap<String, StoredRsvp>,
        /// An invite to an event WhatsApp keeps outside the chat (how phones send events
        /// now): its answers aren't messages, so it's answered in WhatsApp.
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        invite: bool,
    },
    /// A place (one without coordinates is `Media` of kind `Location`).
    Location {
        latitude: f64,
        longitude: f64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        name: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        address: Option<String>,
        /// A live location (its updates go to the phone only).
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        live: bool,
    },
    /// Contact cards (ones without a vCard are `Media` of kind `Contact`).
    Contacts {
        contacts: Vec<StoredContact>,
    },
    /// A view-once photo, video or voice message (see `view_once`). WhatsApp usually keeps its
    /// file from linked devices: then `kind` is unknown and it opens on the phone only.
    ViewOnce {
        #[serde(default, skip_serializing_if = "Option::is_none")]
        kind: Option<StoredMedia>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        caption: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        info: Option<StoredMediaInfo>,
        /// Opened here: it can't be opened again.
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        opened: bool,
        /// Sent by the user (who can't open it either).
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        own: bool,
    },
    /// Couldn't be decrypted yet; WhatsApp retries, and the real message replaces this.
    Pending,
    /// Deleted for everyone.
    Revoked,
    Unsupported {
        kind: String,
    },
    /// Someone's scheduled message, still sealed: it shows at `at_ms`, when the message itself
    /// replaces this. Not a chat's latest message.
    Scheduled {
        #[serde(default)]
        at_ms: i64,
    },
    /// An invitation to a group, sent as a message (WhatsApp's "group invite" card).
    GroupInvite {
        group: String,
        #[serde(default)]
        name: String,
        code: String,
        /// Unix seconds; 0 when it doesn't say.
        #[serde(default)]
        expiration: i64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        caption: Option<String>,
    },
    /// A shared sticker pack (its file loads from the message's media reference).
    StickerPack {
        id: String,
        name: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        publisher: Option<String>,
        count: u32,
        #[serde(default)]
        animated: bool,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        tray: Option<String>,
    },
    /// A change to the group (people added, leaving, a new subject, …), shown as a room event.
    /// The sender is who made it. Not a message: it isn't unread, doesn't notify, doesn't move
    /// the chat up the list and isn't its preview.
    Group {
        event: StoredGroupEvent,
    },
    /// A call (see `call_log`), shown as a room event. The sender is who made it. It moves the
    /// chat up and can be its preview, but isn't unread and doesn't notify.
    Call {
        video: bool,
        outcome: estuary_base::api::types::CallOutcome,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        duration_secs: Option<u32>,
    },
}

/// What changed in a group ([`StoredBody::Group`]). People by JID (phone number if known, else
/// LID), shown by name when the event is.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "change", rename_all = "snake_case")]
pub(crate) enum StoredGroupEvent {
    /// Added by someone else.
    Added {
        people: Vec<String>,
    },
    /// Joined themselves (an invite link, an approved request).
    Joined {
        people: Vec<String>,
    },
    Left {
        people: Vec<String>,
    },
    /// Removed by an admin.
    Removed {
        people: Vec<String>,
    },
    /// Made admins.
    Promoted {
        people: Vec<String>,
    },
    /// No longer admins.
    Demoted {
        people: Vec<String>,
    },
    Renamed {
        subject: String,
    },
    Described {
        #[serde(default, skip_serializing_if = "Option::is_none")]
        description: Option<String>,
    },
    Created,
    /// The chat's shared theme set (or removed: `cleared`) by `by`. In direct chats too.
    ThemeChanged {
        by: String,
        #[serde(default)]
        cleared: bool,
    },
}

impl StoredGroupEvent {
    /// The people it's about.
    pub(crate) fn people(&self) -> &[String] {
        match self {
            Self::Added { people }
            | Self::Joined { people }
            | Self::Left { people }
            | Self::Removed { people }
            | Self::Promoted { people }
            | Self::Demoted { people } => people,
            Self::ThemeChanged { by, .. } => std::slice::from_ref(by),
            Self::Renamed { .. } | Self::Described { .. } | Self::Created => &[],
        }
    }
}

/// File details of a media message, for showing it before it is downloaded.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub(crate) struct StoredMediaInfo {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) mimetype: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) file_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) size: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) width: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) height: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) seconds: Option<u32>,
    #[serde(default)]
    pub(crate) voice: bool,
    /// Voice note loudness, 0 to 100 per sample.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub(crate) waveform: Vec<u8>,
    /// The message carries a small preview image.
    #[serde(default)]
    pub(crate) thumbnail: bool,
    /// A round video note (WhatsApp's `ptvMessage`).
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub(crate) round: bool,
    /// A video that plays like a GIF (`gifPlayback`).
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub(crate) gif: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum StoredMedia {
    Image,
    Video,
    Audio,
    Document,
    Sticker,
    Location,
    Contact,
}

/// A message that can be shared with people added to a group ([`MessageStore::shareable_history`]).
#[derive(Debug, Clone)]
pub(crate) struct ShareableMessage {
    pub(crate) id: String,
    pub(crate) from_me: bool,
    /// The sender exactly as WhatsApp addressed them.
    pub(crate) wire_sender: String,
    pub(crate) text: String,
    pub(crate) timestamp_ms: i64,
}

/// The message a reply quotes, as quoted.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub(crate) struct StoredReply {
    pub(crate) id: String,
    /// Identity id of the quoted message's sender, when known.
    pub(crate) sender: Option<String>,
    #[serde(default)]
    pub(crate) from_me: bool,
    pub(crate) body: Option<StoredBody>,
    /// The group the quoted message is in, when it isn't this chat ("Reply privately").
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) chat: Option<String>,
}

/// A group from the server's list of the groups we're in.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct GroupInfo {
    pub(crate) jid: String,
    pub(crate) name: String,
    /// The community it belongs to.
    pub(crate) parent: Option<String>,
    /// A community itself (its groups are linked to it).
    pub(crate) is_community: bool,
    pub(crate) member_count: Option<u32>,
}

/// A community and its groups that we are in.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct CommunityRow {
    pub(crate) jid: String,
    pub(crate) name: Option<String>,
    pub(crate) member_count: Option<u32>,
    pub(crate) groups: Vec<String>,
}

/// One reaction to message `target`.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct ReactionRow {
    pub(crate) target: String,
    pub(crate) sender: String,
    /// Address-book or push name of the sender.
    pub(crate) name: Option<String>,
    pub(crate) phone: Option<String>,
    pub(crate) emoji: String,
}

/// Someone who read message `id`.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct ReceiptRow {
    pub(crate) id: String,
    pub(crate) reader: String,
    /// Address-book or push name.
    pub(crate) name: Option<String>,
    pub(crate) phone: Option<String>,
    pub(crate) timestamp_ms: i64,
}

/// One message's times and receipts, from [`MessageStore::message_receipts`].
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct MessageReceipts {
    pub(crate) timestamp_ms: i64,
    pub(crate) from_me: bool,
    /// Identity id of the sender.
    pub(crate) sender: String,
    /// When it was last edited, if it was.
    pub(crate) edited_ms: Option<i64>,
    pub(crate) status: Status,
    /// Who read it (`reader`), newest first.
    pub(crate) read: Vec<ReceiptRow>,
    /// Who it reached (`reader`), newest first.
    pub(crate) delivered: Vec<ReceiptRow>,
}

/// A contact matching [`MessageStore::search_contacts`].
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct ContactRow {
    pub(crate) jid: String,
    pub(crate) name: Option<String>,
    /// Their phone-number JID, if known.
    pub(crate) phone: Option<String>,
}

/// What a reply needs to know about the message it quotes.
#[derive(Debug, Clone, PartialEq)]
/// One of the user's messages WhatsApp holds until `at_ms` (see `scheduled`).
pub(crate) struct ScheduledOutRow {
    pub(crate) chat: String,
    pub(crate) id: String,
    pub(crate) reveal_key_id: String,
    pub(crate) at_ms: i64,
    /// What it says, to list it.
    pub(crate) text: String,
    /// The message itself (protobuf), to store once it goes out.
    pub(crate) message: Vec<u8>,
}

fn scheduled_out_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<ScheduledOutRow> {
    Ok(ScheduledOutRow {
        chat: r.get(0)?,
        id: r.get(1)?,
        reveal_key_id: r.get(2)?,
        at_ms: r.get(3)?,
        text: r.get(4)?,
        message: r.get(5)?,
    })
}

/// A sealed scheduled message, kept until its key comes (see `scheduled`).
pub(crate) struct SealedRow {
    pub(crate) reveal_key_id: String,
    pub(crate) chat: String,
    pub(crate) sender: String,
    pub(crate) sender_alt: Option<String>,
    pub(crate) from_me: bool,
    pub(crate) id: String,
    pub(crate) push_name: String,
    pub(crate) timestamp_ms: i64,
    /// The message as it came (protobuf), sealed.
    pub(crate) message: Vec<u8>,
}

pub(crate) struct QuotedRow {
    pub(crate) sender: String,
    pub(crate) wire_sender: String,
    pub(crate) from_me: bool,
    pub(crate) body: StoredBody,
}

/// Delivery state of a message (ours, or [`Status::Received`] for incoming ones).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Status {
    Failed = -1,
    Sending = 0,
    Sent = 1,
    Delivered = 2,
    Read = 3,
    Received = 10,
}

impl Status {
    fn from_i64(value: i64) -> Self {
        match value {
            -1 => Self::Failed,
            0 => Self::Sending,
            1 => Self::Sent,
            2 => Self::Delivered,
            3 => Self::Read,
            _ => Self::Received,
        }
    }
}

/// A message to insert. `chat` and `sender` are identity ids (or a group JID).
#[derive(Debug, Clone)]
pub(crate) struct NewMessage {
    pub(crate) chat: String,
    pub(crate) id: String,
    pub(crate) sender: String,
    pub(crate) sender_name: Option<String>,
    pub(crate) from_me: bool,
    pub(crate) timestamp_ms: i64,
    pub(crate) body: StoredBody,
    pub(crate) media: Option<Vec<u8>>,
    pub(crate) status: Status,
    pub(crate) wire_chat: String,
    pub(crate) wire_sender: String,
    pub(crate) is_group: bool,
    pub(crate) reply_to: Option<StoredReply>,
    /// WhatsApp's forwarding score: how often the message was forwarded, 0 if it wasn't.
    pub(crate) forwarded: u32,
    /// The post this answers (a community announcement's id). An answer is kept out of the chat
    /// itself: it shows under its post, and leaves the chat's preview, time and unread count
    /// alone.
    pub(crate) thread_root: Option<String>,
}

/// What [`MessageStore::insert`] did.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Inserted {
    New,
    /// Replaced a "waiting for this message" placeholder, or gave a group message stored without
    /// its sender the sender.
    Replaced,
    /// Replaced a scheduled message's placeholder: it arrives now, so it's new to the chat list.
    Revealed,
    Duplicate,
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct MessageRow {
    pub(crate) rowid: i64,
    pub(crate) id: String,
    pub(crate) sender: String,
    /// Address-book name, else the push name.
    pub(crate) sender_name: Option<String>,
    /// The sender's phone-number JID, if known.
    pub(crate) sender_phone: Option<String>,
    pub(crate) from_me: bool,
    pub(crate) timestamp_ms: i64,
    pub(crate) body: StoredBody,
    pub(crate) edited: bool,
    pub(crate) status: Status,
    pub(crate) error: Option<String>,
    pub(crate) reply_to: Option<StoredReply>,
    /// Address-book or push name of the quoted message's sender.
    pub(crate) reply_sender_name: Option<String>,
    /// Forwarding score, 0 if it wasn't forwarded (see [`NewMessage::forwarded`]).
    pub(crate) forwarded: u32,
    /// The post it answers (see [`NewMessage::thread_root`]).
    pub(crate) thread_root: Option<String>,
}

/// The answers to a post, as the post shows them in its chat.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct ThreadRow {
    /// The post's id.
    pub(crate) root: String,
    pub(crate) replies: u32,
    pub(crate) latest: MessageRow,
}

/// Someone looked up by [`MessageStore::people`].
#[derive(Debug, Clone, Default, PartialEq)]
pub(crate) struct PersonRow {
    /// Identity id.
    pub(crate) id: String,
    /// Phone-contact, address-book or push name.
    pub(crate) name: Option<String>,
}

/// One person's vote in a poll.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct PollVoteRow {
    pub(crate) poll: String,
    pub(crate) voter: String,
    /// The answers picked (empty: the vote was taken back).
    pub(crate) options: Vec<String>,
    /// Phone-contact, address-book or push name.
    pub(crate) name: Option<String>,
    /// The voter's phone-number JID, if known.
    pub(crate) phone: Option<String>,
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct ChatRow {
    pub(crate) jid: String,
    /// Group subject, or the contact's address-book or push name.
    pub(crate) name: Option<String>,
    /// For direct chats: the phone-number JID, if known.
    pub(crate) phone: Option<String>,
    pub(crate) is_group: bool,
    pub(crate) last_activity_ms: Option<i64>,
    pub(crate) unread_count: u32,
    pub(crate) pinned: bool,
    pub(crate) archived: bool,
    pub(crate) marked_unread: bool,
    /// Unread messages that mention the user.
    pub(crate) mentions: u32,
    /// Muted until then (-1: for good), if muted at all.
    pub(crate) muted_until_ms: Option<i64>,
    /// A WhatsApp channel the user follows.
    pub(crate) is_channel: bool,
    /// A group the user left or was removed from.
    pub(crate) has_left: bool,
    pub(crate) latest: Option<MessageRow>,
}

/// What [`MessageStore::mention_lookup`] found.
#[derive(Debug, Clone, Default, PartialEq)]
pub(crate) struct MentionRows {
    /// `(JID asked about, name, phone-number JID)`.
    pub(crate) people: Vec<(String, Option<String>, Option<String>)>,
    /// `(group JID, subject)`.
    pub(crate) groups: Vec<(String, Option<String>)>,
}

/// A message found by [`MessageStore::search`].
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct FoundMessage {
    pub(crate) chat: String,
    pub(crate) id: String,
    pub(crate) sender: String,
    /// Address-book name, else the push name.
    pub(crate) sender_name: Option<String>,
    /// The sender's phone-number JID, if known.
    pub(crate) sender_phone: Option<String>,
    pub(crate) from_me: bool,
    pub(crate) timestamp_ms: i64,
    /// From `snippet()` ([`search::snippet_spans`] reads it); mentions still by number.
    pub(crate) snippet: String,
    /// Who the message mentions.
    pub(crate) mentions: StoredMentions,
}

/// People a search word may name, at most this many (a short word fits many names).
const NAMED_LIMIT: u32 = 20;

/// The numbers (phone number and LID, as `@<number>` mentions are written) of the people with a
/// word in their name starting with `word`.
fn numbers_named(conn: &rusqlite::Connection, word: &str) -> rusqlite::Result<Vec<String>> {
    if word.chars().count() < 2 || word.chars().all(|c| c.is_ascii_digit()) {
        return Ok(Vec::new());
    }
    let escaped = word
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_");
    let starts = format!("{escaped}%");
    let inside = format!("% {escaped}%");
    let mut stmt = conn.prepare_cached(
        "SELECT substr(i.wire, 1, instr(i.wire, '@') - 1) FROM identities i
         JOIN contacts k ON k.jid = i.id
         WHERE (i.wire LIKE '%@s.whatsapp.net' OR i.wire LIKE '%@lid')
           AND (k.phonebook_name LIKE ?1 ESCAPE '\\' OR k.phonebook_name LIKE ?2 ESCAPE '\\'
                OR k.full_name LIKE ?1 ESCAPE '\\' OR k.full_name LIKE ?2 ESCAPE '\\'
                OR k.push_name LIKE ?1 ESCAPE '\\' OR k.push_name LIKE ?2 ESCAPE '\\')
         UNION
         SELECT substr(b.wire, 1, instr(b.wire, '@') - 1) FROM phonebook b
         WHERE b.name LIKE ?1 ESCAPE '\\' OR b.name LIKE ?2 ESCAPE '\\'
         LIMIT ?3",
    )?;
    stmt.query_map(params![starts, inside, NAMED_LIMIT], |r| r.get::<_, String>(0))?
        .filter(|number| number.as_ref().map_or(true, |n| !n.is_empty()))
        .collect()
}

/// A chat from history sync. Identities are resolved on import.
#[derive(Debug, Clone)]
pub(crate) struct ImportedChat {
    /// Group JID, or the person's JID forms (phone number first).
    pub(crate) forms: Vec<String>,
    /// Group subject, or (direct chats) the person's address-book name.
    pub(crate) name: Option<String>,
    /// Direct chats: another name WhatsApp has for the person, used when nothing better is known.
    pub(crate) push_name: Option<String>,
    pub(crate) is_group: bool,
    pub(crate) last_activity_ms: Option<i64>,
    pub(crate) unread_count: u32,
    pub(crate) pinned: bool,
    pub(crate) archived: bool,
    /// `chat` is ignored; `sender` holds the sender's wire JID, resolved on import (ours for
    /// our own messages, already an identity id).
    pub(crate) messages: Vec<NewMessage>,
    /// The chat's disappearing-messages timer (seconds, 0: off) and when it was set (Unix ms).
    pub(crate) timer: Option<(u32, i64)>,
    /// Messages that disappear: `(id, when, Unix ms)`.
    pub(crate) expiries: Vec<(String, i64)>,
}

/// A message read here whose read receipt is still to send.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct DueReceipt {
    pub(crate) chat: String,
    pub(crate) id: String,
    /// The chat and sender as WhatsApp addressed them.
    pub(crate) wire_chat: String,
    pub(crate) wire_sender: String,
}

/// Where the user read a chat, which says who sends its read receipts.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ReadOn {
    /// Here: the receipts wait in the store until they're sent (see [`DueReceipt`]).
    ThisDevice,
    /// On another of the user's devices, which sent them.
    AnotherDevice,
}

/// Set once the group messages Estuary 0.2.0 stored twice were cleaned up.
const META_SENDERLESS_COPIES: &str = "senderless_copies_dropped";

#[derive(Clone)]
pub(crate) struct MessageStore {
    db: Database,
    changes: broadcast::Sender<Arc<str>>,
}

impl MessageStore {
    pub(crate) async fn open(path: std::path::PathBuf) -> Result<Self, CoreError> {
        let store = Self {
            db: Database::open(path, MIGRATIONS).await?,
            changes: broadcast::channel(256).0,
        };
        if let Err(e) = store.drop_senderless_copies_once().await {
            tracing::warn!("cannot remove WhatsApp messages stored twice: {e}");
        }
        Ok(store)
    }

    /// Once: Estuary 0.2.0 could store a group message twice, once without its sender (see
    /// [`insert_tx`]), which showed it twice. Drops those copies.
    async fn drop_senderless_copies_once(&self) -> Result<(), CoreError> {
        self.db
            .call(|conn| {
                let tx = conn.transaction()?;
                let done = tx
                    .query_row(
                        "SELECT 1 FROM meta WHERE key = ?1",
                        [META_SENDERLESS_COPIES],
                        |_| Ok(()),
                    )
                    .optional()?;
                if done.is_none() {
                    tx.execute(
                        "DELETE FROM messages
                         WHERE sender = chat AND chat LIKE '%@g.us'
                           AND EXISTS (SELECT 1 FROM messages o
                                       WHERE o.chat = messages.chat AND o.id = messages.id
                                         AND o.sender <> messages.sender)",
                        [],
                    )?;
                    tx.execute(
                        "INSERT INTO meta (key, value) VALUES (?1, '1')",
                        [META_SENDERLESS_COPIES],
                    )?;
                }
                tx.commit()
            })
            .await
    }

    /// The id of every chat that changed, as it changes. Lagging receivers should reload all.
    pub(crate) fn changes(&self) -> broadcast::Receiver<Arc<str>> {
        self.changes.subscribe()
    }

    fn changed(&self, chat: &str) {
        let _ = self.changes.send(Arc::from(chat));
    }

    /// Tells whoever follows [`Self::changes`] that `chat` changed in a way the store doesn't
    /// hold (e.g. it was put in a chat list).
    pub(crate) fn touch(&self, chat: &str) {
        self.changed(chat);
    }

    /// The database itself, for queries kept next to their feature (`media_extra`).
    pub(crate) fn database(&self) -> &Database {
        &self.db
    }

    /// The stable id for a person known by `forms` (JIDs without device, phone number first).
    /// Records the forms, and merges ids that turn out to be the same person.
    pub(crate) async fn resolve(&self, forms: Vec<String>) -> Result<String, CoreError> {
        let (id, merged) = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let result = resolve_tx(&tx, &forms)?;
                tx.commit()?;
                Ok(result)
            })
            .await?;
        for old in merged {
            self.changed(&old);
            self.changed(&id);
        }
        Ok(id)
    }

    /// [`Self::resolve`] for many people at once (each by their forms), with their names: one
    /// call to the database, however many members a group has. In the order asked.
    pub(crate) async fn people(
        &self,
        people: Vec<Vec<String>>,
    ) -> Result<Vec<PersonRow>, CoreError> {
        let (found, any_merged) = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let mut found = Vec::with_capacity(people.len());
                let mut any_merged = false;
                {
                    let mut name_of = tx.prepare_cached(
                        "SELECT COALESCE(phonebook_name, full_name, push_name) FROM contacts
                         WHERE jid = ?1",
                    )?;
                    for forms in &people {
                        let (id, merged) = resolve_tx(&tx, forms)?;
                        any_merged |= !merged.is_empty();
                        let name = name_of.query_row([&id], |r| r.get(0)).optional()?.flatten();
                        found.push(PersonRow { id, name });
                    }
                }
                tx.commit()?;
                Ok((found, any_merged))
            })
            .await?;
        if any_merged {
            // Chats and senders may have merged anywhere.
            self.changed("");
        }
        Ok(found)
    }

    /// Stores a message and updates its chat (an answer to a post only shows under its post).
    /// `counts_as_unread`: an incoming message the user hasn't seen.
    pub(crate) async fn insert(
        &self,
        message: NewMessage,
        counts_as_unread: bool,
    ) -> Result<Inserted, CoreError> {
        let chat = message.chat.clone();
        let outcome = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let answer = message.thread_root.is_some();
                let outcome = insert_tx(&tx, &message, counts_as_unread && !answer)?;
                // Group events (see `StoredBody::Group`) leave the chat as it was, and so does a
                // scheduled message's placeholder: the chat moves up, unread, when it's revealed.
                let event = matches!(
                    message.body,
                    StoredBody::Group { .. } | StoredBody::Scheduled { .. }
                );
                if matches!(outcome, Inserted::New | Inserted::Revealed) && !event && !answer {
                    touch_chat(&tx, &message.chat, message.is_group, message.timestamp_ms)?;
                    if counts_as_unread {
                        tx.execute(
                            "UPDATE chats SET unread_count = unread_count + 1 WHERE jid = ?1",
                            [&message.chat],
                        )?;
                    } else if message.from_me {
                        // Written in: the chat has been read, on the device that sent it.
                        let read_on = if message.status == Status::Sending {
                            ReadOn::ThisDevice
                        } else {
                            ReadOn::AnotherDevice
                        };
                        clear_unread(&tx, &message.chat, read_on)?;
                    }
                }
                tx.commit()?;
                Ok(outcome)
            })
            .await?;
        if outcome != Inserted::Duplicate {
            self.changed(&chat);
        }
        Ok(outcome)
    }

    /// Stores a call's entry ([`StoredBody::Call`]), or updates the one stored for the same call
    /// (a fuller record of it). Only in chats there are: calls with people never written to stay
    /// in WhatsApp's call list.
    pub(crate) async fn put_call(&self, message: NewMessage) -> Result<(), CoreError> {
        let chat = message.chat.clone();
        let changed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let known = tx
                    .query_row("SELECT 1 FROM chats WHERE jid = ?1", [&message.chat], |_| {
                        Ok(())
                    })
                    .optional()?
                    .is_some();
                if !known {
                    return Ok(false);
                }
                if insert_tx(&tx, &message, false)? == Inserted::Duplicate {
                    let body = serde_json::to_string(&message.body)
                        .map_err(|e| rusqlite::Error::ToSqlConversionFailure(Box::new(e)))?;
                    tx.execute(
                        "UPDATE messages SET body = ?4 WHERE chat = ?1 AND sender = ?2 AND id = ?3",
                        params![message.chat, message.sender, message.id, body],
                    )?;
                } else {
                    touch_chat(&tx, &message.chat, message.is_group, message.timestamp_ms)?;
                }
                tx.commit()?;
                Ok(true)
            })
            .await?;
        if changed {
            self.changed(&chat);
        }
        Ok(())
    }

    /// Imports chats and messages from history sync in one transaction, without touching what's
    /// already stored. `own_id`: our identity id, for our messages.
    pub(crate) async fn import(&self, chats: Vec<ImportedChat>) -> Result<(), CoreError> {
        let changed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let mut changed = Vec::with_capacity(chats.len());
                for chat in chats {
                    let jid = if chat.is_group {
                        chat.forms.first().cloned().unwrap_or_default()
                    } else {
                        resolve_tx(&tx, &chat.forms)?.0
                    };
                    if jid.is_empty() {
                        continue;
                    }
                    tx.execute(
                        "INSERT INTO chats (jid, name, is_group, last_activity_ms, unread_count,
                             pinned, archived)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
                         ON CONFLICT (jid) DO UPDATE SET
                             name = COALESCE(chats.name, excluded.name),
                             last_activity_ms = MAX(COALESCE(chats.last_activity_ms, 0),
                                                    COALESCE(excluded.last_activity_ms, 0)),
                             unread_count = MAX(chats.unread_count, excluded.unread_count),
                             pinned = excluded.pinned,
                             archived = excluded.archived",
                        params![
                            jid,
                            chat.name.clone().filter(|_| chat.is_group),
                            chat.is_group,
                            chat.last_activity_ms,
                            chat.unread_count,
                            chat.pinned,
                            chat.archived
                        ],
                    )?;
                    if !chat.is_group {
                        // Contact updates (the address book) and messages are fresher: only fill
                        // in what's missing.
                        fill_contact_tx(&tx, &jid, chat.name.clone(), chat.push_name.clone())?;
                    }
                    for mut message in chat.messages {
                        message.chat = jid.clone();
                        if !message.from_me {
                            message.sender = if chat.is_group {
                                resolve_tx(&tx, std::slice::from_ref(&message.sender))?.0
                            } else {
                                jid.clone()
                            };
                        }
                        if matches!(
                            insert_tx(&tx, &message, false)?,
                            Inserted::New | Inserted::Revealed
                        ) && message.thread_root.is_none()
                        {
                            touch_chat(&tx, &jid, chat.is_group, message.timestamp_ms)?;
                        }
                    }
                    if let Some((seconds, set_at_ms)) = chat.timer {
                        set_timer_tx(&tx, &jid, seconds, set_at_ms)?;
                    }
                    for (id, at_ms) in &chat.expiries {
                        set_expiry_tx(&tx, &jid, id, *at_ms)?;
                    }
                    changed.push(jid);
                }
                tx.commit()?;
                Ok(changed)
            })
            .await?;
        for jid in changed {
            self.changed(&jid);
        }
        Ok(())
    }

    pub(crate) async fn set_status(
        &self,
        chat: &str,
        id: &str,
        status: Status,
        error: Option<String>,
    ) -> Result<(), CoreError> {
        let (chat_owned, id) = (chat.to_owned(), id.to_owned());
        let changed = self
            .db
            .call(move |conn| {
                // Statuses only move forward (a late "delivered" must not undo "read"), except
                // that a failure is always recorded.
                conn.execute(
                    "UPDATE messages SET status = ?3, error = ?4
                     WHERE chat = ?1 AND id = ?2 AND from_me = 1
                       AND (status < ?3 OR status = -1 OR ?3 = -1)",
                    params![chat_owned, id, status as i64, error],
                )
            })
            .await?;
        if changed > 0 {
            self.changed(chat);
        }
        Ok(())
    }

    /// Replaces the body of message `id` (an edit, or a deletion with [`StoredBody::Revoked`]).
    /// Message ids are random per message, so the chat and id identify it. Returns `false` if it
    /// isn't stored.
    pub(crate) async fn edit(
        &self,
        chat: &str,
        id: &str,
        body: StoredBody,
    ) -> Result<bool, CoreError> {
        let (chat_owned, id) = (chat.to_owned(), id.to_owned());
        let edited = !matches!(body, StoredBody::Revoked);
        let json = to_json(&body)?;
        let changed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                // Keep the text it had, for the edit history.
                if edited {
                    tx.execute(
                        "INSERT INTO edits (chat, id, body, timestamp_ms)
                         SELECT chat, id, body, CAST(strftime('%s', 'now') AS INTEGER) * 1000
                         FROM messages WHERE chat = ?1 AND id = ?2",
                        params![chat_owned, id],
                    )?;
                }
                // A disappearing message keeps its expiry (see `set_expiry`).
                let changed = tx.execute(
                    "UPDATE messages SET body = CASE
                             WHEN json_extract(body, '$.expires_ms') IS NULL THEN ?3
                             ELSE json_set(?3, '$.expires_ms', json_extract(body, '$.expires_ms'))
                         END,
                         edited = ?4, media = NULL
                     WHERE chat = ?1 AND id = ?2",
                    params![chat_owned, id, json, edited],
                )?;
                tx.commit()?;
                Ok(changed)
            })
            .await?;
        if changed > 0 {
            self.changed(chat);
        }
        Ok(changed > 0)
    }

    /// Marks the chat read here. Its count goes at once; the read receipts it owes wait in the
    /// store until they're sent ([`Self::due_receipts`]), so none is lost while offline.
    pub(crate) async fn mark_read(&self, chat: &str) -> Result<(), CoreError> {
        self.read_on(chat, ReadOn::ThisDevice).await
    }

    /// Marks the chat read: it was on another of the user's devices, which sent its receipts.
    pub(crate) async fn mark_read_elsewhere(&self, chat: &str) -> Result<(), CoreError> {
        self.read_on(chat, ReadOn::AnotherDevice).await
    }

    async fn read_on(&self, chat: &str, device: ReadOn) -> Result<(), CoreError> {
        let chat_owned = chat.to_owned();
        let changed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let changed = clear_unread(&tx, &chat_owned, device)?;
                tx.commit()?;
                Ok(changed)
            })
            .await?;
        if changed {
            self.changed(chat);
        }
        Ok(())
    }

    /// The read receipts still to send, of every chat, oldest message first.
    pub(crate) async fn due_receipts(&self) -> Result<Vec<DueReceipt>, CoreError> {
        self.db
            .call(|conn| {
                let mut stmt = conn.prepare_cached(
                    // messages_by_receipt: the same expression.
                    "SELECT chat, id, wire_chat, wire_sender FROM messages
                     WHERE receipt_pending <> 0 AND receipt_pending = 2
                     ORDER BY timestamp_ms, rowid",
                )?;
                stmt.query_map([], |r| {
                    Ok(DueReceipt {
                        chat: r.get(0)?,
                        id: r.get(1)?,
                        wire_chat: r.get(2)?,
                        wire_sender: r.get(3)?,
                    })
                })?
                .collect()
            })
            .await
    }

    /// The read receipts of `sent` went out (or never can).
    pub(crate) async fn receipts_sent(&self, sent: Vec<DueReceipt>) -> Result<(), CoreError> {
        self.db
            .call(move |conn| {
                let tx = conn.transaction()?;
                {
                    let mut done = tx.prepare_cached(
                        "UPDATE messages SET receipt_pending = 0
                         WHERE chat = ?1 AND id = ?2 AND receipt_pending = 2",
                    )?;
                    for receipt in &sent {
                        done.execute([&receipt.chat, &receipt.id])?;
                    }
                }
                tx.commit()
            })
            .await
    }

    /// Makes sure a chat exists (starting a new conversation).
    pub(crate) async fn ensure_chat(&self, jid: &str, is_group: bool) -> Result<(), CoreError> {
        let jid_owned = jid.to_owned();
        let inserted = self
            .db
            .call(move |conn| {
                conn.execute(
                    "INSERT OR IGNORE INTO chats (jid, is_group) VALUES (?1, ?2)",
                    params![jid_owned, is_group],
                )
            })
            .await?;
        if inserted > 0 {
            self.changed(jid);
        }
        Ok(())
    }

    pub(crate) async fn set_chat_name(&self, jid: &str, name: &str) -> Result<(), CoreError> {
        let (jid_owned, name) = (jid.to_owned(), name.to_owned());
        let changed = self
            .db
            .call(move |conn| {
                conn.execute(
                    "UPDATE chats SET name = ?2 WHERE jid = ?1 AND name IS NOT ?2",
                    params![jid_owned, name],
                )
            })
            .await?;
        if changed > 0 {
            self.changed(jid);
        }
        Ok(())
    }

    /// Records a contact's names (`jid` is an identity id). `None` leaves a name unchanged.
    pub(crate) async fn set_contact(
        &self,
        jid: &str,
        full_name: Option<String>,
        push_name: Option<String>,
    ) -> Result<(), CoreError> {
        if full_name.is_none() && push_name.is_none() {
            return Ok(());
        }
        let jid_owned = jid.to_owned();
        let changed = self
            .db
            .call(move |conn| set_contact_tx(conn, &jid_owned, full_name, push_name))
            .await?;
        if changed {
            // Names show in the chat list (direct chats) and timelines (group senders).
            self.changed(jid);
        }
        Ok(())
    }

    /// Records push names from history sync: `(JID as WhatsApp sent it, name)`.
    pub(crate) async fn set_push_names(
        &self,
        names: Vec<(String, String)>,
    ) -> Result<(), CoreError> {
        let changed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let mut changed = Vec::new();
                for (wire, name) in names {
                    let (id, _) = resolve_tx(&tx, std::slice::from_ref(&wire))?;
                    if set_contact_tx(&tx, &id, None, Some(name))? {
                        changed.push(id);
                    }
                }
                tx.commit()?;
                Ok(changed)
            })
            .await?;
        for id in changed {
            self.changed(&id);
        }
        Ok(())
    }

    pub(crate) async fn chat(&self, jid: &str) -> Result<Option<ChatRow>, CoreError> {
        let jid = jid.to_owned();
        self.db
            .call(move |conn| {
                conn.prepare_cached(&format!("{CHAT_QUERY} WHERE c.jid = ?1"))?
                    .query_row([&jid], chat_row)
                    .optional()?
                    .map(|row| with_latest(conn, row))
                    .transpose()
            })
            .await
    }

    /// Chats, most recently active first. Communities themselves aren't chats.
    pub(crate) async fn chats(&self, limit: usize) -> Result<Vec<ChatRow>, CoreError> {
        let limit = i64::try_from(limit).unwrap_or(i64::MAX);
        self.db
            .call(move |conn| {
                let rows: Vec<ChatRow> = {
                    // Channels only while they're shown (Preferences â€º WhatsApp Channels).
                    let channels = if crate::updates::channels_on() {
                        ""
                    } else {
                        "AND NOT c.is_channel"
                    };
                    let mut stmt = conn.prepare_cached(&format!(
                        "{CHAT_QUERY} WHERE c.jid NOT IN (SELECT jid FROM communities) {channels}
                         ORDER BY c.last_activity_ms IS NULL,
                                               c.last_activity_ms DESC LIMIT ?1"
                    ))?;
                    stmt.query_map([limit], chat_row)?
                        .collect::<rusqlite::Result<_>>()?
                };
                rows.into_iter().map(|row| with_latest(conn, row)).collect()
            })
            .await
    }

    /// Up to `limit` messages older than `before` (`(timestamp, rowid)`; `None`: the newest),
    /// oldest first, and whether older ones exist. `thread`: of that post and its answers;
    /// without, of the chat itself, which leaves answers out.
    pub(crate) async fn page(
        &self,
        chat: &str,
        thread: Option<&str>,
        before: Option<(i64, i64)>,
        limit: usize,
    ) -> Result<(Vec<MessageRow>, bool), CoreError> {
        let (chat, thread) = (chat.to_owned(), thread.map(ToOwned::to_owned));
        let limit = i64::try_from(limit).unwrap_or(i64::MAX);
        self.db
            .call(move |conn| {
                let (ts, rowid) = before.unwrap_or((i64::MAX, i64::MAX));
                let mut stmt = conn.prepare_cached(&format!(
                    "{MESSAGE_QUERY} WHERE {}
                       AND (m.timestamp_ms < ?3 OR (m.timestamp_ms = ?3 AND m.rowid < ?4))
                     ORDER BY m.timestamp_ms DESC, m.rowid DESC LIMIT ?5",
                    timeline_scope(thread.is_some())
                ))?;
                let mut rows: Vec<MessageRow> = stmt
                    .query_map(params![chat, thread, ts, rowid, limit + 1], message_row)?
                    .collect::<rusqlite::Result<_>>()?;
                let more = rows.len() > usize::try_from(limit).unwrap_or(usize::MAX);
                rows.truncate(usize::try_from(limit).unwrap_or(usize::MAX));
                rows.reverse();
                Ok((rows, more))
            })
            .await
    }

    /// All messages of the chat (or of `thread` in it, as in [`Self::page`]) at or after `from`
    /// (timestamp, rowid), oldest first.
    pub(crate) async fn since(
        &self,
        chat: &str,
        thread: Option<&str>,
        from: (i64, i64),
    ) -> Result<Vec<MessageRow>, CoreError> {
        let (chat, thread) = (chat.to_owned(), thread.map(ToOwned::to_owned));
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(&format!(
                    "{MESSAGE_QUERY} WHERE {}
                       AND (m.timestamp_ms > ?3 OR (m.timestamp_ms = ?3 AND m.rowid >= ?4))
                     ORDER BY m.timestamp_ms, m.rowid",
                    timeline_scope(thread.is_some())
                ))?;
                stmt.query_map(params![chat, thread, from.0, from.1], message_row)?
                    .collect()
            })
            .await
    }

    /// What was answered to posts `ids` of `chat`: those with answers, with how many and the
    /// latest. Deleted answers and ones that couldn't be sent don't count.
    pub(crate) async fn threads(
        &self,
        chat: &str,
        ids: Vec<String>,
    ) -> Result<Vec<ThreadRow>, CoreError> {
        const COUNTED: &str = "m.status <> -1 AND json_extract(m.body, '$.type') <> 'revoked'";
        let chat = chat.to_owned();
        let ids = serde_json::to_string(&ids).map_err(|e| CoreError::storage(e.to_string()))?;
        self.db
            .call(move |conn| {
                let counts = conn
                    .prepare_cached(&format!(
                        "SELECT m.thread_root, COUNT(*) FROM messages m
                         WHERE m.chat = ?1 AND m.thread_root IS NOT NULL
                           AND m.thread_root IN (SELECT value FROM json_each(?2)) AND {COUNTED}
                         GROUP BY m.thread_root"
                    ))?
                    .query_map(params![chat, ids], |r| Ok((r.get(0)?, r.get(1)?)))?
                    .collect::<rusqlite::Result<Vec<(String, u32)>>>()?;
                let mut latest = conn.prepare_cached(&format!(
                    "{MESSAGE_QUERY} WHERE m.chat = ?1 AND m.thread_root = ?2 AND {COUNTED}
                     ORDER BY m.timestamp_ms DESC, m.rowid DESC LIMIT 1"
                ))?;
                counts
                    .into_iter()
                    .map(|(root, replies)| {
                        let latest = latest.query_row([&chat, &root], message_row)?;
                        Ok(ThreadRow { root, replies, latest })
                    })
                    .collect()
            })
            .await
    }

    /// Whether message `id` of `chat` has answers under it.
    pub(crate) async fn has_answers(&self, chat: &str, id: &str) -> Result<bool, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT EXISTS (SELECT 1 FROM messages WHERE chat = ?1 AND thread_root = ?2)",
                    [chat, id],
                    |r| r.get(0),
                )
            })
            .await
    }

    /// The post message `id` of `chat` answers, if it's an answer.
    pub(crate) async fn thread_root(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<Option<String>, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT thread_root FROM messages
                     WHERE chat = ?1 AND id = ?2 AND thread_root IS NOT NULL LIMIT 1",
                    [chat, id],
                    |r| r.get(0),
                )
                .optional()
            })
            .await
    }

    /// Messages whose text (or caption, or poll question) matches `query`, newest first. A word
    /// that starts a word of someone's name also finds the messages mentioning them (written
    /// `@<number>`).
    pub(crate) async fn search(&self, query: MessageQuery) -> Result<Vec<FoundMessage>, CoreError> {
        self.db
            .call(move |conn| {
                let alternatives = query
                    .words
                    .iter()
                    .map(|word| numbers_named(conn, word))
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                let expression = if alternatives.iter().any(|numbers| !numbers.is_empty()) {
                    search::expression_with_alternatives(&query.words, &alternatives)
                } else {
                    query.expression.clone()
                };
                let mut stmt = conn.prepare_cached(&format!(
                    "SELECT m.chat, m.id, m.sender,
                            COALESCE(k.phonebook_name, k.full_name, m.sender_name, k.push_name),
                            (SELECT i.wire FROM identities i
                             WHERE i.id = m.sender AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1),
                            m.from_me, m.timestamp_ms, {}, json_extract(m.body, '$.mentions')
                     FROM messages_fts
                     JOIN messages m ON m.rowid = messages_fts.rowid
                     LEFT JOIN contacts k ON k.jid = m.sender
                     WHERE messages_fts MATCH ?1 AND m.timestamp_ms < ?2
                       AND (?4 IS NULL OR m.chat = ?4)
                     ORDER BY m.timestamp_ms DESC, m.rowid DESC LIMIT ?3",
                    search::snippet_sql("messages_fts")
                ))?;
                stmt.query_map(
                    params![
                        expression,
                        query.before_ms.unwrap_or(i64::MAX),
                        query.limit,
                        query.chat_id
                    ],
                    |row| {
                        Ok(FoundMessage {
                            chat: row.get(0)?,
                            id: row.get(1)?,
                            sender: row.get(2)?,
                            sender_name: row.get(3)?,
                            sender_phone: row.get(4)?,
                            from_me: row.get(5)?,
                            timestamp_ms: row.get(6)?,
                            snippet: row.get(7)?,
                            mentions: row
                                .get::<_, Option<String>>(8)?
                                .and_then(|json| serde_json::from_str(&json).ok())
                                .unwrap_or_default(),
                        })
                    },
                )?
                .collect()
            })
            .await
    }

    /// `(chat, id)` of every message with a file.
    pub(crate) async fn media_ids(&self) -> Result<Vec<(String, String)>, CoreError> {
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare("SELECT chat, id FROM messages WHERE media IS NOT NULL")?;
                stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?.collect()
            })
            .await
    }

    /// The oldest stored message of `chat`: (wire chat JID, id, from me, timestamp). Answers to
    /// posts don't count: the phone goes back from the chat's own messages.
    pub(crate) async fn oldest(
        &self,
        chat: &str,
    ) -> Result<Option<(String, String, bool, i64)>, CoreError> {
        let chat = chat.to_owned();
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT wire_chat, id, from_me, timestamp_ms FROM messages
                     WHERE chat = ?1 AND thread_root IS NULL
                     ORDER BY timestamp_ms, rowid LIMIT 1",
                    [chat],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                )
                .optional()
            })
            .await
    }

    /// Mutes `chat` until `until_ms` (-1: until unmuted), or unmutes it (`None`).
    pub(crate) async fn set_muted(
        &self,
        chat: &str,
        until_ms: Option<i64>,
    ) -> Result<(), CoreError> {
        let chat = chat.to_owned();
        self.db
            .call(move |conn| match until_ms {
                Some(until) => conn.execute(
                    "INSERT OR REPLACE INTO mutes (chat, until_ms) VALUES (?1, ?2)",
                    params![chat, until],
                ),
                None => conn.execute("DELETE FROM mutes WHERE chat = ?1", [chat]),
            })
            .await
            .map(drop)
    }

    /// Whether `chat` is muted at `now_ms`.
    pub(crate) async fn is_muted(&self, chat: &str, now_ms: i64) -> Result<bool, CoreError> {
        self.mute_end(chat)
            .await
            .map(|until| until.is_some_and(|until| until == -1 || until > now_ms))
    }

    /// When `chat`'s mute ends (Unix ms; -1: when unmuted), `None` if it was never muted. A mute
    /// that ended may still be there.
    pub(crate) async fn mute_end(&self, chat: &str) -> Result<Option<i64>, CoreError> {
        let chat = chat.to_owned();
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT until_ms FROM mutes WHERE chat = ?1",
                    [chat],
                    |row| row.get::<_, i64>(0),
                )
                .optional()
            })
            .await}

    pub(crate) async fn set_chat_flags(
        &self,
        jid: &str,
        pinned: Option<bool>,
        archived: Option<bool>,
    ) -> Result<(), CoreError> {
        let jid_owned = jid.to_owned();
        let changed = self
            .db
            .call(move |conn| {
                conn.execute(
                    "UPDATE chats SET pinned = COALESCE(?2, pinned), archived = COALESCE(?3, archived)
                     WHERE jid = ?1
                       AND (pinned IS NOT COALESCE(?2, pinned)
                            OR archived IS NOT COALESCE(?3, archived))",
                    params![jid_owned, pinned, archived],
                )
            })
            .await?;
        if changed > 0 {
            self.changed(jid);
        }
        Ok(())
    }

    /// The phone number (digits) of a person known by `id` (a phone-number or LID identity).
    pub(crate) async fn phone_of(&self, id: &str) -> Result<Option<String>, CoreError> {
        let digits = |wire: &str| -> String {
            wire.split(['@', ':'])
                .next()
                .unwrap_or_default()
                .chars()
                .filter(char::is_ascii_digit)
                .collect()
        };
        if id.ends_with("@s.whatsapp.net") {
            return Ok(Some(digits(id)).filter(|d| !d.is_empty()));
        }
        let id = id.to_owned();
        let wire: Option<String> = self
            .db
            .call(move |conn| {
                conn.query_row(
                    &format!(
                        "SELECT wire FROM identities
                         WHERE id = {ID_OF_1} AND wire LIKE '%@s.whatsapp.net' LIMIT 1"
                    ),
                    [id],
                    |row| row.get(0),
                )
                .optional()
            })
            .await?;
        Ok(wire.map(|w| digits(&w)).filter(|d| !d.is_empty()))
    }

    /// Every JID form known for a person (`id`: an identity id or any JID form of them),
    /// including `id` itself.
    pub(crate) async fn forms_of(&self, id: &str) -> Result<Vec<String>, CoreError> {
        let id = id.to_owned();
        self.db
            .call(move |conn| {
                let mut statement = conn.prepare_cached(&format!(
                    "SELECT wire FROM identities WHERE id = {ID_OF_1} UNION SELECT ?1"
                ))?;
                let forms = statement
                    .query_map([id], |row| row.get(0))?
                    .collect::<rusqlite::Result<Vec<String>>>()?;
                Ok(forms)
            })
            .await
    }

    /// Forgets address-book names that are only a number (see `looks_like_number`): 0.1 took
    /// them from history sync, where they are often a partly hidden phone number. Returns how
    /// many were forgotten.
    pub(crate) async fn forget_number_names(&self) -> Result<usize, CoreError> {
        let forgotten = self
            .db
            .call(|conn| {
                let tx = conn.transaction()?;
                let numbers: Vec<String> = {
                    let mut statement = tx.prepare(
                        "SELECT jid, full_name FROM contacts WHERE full_name IS NOT NULL",
                    )?;
                    statement
                        .query_map([], |row| {
                            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
                        })?
                        .filter_map(Result::ok)
                        .filter(|(_, name)| looks_like_number(name))
                        .map(|(jid, _)| jid)
                        .collect()
                };
                for jid in &numbers {
                    tx.execute("UPDATE contacts SET full_name = NULL WHERE jid = ?1", [jid])?;
                }
                tx.commit()?;
                Ok(numbers)
            })
            .await?;
        for jid in &forgotten {
            self.changed(jid);
        }
        Ok(forgotten.len())
    }

    /// The chat's recent plain-text messages that can be shared with people added to it
    /// (WhatsApp's group history sharing): sent or received since `since_ms`, not disappearing,
    /// newest first, at most `limit`.
    pub(crate) async fn shareable_history(
        &self,
        chat: &str,
        since_ms: i64,
        limit: u32,
    ) -> Result<Vec<ShareableMessage>, CoreError> {
        let chat = chat.to_owned();
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare(
                    "SELECT id, from_me, wire_sender, json_extract(body, '$.text'), timestamp_ms
                     FROM messages
                     WHERE chat = ?1 AND timestamp_ms >= ?2 AND thread_root IS NULL
                       AND json_extract(body, '$.type') = 'text'
                       AND json_extract(body, '$.expires_ms') IS NULL
                       AND status IN (1, 2, 3, 10)
                     ORDER BY timestamp_ms DESC LIMIT ?3",
                )?;
                stmt.query_map(params![chat, since_ms, limit], |r| {
                    Ok(ShareableMessage {
                        id: r.get(0)?,
                        from_me: r.get(1)?,
                        wire_sender: r.get(2)?,
                        text: r.get::<_, Option<String>>(3)?.unwrap_or_default(),
                        timestamp_ms: r.get(4)?,
                    })
                })?
                .filter(|m| m.as_ref().map_or(true, |m| !m.text.is_empty()))
                .collect::<rusqlite::Result<Vec<_>>>()
            })
            .await
    }

    /// Locks or unlocks a chat (WhatsApp's chat lock); `true` if that changed it.
    pub(crate) async fn set_locked(&self, jid: &str, locked: bool) -> Result<bool, CoreError> {
        let jid = jid.to_owned();
        let changed = self
            .db
            .call(move |conn| {
                conn.execute(
                    "UPDATE chats SET locked = ?2 WHERE jid = ?1 AND locked IS NOT ?2",
                    params![jid, locked],
                )
            })
            .await?;
        Ok(changed > 0)
    }

    /// The chats locked on WhatsApp.
    pub(crate) async fn locked_chats(&self) -> Result<Vec<String>, CoreError> {
        self.db
            .call(|conn| {
                let mut stmt = conn.prepare("SELECT jid FROM chats WHERE locked = 1 ORDER BY jid")?;
                stmt.query_map([], |r| r.get(0))?
                    .collect::<rusqlite::Result<Vec<String>>>()
            })
            .await
    }

    /// `member`'s tag in group `chat` as of `at_ms` (empty: they removed it), unless a newer
    /// change is stored already. `true` if it changed.
    pub(crate) async fn set_member_label(
        &self,
        chat: &str,
        member: &str,
        label: &str,
        at_ms: i64,
    ) -> Result<bool, CoreError> {
        let (chat_owned, member, label) = (chat.to_owned(), member.to_owned(), label.trim().to_owned());
        let changed = self
            .db
            .call(move |conn| {
                conn.execute(
                    "INSERT INTO member_labels (chat, member, label, at_ms) VALUES (?1, ?2, ?3, ?4)
                     ON CONFLICT (chat, member) DO UPDATE SET label = excluded.label, at_ms = excluded.at_ms
                     WHERE excluded.at_ms >= member_labels.at_ms AND excluded.label IS NOT member_labels.label",
                    params![chat_owned, member, label, at_ms],
                )
            })
            .await?;
        if changed > 0 {
            self.changed(chat);
        }
        Ok(changed > 0)
    }

    /// The members' tags in group `chat` (identity id → tag), without empty ones.
    pub(crate) async fn member_labels(
        &self,
        chat: &str,
    ) -> Result<std::collections::HashMap<String, String>, CoreError> {
        let chat = chat.to_owned();
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare(
                    "SELECT member, label FROM member_labels WHERE chat = ?1 AND label != ''",
                )?;
                stmt.query_map([chat], |r| Ok((r.get(0)?, r.get(1)?)))?
                    .collect::<rusqlite::Result<std::collections::HashMap<String, String>>>()
            })
            .await
    }

    /// Marks a chat as unread (or not).
    pub(crate) async fn set_marked_unread(&self, jid: &str, unread: bool) -> Result<(), CoreError> {
        let jid_owned = jid.to_owned();
        let changed = self
            .db
            .call(move |conn| {
                conn.execute(
                    "UPDATE chats SET marked_unread = ?2 WHERE jid = ?1 AND marked_unread IS NOT ?2",
                    params![jid_owned, unread],
                )
            })
            .await?;
        if changed > 0 {
            self.changed(jid);
        }
        Ok(())
    }

    /// The chat's pictures and videos, files or links, newest first (before `before_ms`).
    pub(crate) async fn gallery(
        &self,
        chat: &str,
        kind: estuary_base::api::types::GalleryKind,
        before_ms: Option<i64>,
        limit: u32,
    ) -> Result<Vec<MessageRow>, CoreError> {
        use estuary_base::api::types::GalleryKind;
        let condition = match kind {
            GalleryKind::Media => {
                "json_extract(m.body, '$.type') = 'media'
                 AND json_extract(m.body, '$.kind') IN ('image', 'video')"
            }
            GalleryKind::Files => {
                "json_extract(m.body, '$.type') = 'media'
                 AND json_extract(m.body, '$.kind') IN ('document', 'audio')"
            }
            GalleryKind::Links => {
                "json_extract(m.body, '$.type') = 'text'
                 AND (json_extract(m.body, '$.text') LIKE '%https://%'
                      OR json_extract(m.body, '$.text') LIKE '%http://%')"
            }
        };
        let chat = chat.to_owned();
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare(&format!(
                    "{MESSAGE_QUERY} WHERE m.chat = ?1 AND m.timestamp_ms < ?2
                       AND m.thread_root IS NULL AND {condition}
                     ORDER BY m.timestamp_ms DESC, m.rowid DESC LIMIT ?3"
                ))?;
                stmt.query_map(
                    params![chat, before_ms.unwrap_or(i64::MAX), limit],
                    message_row,
                )?
                .collect::<rusqlite::Result<Vec<_>>>()
            })
            .await
    }

    /// Records the groups we're in (names, communities and which community each belongs to):
    /// the server's whole list, asked for at `asked_ms`. A group we have that isn't in it was
    /// left, unless it's one of `joined_since` (joined while the list was on its way). An empty
    /// list says nothing about that: it's more likely a failed answer.
    pub(crate) async fn set_groups(
        &self,
        groups: Vec<GroupInfo>,
        asked_ms: i64,
        joined_since: Vec<String>,
    ) -> Result<(), CoreError> {
        let to_json =
            |ids: &[&str]| serde_json::to_string(ids).map_err(|e| CoreError::storage(e.to_string()));
        let listed: Vec<&str> = groups.iter().map(|g| g.jid.as_str()).collect();
        let listed_json = to_json(&listed)?;
        let present: Vec<&str> =
            listed.iter().copied().chain(joined_since.iter().map(String::as_str)).collect();
        let present_json = to_json(&present)?;
        self.db
            .call(move |conn| {
                let tx = conn.transaction()?;
                if !groups.is_empty() {
                    // Before the communities are replaced: one just left isn't a group chat.
                    mark_left_tx(&tx, &present_json, asked_ms)?;
                    // Left after the list was asked for: it may still name the group.
                    tx.execute(
                        "UPDATE chats SET left_ms = NULL
                         WHERE left_ms <= ?2 AND jid IN (SELECT value FROM json_each(?1))",
                        params![listed_json, asked_ms],
                    )?;
                }
                tx.execute("DELETE FROM communities", [])?;
                for group in &groups {
                    if group.is_community {
                        tx.execute(
                            "INSERT INTO communities (jid, name, member_count) VALUES (?1, ?2, ?3)",
                            params![
                                group.jid,
                                Some(&group.name).filter(|n| !n.is_empty()),
                                group.member_count
                            ],
                        )?;
                    } else {
                        tx.execute(
                            "INSERT INTO chats (jid, name, is_group, parent) VALUES (?1, ?2, 1, ?3)
                             ON CONFLICT (jid) DO UPDATE SET
                                 name = COALESCE(excluded.name, chats.name),
                                 parent = excluded.parent",
                            params![
                                group.jid,
                                Some(&group.name).filter(|n| !n.is_empty()),
                                group.parent
                            ],
                        )?;
                    }
                }
                tx.commit()
            })
            .await?;
        self.changed("");
        Ok(())
    }

    /// Records that the user left group `chat` or was removed from it (`at_ms`), or that they're
    /// in it again (`None`). Communities themselves and channels are never marked. The first
    /// time kept is when they left. Returns whether that changed anything.
    pub(crate) async fn set_left(
        &self,
        chat: &str,
        at_ms: Option<i64>,
    ) -> Result<bool, CoreError> {
        let chat_owned = chat.to_owned();
        let changed = self
            .db
            .call(move |conn| match at_ms {
                Some(at_ms) => conn.execute(
                    "UPDATE chats SET left_ms = ?2
                     WHERE jid = ?1 AND left_ms IS NULL AND is_group AND NOT is_channel
                       AND jid NOT IN (SELECT jid FROM communities)",
                    params![chat_owned, at_ms],
                ),
                None => conn.execute(
                    "UPDATE chats SET left_ms = NULL WHERE jid = ?1 AND left_ms IS NOT NULL",
                    [chat_owned],
                ),
            })
            .await?;
        if changed > 0 {
            self.changed(chat);
        }
        Ok(changed > 0)
    }

    /// When the user left group `chat` or was removed from it (Unix ms); `None` while they're in
    /// it, and for every other chat.
    pub(crate) async fn left_ms(&self, chat: &str) -> Result<Option<i64>, CoreError> {
        let chat = chat.to_owned();
        self.db
            .call(move |conn| {
                conn.prepare_cached("SELECT left_ms FROM chats WHERE jid = ?1")?
                    .query_row([chat], |r| r.get(0))
                    .optional()
                    .map(Option::flatten)
            })
            .await
    }

    /// Ids of people we only know by LID (no phone number yet), whose names can't be matched
    /// to the address book.
    pub(crate) async fn lid_only_ids(&self) -> Result<Vec<String>, CoreError> {
        self.db
            .call(|conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT DISTINCT i.id FROM identities i
                     WHERE i.id LIKE '%@lid'
                       AND NOT EXISTS (SELECT 1 FROM identities p
                                       WHERE p.id = i.id AND p.wire LIKE '%@s.whatsapp.net')",
                )?;
                stmt.query_map([], |r| r.get(0))?.collect()
            })
            .await
    }

    /// Records that each list of JID forms (phone number, LID) is one person, merging what is
    /// stored under them. Lists whose forms are already linked are skipped. Returns how many
    /// people gained a link.
    pub(crate) async fn link_identities(
        &self,
        people: Vec<Vec<String>>,
    ) -> Result<usize, CoreError> {
        let linked = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let mut linked = 0;
                {
                    let mut lookup =
                        tx.prepare_cached("SELECT id FROM identities WHERE wire = ?1")?;
                    for forms in &people {
                        let mut ids = Vec::with_capacity(forms.len());
                        for form in forms {
                            ids.push(
                                lookup
                                    .query_row([form], |r| r.get::<_, String>(0))
                                    .optional()?,
                            );
                        }
                        let first = ids.first().cloned().flatten();
                        if first.is_some() && ids.iter().all(|id| *id == first) {
                            continue;
                        }
                        resolve_tx(&tx, forms)?;
                        linked += 1;
                    }
                }
                tx.commit()?;
                Ok(linked)
            })
            .await?;
        if linked > 0 {
            // Chats and senders may have merged anywhere.
            self.changed("");
        }
        Ok(linked)
    }

    /// Identities that hold more than one LID, with their forms: several people merged into one
    /// (each person has one LID). 0.8.0 did that on group calls (see [`would_join_two_people`]).
    pub(crate) async fn merged_people(&self) -> Result<Vec<(String, Vec<String>)>, CoreError> {
        self
            .db
            .call(|conn| {
                let ids = conn
                    .prepare(
                        "SELECT id FROM identities GROUP BY id
                         HAVING SUM(substr(wire, instr(wire, '@') + 1) LIKE '%lid') > 1",
                    )?
                    .query_map([], |r| r.get::<_, String>(0))?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                let mut wires_of = conn.prepare("SELECT wire FROM identities WHERE id = ?1")?;
                ids.into_iter()
                    .map(|id| {
                        let wires = wires_of
                            .query_map([&id], |r| r.get::<_, String>(0))?
                            .collect::<rusqlite::Result<Vec<_>>>()?;
                        Ok((id, wires))
                    })
                    .collect::<rusqlite::Result<Vec<_>>>()
            })
            .await
    }

    /// Undoes a merge of several people into identity `old`: each list in `people` is one
    /// person's forms. Each gets an id of their own again (their phone number, else their LID;
    /// whoever has `old` among their forms keeps it, and ids made the usual way come back as they
    /// were, so pins, mutes and drafts stored under them return too). What the merge moved goes
    /// back by how WhatsApp addressed it: messages by `wire_chat` and `wire_sender`; reactions,
    /// receipts, deliveries and votes in direct chats by their message. Names start over: the
    /// latest name each sent with a message, and the phone's contacts (WhatsApp's own names come
    /// with the next sync of its contacts). Returns how many people were split off.
    pub(crate) async fn split_identity(
        &self,
        old: String,
        people: Vec<Vec<String>>,
    ) -> Result<usize, CoreError> {
        let split = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let split = split_identity_tx(&tx, &old, &people)?;
                tx.commit()?;
                Ok(split)
            })
            .await?;
        if split > 0 {
            self.changed("");
        }
        Ok(split)
    }

    /// Records that `reader` read messages `ids` of `chat` (the first time counts), which makes
    /// ours among them read.
    pub(crate) async fn add_read_receipts(
        &self,
        chat: &str,
        ids: Vec<String>,
        reader: String,
        timestamp_ms: i64,
    ) -> Result<(), CoreError> {
        let chat_owned = chat.to_owned();
        let changed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let mut changed = 0;
                {
                    let mut insert = tx.prepare_cached(
                        "INSERT OR IGNORE INTO receipts (chat, id, reader, timestamp_ms)
                         VALUES (?1, ?2, ?3, ?4)",
                    )?;
                    for id in &ids {
                        changed += insert.execute(params![chat_owned, id, reader, timestamp_ms])?;
                    }
                }
                changed += raise_status(&tx, &chat_owned, &ids, Status::Read)?;
                tx.commit()?;
                Ok(changed)
            })
            .await?;
        if changed > 0 {
            self.changed(chat);
        }
        Ok(())
    }

    /// Who read which of messages `ids` of `chat`.
    pub(crate) async fn read_receipts(
        &self,
        chat: &str,
        ids: Vec<String>,
    ) -> Result<Vec<ReceiptRow>, CoreError> {
        let chat = chat.to_owned();
        let ids = serde_json::to_string(&ids).map_err(|e| CoreError::storage(e.to_string()))?;
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT r.id, r.reader, COALESCE(k.phonebook_name, k.full_name, k.push_name),
                            (SELECT i.wire FROM identities i
                             WHERE i.id = r.reader AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1),
                            r.timestamp_ms
                     FROM receipts r LEFT JOIN contacts k ON k.jid = r.reader
                     WHERE r.chat = ?1 AND r.id IN (SELECT value FROM json_each(?2))",
                )?;
                stmt.query_map(params![chat, ids], |row| {
                    Ok(ReceiptRow {
                        id: row.get(0)?,
                        reader: row.get(1)?,
                        name: row.get(2)?,
                        phone: row.get(3)?,
                        timestamp_ms: row.get(4)?,
                    })
                })?
                .collect()
            })
            .await
    }

    /// Records that messages `ids` of `chat` reached `recipient` (the first time counts), which
    /// makes ours among them delivered. Who they reached only shows in "Message info", so only
    /// that is a change to the chat.
    pub(crate) async fn add_deliveries(
        &self,
        chat: &str,
        ids: Vec<String>,
        recipient: String,
        timestamp_ms: i64,
    ) -> Result<(), CoreError> {
        let chat_owned = chat.to_owned();
        let changed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                {
                    let mut insert = tx.prepare_cached(
                        "INSERT OR IGNORE INTO deliveries (chat, id, recipient, timestamp_ms)
                         VALUES (?1, ?2, ?3, ?4)",
                    )?;
                    for id in &ids {
                        insert.execute(params![chat_owned, id, recipient, timestamp_ms])?;
                    }
                }
                let changed = raise_status(&tx, &chat_owned, &ids, Status::Delivered)?;
                tx.commit()?;
                Ok(changed)
            })
            .await?;
        if changed > 0 {
            self.changed(chat);
        }
        Ok(())
    }

    /// When message `id` of `chat` was sent and last edited, and who it reached and who read it
    /// (newest first). `None` if it isn't stored.
    pub(crate) async fn message_receipts(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<Option<MessageReceipts>, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                let Some((timestamp_ms, from_me, sender, edited_ms, status)) = conn
                    .query_row(
                        "SELECT m.timestamp_ms, m.from_me, m.sender,
                                (SELECT MAX(e.timestamp_ms) FROM edits e
                                 WHERE e.chat = m.chat AND e.id = m.id),
                                m.status
                         FROM messages m WHERE m.chat = ?1 AND m.id = ?2
                         ORDER BY m.from_me DESC LIMIT 1",
                        params![chat, id],
                        |r| {
                            Ok((
                                r.get(0)?,
                                r.get(1)?,
                                r.get(2)?,
                                r.get(3)?,
                                Status::from_i64(r.get(4)?),
                            ))
                        },
                    )
                    .optional()?
                else {
                    return Ok(None);
                };
                // Both tables name the person in their third column.
                let people = |table: &str, person: &str| -> rusqlite::Result<Vec<ReceiptRow>> {
                    let mut stmt = conn.prepare_cached(&format!(
                        "SELECT t.id, t.{person}, COALESCE(k.phonebook_name, k.full_name, k.push_name),
                                (SELECT i.wire FROM identities i
                                 WHERE i.id = t.{person} AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1),
                                t.timestamp_ms
                         FROM {table} t LEFT JOIN contacts k ON k.jid = t.{person}
                         WHERE t.chat = ?1 AND t.id = ?2
                         ORDER BY t.timestamp_ms DESC"
                    ))?;
                    stmt.query_map(params![chat, id], |row| {
                        Ok(ReceiptRow {
                            id: row.get(0)?,
                            reader: row.get(1)?,
                            name: row.get(2)?,
                            phone: row.get(3)?,
                            timestamp_ms: row.get(4)?,
                        })
                    })?
                    .collect()
                };
                Ok(Some(MessageReceipts {
                    timestamp_ms,
                    from_me,
                    sender,
                    edited_ms,
                    status,
                    read: people("receipts", "reader")?,
                    delivered: people("deliveries", "recipient")?,
                }))
            })
            .await
    }

    /// The stored message (media reference) of `chat`'s message `id`.
    pub(crate) async fn media_blob(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<Option<Vec<u8>>, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT media FROM messages WHERE chat = ?1 AND id = ?2",
                    params![chat, id],
                    |row| row.get::<_, Option<Vec<u8>>>(0),
                )
                .optional()
                .map(Option::flatten)
            })
            .await
    }

    /// Sets `voter`'s choice in poll `poll` (an empty list takes the vote back).
    pub(crate) async fn set_poll_vote(
        &self,
        chat: &str,
        poll: &str,
        voter: &str,
        options: Vec<String>,
        timestamp_ms: i64,
    ) -> Result<(), CoreError> {
        let options =
            serde_json::to_string(&options).map_err(|e| CoreError::storage(e.to_string()))?;
        let (chat_owned, poll, voter) = (chat.to_owned(), poll.to_owned(), voter.to_owned());
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT INTO poll_votes (chat, poll, voter, options, timestamp_ms)
                     VALUES (?1, ?2, ?3, ?4, ?5)
                     ON CONFLICT (chat, poll, voter) DO UPDATE
                     SET options = excluded.options, timestamp_ms = excluded.timestamp_ms
                     WHERE excluded.timestamp_ms >= poll_votes.timestamp_ms",
                    params![chat_owned, poll, voter, options, timestamp_ms],
                )
            })
            .await?;
        self.changed(chat);
        Ok(())
    }

    /// The votes in polls `polls` of `chat`, with who voted.
    pub(crate) async fn poll_votes(
        &self,
        chat: &str,
        polls: Vec<String>,
    ) -> Result<Vec<PollVoteRow>, CoreError> {
        let chat = chat.to_owned();
        let polls = serde_json::to_string(&polls).map_err(|e| CoreError::storage(e.to_string()))?;
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT v.poll, v.voter, v.options,
                            COALESCE(k.phonebook_name, k.full_name, k.push_name),
                            (SELECT i.wire FROM identities i
                             WHERE i.id = v.voter AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1)
                     FROM poll_votes v LEFT JOIN contacts k ON k.jid = v.voter
                     WHERE v.chat = ?1 AND v.poll IN (SELECT value FROM json_each(?2))
                     ORDER BY v.timestamp_ms",
                )?;
                stmt.query_map(params![chat, polls], |r| {
                    let options: String = r.get(2)?;
                    Ok(PollVoteRow {
                        poll: r.get(0)?,
                        voter: r.get(1)?,
                        options: serde_json::from_str(&options).unwrap_or_default(),
                        name: r.get(3)?,
                        phone: r.get(4)?,
                    })
                })?
                .collect()
            })
            .await
    }

    /// Pins or unpins a message.
    pub(crate) async fn set_pin(
        &self,
        chat: &str,
        id: &str,
        pinned: bool,
        timestamp_ms: i64,
    ) -> Result<(), CoreError> {
        let (chat_owned, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                if pinned {
                    conn.execute(
                        "INSERT OR REPLACE INTO pins (chat, id, timestamp_ms) VALUES (?1, ?2, ?3)",
                        params![chat_owned, id, timestamp_ms],
                    )
                } else {
                    conn.execute(
                        "DELETE FROM pins WHERE chat = ?1 AND id = ?2",
                        params![chat_owned, id],
                    )
                }
            })
            .await?;
        self.changed(chat);
        Ok(())
    }

    /// The pinned messages of `chat`, oldest pin first.
    pub(crate) async fn pins(&self, chat: &str) -> Result<Vec<String>, CoreError> {
        let chat = chat.to_owned();
        self.db
            .call(move |conn| {
                let mut stmt = conn
                    .prepare_cached("SELECT id FROM pins WHERE chat = ?1 ORDER BY timestamp_ms")?;
                stmt.query_map([chat], |r| r.get(0))?.collect()
            })
            .await
    }

    /// Earlier versions of message `id`: (body, when it was replaced).
    pub(crate) async fn edits(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<Vec<(StoredBody, i64)>, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT body, timestamp_ms FROM edits WHERE chat = ?1 AND id = ?2 ORDER BY rowid",
                )?;
                stmt.query_map(params![chat, id], |r| {
                    let body: String = r.get(0)?;
                    Ok((serde_json::from_str(&body).unwrap_or(StoredBody::Pending), r.get(1)?))
                })?
                .collect()
            })
            .await
    }

    /// The text body and time of message `id`.
    pub(crate) async fn message_body(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<Option<(StoredBody, i64, String)>, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT body, timestamp_ms, sender FROM messages WHERE chat = ?1 AND id = ?2",
                    params![chat, id],
                    |r| {
                        let body: String = r.get(0)?;
                        Ok((
                            serde_json::from_str(&body).unwrap_or(StoredBody::Pending),
                            r.get(1)?,
                            r.get(2)?,
                        ))
                    },
                )
                .optional()
            })
            .await
    }

    /// Removes a message (one that failed to send), and the answers to it, which showed nowhere
    /// else.
    pub(crate) async fn delete_message(&self, chat: &str, id: &str) -> Result<(), CoreError> {
        let (chat_owned, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                let tx = conn.transaction()?;
                delete_message_tx(&tx, &chat_owned, &id)?;
                tx.commit()
            })
            .await?;
        self.changed(chat);
        Ok(())
    }

    /// Deletes `chat`'s messages up to `upto_ms` and what hangs on them (reactions, receipts,
    /// votes, …), as clearing the chat on the phone does. `forget`: the chat goes from the list
    /// too, as deleting it does (a new message brings it back). Returns whether anything went.
    pub(crate) async fn clear_chat(
        &self,
        chat: &str,
        upto_ms: i64,
        forget: bool,
    ) -> Result<bool, CoreError> {
        let chat_owned = chat.to_owned();
        let changed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let chat = chat_owned.as_str();
                let mut gone = tx.execute(
                    "DELETE FROM messages WHERE chat = ?1 AND timestamp_ms <= ?2",
                    params![chat, upto_ms],
                )?;
                // Answers to posts that went show nowhere any more.
                gone += tx.execute(
                    "DELETE FROM messages WHERE chat = ?1 AND thread_root IS NOT NULL
                       AND thread_root NOT IN (SELECT id FROM messages WHERE chat = ?1)",
                    [chat],
                )?;
                // What belonged to the messages deleted.
                for (table, column) in [
                    ("receipts", "id"),
                    ("deliveries", "id"),
                    ("reactions", "target"),
                    ("poll_votes", "poll"),
                    ("pins", "id"),
                    ("edits", "id"),
                    ("pending_revokes", "id"),
                    ("reuploads", "id"),
                ] {
                    tx.execute(
                        &format!(
                            "DELETE FROM {table} WHERE chat = ?1 AND {column} NOT IN
                                 (SELECT id FROM messages WHERE chat = ?1)"
                        ),
                        [chat],
                    )?;
                }
                let left: i64 = tx.query_row(
                    "SELECT COUNT(*) FROM messages WHERE chat = ?1",
                    [chat],
                    |r| r.get(0),
                )?;
                if forget && left == 0 {
                    gone += tx.execute("DELETE FROM chats WHERE jid = ?1", [chat])?;
                } else {
                    tx.execute(
                        "UPDATE chats SET unread_count = 0, unread_mentions = 0, marked_unread = 0
                         WHERE jid = ?1",
                        [chat],
                    )?;
                }
                tx.commit()?;
                Ok(gone > 0)
            })
            .await?;
        self.changed(chat);
        Ok(changed)
    }

    /// Notes one of the user's messages WhatsApp holds until its time (see `scheduled`).
    pub(crate) async fn put_scheduled_out(&self, row: ScheduledOutRow) -> Result<(), CoreError> {
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT OR REPLACE INTO scheduled_out (chat, id, reveal_key_id, at_ms, text, message)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                    params![row.chat, row.id, row.reveal_key_id, row.at_ms, row.text, row.message],
                )
            })
            .await
            .map(drop)}

    /// The user's messages WhatsApp holds in `chat`, soonest first.
    pub(crate) async fn scheduled_out(&self, chat: &str) -> Result<Vec<ScheduledOutRow>, CoreError> {
        let chat = chat.to_owned();
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare(
                    "SELECT chat, id, reveal_key_id, at_ms, text, message FROM scheduled_out
                     WHERE chat = ?1 ORDER BY at_ms",
                )?;
                stmt.query_map([chat], scheduled_out_row)?
                    .collect::<rusqlite::Result<Vec<_>>>()
            })
            .await}

    /// Takes (and forgets) the held message `id` of `chat`, or (`id` `None`) the one with
    /// `reveal_key_id`.
    pub(crate) async fn take_scheduled_out(
        &self,
        chat_id: Option<(&str, &str)>,
        reveal_key_id: Option<&str>,
    ) -> Result<Option<ScheduledOutRow>, CoreError> {
        let key = chat_id.map(|(c, i)| (c.to_owned(), i.to_owned()));
        let reveal = reveal_key_id.map(ToOwned::to_owned);
        self.db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let row = match (&key, &reveal) {
                    (Some((chat, id)), _) => tx
                        .query_row(
                            "SELECT chat, id, reveal_key_id, at_ms, text, message FROM scheduled_out
                             WHERE chat = ?1 AND id = ?2",
                            params![chat, id],
                            scheduled_out_row,
                        )
                        .optional()?,
                    (None, Some(reveal)) => tx
                        .query_row(
                            "SELECT chat, id, reveal_key_id, at_ms, text, message FROM scheduled_out
                             WHERE reveal_key_id = ?1",
                            [reveal],
                            scheduled_out_row,
                        )
                        .optional()?,
                    (None, None) => None,
                };
                if let Some(row) = &row {
                    tx.execute(
                        "DELETE FROM scheduled_out WHERE chat = ?1 AND id = ?2",
                        params![row.chat, row.id],
                    )?;
                }
                tx.commit()?;
                Ok(row)
            })
            .await}

    /// Keeps a sealed scheduled message until its key comes (see `scheduled`).
    pub(crate) async fn put_sealed(&self, sealed: SealedRow) -> Result<(), CoreError> {
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT OR REPLACE INTO sealed (reveal_key_id, chat, sender, sender_alt,
                         from_me, id, push_name, timestamp_ms, message)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
                    params![
                        sealed.reveal_key_id,
                        sealed.chat,
                        sealed.sender,
                        sealed.sender_alt,
                        sealed.from_me,
                        sealed.id,
                        sealed.push_name,
                        sealed.timestamp_ms,
                        sealed.message,
                    ],
                )
            })
            .await
            .map(drop)}

    /// The sealed message `reveal_key_id` names, forgotten here (it's opened now).
    pub(crate) async fn take_sealed(&self, reveal_key_id: &str) -> Result<Option<SealedRow>, CoreError> {
        let key = reveal_key_id.to_owned();
        self.db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let row = tx
                    .query_row(
                        "SELECT reveal_key_id, chat, sender, sender_alt, from_me, id, push_name,
                                timestamp_ms, message
                         FROM sealed WHERE reveal_key_id = ?1",
                        [&key],
                        |r| {
                            Ok(SealedRow {
                                reveal_key_id: r.get(0)?,
                                chat: r.get(1)?,
                                sender: r.get(2)?,
                                sender_alt: r.get(3)?,
                                from_me: r.get(4)?,
                                id: r.get(5)?,
                                push_name: r.get(6)?,
                                timestamp_ms: r.get(7)?,
                                message: r.get(8)?,
                            })
                        },
                    )
                    .optional()?;
                tx.execute("DELETE FROM sealed WHERE reveal_key_id = ?1", [&key])?;
                tx.commit()?;
                Ok(row)
            })
            .await}

    /// Where the file of message `id` is since its sender's phone uploaded it again, if it did.
    pub(crate) async fn reupload_path(&self, chat: &str, id: &str) -> Result<Option<String>, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT direct_path FROM reuploads WHERE chat = ?1 AND id = ?2",
                    params![chat, id],
                    |r| r.get(0),
                )
                .optional()
            })
            .await}

    /// Notes where the file of message `id` is now (see [`Self::reupload_path`]).
    pub(crate) async fn set_reupload_path(
        &self,
        chat: &str,
        id: &str,
        direct_path: &str,
    ) -> Result<(), CoreError> {
        let (chat, id, path) = (chat.to_owned(), id.to_owned(), direct_path.to_owned());
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT OR REPLACE INTO reuploads (chat, id, direct_path) VALUES (?1, ?2, ?3)",
                    params![chat, id, path],
                )
            })
            .await
            .map(drop)}

    /// The time of `chat`'s newest message (Unix ms), `None` if it has none.
    pub(crate) async fn last_message_ms(&self, chat: &str) -> Result<Option<i64>, CoreError> {
        let chat = chat.to_owned();
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT MAX(timestamp_ms) FROM messages WHERE chat = ?1",
                    [chat],
                    |r| r.get(0),
                )
            })
            .await}

    /// The status of our message `id` in `chat`; `None` if we have no such message.
    pub(crate) async fn own_status(&self, chat: &str, id: &str) -> Result<Option<Status>, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        let status: Option<i64> = self
            .db
            .call(move |conn| {
                conn.query_row(
                    "SELECT status FROM messages WHERE chat = ?1 AND id = ?2 AND from_me = 1",
                    params![chat, id],
                    |r| r.get(0),
                )
                .optional()
            })
            .await?;
        Ok(status.map(Status::from_i64))
    }

    /// Marks our messages still "being sent" as failed, with `reason`. For when the store opens:
    /// nothing is sending them any more (the app stopped mid-send), and they would show as being
    /// sent forever. Retrying sends one with the same id, so nobody gets it twice.
    pub(crate) async fn fail_interrupted_sends(&self, reason: &str) -> Result<usize, CoreError> {
        let reason = reason.to_owned();
        let chats = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let chats = {
                    let mut stmt = tx.prepare(
                        "SELECT DISTINCT chat FROM messages WHERE from_me = 1 AND status = 0",
                    )?;
                    stmt.query_map([], |r| r.get::<_, String>(0))?
                        .collect::<rusqlite::Result<Vec<_>>>()?
                };
                tx.execute(
                    "UPDATE messages SET status = -1, error = ?1 WHERE from_me = 1 AND status = 0",
                    [reason],
                )?;
                tx.commit()?;
                Ok(chats)
            })
            .await?;
        for chat in &chats {
            self.changed(chat);
        }
        Ok(chats.len())
    }

    /// Remembers to delete our message `id` of `chat` for everyone (see `outgoing`).
    pub(crate) async fn add_pending_revoke(
        &self,
        chat: &str,
        id: &str,
        at_ms: i64,
    ) -> Result<(), CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT INTO pending_revokes (chat, id, at_ms) VALUES (?1, ?2, ?3)
                     ON CONFLICT (chat, id) DO NOTHING",
                    params![chat, id, at_ms],
                )
            })
            .await
            .map(drop)
    }

    /// Forgets a deletion from [`Self::add_pending_revoke`] (done, or no longer needed).
    pub(crate) async fn remove_pending_revoke(&self, chat: &str, id: &str) -> Result<(), CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.execute(
                    "DELETE FROM pending_revokes WHERE chat = ?1 AND id = ?2",
                    params![chat, id],
                )
            })
            .await
            .map(drop)
    }

    /// The deletions still to send: `(chat, id, when the user deleted it)`, oldest first.
    pub(crate) async fn pending_revokes(&self) -> Result<Vec<(String, String, i64)>, CoreError> {
        self.db
            .call(|conn| {
                let mut stmt =
                    conn.prepare("SELECT chat, id, at_ms FROM pending_revokes ORDER BY at_ms")?;
                stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
                    .collect::<rusqlite::Result<Vec<_>>>()
            })
            .await
    }

    /// Adds answer `option` to poll `poll` of `chat` (someone added it on WhatsApp), if the poll
    /// is stored and doesn't have it yet. Its votes then count like the others'.
    pub(crate) async fn add_poll_option(
        &self,
        chat: &str,
        poll: &str,
        option: String,
        added_by: &str,
    ) -> Result<(), CoreError> {
        let (chat_owned, poll, added_by) = (chat.to_owned(), poll.to_owned(), added_by.to_owned());
        let changed = self
            .db
            .call(move |conn| {
                // In place, so the rest of the body (a disappearing message's expiry) stays.
                conn.execute(
                    "UPDATE messages
                     SET body = json_set(
                         json_set(body, '$.options', json_insert(
                             COALESCE(json_extract(body, '$.options'), json('[]')), '$[#]', ?3)),
                         '$.added_by', json_patch(
                             COALESCE(json_extract(body, '$.added_by'), json('{}')),
                             json_object(?3, ?4)))
                     WHERE chat = ?1 AND id = ?2 AND json_extract(body, '$.type') = 'poll'
                       AND NOT EXISTS (SELECT 1 FROM json_each(body, '$.options')
                                       WHERE value = ?3)",
                    params![chat_owned, poll, option, added_by],
                )
            })
            .await?;
        if changed > 0 {
            self.changed(chat);
        }
        Ok(())
    }

    /// Records `responder`'s answer to event `event`, unless they answered later already.
    pub(crate) async fn set_event_response(
        &self,
        chat: &str,
        event: &str,
        responder: &str,
        rsvp: StoredRsvp,
    ) -> Result<(), CoreError> {
        let rsvp_json = serde_json::to_string(&rsvp).map_err(|e| CoreError::storage(e.to_string()))?;
        let (chat_owned, event, responder) = (chat.to_owned(), event.to_owned(), responder.to_owned());
        let changed = self
            .db
            .call(move |conn| {
                conn.execute(
                    "UPDATE messages
                     SET body = json_set(body, '$.responses', json_patch(
                         COALESCE(json_extract(body, '$.responses'), json('{}')),
                         json_object(?3, json(?4))))
                     WHERE chat = ?1 AND id = ?2 AND json_extract(body, '$.type') = 'event'
                       AND COALESCE((SELECT json_extract(value, '$.at_ms')
                                     FROM json_each(body, '$.responses') WHERE key = ?3), 0) <= ?5",
                    params![chat_owned, event, responder, rsvp_json, rsvp.at_ms],
                )
            })
            .await?;
        if changed > 0 {
            self.changed(chat);
        }
        Ok(())
    }

    /// The latest event `sender` set up in `chat` (an edit of an event names no event).
    pub(crate) async fn latest_event_from(
        &self,
        chat: &str,
        sender: &str,
    ) -> Result<Option<String>, CoreError> {
        let (chat, sender) = (chat.to_owned(), sender.to_owned());
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT id FROM messages
                     WHERE chat = ?1 AND sender = ?2 AND json_extract(body, '$.type') = 'event'
                     ORDER BY timestamp_ms DESC LIMIT 1",
                    params![chat, sender],
                    |r| r.get(0),
                )
                .optional()
            })
            .await
    }

    /// An edited event: its new details, keeping the answers it had.
    pub(crate) async fn edit_event(
        &self,
        chat: &str,
        event: &str,
        body: StoredBody,
    ) -> Result<(), CoreError> {
        let Some(old) = self.quoted(chat, event).await? else {
            return Ok(());
        };
        let body = match (old.body, body) {
            (
                StoredBody::Event { responses, .. },
                StoredBody::Event {
                    name,
                    description,
                    starts_at_ms,
                    ends_at_ms,
                    place,
                    latitude,
                    longitude,
                    join_link,
                    call,
                    canceled,
                    invite,
                    ..
                },
            ) => StoredBody::Event {
                name,
                description,
                starts_at_ms,
                ends_at_ms,
                place,
                latitude,
                longitude,
                join_link,
                call,
                canceled,
                responses,
                invite,
            },
            _ => return Ok(()),
        };
        self.edit(chat, event, body).await.map(drop)
    }

    /// Events in every chat that start (or, without a start, were set up) at `after_ms` or
    /// later, or that are still going on then, soonest first.
    pub(crate) async fn events_after(&self, after_ms: i64) -> Result<Vec<FoundEvent>, CoreError> {
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT m.chat,
                            COALESCE(c.name, (SELECT COALESCE(d.phonebook_name, d.full_name, d.push_name)
                                              FROM contacts d WHERE d.jid = m.chat)),
                            m.id, m.sender,
                            COALESCE(k.phonebook_name, k.full_name, m.sender_name, k.push_name),
                            (SELECT i.wire FROM identities i
                             WHERE i.id = m.sender AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1),
                            m.from_me, m.body
                     FROM messages m
                     LEFT JOIN chats c ON c.jid = m.chat
                     LEFT JOIN contacts k ON k.jid = m.sender
                     WHERE json_extract(m.body, '$.type') = 'event'
                       AND NOT COALESCE(json_extract(m.body, '$.canceled'), 0)
                       AND MAX(COALESCE(json_extract(m.body, '$.ends_at_ms'),
                                        json_extract(m.body, '$.starts_at_ms'),
                                        m.timestamp_ms), m.timestamp_ms) >= ?1
                     ORDER BY COALESCE(json_extract(m.body, '$.starts_at_ms'), m.timestamp_ms)
                     LIMIT 200",
                )?;
                stmt.query_map([after_ms], |r| {
                    let body: String = r.get(7)?;
                    Ok(FoundEvent {
                        chat: r.get(0)?,
                        chat_name: r.get(1)?,
                        id: r.get(2)?,
                        sender: r.get(3)?,
                        sender_name: r.get(4)?,
                        sender_phone: r.get(5)?,
                        from_me: r.get(6)?,
                        body: serde_json::from_str(&body).unwrap_or(StoredBody::Pending),
                    })
                })?
                .collect()
            })
            .await
    }

    /// What is known about people and groups that messages mention (see `mentions`): of the
    /// JIDs in `people` (phone number or LID forms), the ones we know of (as one of our
    /// identities or a number in the phone's contacts) with their name and phone-number JID;
    /// of the JIDs in `groups`, the ones that are our group chats, with their subject.
    pub(crate) async fn mention_lookup(
        &self,
        people: Vec<String>,
        groups: Vec<String>,
    ) -> Result<MentionRows, CoreError> {
        let to_json = |list: &Vec<String>| {
            serde_json::to_string(list).map_err(|e| CoreError::storage(e.to_string()))
        };
        let (people, groups) = (to_json(&people)?, to_json(&groups)?);
        self.db
            .call(move |conn| {
                let found_people = {
                    let mut stmt = conn.prepare_cached(
                        "SELECT w.value,
                                COALESCE(k.phonebook_name, k.full_name, k.push_name, b.name),
                                COALESCE((SELECT p.wire FROM identities p
                                          WHERE p.id = i.id AND p.wire LIKE '%@s.whatsapp.net'
                                          LIMIT 1),
                                         CASE WHEN w.value LIKE '%@s.whatsapp.net' THEN w.value END)
                         FROM json_each(?1) w
                         LEFT JOIN identities i ON i.wire = w.value
                         LEFT JOIN contacts k ON k.jid = i.id
                         LEFT JOIN phonebook b ON b.wire = w.value
                         WHERE i.id IS NOT NULL OR b.name IS NOT NULL",
                    )?;
                    stmt.query_map([people], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
                        .collect::<rusqlite::Result<Vec<_>>>()?
                };
                let found_groups = {
                    let mut stmt = conn.prepare_cached(
                        "SELECT jid, name FROM chats
                         WHERE is_group AND jid IN (SELECT value FROM json_each(?1))",
                    )?;
                    stmt.query_map([groups], |r| Ok((r.get(0)?, r.get(1)?)))?
                        .collect::<rusqlite::Result<Vec<_>>>()?
                };
                Ok(MentionRows {
                    people: found_people,
                    groups: found_groups,
                })
            })
            .await
    }

    /// Stores the media reference of a message we sent, once uploaded.
    pub(crate) async fn set_media(
        &self,
        chat: &str,
        id: &str,
        media: Vec<u8>,
    ) -> Result<(), CoreError> {
        let (chat_owned, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.execute(
                    "UPDATE messages SET media = ?3 WHERE chat = ?1 AND id = ?2",
                    params![chat_owned, id, media],
                )
            })
            .await?;
        self.changed(chat);
        Ok(())
    }

    /// Adds file details to a stored media message.
    pub(crate) async fn set_media_info(
        &self,
        chat: &str,
        id: &str,
        info: StoredMediaInfo,
    ) -> Result<(), CoreError> {
        let info = serde_json::to_string(&info).map_err(|e| CoreError::storage(e.to_string()))?;
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.execute(
                    "UPDATE messages SET body = json_set(body, '$.info', json(?3))
                     WHERE chat = ?1 AND id = ?2",
                    params![chat, id, info],
                )
            })
            .await
            .map(drop)
    }

    /// Adds the link preview to text message `id` (made after it was shown).
    pub(crate) async fn set_preview(
        &self,
        chat: &str,
        id: &str,
        preview: StoredLinkPreview,
    ) -> Result<(), CoreError> {
        let preview =
            serde_json::to_string(&preview).map_err(|e| CoreError::storage(e.to_string()))?;
        let (chat_owned, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.execute(
                    "UPDATE messages SET body = json_set(body, '$.preview', json(?3))
                     WHERE chat = ?1 AND id = ?2",
                    params![chat_owned, id, preview],
                )
            })
            .await?;
        self.changed(chat);
        Ok(())
    }

    /// Sets (or with `None` removes) `sender`'s reaction to message `target`.
    pub(crate) async fn set_reaction(
        &self,
        chat: &str,
        target: &str,
        sender: &str,
        emoji: Option<String>,
        timestamp_ms: i64,
    ) -> Result<(), CoreError> {
        let (chat_owned, target, sender) = (chat.to_owned(), target.to_owned(), sender.to_owned());
        self.db
            .call(move |conn| match emoji.filter(|e| !e.is_empty()) {
                Some(emoji) => conn.execute(
                    "INSERT INTO reactions (chat, target, sender, emoji, timestamp_ms)
                     VALUES (?1, ?2, ?3, ?4, ?5)
                     ON CONFLICT (chat, target, sender) DO UPDATE
                     SET emoji = excluded.emoji, timestamp_ms = excluded.timestamp_ms
                     WHERE excluded.timestamp_ms >= reactions.timestamp_ms",
                    params![chat_owned, target, sender, emoji, timestamp_ms],
                ),
                None => conn.execute(
                    "DELETE FROM reactions WHERE chat = ?1 AND target = ?2 AND sender = ?3",
                    params![chat_owned, target, sender],
                ),
            })
            .await?;
        self.changed(chat);
        Ok(())
    }

    /// The reactions to messages `ids` of `chat`, oldest first.
    pub(crate) async fn reactions(
        &self,
        chat: &str,
        ids: Vec<String>,
    ) -> Result<Vec<ReactionRow>, CoreError> {
        let chat = chat.to_owned();
        let ids = serde_json::to_string(&ids).map_err(|e| CoreError::storage(e.to_string()))?;
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT r.target, r.sender, COALESCE(k.phonebook_name, k.full_name, k.push_name),
                            (SELECT i.wire FROM identities i
                             WHERE i.id = r.sender AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1),
                            r.emoji
                     FROM reactions r LEFT JOIN contacts k ON k.jid = r.sender
                     WHERE r.chat = ?1 AND r.target IN (SELECT value FROM json_each(?2))
                     ORDER BY r.timestamp_ms",
                )?;
                stmt.query_map(params![chat, ids], |row| {
                    Ok(ReactionRow {
                        target: row.get(0)?,
                        sender: row.get(1)?,
                        name: row.get(2)?,
                        phone: row.get(3)?,
                        emoji: row.get(4)?,
                    })
                })?
                .collect()
            })
            .await
    }

    /// `sender`'s reaction to `target`, if any.
    pub(crate) async fn reaction_of(
        &self,
        chat: &str,
        target: &str,
        sender: &str,
    ) -> Result<Option<String>, CoreError> {
        let (chat, target, sender) = (chat.to_owned(), target.to_owned(), sender.to_owned());
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT emoji FROM reactions WHERE chat = ?1 AND target = ?2 AND sender = ?3",
                    params![chat, target, sender],
                    |row| row.get(0),
                )
                .optional()
            })
            .await
    }

    /// The address-book or push name of a person (`id`: an identity id or any JID form of them).
    pub(crate) async fn contact_name(&self, id: &str) -> Result<Option<String>, CoreError> {
        let id = id.to_owned();
        self.db
            .call(move |conn| {
                conn.query_row(
                    &format!("SELECT COALESCE(phonebook_name, full_name, push_name) FROM contacts WHERE jid = {ID_OF_1}"),
                    [id],
                    |row| row.get(0),
                )
                .optional()
                .map(Option::flatten)
            })
            .await
    }

    /// Whether `id` is one of the user's contacts (a name from WhatsApp's contacts or the
    /// phone's address book), not only someone who wrote.
    pub(crate) async fn is_saved_contact(&self, id: &str) -> Result<bool, CoreError> {
        let id = id.to_owned();
        self.db
            .call(move |conn| {
                conn.query_row(
                    &format!(
                        "SELECT COALESCE(phonebook_name, full_name) IS NOT NULL FROM contacts
                         WHERE jid = {ID_OF_1}"
                    ),
                    [id],
                    |row| row.get::<_, bool>(0),
                )
                .optional()
                .map(|saved| saved.unwrap_or(false))
            })
            .await
    }

    /// Records one group we just joined or created (or are in again).
    pub(crate) async fn add_group(
        &self,
        jid: &str,
        name: &str,
        parent: Option<&str>,
    ) -> Result<(), CoreError> {
        let (jid_owned, name, parent) = (
            jid.to_owned(),
            Some(name.to_owned()).filter(|n| !n.is_empty()),
            parent.map(ToOwned::to_owned),
        );
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT INTO chats (jid, name, is_group, parent) VALUES (?1, ?2, 1, ?3)
                     ON CONFLICT (jid) DO UPDATE SET
                         name = COALESCE(excluded.name, chats.name),
                         parent = COALESCE(excluded.parent, chats.parent),
                         left_ms = NULL",
                    params![jid_owned, name, parent],
                )
            })
            .await?;
        self.changed(jid);
        Ok(())
    }

    /// The groups of community `community` we know of: (jid, name).
    pub(crate) async fn groups_in(
        &self,
        community: &str,
    ) -> Result<Vec<(String, Option<String>)>, CoreError> {
        let community = community.to_owned();
        self.db
            .call(move |conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT jid, name FROM chats WHERE parent = ?1 ORDER BY lower(name)",
                )?;
                stmt.query_map([community], |r| Ok((r.get(0)?, r.get(1)?)))?
                    .collect()
            })
            .await
    }

    /// Communities we're in, with the groups of each that we're in (not those left).
    pub(crate) async fn communities(&self) -> Result<Vec<CommunityRow>, CoreError> {
        self.db
            .call(|conn| {
                let mut stmt = conn.prepare_cached(
                    "SELECT m.jid, m.name, m.member_count,
                            (SELECT json_group_array(c.jid) FROM chats c
                             WHERE c.parent = m.jid AND c.left_ms IS NULL)
                     FROM communities m ORDER BY lower(m.name), m.jid",
                )?;
                stmt.query_map([], |row| {
                    Ok(CommunityRow {
                        jid: row.get(0)?,
                        name: row.get(1)?,
                        member_count: row.get(2)?,
                        groups: serde_json::from_str(&row.get::<_, String>(3)?).unwrap_or_default(),
                    })
                })?
                .collect()
            })
            .await
    }

    /// Contacts whose name or number contains `query`.
    pub(crate) async fn search_contacts(
        &self,
        query: &str,
        limit: u32,
    ) -> Result<Vec<ContactRow>, CoreError> {
        let mut pattern = String::from("%");
        for c in query.trim().chars() {
            if matches!(c, '\\' | '%' | '_') {
                pattern.push('\\');
            }
            pattern.push(c);
        }
        pattern.push('%');
        self.db
            .call(move |conn| {
                // People WhatsApp told us about, then phone contacts not among them yet.
                let mut stmt = conn.prepare_cached(
                    "SELECT jid, name, phone FROM (
                         SELECT k.jid AS jid,
                                COALESCE(k.phonebook_name, k.full_name, k.push_name) AS name,
                                (SELECT i.wire FROM identities i
                                 WHERE i.id = k.jid AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1)
                                    AS phone,
                                k.phonebook_name IS NULL AND k.full_name IS NULL AS unsaved
                         FROM contacts k
                         WHERE k.phonebook_name LIKE ?1 ESCAPE '\\'
                            OR k.full_name LIKE ?1 ESCAPE '\\' OR k.push_name LIKE ?1 ESCAPE '\\'
                            OR k.jid LIKE ?1 ESCAPE '\\'
                         UNION ALL
                         SELECT p.wire, p.name, p.wire, 0 FROM phonebook p
                         WHERE (p.name LIKE ?1 ESCAPE '\\' OR p.wire LIKE ?1 ESCAPE '\\')
                           AND NOT EXISTS (SELECT 1 FROM identities i JOIN contacts k ON k.jid = i.id
                                           WHERE i.wire = p.wire)
                     )
                     ORDER BY unsaved, name
                     LIMIT ?2",
                )?;
                stmt.query_map(params![pattern, limit], |row| {
                    Ok(ContactRow {
                        jid: row.get(0)?,
                        name: row.get(1)?,
                        phone: row.get(2)?,
                    })
                })?
                .collect()
            })
            .await
    }

    /// The message `id` of `chat`, as a reply quotes it.
    pub(crate) async fn quoted(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<Option<QuotedRow>, CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT sender, wire_sender, from_me, body FROM messages
                     WHERE chat = ?1 AND id = ?2",
                    params![chat, id],
                    |row| {
                        Ok(QuotedRow {
                            sender: row.get(0)?,
                            wire_sender: row.get(1)?,
                            from_me: row.get(2)?,
                            body: parse_body(&row.get::<_, String>(3)?),
                        })
                    },
                )
                .optional()
            })
            .await
    }

    pub(crate) async fn meta(&self, key: &'static str) -> Result<Option<String>, CoreError> {
        self.db
            .call(move |conn| {
                conn.query_row("SELECT value FROM meta WHERE key = ?1", [key], |r| r.get(0))
                    .optional()
            })
            .await
    }

    pub(crate) async fn set_meta(&self, key: &'static str, value: String) -> Result<(), CoreError> {
        self.db
            .call(move |conn| {
                conn.execute(
                    "INSERT INTO meta (key, value) VALUES (?1, ?2)
                     ON CONFLICT (key) DO UPDATE SET value = excluded.value",
                    params![key, value],
                )
            })
            .await
            .map(drop)
    }

    /// Replaces the phone's contacts: `(phone-number JID, name)`. Returns whether anything
    /// changed.
    pub(crate) async fn set_phonebook(
        &self,
        entries: Vec<(String, String)>,
    ) -> Result<bool, CoreError> {
        let changed = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let current: Vec<(String, String)> = tx
                    .prepare("SELECT wire, name FROM phonebook ORDER BY wire")?
                    .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?
                    .collect::<rusqlite::Result<_>>()?;
                let mut wanted = std::collections::BTreeMap::new();
                for (wire, name) in entries {
                    // The first of several contacts with one number wins.
                    wanted.entry(wire).or_insert(name);
                }
                if current.len() == wanted.len()
                    && current
                        .iter()
                        .zip(&wanted)
                        .all(|((w1, n1), (w2, n2))| w1 == w2 && n1 == n2)
                {
                    return Ok(false);
                }
                tx.execute("DELETE FROM phonebook", [])?;
                {
                    let mut insert =
                        tx.prepare("INSERT INTO phonebook (wire, name) VALUES (?1, ?2)")?;
                    for (wire, name) in &wanted {
                        insert.execute(params![wire, name])?;
                    }
                }
                tx.execute_batch(
                    "INSERT OR IGNORE INTO contacts (jid)
                         SELECT DISTINCT i.id FROM identities i JOIN phonebook p ON p.wire = i.wire;
                     UPDATE contacts SET phonebook_name =
                         (SELECT p.name FROM identities i JOIN phonebook p ON p.wire = i.wire
                          WHERE i.id = contacts.jid LIMIT 1);",
                )?;
                tx.commit()?;
                Ok(true)
            })
            .await?;
        if changed {
            self.changed("");
        }
        Ok(changed)
    }

    /// Deletes all chats, messages and contacts (relinking a different phone number), and when
    /// the old number's groups and the like were last fetched, so the new one's are at once.
    pub(crate) async fn clear(&self) -> Result<(), CoreError> {
        self.db
            .call(|conn| {
                conn.execute_batch(
                    "DELETE FROM messages; DELETE FROM chats; DELETE FROM contacts; DELETE FROM receipts;
                     DELETE FROM reactions; DELETE FROM poll_votes; DELETE FROM pins;
                     DELETE FROM edits; DELETE FROM deliveries; DELETE FROM pending_revokes;
                     DELETE FROM identities;
                     DELETE FROM meta WHERE key LIKE 'timer:%' OR key = 'default_timer'
                         OR key LIKE '%\\_synced\\_ms' ESCAPE '\\';",
                )
            })
            .await?;
        self.changed("");
        Ok(())
    }
}

// --- Disappearing messages and view once --------------------------------------------------------
//
// Each chat's timer is a `meta` row, `timer:<chat>` = "<seconds> <set at, Unix ms>". A message
// that disappears carries its time in its body's JSON (`expires_ms`, which `StoredBody` ignores),
// so no table is needed for either.

/// Meta key of the account's default timer for new chats (seconds), as last known.
pub(crate) const META_DEFAULT_TIMER: &str = "default_timer";

impl MessageStore {
    /// Counts an unread message in `chat` that mentions the user (cleared when the chat is read).
    pub(crate) async fn add_mention(&self, chat: &str) -> Result<(), CoreError> {
        let jid = chat.to_owned();
        self.db
            .call(move |conn| {
                conn.execute(
                    "UPDATE chats SET unread_mentions = unread_mentions + 1 WHERE jid = ?1",
                    [jid],
                )
            })
            .await?;
        self.changed(chat);
        Ok(())
    }

    /// The disappearing-messages timer of `chat` (seconds, 0: off) and when it was set (Unix
    /// ms); `None` if nothing is known about it.
    pub(crate) async fn chat_timer(&self, chat: &str) -> Result<Option<(u32, i64)>, CoreError> {
        let key = timer_key(chat);
        self.db
            .call(move |conn| {
                Ok(conn
                    .query_row("SELECT value FROM meta WHERE key = ?1", [key], |r| {
                        r.get::<_, String>(0)
                    })
                    .optional()?
                    .and_then(|value| parse_timer(&value)))
            })
            .await
    }

    /// Sets `chat`'s timer, unless the one stored was set later. Returns whether it changed.
    pub(crate) async fn set_chat_timer(
        &self,
        chat: &str,
        seconds: u32,
        set_at_ms: i64,
    ) -> Result<bool, CoreError> {
        let chat_owned = chat.to_owned();
        let changed = self
            .db
            .call(move |conn| set_timer_tx(conn, &chat_owned, seconds, set_at_ms))
            .await?;
        if changed {
            self.changed(chat);
        }
        Ok(changed)
    }

    /// Message `id` of `chat` disappears at `at_ms` (Unix ms).
    pub(crate) async fn set_expiry(
        &self,
        chat: &str,
        id: &str,
        at_ms: i64,
    ) -> Result<(), CoreError> {
        let (chat, id) = (chat.to_owned(), id.to_owned());
        self.db
            .call(move |conn| set_expiry_tx(conn, &chat, &id, at_ms))
            .await
    }

    /// Deletes the messages whose time is up (with their reactions, receipts and the like).
    /// Returns when the next one is due, if any.
    pub(crate) async fn delete_expired(&self, now_ms: i64) -> Result<Option<i64>, CoreError> {
        let (chats, next) = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let expired: Vec<(String, String)> = tx
                    .prepare(
                        // messages_by_expiry: the same expression, and its condition.
                        "SELECT chat, id FROM messages
                         WHERE json_extract(body, '$.expires_ms') IS NOT NULL
                           AND json_extract(body, '$.expires_ms') <= ?1",
                    )?
                    .query_map([now_ms], |r| Ok((r.get(0)?, r.get(1)?)))?
                    .collect::<rusqlite::Result<_>>()?;
                let mut chats = std::collections::BTreeSet::new();
                for (chat, id) in expired {
                    delete_message_tx(&tx, &chat, &id)?;
                    for sql in [
                        "DELETE FROM reactions WHERE chat = ?1 AND target = ?2",
                        "DELETE FROM receipts WHERE chat = ?1 AND id = ?2",
                        "DELETE FROM deliveries WHERE chat = ?1 AND id = ?2",
                        "DELETE FROM poll_votes WHERE chat = ?1 AND poll = ?2",
                        "DELETE FROM pins WHERE chat = ?1 AND id = ?2",
                        "DELETE FROM edits WHERE chat = ?1 AND id = ?2",
                    ] {
                        tx.execute(sql, params![chat, id])?;
                    }
                    chats.insert(chat);
                }
                let next: Option<i64> = tx.query_row(
                    "SELECT MIN(json_extract(body, '$.expires_ms')) FROM messages
                     WHERE json_extract(body, '$.expires_ms') IS NOT NULL",
                    [],
                    |r| r.get(0),
                )?;
                tx.commit()?;
                Ok((chats, next))
            })
            .await?;
        for chat in chats {
            self.changed(&chat);
        }
        Ok(next)
    }

    /// Whether the user has sent anything in `chat` other than message `except`.
    pub(crate) async fn has_own_messages(
        &self,
        chat: &str,
        except: &str,
    ) -> Result<bool, CoreError> {
        let (chat, except) = (chat.to_owned(), except.to_owned());
        self.db
            .call(move |conn| {
                conn.query_row(
                    "SELECT EXISTS (SELECT 1 FROM messages
                                    WHERE chat = ?1 AND from_me = 1 AND id != ?2)",
                    params![chat, except],
                    |r| r.get(0),
                )
            })
            .await
    }

    /// Marks view-once message `id` of `chat` (someone else's, not yet opened) as opened and
    /// forgets its file. Returns the chat and sender as WhatsApp addressed them, for the
    /// "opened" receipt; `None` if there was nothing to open.
    pub(crate) async fn open_view_once(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<Option<(String, String)>, CoreError> {
        let (chat_owned, id) = (chat.to_owned(), id.to_owned());
        let opened = self
            .db
            .call(move |conn| {
                let tx = conn.transaction()?;
                let wire: Option<(String, String)> = tx
                    .query_row(
                        "SELECT wire_chat, wire_sender FROM messages
                         WHERE chat = ?1 AND id = ?2 AND from_me = 0
                           AND json_extract(body, '$.type') = 'view_once'
                           AND COALESCE(json_extract(body, '$.opened'), 0) = 0",
                        params![chat_owned, id],
                        |r| Ok((r.get(0)?, r.get(1)?)),
                    )
                    .optional()?;
                if wire.is_some() {
                    tx.execute(
                        "UPDATE messages SET body = json_set(body, '$.opened', json('true')),
                             media = NULL
                         WHERE chat = ?1 AND id = ?2",
                        params![chat_owned, id],
                    )?;
                }
                tx.commit()?;
                Ok(wire)
            })
            .await?;
        if opened.is_some() {
            self.changed(chat);
        }
        Ok(opened)
    }
}

fn timer_key(chat: &str) -> String {
    format!("timer:{chat}")
}

/// "<seconds> <set at>" as stored in `meta`.
fn parse_timer(value: &str) -> Option<(u32, i64)> {
    let (seconds, set_at) = value.split_once(' ')?;
    Some((seconds.parse().ok()?, set_at.parse().ok()?))
}

fn set_timer_tx(
    conn: &Connection,
    chat: &str,
    seconds: u32,
    set_at_ms: i64,
) -> rusqlite::Result<bool> {
    let key = timer_key(chat);
    let current = conn
        .prepare_cached("SELECT value FROM meta WHERE key = ?1")?
        .query_row([&key], |r| r.get::<_, String>(0))
        .optional()?
        .and_then(|value| parse_timer(&value));
    // A later setting wins.
    if current.is_some_and(|(_, at)| at > set_at_ms) {
        return Ok(false);
    }
    conn.prepare_cached(
        "INSERT INTO meta (key, value) VALUES (?1, ?2)
         ON CONFLICT (key) DO UPDATE SET value = excluded.value",
    )?
    .execute(params![key, format!("{seconds} {set_at_ms}")])?;
    Ok(current.is_none_or(|(s, _)| s != seconds))
}

fn set_expiry_tx(conn: &Connection, chat: &str, id: &str, at_ms: i64) -> rusqlite::Result<()> {
    conn.prepare_cached(
        "UPDATE messages SET body = json_set(body, '$.expires_ms', ?3)
         WHERE chat = ?1 AND id = ?2",
    )?
    .execute(params![chat, id, at_ms])?;
    Ok(())
}

/// Deletes message `id` of `chat` and the answers to it.
fn delete_message_tx(tx: &Transaction<'_>, chat: &str, id: &str) -> rusqlite::Result<()> {
    tx.prepare_cached("DELETE FROM messages WHERE chat = ?1 AND id = ?2")?
        .execute([chat, id])?;
    tx.prepare_cached("DELETE FROM messages WHERE chat = ?1 AND thread_root = ?2")?
        .execute([chat, id])?;
    Ok(())
}

/// Our messages `ids` of `chat` got as far as `status` (they never go back). Returns how many
/// moved.
fn raise_status(
    tx: &Transaction<'_>,
    chat: &str,
    ids: &[String],
    status: Status,
) -> rusqlite::Result<usize> {
    let mut raise = tx.prepare_cached(
        "UPDATE messages SET status = ?3
         WHERE chat = ?1 AND id = ?2 AND from_me = 1 AND status >= 0 AND status < ?3",
    )?;
    let mut raised = 0;
    for id in ids {
        raised += raise.execute(params![chat, id, status as i64])?;
    }
    Ok(raised)
}

/// Marks the group chats missing from `present` (a JSON list of JIDs) as left at `at_ms`: not
/// communities themselves (listed as such, or another group's parent) or channels. See
/// [`MessageStore::set_groups`].
fn mark_left_tx(tx: &Transaction<'_>, present: &str, at_ms: i64) -> rusqlite::Result<usize> {
    tx.execute(
        "UPDATE chats SET left_ms = ?2
         WHERE left_ms IS NULL AND is_group AND NOT is_channel AND jid LIKE '%@g.us'
           AND jid NOT IN (SELECT value FROM json_each(?1))
           AND jid NOT IN (SELECT jid FROM communities)
           AND jid NOT IN (SELECT parent FROM chats WHERE parent IS NOT NULL)",
        params![present, at_ms],
    )
}

/// SQL for the identity id of `?1`, which is an identity id or a JID form of a person.
const ID_OF_1: &str = "COALESCE((SELECT id FROM identities WHERE wire = ?1), ?1)";

const CHAT_QUERY: &str =
    "SELECT c.jid, COALESCE(c.name, k.phonebook_name, k.full_name, k.push_name),
                                 (SELECT i.wire FROM identities i
                                  WHERE i.id = c.jid AND i.wire LIKE '%@s.whatsapp.net' LIMIT 1),
                                 c.is_group, c.last_activity_ms, c.unread_count, c.pinned,
                                 c.archived, c.marked_unread, c.unread_mentions,
                                 (SELECT u.until_ms FROM mutes u WHERE u.chat = c.jid),
                                 c.is_channel, c.left_ms IS NOT NULL
                          FROM chats c LEFT JOIN contacts k ON k.jid = c.jid";

const MESSAGE_QUERY: &str = "SELECT m.rowid, m.id, m.sender,
                                    COALESCE(k.phonebook_name, k.full_name, m.sender_name, k.push_name),
                                    (SELECT i.wire FROM identities i
                                     WHERE i.id = m.sender AND i.wire LIKE '%@s.whatsapp.net'
                                     LIMIT 1),
                                    m.from_me, m.timestamp_ms, m.body, m.edited, m.status, m.error,
                                    m.reply_to,
                                    (SELECT COALESCE(r.phonebook_name, r.full_name, r.push_name) FROM contacts r
                                     WHERE r.jid = json_extract(m.reply_to, '$.sender')),
                                    m.forwarded, m.thread_root
                             FROM messages m LEFT JOIN contacts k ON k.jid = m.sender";

/// SQL for the messages a timeline shows, of chat `?1`. A thread: post `?2` and the answers to
/// it. The chat itself: everything but answers (`?2` is null, and only named so that both take
/// the same parameters).
fn timeline_scope(thread: bool) -> &'static str {
    if thread {
        "m.rowid IN (SELECT rowid FROM messages WHERE chat = ?1 AND thread_root = ?2
                     UNION ALL
                     SELECT rowid FROM messages WHERE chat = ?1 AND id = ?2)"
    } else {
        "m.chat = ?1 AND m.thread_root IS NULL AND ?2 IS NULL"
    }
}

/// A LID form ("…@lid", "…@hosted.lid"): each person has one.
pub(crate) fn is_lid_wire(wire: &str) -> bool {
    wire.rsplit_once('@').is_some_and(|(_, server)| server.ends_with("lid"))
}

/// A phone-number form ("…@s.whatsapp.net", "…@hosted").
fn is_pn_wire(wire: &str) -> bool {
    wire.rsplit_once('@')
        .is_some_and(|(_, server)| server == "s.whatsapp.net" || server == "hosted")
}

/// `wire` without its device or agent ("123:4@lid" → "123@lid"), as identities keep it.
fn bare_wire(wire: &str) -> String {
    match wire.rsplit_once('@') {
        Some((user, server)) => {
            let user = user.split([':', '.']).next().unwrap_or(user);
            format!("{user}@{server}")
        }
        None => wire.to_owned(),
    }
}

/// Whether linking `forms` with the identities `found` under them would make one person of two:
/// two LIDs under one id (each person has exactly one), or two identities that each have a phone
/// number already. Such a link is wrong data (0.8.0 paired a group call's creator with the
/// number of whoever rang, and merged three people into one); it's left out. A second number
/// joining a person (a number change) is fine.
fn would_join_two_people(
    tx: &Transaction<'_>,
    found: &[String],
    forms: &[String],
) -> rusqlite::Result<bool> {
    let mut wires_of = tx.prepare_cached("SELECT wire FROM identities WHERE id = ?1")?;
    let mut lids: Vec<String> = forms.iter().filter(|f| is_lid_wire(f)).cloned().collect();
    let mut numbered = 0;
    for id in found {
        let wires = wires_of
            .query_map([id], |r| r.get::<_, String>(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        if wires.iter().any(|w| is_pn_wire(w)) {
            numbered += 1;
        }
        lids.extend(wires.into_iter().filter(|w| is_lid_wire(w)));
    }
    lids.sort();
    lids.dedup();
    Ok(lids.len() > 1 || numbered > 1)
}

/// See [`MessageStore::resolve`]. Returns the id and the ids merged into it.
fn resolve_tx(tx: &Transaction<'_>, forms: &[String]) -> rusqlite::Result<(String, Vec<String>)> {
    let mut id_of = tx.prepare_cached("SELECT id FROM identities WHERE wire = ?1")?;
    let mut found: Vec<String> = Vec::new();
    let mut all_known = true;
    for form in forms {
        let id: Option<String> = id_of.query_row([form], |r| r.get(0)).optional()?;
        match id {
            Some(id) if !found.contains(&id) => found.push(id),
            Some(_) => {}
            None => all_known = false,
        }
    }
    // The usual case, for every message and receipt: known already, so nothing is written.
    if all_known && found.len() == 1 {
        return Ok((found.remove(0), Vec::new()));
    }
    if forms.len() > 1 && would_join_two_people(tx, &found, forms)? {
        // Not linked: each form keeps (or gets) a person of its own, and the LID's answers.
        tracing::warn!("WhatsApp: a phone number and a LID of different people were not linked");
        for form in forms {
            tx.prepare_cached("INSERT OR IGNORE INTO identities (wire, id) VALUES (?1, ?1)")?
                .execute([form])?;
        }
        let form = forms
            .iter()
            .find(|f| is_lid_wire(f))
            .unwrap_or(&forms[0]);
        let id = id_of.query_row([form], |r| r.get(0))?;
        return Ok((id, Vec::new()));
    }
    let Some(id) = found.first().cloned().or_else(|| forms.first().cloned()) else {
        return Ok((String::new(), Vec::new()));
    };
    for form in forms {
        tx.prepare_cached(
            "INSERT INTO identities (wire, id) VALUES (?1, ?2)
             ON CONFLICT (wire) DO UPDATE SET id = excluded.id",
        )?
        .execute(params![form, id])?;
    }
    let merged: Vec<String> = found.into_iter().skip(1).collect();
    for old in &merged {
        merge_identity(tx, old, &id)?;
    }
    refresh_phonebook_name(tx, &id)?;
    Ok((id, merged))
}

/// Sets the phone-contacts name of identity `id` from `phonebook` (by any of its forms).
fn refresh_phonebook_name(conn: &Connection, id: &str) -> rusqlite::Result<bool> {
    let name: Option<String> = conn
        .prepare_cached(
            "SELECT p.name FROM identities i JOIN phonebook p ON p.wire = i.wire
             WHERE i.id = ?1 LIMIT 1",
        )?
        .query_row([id], |row| row.get(0))
        .optional()?;
    let changed = match name {
        Some(name) => conn
            .prepare_cached(
                "INSERT INTO contacts (jid, phonebook_name) VALUES (?1, ?2)
                 ON CONFLICT (jid) DO UPDATE SET phonebook_name = excluded.phonebook_name
                 WHERE contacts.phonebook_name IS NOT excluded.phonebook_name",
            )?
            .execute(params![id, name])?,
        None => conn
            .prepare_cached(
                "UPDATE contacts SET phonebook_name = NULL
                 WHERE jid = ?1 AND phonebook_name IS NOT NULL",
            )?
            .execute([id])?,
    };
    Ok(changed > 0)
}

/// Folds everything stored under identity `old` into `new`.
fn merge_identity(tx: &Transaction<'_>, old: &str, new: &str) -> rusqlite::Result<()> {
    tx.execute(
        "UPDATE identities SET id = ?2 WHERE id = ?1",
        params![old, new],
    )?;
    // Messages: duplicates (same message under both ids) are dropped.
    tx.execute(
        "UPDATE OR IGNORE messages SET chat = ?2 WHERE chat = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM messages WHERE chat = ?1", [old])?;
    tx.execute(
        "UPDATE OR IGNORE receipts SET chat = ?2 WHERE chat = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM receipts WHERE chat = ?1", [old])?;
    tx.execute(
        "UPDATE OR IGNORE receipts SET reader = ?2 WHERE reader = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM receipts WHERE reader = ?1", [old])?;
    tx.execute(
        "UPDATE OR IGNORE deliveries SET chat = ?2 WHERE chat = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM deliveries WHERE chat = ?1", [old])?;
    tx.execute(
        "UPDATE OR IGNORE deliveries SET recipient = ?2 WHERE recipient = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM deliveries WHERE recipient = ?1", [old])?;
    tx.execute(
        "UPDATE OR IGNORE reactions SET chat = ?2 WHERE chat = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM reactions WHERE chat = ?1", [old])?;
    tx.execute(
        "UPDATE OR IGNORE reactions SET sender = ?2 WHERE sender = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM reactions WHERE sender = ?1", [old])?;
    tx.execute(
        "UPDATE OR IGNORE poll_votes SET chat = ?2 WHERE chat = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM poll_votes WHERE chat = ?1", [old])?;
    tx.execute(
        "UPDATE OR IGNORE poll_votes SET voter = ?2 WHERE voter = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM poll_votes WHERE voter = ?1", [old])?;
    tx.execute(
        "UPDATE OR IGNORE messages SET sender = ?2 WHERE sender = ?1",
        params![old, new],
    )?;
    tx.execute("DELETE FROM messages WHERE sender = ?1", [old])?;
    // The chat.
    tx.execute(
        "INSERT INTO chats (jid, name, is_group, last_activity_ms, unread_count)
         SELECT ?2, name, is_group, last_activity_ms, unread_count FROM chats WHERE jid = ?1
         ON CONFLICT (jid) DO UPDATE SET
             name = COALESCE(chats.name, excluded.name),
             last_activity_ms = MAX(COALESCE(chats.last_activity_ms, 0),
                                    COALESCE(excluded.last_activity_ms, 0)),
             unread_count = chats.unread_count + excluded.unread_count",
        params![old, new],
    )?;
    tx.execute("DELETE FROM chats WHERE jid = ?1", [old])?;
    // Names.
    let names: Option<(Option<String>, Option<String>)> = tx
        .query_row(
            "SELECT full_name, push_name FROM contacts WHERE jid = ?1",
            [old],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    tx.execute("DELETE FROM contacts WHERE jid = ?1", [old])?;
    if let Some((full_name, push_name)) = names {
        set_contact_tx(tx, new, full_name, push_name)?;
    }
    Ok(())
}

/// See [`MessageStore::split_identity`].
fn split_identity_tx(
    tx: &Transaction<'_>,
    old: &str,
    people: &[Vec<String>],
) -> rusqlite::Result<usize> {
    // Each person's id: whoever has `old` keeps it, the others their number, else their LID.
    let ids: Vec<String> = people
        .iter()
        .map(|forms| {
            if forms.iter().any(|form| form == old) {
                old.to_owned()
            } else {
                forms
                    .iter()
                    .find(|form| is_pn_wire(form))
                    .or_else(|| forms.first())
                    .cloned()
                    .unwrap_or_else(|| old.to_owned())
            }
        })
        .collect();
    let split = ids.iter().filter(|id| *id != old).count();
    if split == 0 {
        return Ok(0);
    }
    for (forms, id) in people.iter().zip(&ids) {
        for form in forms {
            tx.execute(
                "UPDATE identities SET id = ?2 WHERE wire = ?1",
                params![form, id],
            )?;
        }
    }
    let owner_of = |wire: &str| -> Option<&String> {
        let bare = bare_wire(wire);
        people
            .iter()
            .zip(&ids)
            .find(|(forms, _)| forms.contains(&bare))
            .map(|(_, id)| id)
    };

    // Messages, by how WhatsApp addressed them. The direct chat's message ids, and whose chat
    // each is in now, for what hangs off them below.
    type Row = (i64, String, String, String, bool, String, String);
    let rows: Vec<Row> = tx
        .prepare(
            "SELECT rowid, id, chat, sender, from_me, wire_chat, wire_sender FROM messages
             WHERE chat = ?1 OR sender = ?1",
        )?
        .query_map([old], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?))
        })?
        .collect::<rusqlite::Result<_>>()?;
    let mut chat_of_message: std::collections::HashMap<String, String> =
        std::collections::HashMap::new();
    {
        let mut update =
            tx.prepare("UPDATE OR IGNORE messages SET chat = ?2, sender = ?3 WHERE rowid = ?1")?;
        for (rowid, id, chat, sender, from_me, wire_chat, wire_sender) in rows {
            let new_chat = if chat == old {
                owner_of(&wire_chat).cloned().unwrap_or_else(|| chat.clone())
            } else {
                chat.clone()
            };
            let new_sender = if sender == old && !from_me {
                owner_of(&wire_sender).cloned().unwrap_or_else(|| sender.clone())
            } else {
                sender.clone()
            };
            if chat == old {
                chat_of_message.insert(id, new_chat.clone());
            }
            if new_chat != chat || new_sender != sender {
                update.execute(params![rowid, new_chat, new_sender])?;
            }
        }
    }

    // Reactions, receipts, deliveries and votes in the direct chat follow their message; the
    // other person in them (who reacted, read, received, voted) is whoever the chat is with now.
    // In groups who that was can't be told any more: those stay with `old`.
    for (table, message, person) in [
        ("reactions", "target", "sender"),
        ("receipts", "id", "reader"),
        ("deliveries", "id", "recipient"),
        ("poll_votes", "poll", "voter"),
    ] {
        let rows: Vec<(String, String)> = tx
            .prepare(&format!("SELECT {message}, {person} FROM {table} WHERE chat = ?1"))?
            .query_map([old], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<rusqlite::Result<_>>()?;
        let mut update = tx.prepare(&format!(
            "UPDATE OR IGNORE {table} SET chat = ?4, {person} = ?5
             WHERE chat = ?1 AND {message} = ?2 AND {person} = ?3"
        ))?;
        for (target, who) in rows {
            let Some(chat) = chat_of_message.get(&target).filter(|chat| *chat != old) else {
                continue;
            };
            let new_who = if who == old { chat.clone() } else { who.clone() };
            update.execute(params![old, target, who, chat, new_who])?;
        }
    }

    // Each person's direct chat, as recent as its latest message (unread counts stay with `old`:
    // what was read in the merged chat can't be told apart); none for one with no messages.
    for id in &ids {
        let latest: Option<i64> = tx.query_row(
            "SELECT MAX(timestamp_ms) FROM messages WHERE chat = ?1",
            [id],
            |r| r.get(0),
        )?;
        match latest {
            Some(latest) => {
                tx.execute(
                    "INSERT INTO chats (jid, is_group, last_activity_ms) VALUES (?1, 0, ?2)
                     ON CONFLICT (jid) DO UPDATE SET last_activity_ms = excluded.last_activity_ms",
                    params![id, latest],
                )?;
            }
            None => {
                tx.execute("DELETE FROM chats WHERE jid = ?1 AND is_group = 0", [id])?;
            }
        }
    }

    // Names start over: the merge kept only one person's. The latest each sent with a message,
    // and the phone's contacts; WhatsApp's own come back with its next contacts sync.
    for id in &ids {
        let push_name: Option<String> = tx
            .query_row(
                "SELECT sender_name FROM messages
                 WHERE sender = ?1 AND from_me = 0 AND sender_name IS NOT NULL
                 ORDER BY timestamp_ms DESC LIMIT 1",
                [id],
                |r| r.get(0),
            )
            .optional()?;
        tx.execute(
            "INSERT INTO contacts (jid, full_name, push_name) VALUES (?1, NULL, ?2)
             ON CONFLICT (jid) DO UPDATE SET full_name = NULL, push_name = excluded.push_name",
            params![id, push_name],
        )?;
        refresh_phonebook_name(tx, id)?;
    }
    Ok(split)
}

/// Like [`set_contact_tx`], but only fills in names not known yet.
fn fill_contact_tx(
    conn: &Connection,
    jid: &str,
    full_name: Option<String>,
    push_name: Option<String>,
) -> rusqlite::Result<bool> {
    if full_name.is_none() && push_name.is_none() {
        return Ok(false);
    }
    let changed = conn
        .prepare_cached(
            "INSERT INTO contacts (jid, full_name, push_name) VALUES (?1, ?2, ?3)
             ON CONFLICT (jid) DO UPDATE SET
                 full_name = COALESCE(contacts.full_name, excluded.full_name),
                 push_name = COALESCE(contacts.push_name, excluded.push_name)
             WHERE (contacts.full_name IS NULL AND excluded.full_name IS NOT NULL)
                OR (contacts.push_name IS NULL AND excluded.push_name IS NOT NULL)",
        )?
        .execute(params![jid, full_name, push_name])?;
    Ok(changed > 0)
}

/// A name with no letters but some digits: a phone number, possibly partly hidden
/// ("+91 98•••••12"), not a name someone chose.
pub(crate) fn looks_like_number(name: &str) -> bool {
    !name.chars().any(char::is_alphabetic) && name.chars().any(|c| c.is_ascii_digit())
}

fn set_contact_tx(
    conn: &Connection,
    jid: &str,
    full_name: Option<String>,
    push_name: Option<String>,
) -> rusqlite::Result<bool> {
    let changed = conn
        .prepare_cached(
            "INSERT INTO contacts (jid, full_name, push_name) VALUES (?1, ?2, ?3)
             ON CONFLICT (jid) DO UPDATE SET
                 full_name = COALESCE(excluded.full_name, contacts.full_name),
                 push_name = COALESCE(excluded.push_name, contacts.push_name)
             WHERE contacts.full_name IS NOT COALESCE(excluded.full_name, contacts.full_name)
                OR contacts.push_name IS NOT COALESCE(excluded.push_name, contacts.push_name)",
        )?
        .execute(params![jid, full_name, push_name])?;
    Ok(changed > 0)
}

fn insert_tx(
    tx: &Transaction<'_>,
    m: &NewMessage,
    receipt_pending: bool,
) -> rusqlite::Result<Inserted> {
    let body = serde_json::to_string(&m.body)
        .map_err(|e| rusqlite::Error::ToSqlConversionFailure(Box::new(e)))?;
    let reply_to = m
        .reply_to
        .as_ref()
        .map(serde_json::to_string)
        .transpose()
        .map_err(|e| rusqlite::Error::ToSqlConversionFailure(Box::new(e)))?;
    let stored_body = |tx: &Transaction<'_>| {
        tx.prepare_cached("SELECT body FROM messages WHERE chat = ?1 AND sender = ?2 AND id = ?3")?
            .query_row(params![m.chat, m.sender, m.id], |r| r.get::<_, String>(0))
            .optional()
    };
    let mut existing = stored_body(tx)?;
    // A group message whose sender wasn't known (history without a participant) is stored with
    // the group as its sender. It's the same message as any copy with the real sender, which
    // would otherwise show twice.
    let mut sender_found = false;
    if existing.is_none() && m.is_group && !m.from_me {
        if m.sender == m.chat {
            let stored = tx
                .prepare_cached("SELECT 1 FROM messages WHERE chat = ?1 AND id = ?2 LIMIT 1")?
                .exists(params![m.chat, m.id])?;
            if stored {
                return Ok(Inserted::Duplicate);
            }
        } else {
            sender_found = tx
                .prepare_cached(
                    "UPDATE messages SET sender = ?2, wire_sender = ?4
                     WHERE chat = ?1 AND sender = ?1 AND id = ?3",
                )?
                .execute(params![m.chat, m.sender, m.id, m.wire_sender])?
                > 0;
            if sender_found {
                existing = stored_body(tx)?;
            }
        }
    }
    match existing {
        None => {
            tx.prepare_cached(
                "INSERT INTO messages
                     (chat, id, sender, sender_name, from_me, timestamp_ms, body, media, status,
                      wire_chat, wire_sender, receipt_pending, reply_to, forwarded, thread_root)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15)",
            )?
            .execute(params![
                m.chat,
                m.id,
                m.sender,
                m.sender_name,
                m.from_me,
                m.timestamp_ms,
                body,
                m.media,
                m.status as i64,
                m.wire_chat,
                m.wire_sender,
                receipt_pending,
                reply_to,
                m.forwarded,
                m.thread_root
            ])?;
            Ok(Inserted::New)
        }
        Some(old)
            if m.body != StoredBody::Pending
                && matches!(
                    parse_body(&old),
                    StoredBody::Pending | StoredBody::Scheduled { .. }
                ) =>
        {
            // A scheduled message is dated when it shows, not when it came sealed.
            let revealed = matches!(parse_body(&old), StoredBody::Scheduled { .. });
            tx.prepare_cached(
                "UPDATE messages SET body = ?4, media = ?5,
                     sender_name = COALESCE(?6, sender_name), reply_to = COALESCE(?7, reply_to),
                     forwarded = ?8,
                     timestamp_ms = CASE WHEN ?9 THEN ?10 ELSE timestamp_ms END,
                     thread_root = ?11
                 WHERE chat = ?1 AND sender = ?2 AND id = ?3",
            )?
            .execute(params![
                m.chat,
                m.sender,
                m.id,
                body,
                m.media,
                m.sender_name,
                reply_to,
                m.forwarded,
                revealed,
                m.timestamp_ms,
                m.thread_root
            ])?;
            Ok(if revealed {
                Inserted::Revealed
            } else {
                Inserted::Replaced
            })
        }
        Some(_) if sender_found => Ok(Inserted::Replaced),
        Some(_) => Ok(Inserted::Duplicate),
    }
}

fn touch_chat(
    conn: &Connection,
    jid: &str,
    is_group: bool,
    timestamp_ms: i64,
) -> rusqlite::Result<()> {
    conn.prepare_cached(
        "INSERT INTO chats (jid, is_group, last_activity_ms) VALUES (?1, ?2, ?3)
         ON CONFLICT (jid) DO UPDATE SET
             last_activity_ms = MAX(COALESCE(chats.last_activity_ms, 0), excluded.last_activity_ms)",
    )?
    .execute(params![jid, is_group, timestamp_ms])?;
    Ok(())
}

/// Sets the chat's unread count to zero. What it owes in read receipts is left to send if it was
/// read here (channels have none), and done with if another device sent them. Returns whether the
/// count changed.
fn clear_unread(conn: &Connection, chat: &str, read_on: ReadOn) -> rusqlite::Result<bool> {
    // messages_by_receipt: the same expression in both.
    let receipts = match read_on {
        ReadOn::ThisDevice => {
            "UPDATE messages SET receipt_pending =
                 CASE WHEN EXISTS (SELECT 1 FROM chats WHERE jid = ?1 AND is_channel) THEN 0
                      ELSE 2 END
             WHERE chat = ?1 AND receipt_pending <> 0 AND receipt_pending = 1"
        }
        ReadOn::AnotherDevice => {
            "UPDATE messages SET receipt_pending = 0 WHERE chat = ?1 AND receipt_pending <> 0"
        }
    };
    conn.prepare_cached(receipts)?.execute([chat])?;
    let changed = conn
        .prepare_cached(
            "UPDATE chats SET unread_count = 0, marked_unread = 0, unread_mentions = 0
             WHERE jid = ?1 AND (unread_count > 0 OR marked_unread OR unread_mentions > 0)",
        )?
        .execute([chat])?;
    Ok(changed > 0)
}

fn chat_row(row: &Row<'_>) -> rusqlite::Result<ChatRow> {
    Ok(ChatRow {
        jid: row.get(0)?,
        name: row.get(1)?,
        phone: row.get(2)?,
        is_group: row.get(3)?,
        last_activity_ms: row.get(4)?,
        unread_count: row.get(5)?,
        pinned: row.get(6)?,
        archived: row.get(7)?,
        marked_unread: row.get(8)?,
        mentions: row.get(9)?,
        muted_until_ms: row.get(10)?,
        is_channel: row.get(11)?,
        has_left: row.get(12)?,
        latest: None,
    })
}

fn with_latest(conn: &Connection, mut chat: ChatRow) -> rusqlite::Result<ChatRow> {
    chat.latest = conn
        .prepare_cached(&format!(
            "{MESSAGE_QUERY} WHERE m.chat = ?1 AND m.thread_root IS NULL
                 AND COALESCE(json_extract(m.body, '$.type'), '') NOT IN ('group', 'scheduled')
             ORDER BY m.timestamp_ms DESC, m.rowid DESC LIMIT 1"
        ))?
        .query_row([&chat.jid], message_row)
        .optional()?;
    Ok(chat)
}

fn message_row(row: &Row<'_>) -> rusqlite::Result<MessageRow> {
    let body: String = row.get(7)?;
    Ok(MessageRow {
        rowid: row.get(0)?,
        id: row.get(1)?,
        sender: row.get(2)?,
        sender_name: row.get(3)?,
        sender_phone: row.get(4)?,
        from_me: row.get(5)?,
        timestamp_ms: row.get(6)?,
        body: parse_body(&body),
        edited: row.get(8)?,
        status: Status::from_i64(row.get(9)?),
        error: row.get(10)?,
        reply_to: row
            .get::<_, Option<String>>(11)?
            .and_then(|json| serde_json::from_str(&json).ok()),
        reply_sender_name: row.get(12)?,
        forwarded: row.get(13)?,
        thread_root: row.get(14)?,
    })
}

fn parse_body(json: &str) -> StoredBody {
    serde_json::from_str(json).unwrap_or(StoredBody::Unsupported {
        kind: "unreadable".to_owned(),
    })
}

fn to_json(body: &StoredBody) -> Result<String, CoreError> {
    serde_json::to_string(body).map_err(|e| CoreError::storage(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    const PN: &str = "15551234567@s.whatsapp.net";
    const LID: &str = "100000012345678@lid";

    fn message(chat: &str, id: &str, ts: i64, from_me: bool) -> NewMessage {
        NewMessage {
            chat: chat.into(),
            id: id.into(),
            sender: if from_me { "me" } else { chat }.into(),
            sender_name: Some("One".into()),
            from_me,
            timestamp_ms: ts,
            body: StoredBody::Text {
                text: id.into(),
                preview: None,
                mentions: Default::default(),
            },
            media: None,
            status: if from_me {
                Status::Sending
            } else {
                Status::Received
            },
            wire_chat: chat.into(),
            wire_sender: chat.into(),
            is_group: false,
            reply_to: None,
            forwarded: 0,
            thread_root: None,
        }
    }

    async fn store(name: &str) -> MessageStore {
        let path =
            std::env::temp_dir().join(format!("estuary-wa-{name}-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        MessageStore::open(path).await.unwrap()
    }

    #[tokio::test]
    async fn group_messages_without_their_sender_are_stored_once() {
        const GROUP: &str = "120363000000000000@g.us";
        let in_group = |id: &str, sender: &str| NewMessage {
            sender: sender.into(),
            wire_sender: sender.into(),
            is_group: true,
            ..message(GROUP, id, 10, false)
        };
        let store = store("senderless").await;
        // Sender known first: a copy without it (the group in its place) is the same message.
        assert_eq!(
            store.insert(in_group("a", PN), false).await.unwrap(),
            Inserted::New
        );
        assert_eq!(
            store.insert(in_group("a", GROUP), false).await.unwrap(),
            Inserted::Duplicate
        );
        // Sender unknown first: the copy with it fills it in.
        assert_eq!(
            store.insert(in_group("b", GROUP), false).await.unwrap(),
            Inserted::New
        );
        assert_eq!(
            store.insert(in_group("b", PN), false).await.unwrap(),
            Inserted::Replaced
        );
        let senders = |rows: Vec<MessageRow>| {
            rows.into_iter()
                .map(|r| (r.id, r.sender))
                .collect::<Vec<_>>()
        };
        let expected = vec![
            ("a".to_owned(), PN.to_owned()),
            ("b".to_owned(), PN.to_owned()),
        ];
        assert_eq!(
            senders(store.page(GROUP, None, None, 10).await.unwrap().0),
            expected
        );

        // Copies stored twice by 0.2.0 are dropped (once).
        store
            .database()
            .call(|conn| {
                conn.execute(
                    "INSERT INTO messages (chat, id, sender, from_me, timestamp_ms, body, status,
                         wire_chat, wire_sender)
                     SELECT chat, id, chat, from_me, timestamp_ms, body, status, wire_chat, chat
                     FROM messages WHERE id = 'a'",
                    [],
                )?;
                conn.execute("DELETE FROM meta WHERE key = ?1", [META_SENDERLESS_COPIES])
            })
            .await
            .unwrap();
        assert_eq!(store.page(GROUP, None, None, 10).await.unwrap().0.len(), 3);
        store.drop_senderless_copies_once().await.unwrap();
        assert_eq!(
            senders(store.page(GROUP, None, None, 10).await.unwrap().0),
            expected
        );
    }

    #[tokio::test]
    async fn scheduled_placeholders_wait_quietly_until_revealed() {
        let store = store("scheduled").await;
        store.insert(message(PN, "a", 10, false), true).await.unwrap();
        let mut waiting = message(PN, "s", 20, false);
        waiting.body = StoredBody::Scheduled { at_ms: 90 };
        assert_eq!(store.insert(waiting, true).await.unwrap(), Inserted::New);
        // Not unread, not newer, not the latest: it hasn't arrived yet.
        let chat = store.chats(10).await.unwrap().remove(0);
        assert_eq!(chat.unread_count, 1);
        assert_eq!(chat.last_activity_ms, Some(10));
        assert_eq!(chat.latest.unwrap().id, "a");
        // Revealed: the message, dated then, as any new one.
        assert_eq!(
            store.insert(message(PN, "s", 90, false), true).await.unwrap(),
            Inserted::Revealed
        );
        let chat = store.chats(10).await.unwrap().remove(0);
        assert_eq!(chat.unread_count, 2);
        assert_eq!(chat.last_activity_ms, Some(90));
        let latest = chat.latest.unwrap();
        assert_eq!((latest.id.as_str(), latest.timestamp_ms), ("s", 90));
        assert!(matches!(latest.body, StoredBody::Text { .. }));
    }

    #[tokio::test]
    async fn unread_receipts_paging_and_placeholders() {
        let store = store("basic").await;
        let mut changes = store.changes();
        assert_eq!(
            store
                .insert(message(PN, "a", 10, false), true)
                .await
                .unwrap(),
            Inserted::New
        );
        assert_eq!(
            store
                .insert(message(PN, "a", 10, false), true)
                .await
                .unwrap(),
            Inserted::Duplicate
        );
        let mut pending = message(PN, "b", 20, false);
        pending.body = StoredBody::Pending;
        assert_eq!(store.insert(pending, true).await.unwrap(), Inserted::New);
        assert_eq!(
            store
                .insert(message(PN, "b", 20, false), true)
                .await
                .unwrap(),
            Inserted::Replaced
        );
        assert_eq!(&*changes.recv().await.unwrap(), PN);

        let chats = store.chats(10).await.unwrap();
        assert_eq!(chats[0].unread_count, 2);
        assert_eq!(
            chats[0].latest.as_ref().unwrap().body,
            StoredBody::Text {
                text: "b".into(),
                preview: None,
                mentions: Default::default(),
            }
        );

        store
            .set_contact(PN, Some("Uno".into()), None)
            .await
            .unwrap();
        assert_eq!(
            store.chats(10).await.unwrap()[0].name.as_deref(),
            Some("Uno")
        );

        store.mark_read(PN).await.unwrap();
        assert_eq!(store.due_receipts().await.unwrap().len(), 2);
        assert_eq!(store.chats(10).await.unwrap()[0].unread_count, 0);

        store
            .insert(message(PN, "c", 30, true), false)
            .await
            .unwrap();
        let (newest, more) = store.page(PN, None, None, 2).await.unwrap();
        assert_eq!(
            newest.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(),
            ["b", "c"]
        );
        assert!(more);
        let first = &newest[0];
        let (older, more) = store
            .page(PN, None, Some((first.timestamp_ms, first.rowid)), 5)
            .await
            .unwrap();
        assert_eq!(older.len(), 1);
        assert!(!more);

        store.set_status(PN, "c", Status::Read, None).await.unwrap();
        store
            .add_deliveries(PN, vec!["c".into()], PN.into(), 40)
            .await
            .unwrap();
        let all = store.since(PN, None, (0, 0)).await.unwrap();
        assert_eq!(all.last().unwrap().status, Status::Read);

        assert!(store.edit(PN, "a", StoredBody::Revoked).await.unwrap());
        assert_eq!(
            store.since(PN, None, (0, 0)).await.unwrap()[0].body,
            StoredBody::Revoked
        );
    }

    #[tokio::test]
    async fn one_person_two_jids_is_one_chat() {
        let store = store("identities").await;
        // First seen by LID only, then by phone number only: two ids for now.
        let lid_id = store.resolve(vec![LID.into()]).await.unwrap();
        store
            .insert(message(&lid_id, "a", 10, false), true)
            .await
            .unwrap();
        let pn_id = store.resolve(vec![PN.into()]).await.unwrap();
        store
            .insert(message(&pn_id, "b", 20, false), true)
            .await
            .unwrap();
        store
            .set_contact(&lid_id, None, Some("Alice".into()))
            .await
            .unwrap();
        assert_eq!(store.chats(10).await.unwrap().len(), 2);

        // Learning that both are the same person merges them into one chat.
        let id = store.resolve(vec![PN.into(), LID.into()]).await.unwrap();
        assert_eq!(id, pn_id);
        let chats = store.chats(10).await.unwrap();
        assert_eq!(chats.len(), 1);
        assert_eq!(chats[0].jid, PN);
        assert_eq!(chats[0].unread_count, 2);
        assert_eq!(chats[0].name.as_deref(), Some("Alice"));
        assert_eq!(chats[0].phone.as_deref(), Some(PN));
        assert_eq!(store.since(PN, None, (0, 0)).await.unwrap().len(), 2);
        // Both forms now resolve to the same id.
        assert_eq!(store.resolve(vec![LID.into()]).await.unwrap(), PN);
    }

    const PN_A: &str = "15550000001@s.whatsapp.net";
    const LID_A: &str = "100000000000001@lid";
    const PN_B: &str = "15550000002@s.whatsapp.net";
    const LID_B: &str = "100000000000002@lid";
    const PN_C: &str = "15550000003@s.whatsapp.net";
    const LID_C: &str = "100000000000003@lid";

    #[tokio::test]
    async fn two_people_are_never_linked_into_one() {
        let store = store("two-people").await;
        let a = store.resolve(vec![PN_A.into(), LID_A.into()]).await.unwrap();
        let b = store.resolve(vec![PN_B.into(), LID_B.into()]).await.unwrap();
        let c = store.resolve(vec![PN_C.into()]).await.unwrap();
        // A's LID with B's number (0.8.0's group-call offer): two LIDs, so not linked.
        assert_eq!(store.resolve(vec![PN_B.into(), LID_A.into()]).await.unwrap(), a);
        // A's LID with C's number: two people with a number each.
        assert_eq!(store.resolve(vec![PN_C.into(), LID_A.into()]).await.unwrap(), a);
        assert_eq!(store.resolve(vec![PN_B.into()]).await.unwrap(), b);
        assert_eq!(store.resolve(vec![PN_C.into()]).await.unwrap(), c);
        assert_eq!(store.resolve(vec![LID_A.into()]).await.unwrap(), a);
        assert!(store.merged_people().await.unwrap().is_empty());
        // A new LID for C (C had none) still links, and so does a new number for A.
        assert_eq!(store.resolve(vec![PN_C.into(), LID_C.into()]).await.unwrap(), c);
        let new_number = "15550000009@s.whatsapp.net";
        assert_eq!(store.resolve(vec![new_number.into(), LID_A.into()]).await.unwrap(), a);
    }

    #[tokio::test]
    async fn people_merged_by_a_group_call_are_split_again() {
        const GROUP: &str = "120363000000000001@g.us";
        let store = store("split").await;
        store
            .set_phonebook(vec![
                (PN_A.into(), "Asha".into()),
                (PN_B.into(), "Bilal".into()),
                (PN_C.into(), "Chen".into()),
            ])
            .await
            .unwrap();
        let mut ids = Vec::new();
        for (pn, lid, name) in [(PN_A, LID_A, "A"), (PN_B, LID_B, "B"), (PN_C, LID_C, "C")] {
            let id = store.resolve(vec![pn.into(), lid.into()]).await.unwrap();
            // Their direct chat, as WhatsApp addressed it (B's by LID), a reply from us, a
            // reaction and a receipt in it, and a message of theirs in a group (from a device).
            let wire = if name == "B" { lid } else { pn };
            let mut theirs = message(&id, &format!("{name}-dm"), 10, false);
            theirs.wire_chat = wire.into();
            theirs.wire_sender = wire.into();
            theirs.sender_name = Some(format!("{name} push"));
            store.insert(theirs, false).await.unwrap();
            let mut ours = message(&id, &format!("{name}-reply"), 20, true);
            ours.wire_chat = wire.into();
            store.insert(ours, false).await.unwrap();
            store
                .set_reaction(&id, &format!("{name}-reply"), &id, Some("👍".into()), 21)
                .await
                .unwrap();
            store
                .add_read_receipts(&id, vec![format!("{name}-reply")], id.clone(), 22)
                .await
                .unwrap();
            let device = format!("{}:3@lid", lid.trim_end_matches("@lid"));
            store
                .insert(
                    NewMessage {
                        sender: id.clone(),
                        wire_sender: device,
                        is_group: true,
                        ..message(GROUP, &format!("{name}-group"), 30, false)
                    },
                    false,
                )
                .await
                .unwrap();
            ids.push(id);
        }

        // What 0.8.0 did: B and C folded into A.
        store
            .database()
            .call(|conn| {
                let tx = conn.transaction()?;
                merge_identity(&tx, PN_B, PN_A)?;
                merge_identity(&tx, PN_C, PN_A)?;
                tx.commit()
            })
            .await
            .unwrap();
        assert_eq!(store.chats(10).await.unwrap().len(), 2);
        let merged = store.merged_people().await.unwrap();
        assert_eq!(merged.len(), 1);
        assert_eq!(merged[0].0, PN_A);

        let people = vec![
            vec![LID_A.into(), PN_A.into()],
            vec![LID_B.into(), PN_B.into()],
            vec![LID_C.into(), PN_C.into()],
        ];
        assert_eq!(store.split_identity(PN_A.into(), people).await.unwrap(), 2);
        assert!(store.merged_people().await.unwrap().is_empty());
        assert_eq!(store.resolve(vec![LID_B.into()]).await.unwrap(), PN_B);
        assert_eq!(store.resolve(vec![LID_C.into()]).await.unwrap(), PN_C);

        let chats = store.chats(10).await.unwrap();
        assert_eq!(chats.len(), 4);
        for (id, name, letter) in [(PN_A, "Asha", "A"), (PN_B, "Bilal", "B"), (PN_C, "Chen", "C")] {
            let chat = chats.iter().find(|c| c.jid == id).unwrap();
            assert_eq!(chat.name.as_deref(), Some(name));
            let ids: Vec<String> = store
                .since(id, None, (0, 0))
                .await
                .unwrap()
                .into_iter()
                .map(|m| m.id)
                .collect();
            assert_eq!(ids, [format!("{letter}-dm"), format!("{letter}-reply")]);
            let reactions = store
                .reactions(id, vec![format!("{letter}-reply")])
                .await
                .unwrap();
            assert_eq!(reactions.len(), 1);
            assert_eq!(reactions[0].sender, id);
            let receipts = store
                .read_receipts(id, vec![format!("{letter}-reply")])
                .await
                .unwrap();
            assert_eq!(receipts.len(), 1);
            assert_eq!(receipts[0].reader, id);
        }
        let in_group: Vec<(String, String)> = store
            .since(GROUP, None, (0, 0))
            .await
            .unwrap()
            .into_iter()
            .map(|m| (m.id, m.sender))
            .collect();
        assert_eq!(
            in_group,
            [
                ("A-group".to_owned(), PN_A.to_owned()),
                ("B-group".to_owned(), PN_B.to_owned()),
                ("C-group".to_owned(), PN_C.to_owned()),
            ]
        );
        assert_eq!(ids, [PN_A, PN_B, PN_C]);
    }

    fn query(text: &str) -> MessageQuery {
        MessageQuery {
            chat_id: None,
            expression: search::match_expression(text).unwrap(),
            words: search::search_words(text),
            before_ms: None,
            limit: 10,
        }
    }

    async fn found(store: &MessageStore, text: &str) -> Vec<String> {
        store
            .search(query(text))
            .await
            .unwrap()
            .into_iter()
            .map(|m| m.id)
            .collect()
    }

    #[tokio::test]
    async fn search_follows_edits_deletions_and_merges() {
        assert!(MIGRATIONS[0].contains(search::TOKENIZER));
        let path =
            std::env::temp_dir().join(format!("estuary-wa-search-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        let store = MessageStore::open(path).await.unwrap();
        // Accents and case don't matter.
        let mut cafe = message(PN, "old", 5, false);
        cafe.body = StoredBody::Text {
            text: "Café olé".into(),
            preview: None,
            mentions: Default::default(),
        };
        store.insert(cafe, true).await.unwrap();
        assert_eq!(found(&store, "cafe").await, ["old"]);

        let mut text = message(PN, "a", 10, false);
        text.body = StoredBody::Text {
            text: "See you at the station".into(),
            preview: None,
            mentions: Default::default(),
        };
        store.insert(text, true).await.unwrap();
        let mut photo = message(PN, "b", 20, false);
        photo.body = StoredBody::Media {
            kind: StoredMedia::Image,
            caption: Some("station photo".into()),
            info: None,
            mentions: Default::default(),
        };
        store.insert(photo, true).await.unwrap();

        let hits = store.search(query("STAT")).await.unwrap();
        assert_eq!(
            hits.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(),
            ["b", "a"]
        );
        assert_eq!(
            search::snippet_spans(&hits[1].snippet)
                .iter()
                .filter(|s| s.highlighted)
                .count(),
            1
        );
        let older = store
            .search(MessageQuery {
                chat_id: None,
                before_ms: Some(20),
                ..query("station")
            })
            .await
            .unwrap();
        assert_eq!(older.len(), 1);

        assert!(
            store
                .edit(
                    PN,
                    "a",
                    StoredBody::Text {
                        text: "at the airport".into(),
                        preview: None,
                        mentions: Default::default(),
                    }
                )
                .await
                .unwrap()
        );
        assert_eq!(found(&store, "station").await, ["b"]);
        assert_eq!(found(&store, "airport").await, ["a"]);
        assert!(store.edit(PN, "b", StoredBody::Revoked).await.unwrap());
        assert!(found(&store, "station").await.is_empty());

        // Messages stay findable when two identities of a person merge.
        assert_eq!(store.resolve(vec![PN.into()]).await.unwrap(), PN);
        let lid_id = store.resolve(vec![LID.into()]).await.unwrap();
        let mut lid_message = message(&lid_id, "c", 30, false);
        lid_message.body = StoredBody::Text {
            text: "airport pickup".into(),
            preview: None,
            mentions: Default::default(),
        };
        store.insert(lid_message, true).await.unwrap();
        store.resolve(vec![PN.into(), LID.into()]).await.unwrap();
        let hits = store.search(query("airport")).await.unwrap();
        assert_eq!(
            hits.iter()
                .map(|m| (m.chat.as_str(), m.id.as_str()))
                .collect::<Vec<_>>(),
            [(PN, "c"), (PN, "a")]
        );

        // A mention (written by number) is found by the person's name.
        store
            .set_contact(PN, Some("Alice Jones".into()), None)
            .await
            .unwrap();
        let mut mention = message(PN, "d", 40, false);
        mention.body = StoredBody::Text {
            text: "ask @15551234567 about lunch".into(),
            preview: None,
            mentions: StoredMentions {
                people: vec![PN.into()],
                ..Default::default()
            },
        };
        store.insert(mention, true).await.unwrap();
        assert_eq!(found(&store, "jon lunch").await, ["d"]);
        let hit = store.search(query("alice")).await.unwrap().remove(0);
        assert_eq!(hit.mentions.people, [PN]);
        assert!(hit.snippet.contains("15551234567"));

        store.clear().await.unwrap();
        assert!(found(&store, "airport").await.is_empty());
    }

    #[tokio::test]
    async fn linking_a_lid_to_a_number_brings_the_address_book_name() {
        let store = store("link").await;
        // A group message from someone known only by LID; their name is in the address book
        // under their phone number.
        let lid_id = store.resolve(vec![LID.into()]).await.unwrap();
        let mut group_message = message("123@g.us", "g1", 10, false);
        group_message.sender = lid_id.clone();
        group_message.sender_name = None;
        group_message.is_group = true;
        store.insert(group_message, true).await.unwrap();
        let pn_id = store.resolve(vec![PN.into()]).await.unwrap();
        store
            .set_contact(&pn_id, Some("Alice".into()), None)
            .await
            .unwrap();
        assert_eq!(
            store.lid_only_ids().await.unwrap(),
            std::slice::from_ref(&lid_id)
        );
        let before = &store.since("123@g.us", None, (0, 0)).await.unwrap()[0];
        assert_eq!(before.sender_name, None);

        assert_eq!(
            store
                .link_identities(vec![vec![PN.into(), LID.into()]])
                .await
                .unwrap(),
            1
        );
        let after = &store.since("123@g.us", None, (0, 0)).await.unwrap()[0];
        assert_eq!(after.sender_name.as_deref(), Some("Alice"));
        assert!(store.lid_only_ids().await.unwrap().is_empty());
        // Linking again changes nothing.
        assert_eq!(
            store
                .link_identities(vec![vec![PN.into(), LID.into()]])
                .await
                .unwrap(),
            0
        );
    }

    fn imported(forms: &[&str], name: Option<&str>, push_name: Option<&str>) -> ImportedChat {
        ImportedChat {
            forms: forms.iter().map(|f| (*f).to_owned()).collect(),
            name: name.map(Into::into),
            push_name: push_name.map(Into::into),
            is_group: false,
            last_activity_ms: Some(1),
            unread_count: 0,
            pinned: false,
            archived: false,
            messages: Vec::new(),
            timer: None,
            expiries: Vec::new(),
        }
    }

    #[tokio::test]
    async fn history_names_never_replace_address_book_names() {
        let store = store("history-names").await;
        let id = store.resolve(vec![PN.into(), LID.into()]).await.unwrap();
        store
            .set_contact(&id, Some("Alice".into()), Some("ali".into()))
            .await
            .unwrap();
        store
            .import(vec![imported(&[PN, LID], Some("Someone else"), Some("al"))])
            .await
            .unwrap();
        assert_eq!(
            store.contact_name(&id).await.unwrap().as_deref(),
            Some("Alice")
        );
        // A person new to us takes history's names.
        let other = "15550000000@s.whatsapp.net";
        store
            .import(vec![imported(&[other], None, Some("Bob"))])
            .await
            .unwrap();
        assert_eq!(
            store.contact_name(other).await.unwrap().as_deref(),
            Some("Bob")
        );
        // Names are found by any form of the person.
        assert_eq!(
            store.contact_name(LID).await.unwrap().as_deref(),
            Some("Alice")
        );
        assert_eq!(
            store.phone_of(LID).await.unwrap().as_deref(),
            Some("15551234567")
        );
        let mut forms = store.forms_of(LID).await.unwrap();
        forms.sort();
        assert_eq!(forms, [LID, PN]);
    }

    #[tokio::test]
    async fn number_names_are_forgotten() {
        let store = store("number-names").await;
        let id = store.resolve(vec![PN.into()]).await.unwrap();
        store
            .set_contact(&id, Some("+1 555•••••67".into()), Some("Alice".into()))
            .await
            .unwrap();
        let hindi = store
            .resolve(vec!["15550000001@s.whatsapp.net".into()])
            .await
            .unwrap();
        store
            .set_contact(&hindi, Some("अमित 2".into()), None)
            .await
            .unwrap();
        assert_eq!(store.forget_number_names().await.unwrap(), 1);
        assert_eq!(
            store.contact_name(&id).await.unwrap().as_deref(),
            Some("Alice")
        );
        assert_eq!(
            store.contact_name(&hindi).await.unwrap().as_deref(),
            Some("अमित 2")
        );
        assert!(looks_like_number("+91 98765 43210"));
        assert!(!looks_like_number("🙂"));
        assert!(!looks_like_number("Room 101"));
    }

    #[tokio::test]
    async fn phone_contacts_name_people_first() {
        let store = store("phonebook").await;
        let id = store.resolve(vec![PN.into()]).await.unwrap();
        store
            .set_contact(&id, Some("Alice WA".into()), Some("ali".into()))
            .await
            .unwrap();
        let entries = vec![
            (PN.to_owned(), "Alice Phone".to_owned()),
            ("15550000002@s.whatsapp.net".to_owned(), "Carol".to_owned()),
        ];
        assert!(store.set_phonebook(entries.clone()).await.unwrap());
        assert!(!store.set_phonebook(entries).await.unwrap());
        assert_eq!(
            store.contact_name(&id).await.unwrap().as_deref(),
            Some("Alice Phone")
        );
        // Someone first seen by LID gets the name once their number is known.
        let lid_id = store.resolve(vec![LID.into()]).await.unwrap();
        assert_eq!(store.contact_name(&lid_id).await.unwrap(), None);
        let carol_lid = "100000099999999@lid";
        store
            .resolve(vec!["15550000002@s.whatsapp.net".into(), carol_lid.into()])
            .await
            .unwrap();
        assert_eq!(
            store.contact_name(carol_lid).await.unwrap().as_deref(),
            Some("Carol")
        );
        // Search finds phone contacts, saved names first.
        store
            .set_phonebook(vec![
                (PN.to_owned(), "Alice Phone".to_owned()),
                ("15550000003@s.whatsapp.net".to_owned(), "Alicia".to_owned()),
            ])
            .await
            .unwrap();
        let found: Vec<_> = store
            .search_contacts("ali", 10)
            .await
            .unwrap()
            .into_iter()
            .map(|c| c.name.unwrap_or_default())
            .collect();
        assert_eq!(found, ["Alice Phone", "Alicia"]);
        // Carol is no longer a phone contact.
        assert_eq!(store.contact_name(carol_lid).await.unwrap(), None);
        // Forgetting the phone's contacts brings back WhatsApp's names.
        store.set_phonebook(Vec::new()).await.unwrap();
        assert_eq!(
            store.contact_name(&id).await.unwrap().as_deref(),
            Some("Alice WA")
        );
    }

    #[tokio::test]
    async fn message_info_forwarding_and_receipts() {
        let store = store("receipts").await;
        let group = "123@g.us";
        let alice = store.resolve(vec![PN.into()]).await.unwrap();
        // Known by a LID only, for now.
        let bob = store.resolve(vec![LID.into()]).await.unwrap();
        store
            .set_contact(&alice, Some("Alice".into()), None)
            .await
            .unwrap();
        let mut sent = message(group, "m1", 1_000, true);
        sent.forwarded = 2;
        store.insert(sent, false).await.unwrap();
        store
            .insert(message(group, "m2", 2_000, true), false)
            .await
            .unwrap();
        let (rows, _) = store.page(group, None, None, 10).await.unwrap();
        let forwarded: Vec<u32> = rows.iter().map(|r| r.forwarded).collect();
        assert_eq!(forwarded, [2, 0]);

        let ids = || vec!["m1".to_owned()];
        store
            .add_deliveries(group, ids(), alice.clone(), 1_100)
            .await
            .unwrap();
        store
            .add_deliveries(group, ids(), bob.clone(), 1_200)
            .await
            .unwrap();
        // The first delivery counts.
        store
            .add_deliveries(group, ids(), bob.clone(), 9_999)
            .await
            .unwrap();
        store
            .add_read_receipts(group, ids(), alice.clone(), 1_500)
            .await
            .unwrap();
        store
            .edit(
                group,
                "m1",
                StoredBody::Text {
                    text: "changed".into(),
                    preview: None,
                    mentions: Default::default(),
                },
            )
            .await
            .unwrap();

        let info = store.message_receipts(group, "m1").await.unwrap().unwrap();
        assert!(info.from_me);
        assert_eq!(info.timestamp_ms, 1_000);
        assert!(info.edited_ms.is_some());
        let read: Vec<_> = info.read.iter().map(|r| r.reader.as_str()).collect();
        assert_eq!(read, [alice.as_str()]);
        assert_eq!(info.read[0].name.as_deref(), Some("Alice"));
        let delivered: Vec<_> = info
            .delivered
            .iter()
            .map(|r| (r.reader.as_str(), r.timestamp_ms))
            .collect();
        assert_eq!(delivered, [(bob.as_str(), 1_200), (alice.as_str(), 1_100)]);
        assert!(
            store
                .message_receipts(group, "nope")
                .await
                .unwrap()
                .is_none()
        );

        // Bob turns out to be Alice's LID: his deliveries become hers (hers stay).
        store
            .resolve(vec![PN.into(), LID.into()])
            .await
            .unwrap();
        let info = store.message_receipts(group, "m1").await.unwrap().unwrap();
        assert_eq!(info.delivered.len(), 1);
    }

    #[tokio::test]
    async fn timers_and_expiring_messages() {
        let store = store("disappearing").await;
        assert_eq!(store.chat_timer(PN).await.unwrap(), None);
        assert!(store.set_chat_timer(PN, 86_400, 1_000).await.unwrap());
        // An older setting arriving late doesn't win; the same one again is no change.
        assert!(!store.set_chat_timer(PN, 0, 500).await.unwrap());
        assert!(!store.set_chat_timer(PN, 86_400, 2_000).await.unwrap());
        assert_eq!(store.chat_timer(PN).await.unwrap(), Some((86_400, 2_000)));
        assert!(store.set_chat_timer(PN, 0, 3_000).await.unwrap());
        assert_eq!(store.chat_timer(PN).await.unwrap(), Some((0, 3_000)));

        for (id, ts) in [("a", 10), ("b", 20), ("c", 30)] {
            store
                .insert(message(PN, id, ts, false), false)
                .await
                .unwrap();
        }
        store.set_expiry(PN, "a", 100).await.unwrap();
        store.set_expiry(PN, "b", 200).await.unwrap();
        // An edit keeps the expiry, and the body still reads as before.
        store
            .edit(
                PN,
                "b",
                StoredBody::Text {
                    text: "b2".into(),
                    preview: None,
                    mentions: Default::default(),
                },
            )
            .await
            .unwrap();
        store
            .set_reaction(PN, "a", PN, Some("👍".into()), 15)
            .await
            .unwrap();
        assert_eq!(store.delete_expired(50).await.unwrap(), Some(100));
        assert_eq!(store.delete_expired(150).await.unwrap(), Some(200));
        let left: Vec<String> = store
            .since(PN, None, (0, 0))
            .await
            .unwrap()
            .into_iter()
            .map(|m| m.id)
            .collect();
        assert_eq!(left, ["b", "c"]);
        assert!(
            store
                .reactions(PN, vec!["a".to_owned()])
                .await
                .unwrap()
                .is_empty()
        );
        assert_eq!(store.delete_expired(250).await.unwrap(), None);
        assert_eq!(store.since(PN, None, (0, 0)).await.unwrap().len(), 1);
        assert!(!store.has_own_messages(PN, "x").await.unwrap());
        store
            .insert(message(PN, "mine", 40, true), false)
            .await
            .unwrap();
        assert!(!store.has_own_messages(PN, "mine").await.unwrap());
        assert!(store.has_own_messages(PN, "x").await.unwrap());
    }

    #[tokio::test]
    async fn view_once_opens_once() {
        let store = store("view-once").await;
        let mut once = message(PN, "v", 10, false);
        once.body = StoredBody::ViewOnce {
            kind: Some(StoredMedia::Image),
            caption: None,
            info: None,
            opened: false,
            own: false,
        };
        once.media = Some(vec![1, 2, 3]);
        store.insert(once, false).await.unwrap();
        store
            .insert(message(PN, "t", 20, false), false)
            .await
            .unwrap();
        assert_eq!(
            store.open_view_once(PN, "v").await.unwrap(),
            Some((PN.to_owned(), PN.to_owned()))
        );
        assert_eq!(store.open_view_once(PN, "v").await.unwrap(), None);
        assert_eq!(store.open_view_once(PN, "t").await.unwrap(), None);
        assert_eq!(store.media_blob(PN, "v").await.unwrap(), None);
        let (body, ..) = store.message_body(PN, "v").await.unwrap().unwrap();
        assert!(matches!(body, StoredBody::ViewOnce { opened: true, .. }));
    }

    #[tokio::test]
    async fn looks_up_mentioned_people_and_groups() {
        let store = store("mention-lookup").await;
        // Known by LID and number, named by push name.
        let id = store.resolve(vec![PN.into(), LID.into()]).await.unwrap();
        store
            .set_contact(&id, None, Some("ali".into()))
            .await
            .unwrap();
        // Only in the phone's contacts.
        let carol = "15550000002@s.whatsapp.net";
        store
            .set_phonebook(vec![(carol.to_owned(), "Carol".to_owned())])
            .await
            .unwrap();
        // Known by LID only, without a name.
        let nameless = "100000099999999@lid";
        store.resolve(vec![nameless.into()]).await.unwrap();
        store
            .add_group("120363000000000001@g.us", "Team", None)
            .await
            .unwrap();
        let mut found = store
            .mention_lookup(
                vec![
                    LID.into(),
                    carol.into(),
                    nameless.into(),
                    "15559999999@s.whatsapp.net".into(),
                ],
                vec![
                    "120363000000000001@g.us".into(),
                    "120363000000000002@g.us".into(),
                ],
            )
            .await
            .unwrap();
        found.people.sort();
        assert_eq!(
            found.people,
            [
                (LID.to_owned(), Some("ali".to_owned()), Some(PN.to_owned())),
                (nameless.to_owned(), None, None),
                (
                    carol.to_owned(),
                    Some("Carol".to_owned()),
                    Some(carol.to_owned())
                ),
            ]
        );
        assert_eq!(
            found.groups,
            [(
                "120363000000000001@g.us".to_owned(),
                Some("Team".to_owned())
            )]
        );
    }

    #[tokio::test]
    async fn events_keep_the_latest_answers() {
        let store = store("events").await;
        let event = |name: &str, canceled: bool| StoredBody::Event {
            name: name.into(),
            description: None,
            starts_at_ms: Some(1_000_000),
            ends_at_ms: None,
            place: None,
            latitude: None,
            longitude: None,
            join_link: None,
            call: false,
            canceled,
            responses: Default::default(),
            invite: false,
        };
        store
            .insert(NewMessage { body: event("Party", false), ..message(PN, "e", 10, false) }, false)
            .await
            .unwrap();
        let rsvp = |response, at_ms| StoredRsvp { response, at_ms };
        let (ann, bob) = ("15550002@s.whatsapp.net", "15550003@s.whatsapp.net");
        store.set_event_response(PN, "e", ann, rsvp(StoredResponse::Going, 20)).await.unwrap();
        store.set_event_response(PN, "e", bob, rsvp(StoredResponse::Maybe, 21)).await.unwrap();
        // An older answer arriving late doesn't replace a newer one.
        store.set_event_response(PN, "e", ann, rsvp(StoredResponse::NotGoing, 15)).await.unwrap();
        let responses = |body: StoredBody| match body {
            StoredBody::Event { responses, .. } => responses,
            _ => panic!("not an event"),
        };
        let now = store.quoted(PN, "e").await.unwrap().unwrap().body;
        assert_eq!(responses(now)[ann].response, StoredResponse::Going);
        // An edit changes the details and keeps the answers.
        assert_eq!(store.latest_event_from(PN, PN).await.unwrap().as_deref(), Some("e"));
        store.edit_event(PN, "e", event("Party at 8", false)).await.unwrap();
        let edited = store.quoted(PN, "e").await.unwrap().unwrap().body;
        assert!(matches!(&edited, StoredBody::Event { name, .. } if name == "Party at 8"));
        assert_eq!(responses(edited).len(), 2);
        // Listed while upcoming, not once called off.
        assert_eq!(store.events_after(500_000).await.unwrap().len(), 1);
        assert!(store.events_after(2_000_000).await.unwrap().is_empty());
        store.edit_event(PN, "e", event("Party at 8", true)).await.unwrap();
        assert!(store.events_after(500_000).await.unwrap().is_empty());
    }

    #[tokio::test]
    async fn answers_added_to_polls() {
        let store = store("poll-options").await;
        let poll = NewMessage {
            body: StoredBody::Poll {
                question: "Lunch?".into(),
                options: vec!["Pizza".into()],
                max_selections: 1,
                anonymous: true,
                allow_add: false,
                added_by: Default::default(),
                quiz: false,
                correct: None,
                ends_at_ms: None,
            },
            ..message(PN, "p", 10, false)
        };
        store.insert(poll, false).await.unwrap();
        store.add_poll_option(PN, "p", "Salad".into(), "15550002@s.whatsapp.net").await.unwrap();
        // Once only, and only to polls.
        store.add_poll_option(PN, "p", "Salad".into(), "15550003@s.whatsapp.net").await.unwrap();
        store.insert(message(PN, "t", 11, false), false).await.unwrap();
        store.add_poll_option(PN, "t", "Soup".into(), "15550002@s.whatsapp.net").await.unwrap();
        let (body, ..) = store.message_body(PN, "p").await.unwrap().unwrap();
        let StoredBody::Poll {
            options, anonymous, added_by, ..
        } = body
        else {
            panic!("not a poll");
        };
        assert_eq!(options, ["Pizza", "Salad"]);
        // The first to add it.
        assert_eq!(added_by.get("Salad").map(String::as_str), Some("15550002@s.whatsapp.net"));
        assert!(anonymous);
        let (body, ..) = store.message_body(PN, "t").await.unwrap().unwrap();
        assert!(matches!(body, StoredBody::Text { .. }));
    }

    #[tokio::test]
    async fn interrupted_sends_fail_and_deletions_wait() {
        let store = store("interrupted").await;
        // `message` stores ours as being sent.
        store.insert(message(PN, "mine", 10, true), false).await.unwrap();
        store.insert(message(PN, "theirs", 11, false), false).await.unwrap();
        assert_eq!(store.fail_interrupted_sends("stopped").await.unwrap(), 1);
        assert_eq!(
            store.own_status(PN, "mine").await.unwrap(),
            Some(Status::Failed)
        );
        assert_eq!(store.own_status(PN, "theirs").await.unwrap(), None);
        assert_eq!(store.fail_interrupted_sends("stopped").await.unwrap(), 0);

        store.add_pending_revoke(PN, "a", 2).await.unwrap();
        store.add_pending_revoke(LID, "b", 1).await.unwrap();
        store.add_pending_revoke(PN, "a", 3).await.unwrap();
        assert_eq!(
            store.pending_revokes().await.unwrap(),
            [
                (LID.to_owned(), "b".to_owned(), 1),
                (PN.to_owned(), "a".to_owned(), 2)
            ]
        );
        store.remove_pending_revoke(LID, "b").await.unwrap();
        assert_eq!(
            store.pending_revokes().await.unwrap(),
            [(PN.to_owned(), "a".to_owned(), 2)]
        );
    }

    async fn unread(store: &MessageStore, chat: &str) -> u32 {
        store.chat(chat).await.unwrap().unwrap().unread_count
    }

    async fn due(store: &MessageStore) -> Vec<String> {
        let due = store.due_receipts().await.unwrap();
        due.into_iter().map(|receipt| receipt.id).collect()
    }

    #[tokio::test]
    async fn receipts_of_what_was_read_wait_until_sent() {
        let store = store("due-receipts").await;
        for (id, ts) in [("a", 1), ("b", 2)] {
            store.insert(message(PN, id, ts, false), true).await.unwrap();
        }
        assert!(due(&store).await.is_empty(), "nothing is owed before it's read");

        // Read while offline: read here at once, with both receipts left to send.
        store.mark_read(PN).await.unwrap();
        assert_eq!(unread(&store, PN).await, 0);
        assert_eq!(due(&store).await, ["a", "b"]);
        // Read again, with a new message: nothing is lost or owed twice.
        store.insert(message(PN, "c", 3, false), true).await.unwrap();
        store.mark_read(PN).await.unwrap();
        assert_eq!(due(&store).await, ["a", "b", "c"]);

        // Only what was sent is done with.
        let mut sent = store.due_receipts().await.unwrap();
        sent.truncate(1);
        assert_eq!(sent[0].wire_sender, PN);
        store.receipts_sent(sent).await.unwrap();
        assert_eq!(due(&store).await, ["b", "c"]);

        // Read on another device, which sent them.
        store.insert(message(PN, "d", 4, false), true).await.unwrap();
        store.mark_read_elsewhere(PN).await.unwrap();
        assert_eq!(unread(&store, PN).await, 0);
        assert!(due(&store).await.is_empty());

        // Answered from here: read, and owed. Answered from the phone: the phone sent them.
        store.insert(message(PN, "e", 5, false), true).await.unwrap();
        store.insert(message(PN, "mine", 6, true), false).await.unwrap();
        assert_eq!(due(&store).await, ["e"]);
        let mut from_phone = message(PN, "phone", 8, true);
        from_phone.status = Status::Sent;
        store.insert(message(PN, "f", 7, false), true).await.unwrap();
        store.insert(from_phone, false).await.unwrap();
        assert_eq!(unread(&store, PN).await, 0);
        assert!(due(&store).await.is_empty());
    }

    #[tokio::test]
    async fn receipts_signal_a_change_once() {
        let store = store("receipt-signals").await;
        store.insert(message(PN, "mine", 1, true), false).await.unwrap();
        store.set_status(PN, "mine", Status::Sent, None).await.unwrap();
        let mut changes = store.changes();
        let ids = || vec!["mine".to_owned()];
        for _ in 0..2 {
            store.add_deliveries(PN, ids(), PN.into(), 2).await.unwrap();
            store.add_read_receipts(PN, ids(), PN.into(), 3).await.unwrap();
        }
        assert_eq!(store.own_status(PN, "mine").await.unwrap(), Some(Status::Read));
        assert_eq!(&*changes.try_recv().unwrap(), PN, "delivered");
        assert_eq!(&*changes.try_recv().unwrap(), PN, "read");
        assert!(changes.try_recv().is_err(), "the second time changed nothing");
    }

    const GROUP: &str = "120363000000000000@g.us";

    fn in_group(id: &str, ts: i64) -> NewMessage {
        NewMessage {
            sender: PN.into(),
            wire_sender: PN.into(),
            is_group: true,
            ..message(GROUP, id, ts, false)
        }
    }

    fn group(jid: &str, parent: Option<&str>, is_community: bool) -> GroupInfo {
        GroupInfo {
            jid: jid.into(),
            name: "Group".into(),
            parent: parent.map(Into::into),
            is_community,
            member_count: None,
        }
    }

    #[tokio::test]
    async fn groups_left_are_remembered_until_joined_again() {
        const OTHER: &str = "120363000000000001@g.us";
        const COMMUNITY: &str = "120363000000000002@g.us";
        const NEW: &str = "120363000000000003@g.us";
        let store = store("left").await;
        let left = async |jid: &str| store.left_ms(jid).await.unwrap();
        let all = || {
            vec![
                group(GROUP, None, false),
                group(OTHER, Some(COMMUNITY), false),
                group(COMMUNITY, None, true),
            ]
        };
        store.set_groups(all(), 100, Vec::new()).await.unwrap();
        // The community has a row of its own (a notification in it), a direct chat has one too.
        store.ensure_chat(COMMUNITY, true).await.unwrap();
        store.ensure_chat(PN, false).await.unwrap();
        store.add_group(NEW, "New", None).await.unwrap();
        assert_eq!(left(GROUP).await, None);

        // An empty list says nothing.
        store.set_groups(Vec::new(), 200, Vec::new()).await.unwrap();
        assert_eq!(left(GROUP).await, None);
        // One without a group: it was left. Not one just joined, nor what isn't a group chat.
        store.set_groups(all(), 250, vec![NEW.into()]).await.unwrap();
        let without = vec![group(OTHER, Some(COMMUNITY), false), group(COMMUNITY, None, true)];
        store.set_groups(without, 300, vec![NEW.into()]).await.unwrap();
        assert_eq!(left(GROUP).await, Some(300));
        assert!(store.chat(GROUP).await.unwrap().unwrap().has_left);
        for jid in [OTHER, NEW, COMMUNITY, PN] {
            assert_eq!(left(jid).await, None, "{jid}");
        }
        // In the list again.
        store.set_groups(all(), 400, vec![NEW.into()]).await.unwrap();
        assert_eq!(left(GROUP).await, None);

        // Left here, while a list from before is on its way.
        assert!(store.set_left(GROUP, Some(500)).await.unwrap());
        assert!(!store.set_left(GROUP, Some(600)).await.unwrap());
        store.set_groups(all(), 450, vec![NEW.into()]).await.unwrap();
        assert_eq!(left(GROUP).await, Some(500));
        // Joined or added again.
        store.add_group(GROUP, "", None).await.unwrap();
        assert_eq!(left(GROUP).await, None);
        store.set_left(GROUP, Some(700)).await.unwrap();
        assert!(store.set_left(GROUP, None).await.unwrap());
        assert_eq!(left(GROUP).await, None);

        // A community isn't left like a group, and doesn't count groups that were.
        assert!(!store.set_left(COMMUNITY, Some(800)).await.unwrap());
        store.set_left(OTHER, Some(800)).await.unwrap();
        assert!(store.communities().await.unwrap()[0].groups.is_empty());
    }

    #[tokio::test]
    async fn answers_stay_out_of_the_chat() {
        let store = store("answers").await;
        let ids = |rows: &[MessageRow]| -> Vec<String> {
            rows.iter().map(|row| row.id.clone()).collect()
        };
        let answer = |id: &str, ts: i64, post: &str| NewMessage {
            thread_root: Some(post.to_owned()),
            ..in_group(id, ts)
        };
        store.insert(in_group("post", 10), true).await.unwrap();
        store.insert(in_group("news", 20), true).await.unwrap();
        let mut changes = store.changes();
        store.insert(answer("one", 30, "post"), true).await.unwrap();
        store.insert(answer("two", 40, "post"), true).await.unwrap();
        assert_eq!(&*changes.try_recv().unwrap(), GROUP, "the post shows its answers");

        // The chat: its preview, time and unread count are those of its own messages.
        let chat = store.chat(GROUP).await.unwrap().unwrap();
        assert_eq!(chat.latest.unwrap().id, "news");
        assert_eq!(chat.last_activity_ms, Some(20));
        assert_eq!(chat.unread_count, 2);
        let (rows, more) = store.page(GROUP, None, None, 10).await.unwrap();
        assert_eq!(ids(&rows), ["post", "news"]);
        assert!(!more);
        assert_eq!(ids(&store.since(GROUP, None, (0, 0)).await.unwrap()), ["post", "news"]);
        // An answer from the user doesn't read the chat, and none owes a receipt.
        let mut mine = answer("mine", 50, "post");
        (mine.from_me, mine.sender, mine.status) = (true, "me".into(), Status::Sending);
        store.insert(mine, false).await.unwrap();
        assert_eq!(unread(&store, GROUP).await, 2);
        store.mark_read(GROUP).await.unwrap();
        assert_eq!(due(&store).await, ["post", "news"]);

        // The thread: the post and its answers, in pages.
        let thread = store.since(GROUP, Some("post"), (0, 0)).await.unwrap();
        assert_eq!(ids(&thread), ["post", "one", "two", "mine"]);
        assert_eq!(thread[1].thread_root.as_deref(), Some("post"));
        let (rows, more) = store.page(GROUP, Some("post"), None, 3).await.unwrap();
        assert_eq!(ids(&rows), ["one", "two", "mine"]);
        assert!(more);
        let before = Some((rows[0].timestamp_ms, rows[0].rowid));
        let (rows, more) = store.page(GROUP, Some("post"), before, 3).await.unwrap();
        assert_eq!(ids(&rows), ["post"]);
        assert!(!more);

        // What the post says of them; one that failed or was deleted doesn't count.
        let posts = || vec!["post".to_owned(), "news".to_owned()];
        let threads = store.threads(GROUP, posts()).await.unwrap();
        assert_eq!(threads.len(), 1);
        assert_eq!((threads[0].root.as_str(), threads[0].replies), ("post", 3));
        assert_eq!(threads[0].latest.id, "mine");
        store.set_status(GROUP, "mine", Status::Failed, None).await.unwrap();
        store.edit(GROUP, "two", StoredBody::Revoked).await.unwrap();
        let threads = store.threads(GROUP, posts()).await.unwrap();
        assert_eq!((threads[0].replies, threads[0].latest.id.as_str()), (1, "one"));

        // Found by search, and gone with their post.
        assert_eq!(found(&store, "one").await, ["one"]);
        assert_eq!(store.thread_root(GROUP, "one").await.unwrap().as_deref(), Some("post"));
        assert!(store.has_answers(GROUP, "post").await.unwrap());
        store.delete_message(GROUP, "post").await.unwrap();
        assert!(!store.has_answers(GROUP, "post").await.unwrap());
        assert_eq!(ids(&store.since(GROUP, None, (0, 0)).await.unwrap()), ["news"]);
    }

    #[tokio::test]
    async fn people_known_already_are_only_read() {
        let store = store("resolve-reads").await;
        let writes = async || {
            store
                .database()
                .call(|conn| conn.query_row("SELECT total_changes()", [], |r| r.get::<_, i64>(0)))
                .await
                .unwrap()
        };
        let forms = || vec![PN.to_owned(), LID.to_owned()];
        let id = store.resolve(forms()).await.unwrap();
        store.set_contact(&id, None, Some("Alice".into())).await.unwrap();
        let before = writes().await;
        assert_eq!(store.resolve(forms()).await.unwrap(), id);
        assert_eq!(store.resolve(vec![LID.into()]).await.unwrap(), id);
        // Many at once, with names, in the order asked.
        let people = store.people(vec![vec![LID.into()], forms()]).await.unwrap();
        assert!(people.iter().all(|person| person.id == id));
        assert_eq!(people[0].name.as_deref(), Some("Alice"));
        assert_eq!(writes().await, before);
        // Someone new is kept, without a name.
        let other = "15557654321@s.whatsapp.net";
        let people = store.people(vec![vec![other.into()], vec![PN.into()]]).await.unwrap();
        assert_eq!((people[0].id.as_str(), people[0].name.as_deref()), (other, None));
        assert_eq!(people[1].id, id);
        assert!(writes().await > before);
    }

    #[test]
    fn preview_pictures_are_base64_and_old_ones_still_read() {
        for bytes in [vec![], vec![255], vec![1, 2], vec![0, 127, 255], (0..=255).collect()] {
            let preview = StoredLinkPreview {
                url: "https://example.org".into(),
                title: None,
                description: None,
                thumbnail: Some(bytes),
            };
            let body = StoredBody::Text {
                text: "https://example.org".into(),
                preview: Some(preview),
                mentions: Default::default(),
            };
            assert_eq!(parse_body(&to_json(&body).unwrap()), body);
        }
        let read = |thumbnail: &str| {
            let json = format!(r#"{{"type":"text","text":"","preview":{{"url":"u"{thumbnail}}}}}"#);
            match parse_body(&json) {
                StoredBody::Text { preview: Some(preview), .. } => preview.thumbnail,
                other => panic!("not a text with a preview: {other:?}"),
            }
        };
        assert_eq!(read(r#","thumbnail":[104,105,33]"#).as_deref(), Some(&b"hi!"[..]));
        assert_eq!(read(r#","thumbnail":"aGkh""#).as_deref(), Some(&b"hi!"[..]));
        assert_eq!(read(r#","thumbnail":"aGk=""#).as_deref(), Some(&b"hi"[..]));
        // Damaged: no picture, but the message is read.
        assert_eq!(read(r#","thumbnail":"?""#), None);
        assert_eq!(read(""), None);
    }
}
