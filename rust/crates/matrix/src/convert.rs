//! Conversions from matrix-sdk(-ui) types to the unified API types.

use std::{collections::HashMap, sync::Arc};

use matrix_sdk::ruma::{
    MilliSecondsSinceUnixEpoch, OwnedUserId, UserId,
    events::{StateEventContentChange, room::message::MessageType},
};
use matrix_sdk_base::crypto::types::events::UtdCause;
use matrix_sdk_ui::{
    eyeball_im::VectorDiff,
    timeline::{
        AnyOtherStateEventContentChange, EncryptedMessage, EventSendState, EventTimelineItem,
        InReplyToDetails, MemberProfileChange, MembershipChange as SdkMembershipChange,
        MsgLikeKind, OtherState, Profile, RoomMembershipChange, TimelineDetails,
        TimelineItem as SdkTimelineItem, TimelineItemContent as SdkContent, TimelineItemKind,
        VirtualTimelineItem,
    },
};

use estuary_base::api::types::{
    EventContent, MediaInfo, MediaKind, MembershipChange, MessageBody, PollAnswer, PollInfo,
    ReactionGroup, Reactor, ReadReceipt, ReplyChat, ReplyPreview, SendState, StateChange,
    TimelineDiff, TimelineEvent, TimelineItem, TimelineItemContent, UndecryptableReason,
};

use super::{
    forward::{self, Forwarded},
    private_reply::{self, PrivateReply},
};

/// A message as Estuary shows it: its body without the fallbacks meant for other clients (a
/// forward's header, a private reply's quote), whether and where from it was forwarded, and the
/// message a private reply answers.
#[derive(Debug, Clone, PartialEq)]
pub(super) struct Shown {
    pub(super) body: MessageBody,
    pub(super) forwarded: Option<Forwarded>,
    pub(super) private_reply: Option<PrivateReply>,
}

/// Why `message` can't be read, for its bubble to say.
fn undecryptable_reason(message: &EncryptedMessage) -> UndecryptableReason {
    let EncryptedMessage::MegolmV1AesSha2 { cause, .. } = message else {
        return UndecryptableReason::Waiting;
    };
    match cause {
        UtdCause::Unknown => UndecryptableReason::Waiting,
        UtdCause::SentBeforeWeJoined => UndecryptableReason::BeforeJoining,
        UtdCause::VerificationViolation => UndecryptableReason::SenderChanged,
        UtdCause::UnsignedDevice | UtdCause::UnknownDevice => UndecryptableReason::SenderUnverified,
        UtdCause::HistoricalMessageAndBackupIsDisabled => UndecryptableReason::NoBackup,
        UtdCause::HistoricalMessageAndDeviceIsUnverified => UndecryptableReason::NeedsVerification,
        UtdCause::WithheldForUnverifiedOrInsecureDevice => UndecryptableReason::OnlyVerifiedDevices,
        UtdCause::WithheldBySender => UndecryptableReason::NotShared,
        UtdCause::Malformed => UndecryptableReason::Malformed,
    }
}

/// The content of event JSON `json` if it may be a forward or a private reply (a cheap test
/// first, so most events aren't parsed).
pub(super) fn special_content(json: &str) -> Option<serde_json::Map<String, serde_json::Value>> {
    #[derive(serde::Deserialize)]
    struct Event {
        content: serde_json::Map<String, serde_json::Value>,
    }
    if !forward::may_be_forwarded(json) && !json.contains(private_reply::KEY) {
        return None;
    }
    serde_json::from_str::<Event>(json)
        .ok()
        .map(|event| event.content)
}

/// `body` of a message with content `content` (JSON) as Estuary shows it. An edited message
/// shows its edit, not a forward's original.
pub(super) fn shown(
    content: &serde_json::Map<String, serde_json::Value>,
    body: MessageBody,
    edited: bool,
) -> Shown {
    let forwarded = forward::parse(content);
    let body = match forwarded.as_ref().and_then(|f| f.body.clone()) {
        Some(original) if !edited => original,
        _ => body,
    };
    let private_reply = private_reply::parse(content, &body);
    let body = private_reply
        .as_ref()
        .map_or(body, |reply| reply.body.clone());
    Shown {
        body,
        forwarded,
        private_reply,
    }
}

