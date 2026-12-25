//! New messages to notify, read from the event cache: what sync brings in, and messages that
//! become readable once their keys arrive.
//!
//! A message is notified once, if it is from someone else, newer than what the user has read,
//! and the account's push rules say so (which covers muted rooms and "mentions only"). Messages
//! that arrived while the app wasn't running are notified on the next start, back to the latest
//! one notified before (at most a day). Message text is never logged.
//!
//! Senders and people written in the text by user ID are named as in the room, looked up on the
//! server when the store doesn't know them (see `people` and `mentions`). Forwards show the
//! original's text and private replies the answer, without their fallbacks (see `convert::shown`).
//!
//! Reactions of others to the user's own messages are reported the same way (new ones only,
//! newer than what the user has read), unless the room is muted. Push rules aren't asked: they
//! usually say not to notify reactions at all (`.m.rule.reaction`).

use std::{
    collections::{HashMap, HashSet, VecDeque},
    sync::Arc,
    time::Duration,
};

use matrix_sdk::{
    Client, Room, RoomState,
    deserialized_responses::TimelineEvent,
    notification_settings::RoomNotificationMode,
    ruma::{
        OwnedEventId, OwnedRoomId, OwnedUserId, UserId,
        events::{
            AnySyncMessageLikeEvent, AnySyncTimelineEvent, OriginalSyncMessageLikeEvent,
            SyncMessageLikeEvent,
            receipt::{ReceiptThread, ReceiptType},
            room::message::{MessageType, Relation, sanitize::remove_plain_reply_fallback},
            rtc::notification::RtcNotificationEventContent,
        },
    },
};
use tokio::sync::broadcast::{
    self,
    error::{RecvError, TryRecvError},
};
use tracing::warn;

use super::{calls, convert, index::MessageIndex, mentions, people::People};
use estuary_base::api::types::{
    ChatRef, IncomingCall, IncomingMessage, IncomingReaction, MediaKind, MessageBody, NetworkKind,
};

/// Collects updates briefly, so a burst in one room is looked at once.
const BATCH_DELAY: Duration = Duration::from_millis(300);
/// Older messages are never notified (e.g. after days offline).
const MAX_AGE_MS: u64 = 24 * 60 * 60 * 1000;
/// Notified (or deliberately skipped) events remembered, so none is notified twice.
const REMEMBERED: usize = 1024;
/// How long a notification waits for names from the server (its sender's, and those of people
/// written in it by user ID).
const LOOKUP_TIMEOUT: Duration = Duration::from_secs(2);

pub(super) async fn run(
    client: Client,
    account_id: Arc<str>,
    index: MessageIndex,
    people: Arc<People>,
    tx: broadcast::Sender<IncomingMessage>,
    reactions: broadcast::Sender<IncomingReaction>,
    calls: broadcast::Sender<IncomingCall>,
) {
    let Some(event_cache) = client.event_cache() else {
        return;
    };
    let mut updates = event_cache.subscribe_to_room_generic_updates();
    let now = super::now_ms();
    let since = match index.notified_until().await {
        Ok(Some(ms)) => ms.max(now.saturating_sub(MAX_AGE_MS)),
        Ok(None) => now,
        Err(e) => {
            warn!("cannot read the notification watermark: {e}");
            now
        }
    };
    let mut notifier = Notifier {
        account_id,
        people,
        since,
        newest: since,
        seen: VecDeque::new(),
        seen_set: HashSet::new(),
        handled: HashMap::new(),
    };
    let mut dirty = HashSet::new();
    loop {
        match updates.recv().await {
            Ok(update) => {
                dirty.insert(update.room_id);
            }
            // Some were missed (catching up in many rooms at once): any room may have news.
            Err(RecvError::Lagged(_)) => super::index::all_rooms(&client, &mut dirty),
            Err(RecvError::Closed) => return,
        }
        tokio::time::sleep(BATCH_DELAY).await;
        loop {
            match updates.try_recv() {
                Ok(update) => {
                    dirty.insert(update.room_id);
                }
                Err(TryRecvError::Lagged(_)) => super::index::all_rooms(&client, &mut dirty),
                Err(TryRecvError::Empty) => break,
                Err(TryRecvError::Closed) => return,
            }
        }
        let before = notifier.newest;
        for room_id in dirty.drain() {
            let Some(room) = client.get_room(&room_id) else {
                continue;
            };
            let (messages, reacted, rang) = notifier.room(&client, &room).await;
            for message in messages {
                let _ = tx.send(message);
            }
            for reaction in reacted {
                let _ = reactions.send(reaction);
            }
            for call in rang {
                let _ = calls.send(call);
            }
        }
        if notifier.newest > before
            && let Err(e) = index.set_notified_until(notifier.newest).await
        {
            warn!("cannot store the notification watermark: {e}");
        }
    }
}

