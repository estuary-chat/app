//! Imports what the phone sends after linking (history sync, in chunks over several minutes):
//! the recent chats with their names and unread counts, their latest messages, and contacts'
//! push names.
//!
//! Runs on its own task so live messages never wait behind it. Each chunk is decoded on the
//! blocking pool and written in one transaction; messages already stored (same chat, sender and
//! id) are skipped, and the chat list is rebuilt once per burst of writes, not per message.
//! Older history is requested on demand by the timeline (`WhatsAppNetwork::request_history`) and
//! arrives here as an on-demand sync.

use std::sync::Arc;

use whatsapp_rust::{
    Jid,
    prelude::{Event, MessageExt, wa},
    wacore_binary::JidExt,
};

use super::{
    comments,
    convert::{self, Incoming, is_supported_chat, media_reference},
    messages::{ImportedChat, MessageStore, NewMessage, Status, StoredReply, looks_like_number},
};
use estuary_base::error::CoreError;

/// History sync types (`HistorySync.HistorySyncType`) that carry conversations.
const INITIAL_BOOTSTRAP: i32 = 0;
const FULL: i32 = 2;
const RECENT: i32 = 3;
const ON_DEMAND: i32 = 6;

/// Keeps a first sync of a busy account from filling the phone; older messages stay on the phone.
/// Answers to a community's announcements have as many besides: they don't show in the chat.
const MAX_MESSAGES_PER_CHAT: usize = 200;

#[derive(Default)]
struct Parsed {
    chats: Vec<ImportedChat>,
    /// `(JID as sent, push name)`.
    push_names: Vec<(String, String)>,
}

/// Imports one history sync notification. `own_id`: our identity id.
pub(crate) async fn import(
    store: &MessageStore,
    event: Arc<Event>,
    own_id: String,
) -> Result<(), CoreError> {
    let parsed = tokio::task::spawn_blocking(move || parse(&event, &own_id))
        .await
        .map_err(|e| CoreError::storage(format!("history import failed: {e}")))??;
    let imported = parsed.chats.len();
    if imported > 0 {
        store.import(parsed.chats).await?;
    }
    if !parsed.push_names.is_empty() {
        store.set_push_names(parsed.push_names).await?;
    }
    if imported > 0 {
        tracing::info!(chats = imported, "imported WhatsApp history");
    }
    Ok(())
}

fn parse(event: &Event, own_id: &str) -> Result<Parsed, CoreError> {
    let Event::HistorySync(sync) = event else {
        return Ok(Parsed::default());
    };
    let with_conversations = matches!(
        sync.sync_type(),
        INITIAL_BOOTSTRAP | FULL | RECENT | ON_DEMAND
    );
    let decode_error =
        |e: &dyn std::fmt::Display| CoreError::storage(format!("bad history sync: {e}"));

    let mut parsed = Parsed::default();
    let mut stream = sync.stream();
    while let Some(conversation) = stream.next_conversation().map_err(|e| decode_error(&e))? {
        if with_conversations && let Some(chat) = conversation_to_chat(&conversation, own_id) {
            parsed.chats.push(chat);
        }
    }
    let rest = stream.remainder().map_err(|e| decode_error(&e))?;
    for pushname in rest.pushnames {
        if let (Some(id), Some(name)) = (pushname.id, pushname.pushname)
            && !name.is_empty()
            && let Ok(jid) = id.parse::<Jid>()
            && (jid.is_pn() || jid.is_lid())
        {
            parsed.push_names.push((jid.to_non_ad().to_string(), name));
        }
    }
    Ok(parsed)
}