/// `body` of a message whose content isn't at hand (being sent, or quoted) as Estuary shows it:
/// without the fallbacks only if they are exactly the ones Estuary (and Extera) write.
pub(super) fn shown_without_content(body: MessageBody) -> Shown {
    if let Some(original) = forward::strip_own_fallback(body.clone()) {
        return Shown {
            body: original,
            forwarded: Some(Forwarded {
                is_msc4553: true,
                ..Forwarded::default()
            }),
            private_reply: None,
        };
    }
    if let Some(reply) = private_reply::parse_own_fallback(&body) {
        return Shown {
            body: reply.body.clone(),
            forwarded: None,
            private_reply: Some(reply),
        };
    }
    Shown {
        body,
        forwarded: None,
        private_reply: None,
    }
}

/// The plain text of a text message (for thread summaries and previews).
pub(super) fn plain_text(body: &MessageBody) -> Option<String> {
    match body {
        MessageBody::Text { text, .. }
        | MessageBody::Emote { text, .. }
        | MessageBody::Notice { text, .. } => Some(text.clone()),
        MessageBody::Media { caption, .. } if !caption.is_empty() => Some(caption.clone()),
        MessageBody::Poll { question, .. } => Some(question.clone()),
        MessageBody::Location { description, .. } => description.clone(),
        MessageBody::Contact { contacts } => contacts.first().map(|c| c.name.clone()),
        _ => None,
    }
}

/// A message's formatted body as sanitized HTML: only the tags and attributes the Matrix spec
/// suggests (no scripts, styles, event handlers or unknown tags; links limited to safe schemes,
/// plus `matrix:` links to people, rooms and messages), without the reply fallback.
pub(super) fn sanitized_html(
    formatted: Option<&matrix_sdk::ruma::events::room::message::FormattedBody>,
) -> Option<String> {
    use matrix_sdk::ruma::{
        events::room::message::MessageFormat,
        html::{Html, SanitizerConfig},
    };
    let formatted = formatted.filter(|f| f.format == MessageFormat::Html)?;
    let html = Html::parse(&formatted.body);
    // Compat: the spec's list plus `matrix:` hrefs (matrix-org/matrix-spec#1108).
    html.sanitize_with(&SanitizerConfig::compat().remove_reply_fallback());
    Some(html.to_string()).filter(|h| !h.trim().is_empty())
}

pub(super) fn millis(timestamp: MilliSecondsSinceUnixEpoch) -> u64 {
    timestamp.get().into()
}

pub(super) fn display_name(profile: &TimelineDetails<Profile>) -> Option<String> {
    match profile {
        TimelineDetails::Ready(profile) => profile.display_name.clone(),
        _ => None,
    }
}

fn index(i: usize) -> u32 {
    u32::try_from(i).unwrap_or(u32::MAX)
}

/// People on screen whose names the timeline items may lack (readers, reactors, senders the
/// store doesn't know yet): display name and avatar, from the store or the server.
pub(super) type Names = HashMap<OwnedUserId, Known>;

/// A person's display name (if known) and avatar.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub(super) struct Known {
    pub(super) name: Option<String>,
    pub(super) avatar: Option<String>,
}

/// `user`'s name: from `profile` (the timeline's), else `names`.
fn name_of(profile: &TimelineDetails<Profile>, user: &UserId, names: &Names) -> Option<String> {
    display_name(profile).or_else(|| names.get(user).and_then(|known| known.name.clone()))
}

/// `user`'s name as `names` has it, else their user ID's localpart.
fn name_or_localpart(user: &UserId, names: &Names) -> String {
    names
        .get(user)
        .and_then(|known| known.name.clone())
        .unwrap_or_else(|| user.localpart().to_owned())
}