struct Notifier {
    account_id: Arc<str>,
    people: Arc<People>,
    /// Messages up to here were there before this run.
    since: u64,
    /// The newest message looked at.
    newest: u64,
    seen: VecDeque<OwnedEventId>,
    seen_set: HashSet<OwnedEventId>,
    /// Per room, the events in memory already looked at, so each new message doesn't read all
    /// of them again (or notify for one twice).
    handled: HashMap<OwnedRoomId, HashSet<OwnedEventId>>,
}

impl Notifier {
    /// The room's new messages and reactions to notify.
    async fn room(
        &mut self,
        client: &Client,
        room: &Room,
    ) -> (
        Vec<IncomingMessage>,
        Vec<IncomingReaction>,
        Vec<IncomingCall>,
    ) {
        let none = || (Vec::new(), Vec::new(), Vec::new());
        if room.state() != RoomState::Joined {
            return none();
        }
        let Some(own) = client.user_id() else {
            return none();
        };
        let Some(event_cache) = client.event_cache() else {
            return none();
        };
        let Ok((cache, _drop_handles)) = event_cache.room(room.room_id()).await else {
            return none();
        };
        let Ok(events) = cache.events().await else {
            return none();
        };

        // Newest first, down to what was there before this run.
        let mut candidates = Vec::new();
        let mut reactions = Vec::new();
        let mut rings = Vec::new();
        let handled = self.handled.remove(room.room_id()).unwrap_or_default();
        let mut looked_at = HashSet::with_capacity(handled.len());
        for event in events.iter().rev() {
            if let Some(id) = event.event_id() {
                if handled.contains(id) {
                    looked_at.insert(id.to_owned());
                    continue;
                }
                // One not decrypted yet is looked at again: it's decrypted in place later.
                if !is_encrypted(event) {
                    looked_at.insert(id.to_owned());
                }
            }
            if let Some(call) = call_notification(event) {
                let ts = convert::millis(call.origin_server_ts);
                if ts <= self.since {
                    break;
                }
                if !self.seen_set.contains(&call.event_id) {
                    self.remember(call.event_id.clone());
                    rings.push(call);
                }
            } else if let Some(message) = message(event) {
                if message.timestamp_ms <= self.since {
                    break;
                }
                if message.sender != own && !self.seen_set.contains(&message.event_id) {
                    candidates.push((message, event.push_actions().map(<[_]>::to_vec)));
                }
            } else if let Some(reaction) = reaction(event) {
                if reaction.timestamp_ms <= self.since {
                    break;
                }
                if reaction.sender != own && !self.seen_set.contains(&reaction.event_id) {
                    reactions.push(reaction);
                }
            }
        }
        self.handled.insert(room.room_id().to_owned(), looked_at);
        let mut calls = Vec::new();
        for ring in rings {
            if let Some(call) = calls::incoming_call(client, room, &self.account_id, &ring).await {
                calls.push(call);
            }
        }
        if candidates.is_empty() && reactions.is_empty() {
            return (Vec::new(), Vec::new(), calls);
        }

        let read_until = read_until(room, own).await;
        let mut mode = None;
        let mut notified = Vec::new();
        for (message, actions) in candidates.into_iter().rev() {
            self.remember(message.event_id.clone());
            self.newest = self.newest.max(message.timestamp_ms);
            if message.timestamp_ms <= read_until {
                continue;
            }
            let notify = match &actions {
                Some(actions) => actions.iter().any(|a| a.should_notify()),
                // Decrypted after sync, without push actions: follow the room's setting.
                None => {
                    if mode.is_none() {
                        mode = Some(room.notification_mode().await);
                    }
                    matches!(mode, Some(None | Some(RoomNotificationMode::AllMessages)))
                }
            };
            if !notify {
                continue;
            }
            let (sender, body) = tokio::join!(
                self.people
                    .lookup_within(room, &message.sender, LOOKUP_TIMEOUT),
                mentions::name_people(room, &self.people, message.body, LOOKUP_TIMEOUT),
            );
            let (sender_name, sender_avatar) = (sender.name, sender.avatar);
            let is_direct = room.is_direct().await.unwrap_or(false);
            // A direct chat without its own picture shows the other person's.
            let chat_avatar = room
                .avatar_url()
                .map(|url| url.to_string())
                .or_else(|| is_direct.then(|| sender_avatar.clone()).flatten());
            notified.push(IncomingMessage {
                chat: self.chat(room),
                chat_name: chat_name(room),
                chat_avatar,
                is_direct,
                event_id: message.event_id.to_string(),
                sender_id: message.sender.to_string(),
                sender_name,
                sender_avatar,
                body,
                timestamp_ms: message.timestamp_ms,
                is_mention: actions.is_some_and(|a| a.iter().any(|a| a.is_highlight())),
            });
        }

        let mut reacted = Vec::new();
        for reaction in reactions.into_iter().rev() {
            self.remember(reaction.event_id.clone());
            self.newest = self.newest.max(reaction.timestamp_ms);
            if reaction.timestamp_ms <= read_until {
                continue;
            }
            // Only reactions to the user's own messages.
            let target = match events
                .iter()
                .find(|event| event.event_id() == Some(&*reaction.target))
            {
                Some(event) => Some(event.clone()),
                None => cache.find_event(&reaction.target).await.ok().flatten(),
            };
            let Some(target) = target.as_ref().and_then(message) else {
                continue;
            };
            if target.sender != own {
                continue;
            }
            if mode.is_none() {
                mode = Some(room.notification_mode().await);
            }
            if matches!(mode, Some(Some(RoomNotificationMode::Mute))) {
                continue;
            }
            let (sender, body) = tokio::join!(
                self.people
                    .lookup_within(room, &reaction.sender, LOOKUP_TIMEOUT),
                mentions::name_people(room, &self.people, target.body, LOOKUP_TIMEOUT),
            );
            let is_direct = room.is_direct().await.unwrap_or(false);
            let chat_avatar = room
                .avatar_url()
                .map(|url| url.to_string())
                .or_else(|| is_direct.then(|| sender.avatar.clone()).flatten());
            reacted.push(IncomingReaction {
                chat: self.chat(room),
                chat_name: chat_name(room),
                chat_avatar,
                is_direct,
                reaction_id: reaction.event_id.to_string(),
                event_id: reaction.target.to_string(),
                sender_id: reaction.sender.to_string(),
                sender_name: sender.name,
                sender_avatar: sender.avatar,
                key: reaction.key,
                body: Some(body),
                timestamp_ms: reaction.timestamp_ms,
            });
        }
        (notified, reacted, calls)
    }