fn conversation_to_chat(conversation: &wa::Conversation, own_id: &str) -> Option<ImportedChat> {
    let wire_chat = conversation.id.parse::<Jid>().ok()?.to_non_ad();
    if !is_supported_chat(&wire_chat) {
        return None;
    }
    let is_group = wire_chat.is_group();
    // A person's phone number and LID, phone number first, so both map to one chat.
    let forms: Vec<String> = if is_group {
        vec![wire_chat.to_string()]
    } else {
        let parse = |jid: &Option<String>| {
            jid.as_deref()
                .and_then(|jid| jid.parse::<Jid>().ok())
                .map(|jid| jid.to_non_ad())
        };
        let pn =
            parse(&conversation.pn_jid).or_else(|| wire_chat.is_pn().then(|| wire_chat.clone()));
        let lid =
            parse(&conversation.lid_jid).or_else(|| wire_chat.is_lid().then(|| wire_chat.clone()));
        pn.into_iter()
            .chain(lid)
            .map(|jid| jid.to_string())
            .collect()
    };
    if forms.is_empty() {
        return None;
    }
    let clean = |name: &Option<String>| {
        name.as_deref()
            .map(str::trim)
            .filter(|name| !name.is_empty())
            .map(ToOwned::to_owned)
    };
    // For a person, `displayName` is often their phone number, partly hidden: not a name. A
    // number is shown from the phone number itself when it's known.
    let (name, push_name) = if is_group {
        (
            clean(&conversation.name).or_else(|| clean(&conversation.display_name)),
            None,
        )
    } else {
        let person = |name: &Option<String>| clean(name).filter(|name| !looks_like_number(name));
        (
            person(&conversation.name),
            person(&conversation.display_name),
        )
    };
    let wire_chat = wire_chat.to_string();

    let mut infos: Vec<&wa::WebMessageInfo> = conversation
        .messages
        .iter()
        .filter_map(|m| m.message.as_option())
        .collect();
    infos.sort_by_key(|info| std::cmp::Reverse(info.message_timestamp));
    let messages = newest_messages(&infos, &wire_chat, is_group, own_id);
    let kept: std::collections::HashSet<&str> = messages.iter().map(|m| m.id.as_str()).collect();
    let expiries = infos
        .iter()
        .copied()
        .filter_map(expiry)
        .filter(|(id, _)| kept.contains(id.as_str()))
        .collect();

    let last_activity_ms = conversation
        .conversation_timestamp
        .or(conversation.last_msg_timestamp)
        .and_then(|secs| i64::try_from(secs).ok())
        .map(|secs| secs * 1000)
        .or_else(|| {
            let shown = messages.iter().find(|m| m.thread_root.is_none());
            shown.map(|m| m.timestamp_ms)
        });

    Some(ImportedChat {
        forms,
        name,
        push_name,
        is_group,
        last_activity_ms,
        unread_count: conversation.unread_count.unwrap_or(0),
        pinned: conversation.pinned.is_some_and(|pinned| pinned > 0),
        archived: conversation.archived.unwrap_or(false),
        messages,
        // No timer given: off, as of when it was last set (if ever).
        timer: Some((
            conversation.ephemeral_expiration.unwrap_or(0),
            conversation
                .ephemeral_setting_timestamp
                .unwrap_or(0)
                .saturating_mul(1000),
        )),
        expiries,
    })
}

/// The newest messages of `infos` (newest first), as many as are kept of a chat. The phone sends
/// thousands for some chats: what comes after those kept isn't converted at all.
fn newest_messages(
    infos: &[&wa::WebMessageInfo],
    wire_chat: &str,
    is_group: bool,
    own_id: &str,
) -> Vec<NewMessage> {
    let mut messages = Vec::new();
    let (mut shown, mut answers) = (0, 0);
    for info in infos {
        if shown == MAX_MESSAGES_PER_CHAT {
            break;
        }
        let Some(message) = history_message(info, wire_chat, is_group, own_id) else {
            continue;
        };
        let count = if message.thread_root.is_some() {
            &mut answers
        } else {
            &mut shown
        };
        if *count < MAX_MESSAGES_PER_CHAT {
            *count += 1;
            messages.push(message);
        }
    }
    messages
}

/// Adds the recent messages someone shared when adding the user to `group` (a WhatsApp history
/// bundle) to the group's chat, leaving the chat's own state (pinned, archived, timer) as it is.
/// How many were new to it.
pub(crate) async fn import_shared(
    store: &MessageStore,
    group: &str,
    messages: &[wa::WebMessageInfo],
    own_id: &str,
) -> Result<usize, CoreError> {
    let current = store.chat(group).await?;
    let (pinned, archived) = current.as_ref().map_or((false, false), |c| (c.pinned, c.archived));
    let new: Vec<NewMessage> = messages
        .iter()
        .filter_map(|info| history_message(info, group, true, own_id))
        .collect();
    let count = new.len();
    if count == 0 {
        return Ok(0);
    }
    store
        .import(vec![ImportedChat {
            forms: vec![group.to_owned()],
            name: None,
            push_name: None,
            is_group: true,
            last_activity_ms: None,
            unread_count: 0,
            pinned,
            archived,
            messages: new,
            timer: None,
            expiries: Vec::new(),
        }])
        .await?;
    Ok(count)
}

/// When a message from history disappears, if it does: `(id, Unix ms)`.
fn expiry(info: &wa::WebMessageInfo) -> Option<(String, i64)> {
    let id = info
        .key
        .as_option()?
        .id
        .clone()
        .filter(|id| !id.is_empty())?;
    let sent = i64::try_from(info.message_timestamp?).ok()?;
    let at = match info.ephemeral_expiration_timestamp.filter(|at| *at > 0) {
        Some(at) => i64::try_from(at).ok()?,
        None => {
            let seconds = info.ephemeral_duration.filter(|s| *s > 0).or_else(|| {
                info.message
                    .as_option()?
                    .get_base_message()
                    .get_ephemeral_expiration()
            })?;
            let start = info
                .ephemeral_start_timestamp
                .and_then(|t| i64::try_from(t).ok())
                .filter(|t| *t > 0)
                .unwrap_or(sent);
            start.saturating_add(i64::from(seconds))
        }
    };
    // Seconds, though a value this big can only be milliseconds.
    Some((id, if at > 100_000_000_000 { at } else { at * 1000 }))
}