pub(super) fn timeline_diff(
    diff: VectorDiff<Arc<SdkTimelineItem>>,
    own: Option<&UserId>,
    names: &Names,
) -> TimelineDiff {
    let timeline_item = |item: &Arc<SdkTimelineItem>| timeline_item(item, own, names);
    match diff {
        VectorDiff::Append { values } => TimelineDiff::Append {
            items: values.iter().map(&timeline_item).collect(),
        },
        VectorDiff::Clear => TimelineDiff::Clear,
        VectorDiff::PushFront { value } => TimelineDiff::PushFront {
            item: timeline_item(&value),
        },
        VectorDiff::PushBack { value } => TimelineDiff::PushBack {
            item: timeline_item(&value),
        },
        VectorDiff::PopFront => TimelineDiff::PopFront,
        VectorDiff::PopBack => TimelineDiff::PopBack,
        VectorDiff::Insert { index: i, value } => TimelineDiff::Insert {
            index: index(i),
            item: timeline_item(&value),
        },
        VectorDiff::Set { index: i, value } => TimelineDiff::Set {
            index: index(i),
            item: timeline_item(&value),
        },
        VectorDiff::Remove { index: i } => TimelineDiff::Remove { index: index(i) },
        VectorDiff::Truncate { length } => TimelineDiff::Truncate {
            length: index(length),
        },
        VectorDiff::Reset { values } => TimelineDiff::Reset {
            items: values.iter().map(&timeline_item).collect(),
        },
    }
}

pub(super) fn timeline_item(
    item: &Arc<SdkTimelineItem>,
    own: Option<&UserId>,
    names: &Names,
) -> TimelineItem {
    let content = match item.kind() {
        TimelineItemKind::Event(event) => TimelineItemContent::Event {
            event: timeline_event(event, own, names),
        },
        TimelineItemKind::Virtual(VirtualTimelineItem::DateDivider(ts)) => {
            TimelineItemContent::DateDivider {
                timestamp_ms: millis(*ts),
            }
        }
        TimelineItemKind::Virtual(VirtualTimelineItem::ReadMarker) => {
            TimelineItemContent::ReadMarker
        }
        TimelineItemKind::Virtual(VirtualTimelineItem::TimelineStart) => {
            TimelineItemContent::TimelineStart
        }
    };
    TimelineItem {
        id: item.unique_id().0.clone(),
        content,
    }
}