    fn chat(&self, room: &Room) -> ChatRef {
        ChatRef {
            account_id: self.account_id.to_string(),
            network: NetworkKind::Matrix,
            id: room.room_id().to_string(),
        }
    }

    fn remember(&mut self, event_id: OwnedEventId) {
        if self.seen_set.insert(event_id.clone()) {
            self.seen.push_back(event_id);
            if self.seen.len() > REMEMBERED
                && let Some(old) = self.seen.pop_front()
            {
                self.seen_set.remove(&old);
            }
        }
    }
}

fn chat_name(room: &Room) -> String {
    room.cached_display_name()
        .map(|name| name.to_string())
        .unwrap_or_else(|| room.room_id().to_string())
}

pub(super) struct Message {
    pub(super) event_id: OwnedEventId,
    pub(super) sender: OwnedUserId,
    pub(super) timestamp_ms: u64,
    pub(super) body: MessageBody,
}

/// A reaction (`key`) of `sender` to message `target`.
struct Reaction {
    event_id: OwnedEventId,
    sender: OwnedUserId,
    timestamp_ms: u64,
    target: OwnedEventId,
    key: String,
}

/// A call notification (`org.matrix.msc4075.rtc.notification`, decrypted).
fn call_notification(
    event: &TimelineEvent,
) -> Option<OriginalSyncMessageLikeEvent<RtcNotificationEventContent>> {
    let raw = event.raw();
    let kind: String = raw.get_field("type").ok()??;
    if kind != "org.matrix.msc4075.rtc.notification" && kind != "m.rtc.notification" {
        return None;
    }
    match raw.deserialize().ok()? {
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::RtcNotification(
            SyncMessageLikeEvent::Original(event),
        )) => Some(event),
        _ => None,
    }
}