/// One stored message, with `chat` left for the import to fill in and `sender` holding the
/// sender's JID as sent (resolved on import), or `own_id` for ours.
fn history_message(
    info: &wa::WebMessageInfo,
    wire_chat: &str,
    is_group: bool,
    own_id: &str,
) -> Option<NewMessage> {
    let key = info.key.as_option()?;
    let id = key.id.clone().filter(|id| !id.is_empty())?;
    let from_me = key.from_me.unwrap_or(false);
    // An answer to an announcement, as such or with its post noted beside it.
    let (message, thread_root) = match comments::opened(info.message.as_option()?) {
        Some((post, answer)) => (answer, Some(post)),
        None => (info.message.as_option()?, comments::history_root(info)),
    };
    // Edits and deletions in history are already applied to the messages they refer to.
    let Incoming::New(body) = convert::incoming(message) else {
        return None;
    };
    let body = super::view_once::mark_own(body, from_me);
    let timestamp_ms = i64::try_from(info.message_timestamp?).ok()? * 1000;
    let wire_sender = if from_me {
        own_id.to_owned()
    } else if is_group {
        key.participant
            .clone()
            .or_else(|| info.participant.clone())
            .and_then(|p| p.parse::<Jid>().ok())
            .map_or_else(|| wire_chat.to_owned(), |jid| jid.to_non_ad().to_string())
    } else {
        wire_chat.to_owned()
    };
    let status = if from_me {
        // WebMessageInfo.Status: 3 delivered, 4 read, 5 played.
        match info.status.map(|status| status as i32) {
            Some(3) => Status::Delivered,
            Some(4 | 5) => Status::Read,
            _ => Status::Sent,
        }
    } else {
        Status::Received
    };
    Some(NewMessage {
        chat: String::new(),
        id,
        sender: wire_sender.clone(),
        sender_name: info.push_name.clone().filter(|name| !name.is_empty()),
        from_me,
        timestamp_ms,
        media: media_reference(message, &body),
        body,
        status,
        wire_chat: wire_chat.to_owned(),
        wire_sender,
        is_group,
        // The quoted sender is resolved later, when it's shown.
        reply_to: convert::quote(message).map(|quote| StoredReply {
            id: quote.id,
            sender: quote.participant,
            from_me: false,
            body: quote.body,
            chat: quote.chat.filter(|group| group != wire_chat),
        }),
        forwarded: super::message_info::forwarding_score(message),
        thread_root: thread_root.filter(|_| is_group),
    })
}

#[cfg(test)]
mod tests {
    use whatsapp_rust::prelude::MessageBuilderExt as _;

    use super::*;

    fn info(id: &str, at: u64, post: Option<&str>) -> wa::WebMessageInfo {
        use whatsapp_rust::prelude::MessageField;
        let key = |id: &str| {
            whatsapp_rust::waproto::proto!(wa::MessageKey {
                id: Some(id.to_owned()),
                participant: Some("15551234567@s.whatsapp.net".to_owned()),
                ..Default::default()
            })
        };
        whatsapp_rust::waproto::proto!(wa::WebMessageInfo {
            key: MessageField::some(key(id)),
            message: MessageField::some(wa::Message::text(id.to_owned())),
            message_timestamp: Some(at),
            comment_metadata: match post {
                Some(post) => MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::CommentMetadata {
                        comment_parent_key: MessageField::some(key(post)),
                        ..Default::default()
                    }
                )),
                None => MessageField::none(),
            },
            ..Default::default()
        })
    }

    #[test]
    fn keeps_the_newest_messages_and_knows_answers() {
        const GROUP: &str = "120363000000000000@g.us";
        let ids: Vec<String> = (0..300).map(|n| format!("m{n}")).collect();
        let mut infos: Vec<wa::WebMessageInfo> = ids
            .iter()
            .zip(1000_u64..)
            .map(|(id, at)| info(id, at, None))
            .collect();
        infos.push(info("answer", 5000, Some("m299")));
        let mut newest: Vec<&wa::WebMessageInfo> = infos.iter().collect();
        newest.sort_by_key(|info| std::cmp::Reverse(info.message_timestamp));

        let messages = newest_messages(&newest, GROUP, true, "me");
        assert_eq!(messages.len(), MAX_MESSAGES_PER_CHAT + 1);
        assert_eq!(messages[0].id, "answer");
        assert_eq!(messages[0].thread_root.as_deref(), Some("m299"));
        assert_eq!(messages[1].id, "m299");
        assert_eq!(messages[1].thread_root, None);
        assert_eq!(messages.last().unwrap().id, "m100");
    }
}