fn timeline_event(event: &EventTimelineItem, own: Option<&UserId>, names: &Names) -> TimelineEvent {
    let mut read_by: Vec<ReadReceipt> = event
        .read_receipts()
        .iter()
        .filter(|(user, _)| own != Some(user.as_ref()))
        .map(|(user, receipt)| ReadReceipt {
            user_id: user.to_string(),
            name: Some(name_or_localpart(user, names)),
            avatar_url: names.get(user).and_then(|known| known.avatar.clone()),
            timestamp_ms: receipt.ts.map(millis),
        })
        .collect();
    read_by.sort_by_key(|r| std::cmp::Reverse(r.timestamp_ms));
    let send_state = match event.send_state() {
        None | Some(EventSendState::Sent { .. }) => SendState::Sent,
        Some(EventSendState::NotSentYet { .. }) => SendState::Sending,
        Some(EventSendState::SendingFailed { error, .. }) => SendState::Failed {
            error: error.to_string(),
        },
    };
    let reactions = event
        .reactions()
        .iter()
        .map(|(key, senders)| {
            let reactors: Vec<Reactor> = senders
                .keys()
                .map(|user| Reactor {
                    user_id: user.to_string(),
                    name: name_or_localpart(user, names),
                    avatar_url: names.get(user).and_then(|known| known.avatar.clone()),
                })
                .collect();
            ReactionGroup {
                key: key.clone(),
                count: u32::try_from(senders.len()).unwrap_or(u32::MAX),
                senders: reactors.iter().map(|r| r.name.clone()).collect(),
                reactors,
                is_own: own.is_some_and(|own| senders.contains_key(own)),
            }
        })
        .collect();
    let redacted = matches!(
        event.content(),
        SdkContent::MsgLike(m) if matches!(m.kind, MsgLikeKind::Redacted)
    );
    let thread = match event.content() {
        SdkContent::MsgLike(m) => m.thread_summary.as_ref().map(|summary| {
            let latest = match &summary.latest_event {
                TimelineDetails::Ready(latest) => Some(latest),
                _ => None,
            };
            estuary_base::api::types::ThreadInfo {
                replies: summary.num_replies,
                latest_sender: latest.map(|e| {
                    name_of(&e.sender_profile, &e.sender, names)
                        .unwrap_or_else(|| e.sender.localpart().to_owned())
                }),
                latest_text: latest.and_then(|e| match event_content(&e.content) {
                    EventContent::Message { body } => plain_text(&body),
                    EventContent::State { .. } => None,
                }),
            }
        }),
        _ => None,
    };
    let thread_root = match event.content() {
        SdkContent::MsgLike(m) => m.thread_root.as_ref().map(ToString::to_string),
        _ => None,
    };
    let is_edited = event.content().as_message().is_some_and(|m| m.is_edited());
    let content = match event.content() {
        SdkContent::MsgLike(m) => match &m.kind {
            MsgLikeKind::Poll(poll) => EventContent::Message {
                body: poll_body(poll, own, event.is_own(), Some(names)),
            },
            _ => event_content(event.content()),
        },
        other => event_content(other),
    };
    // Forwards and private replies show without their fallbacks. Not what was redacted or can't
    // be decrypted; stickers (and polls) are only marked as forwarded.
    let readable = matches!(
        event.content(),
        SdkContent::MsgLike(m)
            if !matches!(m.kind, MsgLikeKind::Redacted | MsgLikeKind::UnableToDecrypt(_))
    );
    let special = event
        .original_json()
        .filter(|_| readable)
        .and_then(|raw| special_content(raw.json().get()));
    let is_message = matches!(
        event.content(),
        SdkContent::MsgLike(m) if matches!(m.kind, MsgLikeKind::Message(_))
    );
    let (content, forwarded, private_reply) = match content {
        EventContent::Message { body } if is_message => {
            let shown = match &special {
                Some(special) => shown(special, body, is_edited),
                None if event.is_local_echo() => shown_without_content(body),
                None => Shown {
                    body,
                    forwarded: None,
                    private_reply: None,
                },
            };
            (
                EventContent::Message { body: shown.body },
                shown.forwarded,
                shown.private_reply,
            )
        }
        other => (other, special.as_ref().and_then(forward::parse), None),
    };
    let forwarded = forwarded.as_ref();
    let private_reply = private_reply.as_ref();
    TimelineEvent {
        sender_label: None,
        thread,
        thread_root,
        local_id: event.transaction_id().map(ToString::to_string),
        link_preview: None,
        is_forwarded: forwarded.is_some(),
        // The server's push rules said to highlight it (a mention or a keyword).
        mentions_you: event.is_highlighted() && !event.is_own(),
        forwarded_from: forwarded.and_then(|f| f.origin.clone()),
        views: None,
        reactions,
        // MSC4553: forwards can't be edited.
        can_edit: event.is_editable() && !forwarded.is_some_and(|f| f.is_msc4553),
        can_delete: event.is_own() && !redacted,
        sender_avatar: match event.sender_profile() {
            TimelineDetails::Ready(profile) => profile.avatar_url.as_ref().map(ToString::to_string),
            _ => None,
        }
        .or_else(|| {
            names
                .get(event.sender())
                .and_then(|known| known.avatar.clone())
        }),
        event_id: event.event_id().map(ToString::to_string),
        sender_id: event.sender().to_string(),
        sender_name: name_of(event.sender_profile(), event.sender(), names),
        is_own: event.is_own(),
        timestamp_ms: millis(event.timestamp()),
        content,
        is_edited,
        send_state,
        in_reply_to: event
            .content()
            .in_reply_to()
            .map(|reply| reply_preview(&reply, own, names))
            .or_else(|| private_reply.map(|reply| private_reply_preview(reply, own, names))),
        can_reply: event.can_be_replied_to(),
        read_by,
    }
}