fn reaction(event: &TimelineEvent) -> Option<Reaction> {
    let raw = event.raw();
    let kind: String = raw.get_field("type").ok()??;
    if kind != "m.reaction" {
        return None;
    }
    match raw.deserialize().ok()? {
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::Reaction(
            SyncMessageLikeEvent::Original(reaction),
        )) => Some(Reaction {
            event_id: reaction.event_id,
            sender: reaction.sender,
            timestamp_ms: convert::millis(reaction.origin_server_ts),
            target: reaction.content.relates_to.event_id,
            key: reaction.content.relates_to.key,
        }),
        _ => None,
    }
}

/// `event` as a message (text, media, sticker), for pinned message previews.
pub(super) fn message_of(event: &TimelineEvent) -> Option<Message> {
    message(event)
}

/// `event` as a notifiable message: a new message or sticker (not an edit).
fn message(event: &TimelineEvent) -> Option<Message> {
    let raw = event.raw();
    let kind: String = raw.get_field("type").ok()??;
    if kind != "m.room.message" && kind != "m.sticker" {
        return None;
    }
    match raw.deserialize().ok()? {
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::RoomMessage(
            SyncMessageLikeEvent::Original(message),
        )) => {
            if matches!(message.content.relates_to, Some(Relation::Replacement(_))) {
                return None;
            }
            let body = match &message.content.msgtype {
                MessageType::Text(text) => MessageBody::Text {
                    text: remove_plain_reply_fallback(&text.body).to_owned(),
                    // Formatting for the notification (reply fallback removed).
                    html: convert::sanitized_html(text.formatted.as_ref()),
                },
                other => convert::msgtype_body(other),
            };
            // A forward shows its original, a private reply its answer.
            let body = match convert::special_content(raw.json().get()) {
                Some(content) => convert::shown(&content, body, false).body,
                None => body,
            };
            Some(Message {
                event_id: message.event_id,
                sender: message.sender,
                timestamp_ms: convert::millis(message.origin_server_ts),
                body,
            })
        }
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::Sticker(
            SyncMessageLikeEvent::Original(sticker),
        )) => Some(Message {
            event_id: sticker.event_id,
            sender: sticker.sender,
            timestamp_ms: convert::millis(sticker.origin_server_ts),
            body: MessageBody::Media {
                kind: MediaKind::Sticker,
                caption: String::new(),
                media: None,
                caption_html: None,
            },
        }),
        _ => None,
    }
}

/// Whether `event` is (still) encrypted.
fn is_encrypted(event: &TimelineEvent) -> bool {
    event
        .raw()
        .get_field::<String>("type")
        .ok()
        .flatten()
        .is_some_and(|kind| kind == "m.room.encrypted")
}

/// When the user last read the room (on any device), from their read receipts.
async fn read_until(room: &Room, own: &UserId) -> u64 {
    let mut until = 0;
    for kind in [ReceiptType::Read, ReceiptType::ReadPrivate] {
        if let Ok(Some((_, receipt))) = room
            .load_user_receipt(kind, &ReceiptThread::Unthreaded, own)
            .await
            && let Some(ts) = receipt.ts
        {
            until = until.max(convert::millis(ts));
        }
    }
    until
}