fn reply_preview(reply: &InReplyToDetails, own: Option<&UserId>, names: &Names) -> ReplyPreview {
    match &reply.event {
        TimelineDetails::Ready(quoted) => ReplyPreview {
            event_id: reply.event_id.to_string(),
            sender_id: Some(quoted.sender.to_string()),
            sender_name: name_of(&quoted.sender_profile, &quoted.sender, names)
                .or_else(|| Some(quoted.sender.localpart().to_owned())),
            is_own: own == Some(&*quoted.sender),
            content: Some(match event_content(&quoted.content) {
                EventContent::Message { body } => EventContent::Message {
                    body: shown_without_content(body).body,
                },
                state => state,
            }),
            from_chat: None,
        },
        _ => ReplyPreview {
            event_id: reply.event_id.to_string(),
            sender_id: None,
            sender_name: None,
            is_own: false,
            content: None,
            from_chat: None,
        },
    }
}

/// The quote of a private reply: the start of the message it answers (from its fallback), in
/// the other room (named later, see `timeline`).
fn private_reply_preview(
    reply: &PrivateReply,
    own: Option<&UserId>,
    names: &Names,
) -> ReplyPreview {
    let sender = reply
        .original
        .sender
        .as_deref()
        .and_then(|sender| UserId::parse(sender).ok());
    ReplyPreview {
        event_id: reply.original.event_id.clone(),
        sender_id: reply.original.sender.clone(),
        sender_name: sender.as_deref().map(|user| name_or_localpart(user, names)),
        is_own: sender.is_some() && sender.as_deref() == own,
        content: Some(EventContent::Message {
            body: MessageBody::Text {
                text: reply.excerpt.clone().unwrap_or_default(),
                html: None,
            },
        }),
        from_chat: Some(ReplyChat {
            id: reply.original.room_id.clone(),
            name: None,
        }),
    }
}

pub(super) fn event_content(content: &SdkContent) -> EventContent {
    let state = |change| EventContent::State { change };
    match content {
        SdkContent::MsgLike(msg_like) => EventContent::Message {
            body: message_body(&msg_like.kind),
        },
        SdkContent::MembershipChange(change) => state(membership(change)),
        SdkContent::ProfileChange(change) => state(profile(change)),
        SdkContent::OtherState(other) => state(other_state(other)),
        SdkContent::FailedToParseMessageLike { event_type, .. } => EventContent::Message {
            body: MessageBody::Unsupported {
                event_type: event_type.to_string(),
            },
        },
        SdkContent::FailedToParseState { event_type, .. } => state(StateChange::Other {
            event_type: event_type.to_string(),
        }),
        // Someone started a call (the room's MatrixRTC call; legacy 1:1 calls as voice).
        SdkContent::RtcNotification { call_intent, .. } => state(StateChange::CallLog {
            video: matches!(
                call_intent,
                Some(matrix_sdk::ruma::events::rtc::notification::CallIntent::Video)
            ),
            outcome: estuary_base::api::types::CallOutcome::Started,
            duration_secs: None,
        }),
        SdkContent::CallInvite => state(StateChange::CallLog {
            video: false,
            outcome: estuary_base::api::types::CallOutcome::Started,
            duration_secs: None,
        }),
    }
}

/// A poll with its answers and votes; `own` marks the user's votes. With `names`, each answer
/// lists who picked it, also in an undisclosed poll that is still open: every vote is in the
/// room, and the app shows them there only when the user asks.
pub(super) fn poll_body(
    poll: &matrix_sdk_ui::timeline::PollState,
    own: Option<&UserId>,
    own_poll: bool,
    names: Option<&Names>,
) -> MessageBody {
    let results = poll.results();
    let ended = results.end_time.is_some();
    let disclosed = matches!(
        results.kind,
        matrix_sdk::ruma::events::poll::start::PollKind::Disclosed
    );
    let mut voters = std::collections::HashSet::new();
    let answers = results
        .answers
        .iter()
        .map(|answer| {
            let votes = results.votes.get(&answer.id);
            if let Some(votes) = votes {
                voters.extend(votes.iter().cloned());
            }
            PollAnswer {
                added_by: None,
                id: answer.id.clone(),
                text: answer.text.clone(),
                votes: votes.map_or(0, |v| u32::try_from(v.len()).unwrap_or(u32::MAX)),
                is_own_vote: own
                    .is_some_and(|own| votes.is_some_and(|v| v.iter().any(|u| u == own))),
                voters: match (names, votes) {
                    (Some(names), Some(votes)) => votes
                        .iter()
                        .map(|user| Reactor {
                            user_id: user.to_string(),
                            name: name_or_localpart(user, names),
                            avatar_url: names.get(user).and_then(|known| known.avatar.clone()),
                        })
                        .collect(),
                    _ => Vec::new(),
                },
            }
        })
        .collect();
    MessageBody::Poll {
        question: results.question,
        poll: Some(PollInfo {
            answers,
            max_selections: u32::try_from(results.max_selections).unwrap_or(1).max(1),
            disclosed,
            voters: u32::try_from(voters.len()).unwrap_or(u32::MAX),
            ended,
            can_end: own_poll && !ended,
            // Matrix polls have neither.
            anonymous: false,
            can_add_answer: false,
            is_quiz: false,
            correct_answer: None,
            ends_at_ms: None,
        }),
    }
}

/// A place from its `geo:` URI (`geo:lat,lon[,alt][;u=…]`); the body describes it unless it is
/// the usual "Location was shared at geo:…" fallback.
fn location_body(geo_uri: &str, body: &str) -> MessageBody {
    let coordinates = geo_uri.strip_prefix("geo:").and_then(|rest| {
        let mut parts = rest.split(';').next()?.split(',');
        let latitude = parts.next()?.trim().parse::<f64>().ok()?;
        let longitude = parts.next()?.trim().parse::<f64>().ok()?;
        Some((latitude, longitude))
    });
    match coordinates {
        Some((latitude, longitude)) => MessageBody::Location {
            latitude,
            longitude,
            description: Some(body.trim())
                .filter(|b| !b.is_empty() && !b.contains("geo:"))
                .map(str::to_owned),
            live_until_ms: None,
        },
        None => media(MediaKind::Location, body),
    }
}

fn media(kind: MediaKind, caption: &str) -> MessageBody {
    MessageBody::Media {
        kind,
        caption: caption.to_owned(),
        media: None,
        caption_html: None,
    }
}

/// Marks a source whose server-made thumbnail is wanted.
pub(super) const THUMBNAIL: &str = "t:";

fn source_json(source: &matrix_sdk::ruma::events::room::MediaSource) -> String {
    serde_json::to_string(source).unwrap_or_default()
}

fn uint(n: Option<matrix_sdk::ruma::UInt>) -> Option<u32> {
    n.and_then(|n| u32::try_from(u64::from(n)).ok())
}

fn file_info(
    source: &matrix_sdk::ruma::events::room::MediaSource,
    thumbnail: Option<&matrix_sdk::ruma::events::room::MediaSource>,
    mimetype: Option<&String>,
    filename: &str,
) -> MediaInfo {
    MediaInfo {
        source: source_json(source),
        thumbnail: thumbnail.map(source_json),
        mimetype: mimetype.cloned(),
        filename: Some(filename.to_owned()).filter(|f| !f.is_empty()),
        size: None,
        width: None,
        height: None,
        duration_ms: None,
        is_voice: false,
        waveform: Vec::new(),
        is_round: false,
        is_gif: false,
        view_once: false,
    }
}

/// `formatted`: the caption's formatting (mentions, bold, …), if it was sent with any.
fn media_body(
    kind: MediaKind,
    caption: Option<&str>,
    formatted: Option<&matrix_sdk::ruma::events::room::message::FormattedBody>,
    info: MediaInfo,
) -> MessageBody {
    MessageBody::Media {
        kind,
        caption: caption.unwrap_or_default().to_owned(),
        media: Some(info),
        caption_html: caption.and_then(|_| sanitized_html(formatted)),
    }
}

/// A message's unified body.
pub(super) fn msgtype_body(msgtype: &MessageType) -> MessageBody {
    match msgtype {
        MessageType::Text(c) => MessageBody::Text {
            text: c.body.clone(),
            html: sanitized_html(c.formatted.as_ref()),
        },
        MessageType::Emote(c) => MessageBody::Emote {
            text: c.body.clone(),
            html: sanitized_html(c.formatted.as_ref()),
        },
        MessageType::Notice(c) => MessageBody::Notice {
            text: c.body.clone(),
            html: sanitized_html(c.formatted.as_ref()),
        },
        MessageType::ServerNotice(c) => MessageBody::Notice {
            text: c.body.clone(),
            html: None,
        },
        MessageType::Image(c) => {
            let info = c.info.as_deref();
            let mut media = file_info(
                &c.source,
                info.and_then(|i| i.thumbnail_source.as_ref()),
                info.and_then(|i| i.mimetype.as_ref()),
                c.filename(),
            );
            // No thumbnail sent along: ask the server for one (unencrypted files only).
            if media.thumbnail.is_none()
                && matches!(
                    c.source,
                    matrix_sdk::ruma::events::room::MediaSource::Plain(_)
                )
            {
                media.thumbnail = Some(format!("{THUMBNAIL}{}", media.source));
            }
            media.size = info.and_then(|i| i.size).map(u64::from);
            media.width = uint(info.and_then(|i| i.width));
            media.height = uint(info.and_then(|i| i.height));
            media_body(MediaKind::Image, c.caption(), c.formatted_caption(), media)
        }
        MessageType::Video(c) => {
            let info = c.info.as_deref();
            let mut media = file_info(
                &c.source,
                info.and_then(|i| i.thumbnail_source.as_ref()),
                info.and_then(|i| i.mimetype.as_ref()),
                c.filename(),
            );
            media.size = info.and_then(|i| i.size).map(u64::from);
            media.width = uint(info.and_then(|i| i.width));
            media.height = uint(info.and_then(|i| i.height));
            media.duration_ms = info
                .and_then(|i| i.duration)
                .and_then(|d| u64::try_from(d.as_millis()).ok());
            media_body(MediaKind::Video, c.caption(), c.formatted_caption(), media)
        }
        MessageType::Audio(c) => {
            let info = c.info.as_deref();
            let mut media = file_info(
                &c.source,
                None,
                info.and_then(|i| i.mimetype.as_ref()),
                c.filename(),
            );
            media.size = info.and_then(|i| i.size).map(u64::from);
            media.duration_ms = info
                .and_then(|i| i.duration)
                .or_else(|| c.audio.as_ref().map(|a| a.duration))
                .and_then(|d| u64::try_from(d.as_millis()).ok());
            media.is_voice = c.voice.is_some();
            media.waveform = c
                .audio
                .as_ref()
                .map(|a| {
                    a.waveform
                        .iter()
                        .map(|v| {
                            u16::try_from(u64::from(v.get())).map_or(0.0, |v| f32::from(v) / 1024.0)
                        })
                        .collect()
                })
                .unwrap_or_default();
            media_body(MediaKind::Audio, c.caption(), c.formatted_caption(), media)
        }
        MessageType::File(c) => {
            let info = c.info.as_deref();
            let mut media = file_info(
                &c.source,
                info.and_then(|i| i.thumbnail_source.as_ref()),
                info.and_then(|i| i.mimetype.as_ref()),
                c.filename(),
            );
            media.size = info.and_then(|i| i.size).map(u64::from);
            media_body(MediaKind::File, c.caption(), c.formatted_caption(), media)
        }
        MessageType::Location(c) => location_body(&c.geo_uri, &c.body),
        // FluffyChat's hugs and the like: an action, "Alice hugs you 🤗".
        other if other.msgtype() == super::outgoing::CUTE_EVENT => {
            let data = other.data();
            match data
                .get("cute_type")
                .and_then(|kind| kind.as_str())
                .and_then(super::outgoing::cute_event_text)
            {
                Some(text) => MessageBody::Emote {
                    text: text.to_owned(),
                    html: None,
                },
                None => MessageBody::Text {
                    text: other.body().to_owned(),
                    html: None,
                },
            }
        }
        // Verification requests and custom msgtypes all carry a fallback body.
        other => MessageBody::Text {
            text: other.body().to_owned(),
            html: None,
        },
    }
}

fn message_body(kind: &MsgLikeKind) -> MessageBody {
    match kind {
        MsgLikeKind::Message(message) => msgtype_body(message.msgtype()),
        MsgLikeKind::Sticker(sticker) => {
            let content = sticker.content();
            let source: matrix_sdk::ruma::events::room::MediaSource = content.source.clone().into();
            let mut media = file_info(&source, None, content.info.mimetype.as_ref(), "");
            media.width = uint(content.info.width);
            media.height = uint(content.info.height);
            media_body(MediaKind::Sticker, None, None, media)
        }
        MsgLikeKind::Poll(poll) => poll_body(poll, None, false, None),
        MsgLikeKind::Redacted => MessageBody::Redacted,
        MsgLikeKind::UnableToDecrypt(message) => MessageBody::UnableToDecrypt {
            reason: undecryptable_reason(message),
        },
        MsgLikeKind::Other(other) => MessageBody::Unsupported {
            event_type: other.event_type().to_string(),
        },
        MsgLikeKind::LiveLocation(state) => {
            let until = millis(state.ts())
                .saturating_add(u64::try_from(state.timeout().as_millis()).unwrap_or(u64::MAX));
            let description = state.description().unwrap_or_default();
            match state.latest_location() {
                Some(latest) => match location_body(latest.geo_uri(), description) {
                    MessageBody::Location {
                        latitude,
                        longitude,
                        description,
                        ..
                    } => MessageBody::Location {
                        latitude,
                        longitude,
                        description,
                        live_until_ms: Some(if state.is_live() { until } else { 1 }),
                    },
                    other => other,
                },
                None => media(MediaKind::Location, description),
            }
        }
    }
}

fn membership(change: &RoomMembershipChange) -> StateChange {
    let user = change
        .display_name()
        .unwrap_or_else(|| change.user_id().to_string());
    let change = match change.change() {
        Some(SdkMembershipChange::Joined | SdkMembershipChange::KnockAccepted) => {
            MembershipChange::Joined
        }
        Some(SdkMembershipChange::Left) => MembershipChange::Left,
        Some(SdkMembershipChange::Invited) => MembershipChange::Invited,
        Some(SdkMembershipChange::InvitationAccepted) => MembershipChange::InvitationAccepted,
        Some(SdkMembershipChange::InvitationRejected) => MembershipChange::InvitationRejected,
        Some(SdkMembershipChange::InvitationRevoked) => MembershipChange::InvitationRevoked,
        Some(SdkMembershipChange::Kicked) => MembershipChange::Kicked,
        Some(SdkMembershipChange::Banned | SdkMembershipChange::KickedAndBanned) => {
            MembershipChange::Banned
        }
        Some(SdkMembershipChange::Unbanned) => MembershipChange::Unbanned,
        Some(SdkMembershipChange::Knocked) => MembershipChange::Knocked,
        _ => MembershipChange::Other,
    };
    StateChange::Membership { user, change }
}

fn profile(change: &MemberProfileChange) -> StateChange {
    match change.displayname_change() {
        Some(name) => StateChange::DisplayNameChanged {
            user: name
                .old
                .clone()
                .unwrap_or_else(|| change.user_id().to_string()),
            new_name: name.new.clone(),
        },
        None => StateChange::AvatarChanged {
            user: change.user_id().to_string(),
        },
    }
}

fn other_state(state: &OtherState) -> StateChange {
    match state.content() {
        AnyOtherStateEventContentChange::RoomCreate(_) => StateChange::RoomCreated,
        AnyOtherStateEventContentChange::RoomName(change) => StateChange::RoomNameChanged {
            name: match change {
                StateEventContentChange::Original { content, .. } => Some(content.name.clone()),
                StateEventContentChange::Redacted(_) => None,
            },
        },
        AnyOtherStateEventContentChange::RoomTopic(change) => StateChange::RoomTopicChanged {
            topic: match change {
                StateEventContentChange::Original { content, .. } => Some(content.topic.clone()),
                StateEventContentChange::Redacted(_) => None,
            },
        },
        AnyOtherStateEventContentChange::RoomAvatar(_) => StateChange::RoomAvatarChanged,
        AnyOtherStateEventContentChange::RoomEncryption(_) => StateChange::EncryptionEnabled,
        other => StateChange::Other {
            event_type: other.event_type().to_string(),
        },
    }
}
