//! Conversions between whatsapp-rust's wire types and our stored / unified types.

#[cfg(test)]
use whatsapp_rust::prelude::MessageField;
use whatsapp_rust::{
    Jid, Server,
    prelude::{MessageExt, wa},
    wacore_binary::JidExt,
};

use super::messages::{
    StoredBody, StoredContact, StoredLinkPreview, StoredMedia, StoredMediaInfo, StoredMentions,
    StoredResponse, StoredRsvp,
};
use estuary_base::api::types::{
    MediaInfo, MediaKind, MessageBody, PollAnswer, PollInfo, UndecryptableReason,
};

/// Separates the parts of a WhatsApp media source: `[t␟]chat␟id`.
pub(crate) const SEP: char = '\u{1f}';

/// `(thumbnail, chat, id)` of a media source from [`message_body`].
pub(crate) fn parse_media_source(source: &str) -> Option<(bool, &str, &str)> {
    let (thumbnail, rest) = match source.strip_prefix('t').and_then(|r| r.strip_prefix(SEP)) {
        Some(rest) => (true, rest),
        None => (false, source),
    };
    let (chat, id) = rest.split_once(SEP)?;
    Some((thumbnail, chat, id))
}

/// The media source of message `id` in `chat`, as [`message_body`] gives it.
pub(crate) fn media_source(chat: &str, id: &str) -> String {
    format!("{chat}{SEP}{id}")
}

/// File details of the media in `message`.
pub(crate) fn media_info(message: &wa::Message) -> Option<StoredMediaInfo> {
    let base = message.get_base_message();
    let has = |t: &Option<Vec<u8>>| t.as_ref().is_some_and(|t| !t.is_empty());
    if let Some(m) = base.image_message.as_option() {
        return Some(StoredMediaInfo {
            mimetype: m.mimetype.clone(),
            size: m.file_length,
            width: m.width,
            height: m.height,
            thumbnail: has(&m.jpeg_thumbnail),
            ..Default::default()
        });
    }
    // A round video note is a video sent as `ptvMessage`.
    if let Some((m, round)) = base
        .video_message
        .as_option()
        .map(|m| (m, false))
        .or(base.ptv_message.as_option().map(|m| (m, true)))
    {
        return Some(StoredMediaInfo {
            mimetype: m.mimetype.clone(),
            size: m.file_length,
            width: m.width,
            height: m.height,
            seconds: m.seconds,
            thumbnail: has(&m.jpeg_thumbnail),
            round,
            gif: !round && m.gif_playback.unwrap_or(false),
            ..Default::default()
        });
    }
    if let Some(m) = base.audio_message.as_option() {
        return Some(StoredMediaInfo {
            mimetype: m.mimetype.clone(),
            size: m.file_length,
            seconds: m.seconds,
            voice: m.ptt.unwrap_or(false),
            waveform: m.waveform.clone().unwrap_or_default(),
            ..Default::default()
        });
    }
    if let Some(m) = base.document_message.as_option() {
        return Some(StoredMediaInfo {
            mimetype: m.mimetype.clone(),
            file_name: m.file_name.clone().or(m.title.clone()),
            size: m.file_length,
            thumbnail: has(&m.jpeg_thumbnail),
            ..Default::default()
        });
    }
    if let Some(m) = base.sticker_message.as_option() {
        return Some(StoredMediaInfo {
            // An animated (Lottie) sticker: its file is the animation ("application/was"), and
            // its still picture (see `lottie_still`) is the preview.
            mimetype: if is_lottie(m) {
                Some(LOTTIE_TYPE.to_owned())
            } else {
                m.mimetype.clone()
            },
            thumbnail: lottie_still(m).is_some(),
            size: m.file_length,
            width: m.width,
            height: m.height,
            ..Default::default()
        });
    }
    None
}

/// The type of an animated (Lottie) sticker's file: a zip holding the animation.
pub(crate) const LOTTIE_TYPE: &str = "application/was";

/// An animated (Lottie) sticker's still picture (a PNG), which comes with the message: shown
/// while the animation loads, or if it can't be. `None` for other stickers.
pub(crate) fn lottie_still(m: &wa::message::StickerMessage) -> Option<&[u8]> {
    is_lottie(m)
        .then_some(m.png_thumbnail.as_deref())
        .flatten()
        .filter(|png| !png.is_empty())
}

fn is_lottie(m: &wa::message::StickerMessage) -> bool {
    m.is_lottie.unwrap_or(false)
        || m.mimetype
            .as_deref()
            .is_some_and(|t| t.eq_ignore_ascii_case("application/was"))
}

/// The message inside wrapper `message` (view once, disappearing, sent from another of our
/// devices, …), if it is one: the wrappers `get_base_message` takes off, in the same order.
fn wrapped(message: &wa::Message) -> Option<&wa::Message> {
    macro_rules! first {
        ($($field:ident),+ $(,)?) => {
            $(
                if let Some(inner) = message.$field.as_option().and_then(|w| w.message.as_option()) {
                    return Some(inner);
                }
            )+
        };
    }
    first!(
        device_sent_message,
        ephemeral_message,
        view_once_message,
        view_once_message_v2,
        view_once_message_v2_extension,
        document_with_caption_message,
        group_mentioned_message,
        bot_invoke_message,
        associated_child_message,
        poll_creation_option_image_message,
        event_cover_image,
        group_status_message,
        group_status_message_v2,
        group_status_mention_message,
        status_add_yours,
        status_mention_message,
        question_message,
        question_reply_message,
        spoiler_message,
        lottie_sticker_message,
        audio_sticker_message,
        limit_sharing_message,
        newsletter_admin_profile_message,
        newsletter_admin_profile_message_v2,
        poll_creation_message_v4,
        bot_forwarded_message,
        edited_message,
    );
    None
}

/// `message` and the messages wrapped in it, outermost first; the last is its base message.
fn layers(message: &wa::Message) -> impl Iterator<Item = &wa::Message> {
    // Protobuf decoding limits nesting anyway; this only guards against a cycle in our walk.
    std::iter::successors(Some(message), |m| wrapped(m)).take(64)
}

/// The secret that add-ons to `message` (poll votes) are encrypted with. It can sit on any layer
/// (the outer message, a wrapper, the poll itself); the outermost one wins.
pub(crate) fn message_secret(message: &wa::Message) -> Option<Vec<u8>> {
    layers(message).find_map(|m| {
        m.message_context_info
            .as_option()?
            .message_secret
            .clone()
            .filter(|secret| !secret.is_empty())
    })
}

/// What a wrapper or a link to another message says about the content inside.
#[derive(Debug, PartialEq)]
enum Wrapping {
    /// It belongs to another message, which shows it (an event's cover photo, a photo's HD copy).
    Part,
    /// It is a kind of message we don't show (a status mention: its content is a status).
    Unsupported(&'static str),
}

fn wrapping(message: &wa::Message) -> Option<Wrapping> {
    use wa::message_association::AssociationType as Link;
    for layer in layers(message) {
        // An event's cover photo; a picture of a poll's answer (the poll lists answers by name).
        if layer.event_cover_image.is_set() || layer.poll_creation_option_image_message.is_set() {
            return Some(Wrapping::Part);
        }
        if layer.status_mention_message.is_set() || layer.group_status_mention_message.is_set() {
            return Some(Wrapping::Unsupported("status_mention"));
        }
        if layer.group_status_message.is_set() || layer.group_status_message_v2.is_set() {
            return Some(Wrapping::Unsupported("group_status"));
        }
        if layer.status_add_yours.is_set() {
            return Some(Wrapping::Unsupported("status"));
        }
    }
    // Copies and add-ons of another message, which shows them: the HD (or original quality)
    // copy WhatsApp sends after a photo or video, a motion photo's video, …. An album's photos
    // are messages of their own and stay.
    let link = layers(message).find_map(|m| {
        m.message_context_info
            .as_option()?
            .message_association
            .as_option()?
            .association_type
    })?;
    matches!(
        link,
        Link::HD_IMAGE_DUAL_UPLOAD
            | Link::HD_VIDEO_DUAL_UPLOAD
            | Link::HEVC_VIDEO_DUAL_UPLOAD
            | Link::AV1_VIDEO_DUAL_UPLOAD
            | Link::STREAMED_HD_VIDEO_DUAL_UPLOAD
            | Link::ORIGINAL_IMAGE_DUAL_UPLOAD
            | Link::ORIGINAL_VIDEO_DUAL_UPLOAD
            | Link::MOTION_PHOTO
            | Link::STICKER_ANNOTATION
            | Link::EVENT_COVER_IMAGE
            | Link::MEDIA_POLL
    )
    .then_some(Wrapping::Part)
}

/// What an incoming message means for our store.
#[derive(Debug, Clone, PartialEq)]
pub(crate) enum Incoming {
    /// A message to show.
    New(StoredBody),
    /// The sender edited their message `target`.
    Edit { target: String, body: StoredBody },
    /// The sender deleted their message `target` for everyone.
    Revoke { target: String },
    /// The sender pinned or unpinned message `target` for everyone.
    Pin { target: String, pinned: bool },
    /// The sender voted in poll `poll` (encrypted with the poll's secret).
    PollVote {
        poll: String,
        enc_payload: Vec<u8>,
        enc_iv: Vec<u8>,
    },
    /// The sender added answer `option` to poll `poll` (polls can let voters add answers).
    PollOption { poll: String, option: String },
    /// The sender added an answer to poll `poll` that whatsapp-rust couldn't open (encrypted
    /// with the poll's secret): see `poll_answers::open_added_answer`.
    SealedPollOption {
        poll: String,
        enc_payload: Vec<u8>,
        enc_iv: Vec<u8>,
    },
    /// The sender answered event `event` (encrypted with the event's secret).
    EventResponse {
        event: String,
        enc_payload: Vec<u8>,
        enc_iv: Vec<u8>,
    },
    /// The sender reacted to `target` (an empty `emoji` takes the reaction back).
    React { target: String, emoji: String },
    /// The chat's disappearing-messages timer was set to `seconds` (0: off) at `at_ms` (Unix
    /// ms, 0 if unknown).
    Timer { seconds: u32, at_ms: i64 },
    /// The sender set their tag in the group (empty: removed it); `at_ms` 0 if not said.
    MemberLabel { label: String, at_ms: i64 },
    /// Reactions, receipts in disguise, key distribution, history sync notices, …
    Ignore,
}

/// Classifies a decrypted message.
/// The field numbers set at the top of `message`, sorted: which kind of message it is (WhatsApp's
/// protobuf numbers each kind), and nothing of what it says. For logging what Estuary can't show.
pub(crate) fn field_numbers(message: &wa::Message) -> Vec<u32> {
    use whatsapp_rust::protobuf::Message as _;
    fn varint(bytes: &[u8]) -> Option<(u64, usize)> {
        let mut value = 0u64;
        for (i, byte) in bytes.iter().enumerate().take(10) {
            value |= u64::from(byte & 0x7f) << (7 * i);
            if byte & 0x80 == 0 {
                return Some((value, i + 1));
            }
        }
        None
    }
    let bytes = message.encode_to_vec();
    let mut fields = Vec::new();
    let mut at = 0;
    while at < bytes.len() {
        let Some((key, used)) = varint(&bytes[at..]) else {
            break;
        };
        at += used;
        fields.push(u32::try_from(key >> 3).unwrap_or(u32::MAX));
        at += match key & 7 {
            0 => match varint(&bytes[at..]) {
                Some((_, used)) => used,
                None => break,
            },
            1 => 8,
            2 => match varint(&bytes[at..]) {
                Some((len, used)) => used + usize::try_from(len).unwrap_or(usize::MAX),
                None => break,
            },
            5 => 4,
            _ => break,
        };
    }
    fields.sort_unstable();
    fields.dedup();
    fields
}

pub(crate) fn incoming(message: &wa::Message) -> Incoming {
    let base = message.get_base_message();
    if let Some(protocol) = base.protocol_message.as_option() {
        use wa::message::protocol_message::Type;
        let target = protocol
            .key
            .as_option()
            .and_then(|key| key.id.clone())
            .filter(|id| !id.is_empty());
        return match (protocol.r#type, target) {
            (Some(Type::REVOKE), Some(target)) => Incoming::Revoke { target },
            // An edit we couldn't show must not replace what is shown.
            (Some(Type::MESSAGE_EDIT), Some(target)) => match protocol.edited_message.as_option() {
                Some(edited) => match body(edited) {
                    Some(body) if !matches!(body, StoredBody::Unsupported { .. }) => {
                        Incoming::Edit { target, body }
                    }
                    _ => Incoming::Ignore,
                },
                None => Incoming::Ignore,
            },
            (Some(Type::GroupMemberLabelChange), _) => match protocol.member_label.as_option() {
                Some(label) => Incoming::MemberLabel {
                    label: label.label.clone().unwrap_or_default(),
                    at_ms: label.label_timestamp.unwrap_or(0).saturating_mul(1000),
                },
                None => Incoming::Ignore,
            },
            (Some(Type::EPHEMERAL_SETTING), _) => Incoming::Timer {
                seconds: protocol.ephemeral_expiration.unwrap_or(0),
                at_ms: protocol
                    .ephemeral_setting_timestamp
                    .unwrap_or(0)
                    .saturating_mul(1000),
            },
            _ => Incoming::Ignore,
        };
    }
    if let Some(pin) = base.pin_in_chat_message.as_option()
        && let Some(target) = pin.key.as_option().and_then(|key| key.id.clone())
    {
        use wa::message::pin_in_chat_message::Type;
        return Incoming::Pin {
            target,
            pinned: matches!(pin.r#type, Some(Type::PinForAll)),
        };
    }
    if let Some(update) = base.poll_update_message.as_option()
        && let Some(poll) = update
            .poll_creation_message_key
            .as_option()
            .and_then(|key| key.id.clone())
        && let Some(vote) = update.vote.as_option()
    {
        return Incoming::PollVote {
            poll,
            enc_payload: vote.enc_payload.clone().unwrap_or_default(),
            enc_iv: vote.enc_iv.clone().unwrap_or_default(),
        };
    }
    if let Some(response) = base.enc_event_response_message.as_option()
        && let Some(event) = response
            .event_creation_message_key
            .as_option()
            .and_then(|key| key.id.clone())
            .filter(|id| !id.is_empty())
    {
        return Incoming::EventResponse {
            event,
            enc_payload: response.enc_payload.clone().unwrap_or_default(),
            enc_iv: response.enc_iv.clone().unwrap_or_default(),
        };
    }
    // whatsapp-rust decrypts an added answer (it comes encrypted with the poll's secret) before
    // it gets here. Without the poll it refers to there is nothing to add it to.
    if let Some(added) = base.poll_add_option_message.as_option() {
        let poll = added
            .poll_creation_message_key
            .as_option()
            .and_then(|key| key.id.clone())
            .filter(|id| !id.is_empty());
        let option = added
            .add_option
            .as_option()
            .and_then(|option| option.option_name.clone())
            .filter(|name| !name.trim().is_empty());
        return match (poll, option) {
            (Some(poll), Some(option)) => Incoming::PollOption { poll, option },
            _ => Incoming::Ignore,
        };
    }
    // One it couldn't open comes as it was sent.
    if let Some(sealed) = base.secret_encrypted_message.as_option()
        && sealed.secret_enc_type
            == Some(wa::message::secret_encrypted_message::SecretEncType::PollAddOption)
        && let Some(poll) = sealed
            .target_message_key
            .as_option()
            .and_then(|key| key.id.clone())
            .filter(|id| !id.is_empty())
    {
        return Incoming::SealedPollOption {
            poll,
            enc_payload: sealed.enc_payload.clone().unwrap_or_default(),
            enc_iv: sealed.enc_iv.clone().unwrap_or_default(),
        };
    }
    if let Some(reaction) = base.reaction_message.as_option()
        && let Some(target) = reaction
            .key
            .as_option()
            .and_then(|key| key.id.clone())
            .filter(|id| !id.is_empty())
    {
        return Incoming::React {
            target,
            emoji: reaction.text.clone().unwrap_or_default(),
        };
    }
    // The whole message: view-once wrappers matter.
    match body(message) {
        Some(body) => Incoming::New(body),
        None => Incoming::Ignore,
    }
}

/// The message an incoming message replies to, as it quotes it.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct Quote {
    pub(crate) id: String,
    /// The quoted message's sender (a JID as WhatsApp addressed them).
    pub(crate) participant: Option<String>,
    pub(crate) body: Option<StoredBody>,
    /// A group the quoted message is in, if it's another chat ("Reply privately").
    pub(crate) chat: Option<String>,
}

/// The quote of a reply. Replies are text, media and other messages carrying a context (button
/// and list answers quote the message they answer).
pub(crate) fn quote(message: &wa::Message) -> Option<Quote> {
    let context = super::rich::context_info(message.get_base_message())?;
    let id = context.stanza_id.clone().filter(|id| !id.is_empty())?;
    Some(Quote {
        id,
        participant: context.participant.clone().filter(|p| !p.is_empty()),
        body: context.quoted_message.as_option().and_then(body),
        chat: context
            .remote_jid
            .clone()
            .filter(|jid| jid.ends_with("@g.us")),
    })
}

/// Plain text standing for `body` inside a reply's quote.
pub(crate) fn quote_text(body: &StoredBody) -> String {
    match body {
        StoredBody::Text { text, .. } => text.clone(),
        StoredBody::Media { caption, kind, .. } => caption.clone().unwrap_or_else(|| {
            match kind {
                StoredMedia::Image => "Photo",
                StoredMedia::Video => "Video",
                StoredMedia::Audio => "Audio",
                StoredMedia::Document => "Document",
                StoredMedia::Sticker => "Sticker",
                StoredMedia::Location => "Location",
                StoredMedia::Contact => "Contact",
            }
            .to_owned()
        }),
        StoredBody::Poll { question, .. } => question.clone(),
        StoredBody::Event { name, .. } => format!("📅 {name}"),
        StoredBody::Location { name, address, .. } => name
            .clone()
            .or_else(|| address.clone())
            .unwrap_or_else(|| "Location".to_owned()),
        StoredBody::Contacts { contacts } => contacts
            .first()
            .and_then(|c| c.name.clone())
            .map_or_else(|| "Contact".to_owned(), |n| format!("Contact: {n}")),
        StoredBody::ViewOnce { kind, .. } => super::view_once::label(*kind).to_owned(),
        StoredBody::StickerPack { name, .. } => format!("Sticker pack: {name}"),
        StoredBody::GroupInvite { name, .. } => format!("Group invite: {name}"),
        StoredBody::Pending
        | StoredBody::Scheduled { .. }
        | StoredBody::Revoked
        | StoredBody::Unsupported { .. }
        | StoredBody::Group { .. }
        | StoredBody::Call { .. } => String::new(),
    }
}

/// The link preview the sender attached to a text message.
fn link_preview(base: &wa::Message) -> Option<StoredLinkPreview> {
    let m = base.extended_text_message.as_option()?;
    let url = m.matched_text.clone().filter(|u| !u.is_empty())?;
    let title = m.title.clone().filter(|t| !t.trim().is_empty());
    let description = m.description.clone().filter(|d| !d.trim().is_empty());
    (title.is_some() || description.is_some()).then(|| StoredLinkPreview {
        url,
        title,
        description,
        thumbnail: m.jpeg_thumbnail.clone().filter(|t| !t.is_empty()),
    })
}

/// The displayable content of a message, or `None` for messages that are not shown on their own
/// (reactions, poll votes, key shares, …).
pub(crate) fn body(message: &wa::Message) -> Option<StoredBody> {
    match wrapping(message) {
        Some(Wrapping::Part) => return None,
        Some(Wrapping::Unsupported(kind)) => return Some(unsupported(kind)),
        None => {}
    }
    let base = message.get_base_message();
    // A message mentioning a group comes wrapped (for clients that can't show that).
    if let Some(inner) = base
        .group_mentioned_message
        .as_option()
        .and_then(|wrapper| wrapper.message.as_option())
    {
        return body(inner);
    }
    if message.is_view_once()
        && let Some(body) = super::view_once::body(base)
    {
        return Some(body);
    }
    let mentions = super::mentions::stored(super::rich::context_info(base));
    if let Some(text) = base.text_content() {
        return Some(StoredBody::Text {
            text: text.to_owned(),
            preview: link_preview(base),
            mentions,
        });
    }
    let info = media_info(message);
    let media = |kind, caption: Option<&String>| {
        let caption = caption.filter(|c| !c.is_empty()).cloned();
        Some(StoredBody::Media {
            kind,
            mentions: if caption.is_some() {
                mentions.clone()
            } else {
                StoredMentions::default()
            },
            caption,
            info: info.clone(),
        })
    };
    if let Some(m) = base.image_message.as_option() {
        return media(StoredMedia::Image, m.caption.as_ref());
    }
    if let Some(m) = base.video_message.as_option() {
        return media(StoredMedia::Video, m.caption.as_ref());
    }
    if let Some(m) = base.ptv_message.as_option() {
        return media(StoredMedia::Video, m.caption.as_ref());
    }
    if base.audio_message.is_set() {
        return media(StoredMedia::Audio, None);
    }
    if let Some(m) = base.document_message.as_option() {
        return media(StoredMedia::Document, m.caption.as_ref());
    }
    if base.sticker_message.is_set() {
        return media(StoredMedia::Sticker, None);
    }
    // An invitation to a group, as a card (not a link).
    if let Some(m) = base.group_invite_message.as_option() {
        let text = |t: &Option<String>| t.as_deref().map(str::trim).filter(|t| !t.is_empty()).map(ToOwned::to_owned);
        if let (Some(group), Some(code)) = (text(&m.group_jid), text(&m.invite_code)) {
            return Some(StoredBody::GroupInvite {
                group,
                name: text(&m.group_name).unwrap_or_default(),
                code,
                expiration: m.invite_expiration.unwrap_or(0),
                caption: text(&m.caption),
            });
        }
    }
    if let Some(m) = base.sticker_pack_message.as_option() {
        let text = |t: &Option<String>| t.as_deref().map(str::trim).filter(|t| !t.is_empty()).map(ToOwned::to_owned);
        if m.direct_path.as_deref().is_some_and(|p| !p.is_empty()) {
            return Some(StoredBody::StickerPack {
                id: text(&m.sticker_pack_id).unwrap_or_default(),
                name: text(&m.name).unwrap_or_default(),
                publisher: text(&m.publisher),
                count: u32::try_from(m.stickers.len()).unwrap_or(u32::MAX),
                animated: m.stickers.iter().any(|s| s.is_animated.unwrap_or(false)),
                tray: text(&m.tray_icon_file_name),
            });
        }
    }
    if let Some(m) = base.location_message.as_option() {
        if let (Some(latitude), Some(longitude)) = (m.degrees_latitude, m.degrees_longitude) {
            return Some(StoredBody::Location {
                latitude,
                longitude,
                name: m.name.clone().filter(|s| !s.trim().is_empty()),
                address: m.address.clone().filter(|s| !s.trim().is_empty()),
                live: false,
            });
        }
        return media(
            StoredMedia::Location,
            m.name.as_ref().or(m.address.as_ref()),
        );
    }
    if let Some(m) = base.live_location_message.as_option() {
        if let (Some(latitude), Some(longitude)) = (m.degrees_latitude, m.degrees_longitude) {
            return Some(StoredBody::Location {
                latitude,
                longitude,
                name: m.caption.clone().filter(|s| !s.trim().is_empty()),
                address: None,
                live: true,
            });
        }
        return media(StoredMedia::Location, None);
    }
    if let Some(m) = base.contact_message.as_option() {
        if let Some(vcard) = m.vcard.clone() {
            return Some(StoredBody::Contacts {
                contacts: vec![StoredContact {
                    name: m.display_name.clone(),
                    vcard,
                }],
            });
        }
        return media(StoredMedia::Contact, m.display_name.as_ref());
    }
    if let Some(m) = base.contacts_array_message.as_option() {
        let contacts: Vec<StoredContact> = m
            .contacts
            .iter()
            .filter_map(|c| {
                Some(StoredContact {
                    name: c.display_name.clone(),
                    vcard: c.vcard.clone()?,
                })
            })
            .collect();
        if !contacts.is_empty() {
            return Some(StoredBody::Contacts { contacts });
        }
        return media(StoredMedia::Contact, m.display_name.as_ref());
    }
    if let Some(poll) = poll(base) {
        return Some(poll);
    }
    if let Some(event) = base.event_message.as_option().and_then(event) {
        return Some(event);
    }
    // How phones send an event in a direct chat.
    if let Some(event) = base.event_invite_message.as_option().and_then(event_invite) {
        return Some(event);
    }
    // Payments (UPI): requests, sent payments and split bills, as formatted text.
    if let Some(text) = super::payments::text(base) {
        return Some(StoredBody::Text {
            text,
            preview: None,
            mentions,
        });
    }
    // Business, interactive and event messages, poll results, …, as formatted text.
    if let Some(text) = super::rich::text(base) {
        return Some(StoredBody::Text {
            text,
            preview: None,
            mentions,
        });
    }
    // Anything else with content of its own is marked, so nothing the sender meant to be seen
    // goes missing; the rest (reactions, poll votes, keys, …) is not a message of its own.
    unsupported_kind(base).map(unsupported)
}

/// An event, to answer (one without a name is shown as text).
fn event(m: &wa::message::EventMessage) -> Option<StoredBody> {
    let text = |t: &Option<String>| t.as_deref().map(str::trim).filter(|t| !t.is_empty()).map(ToOwned::to_owned);
    // WhatsApp gives times in seconds.
    let ms = |secs: Option<i64>| secs.filter(|s| *s > 0).map(|s| s.saturating_mul(1000));
    let location = m.location.as_option();
    Some(StoredBody::Event {
        name: text(&m.name)?,
        description: text(&m.description),
        starts_at_ms: ms(m.start_time),
        ends_at_ms: ms(m.end_time),
        place: location.and_then(|l| text(&l.name).or_else(|| text(&l.address))),
        latitude: location.and_then(|l| l.degrees_latitude).filter(|v| *v != 0.0),
        longitude: location.and_then(|l| l.degrees_longitude).filter(|v| *v != 0.0),
        join_link: text(&m.join_link),
        call: m.is_schedule_call.unwrap_or(false),
        canceled: m.is_canceled.unwrap_or(false),
        responses: Default::default(),
        invite: false,
    })
}

/// An event as an invite to it: how phones send events now (2026-12), in groups and direct
/// chats alike. The event itself, and its answers, WhatsApp keeps outside the chat.
fn event_invite(m: &wa::message::EventInviteMessage) -> Option<StoredBody> {
    let text = |t: &Option<String>| t.as_deref().map(str::trim).filter(|t| !t.is_empty()).map(ToOwned::to_owned);
    let ms = |secs: Option<i64>| secs.filter(|s| *s > 0).map(|s| s.saturating_mul(1000));
    Some(StoredBody::Event {
        name: text(&m.event_title)?,
        description: text(&m.caption),
        starts_at_ms: ms(m.start_time),
        ends_at_ms: ms(m.end_time),
        place: text(&m.location_name),
        latitude: None,
        longitude: None,
        join_link: text(&m.call_link),
        call: false,
        canceled: m.is_canceled.unwrap_or(false),
        responses: Default::default(),
        invite: true,
    })
}

fn unsupported(kind: &str) -> StoredBody {
    StoredBody::Unsupported {
        kind: kind.to_owned(),
    }
}

/// The most answers a WhatsApp poll has (also once people added some).
pub(crate) const MAX_POLL_ANSWERS: usize = 12;

/// A poll (or quiz), from whichever of WhatsApp's poll messages `base` is. (The newest ones come
/// wrapped, and `get_base_message` unwraps them.)
fn poll(base: &wa::Message) -> Option<StoredBody> {
    let (_version, poll) = [
        (1, &base.poll_creation_message),
        (2, &base.poll_creation_message_v2),
        (3, &base.poll_creation_message_v3),
        (5, &base.poll_creation_message_v5),
        (6, &base.poll_creation_message_v6),
    ]
    .into_iter()
    .find_map(|(version, poll)| poll.as_option().map(|poll| (version, poll)))?;
    let quiz = poll.poll_type == Some(wa::message::PollType::QUIZ);
    Some(StoredBody::Poll {
        question: poll.name.clone().unwrap_or_default(),
        options: poll
            .options
            .iter()
            .filter_map(|o| o.option_name.clone())
            .collect(),
        max_selections: poll.selectable_options_count.unwrap_or(0),
        anonymous: poll.hide_participant_name.unwrap_or(false),
        allow_add: poll.allow_add_option.unwrap_or(false),
        added_by: Default::default(),
        quiz,
        correct: poll
            .correct_answer
            .as_option()
            .and_then(|answer| answer.option_name.clone())
            .filter(|_| quiz),
        // Milliseconds, as WhatsApp sends it; a small value can only be seconds.
        ends_at_ms: poll
            .end_time
            .filter(|at| *at > 0)
            .map(|at| if at > 100_000_000_000 { at } else { at * 1000 }),
    })
}

/// What kind of message `base` (unwrapped) is if it has content of its own that we don't show;
/// `None` if it has none. Every field of WhatsApp's `Message` is one of:
///
/// - shown (text, media, places, contacts, polls, payments, business messages, events, …);
/// - marked with a kind here, for the app to name ("Unsupported message: Group invite");
/// - not a message of its own, so ignored: the protocol (`protocolMessage`: deletions and edits,
///   applied in `incoming`), keys (`senderKeyDistributionMessage` and its fast-ratchet twin,
///   `groupRootKeyShare`, `rootSecretDistributeMessage`) and metadata (`messageContextInfo`,
///   `statusLinkPreviewMetadata`); changes to other messages (reactions, also encrypted ones;
///   poll votes and added answers; pins; keep-in-chat; event responses; encrypted edits
///   whatsapp-rust couldn't open; cancelled location requests; split bill updates); the envelope
///   of a comment that couldn't be opened (one that could is the message inside it, stored as an
///   answer to its post: see `comments`); an album's header (its photos are messages of their own);
///   sticker and history syncs (`stickerSyncRmrMessage`, `messageHistoryBundle`,
///   `messageHistoryNotice`); call log entries (`callLogMesssage`: calls come from WhatsApp's own
///   call history, see `call_log`); chat privacy settings (`limitSharingMessage`,
///   `acp2SettingMessage`); Meta AI's machinery (`botTaskMessage`, bot registration and group
///   participation, `vpcRequestMessage`); channel-only messages (channels aren't shown); and
///   wrappers with nothing inside;
/// - newer than this code: ignored too, as nothing of them can be read.
fn unsupported_kind(base: &wa::Message) -> Option<&'static str> {
    let kinds = [
        ("call", base.call.is_set() || base.bcall_message.is_set()),
        ("chat", base.chat.is_set()),
        ("group_invite", base.group_invite_message.is_set()),
        // Shown as text when they have any (see `rich`); these are the empty ones.
        ("event", base.event_message.is_set() || base.event_invite_message.is_set()),
        ("buttons", base.buttons_message.is_set()),
        ("list", base.list_message.is_set()),
        (
            "template",
            base.template_message.is_set() || base.highly_structured_message.is_set(),
        ),
        ("interactive", base.interactive_message.is_set()),
        ("product", base.product_message.is_set()),
        ("order", base.order_message.is_set()),
        ("invoice", base.invoice_message.is_set()),
        (
            "channel_invite",
            base.newsletter_admin_invite_message.is_set()
                || base.newsletter_follower_invite_message_v2.is_set(),
        ),
        ("scheduled_call", base.scheduled_call_creation_message.is_set()),
        ("request_phone_number", base.request_phone_number_message.is_set()),
        ("request_location", base.request_location_message.is_set()),
        ("sticker_pack", base.sticker_pack_message.is_set()),
        // An animated sticker without its animation.
        ("lottie_sticker", base.lottie_sticker_message.is_set()),
        ("music", base.music_message.is_set()),
        ("ai_message", base.rich_response_message.is_set()),
        (
            "poll",
            base.poll_creation_message_v4.is_set()
                || base.poll_result_snapshot_message.is_set()
                || base.poll_result_snapshot_message_v3.is_set(),
        ),
        (
            "question",
            base.question_message.is_set() || base.question_response_message.is_set(),
        ),
        ("status_mention", base.status_mention_message.is_set()),
        (
            "status_reply",
            base.status_question_answer_message.is_set() || base.status_quoted_message.is_set(),
        ),
        ("status", base.status_notification_message.is_set()),
        // Revealed later (a scheduled message), encrypted until then.
        ("scheduled_message", base.conditional_reveal_message.is_set()),
        ("instant_photo", base.instant_image_message.is_set()),
        ("instant_video", base.instant_video_message.is_set()),
        // WhatsApp keeps it from linked devices.
        ("unavailable", base.placeholder_message.is_set()),
    ];
    kinds
        .into_iter()
        .find(|(_, set)| *set)
        .map(|(kind, _)| kind)
}

/// The unified view of a stored body; `at` (chat, message id) makes its file downloadable.
pub(crate) fn message_body(body: &StoredBody, at: Option<(&str, &str)>) -> MessageBody {
    match body {
        StoredBody::Text { text, .. } => MessageBody::Text {
            text: text.clone(),
            html: super::markup::to_html(text),
        },
        StoredBody::Media {
            kind,
            caption,
            info,
            ..
        } => MessageBody::Media {
            media: at
                .filter(|_| !matches!(kind, StoredMedia::Location | StoredMedia::Contact))
                .map(|(chat, id)| {
                    let info = info.clone().unwrap_or_default();
                    MediaInfo {
                        source: format!("{chat}{SEP}{id}"),
                        thumbnail: info.thumbnail.then(|| format!("t{SEP}{chat}{SEP}{id}")),
                        mimetype: info.mimetype,
                        filename: info.file_name,
                        size: info.size,
                        width: info.width,
                        height: info.height,
                        duration_ms: info.seconds.map(|s| u64::from(s) * 1000),
                        is_voice: info.voice,
                        waveform: info
                            .waveform
                            .iter()
                            .map(|&v| f32::from(v.min(100)) / 100.0)
                            .collect(),
                        is_round: info.round,
                        is_gif: info.gif,
                        view_once: false,
                    }
                }),
            kind: match kind {
                StoredMedia::Image => MediaKind::Image,
                StoredMedia::Video => MediaKind::Video,
                StoredMedia::Audio => MediaKind::Audio,
                StoredMedia::Document | StoredMedia::Contact => MediaKind::File,
                StoredMedia::Sticker => MediaKind::Sticker,
                StoredMedia::Location => MediaKind::Location,
            },
            caption: caption.clone().unwrap_or_default(),
            // WhatsApp's own markup (*bold*, _italic_, …), like a text message's.
            caption_html: caption.as_deref().and_then(super::markup::to_html),
        },
        StoredBody::Poll {
            question,
            options,
            max_selections,
            anonymous,
            allow_add,
            added_by,
            quiz,
            correct,
            ends_at_ms,
        } => {
            let ends_at_ms = ends_at_ms.and_then(|at| u64::try_from(at).ok());
            let now_ms = u64::try_from(chrono::Utc::now().timestamp_millis()).unwrap_or(0);
            let ended = ends_at_ms.is_some_and(|at| at <= now_ms);
            MessageBody::Poll {
                question: question.clone(),
                poll: (!options.is_empty()).then(|| PollInfo {
                    answers: options
                        .iter()
                        .map(|o| PollAnswer {
                            id: o.clone(),
                            text: o.clone(),
                            votes: 0,
                            is_own_vote: false,
                            voters: Vec::new(),
                            // Named in `mentions::shown_body`, which knows people's names.
                            added_by: added_by.get(o).map(|jid| estuary_base::api::types::Reactor {
                                user_id: jid.clone(),
                                name: jid.split('@').next().unwrap_or(jid).to_owned(),
                                avatar_url: Some(jid.clone()),
                            }),
                        })
                        .collect(),
                    // A quiz has one right answer; 0 means "any number" on WhatsApp.
                    max_selections: if *quiz {
                        1
                    } else if *max_selections == 0 {
                        u32::try_from(options.len()).unwrap_or(1)
                    } else {
                        *max_selections
                    },
                    disclosed: true,
                    voters: 0,
                    ended,
                    can_end: false,
                    anonymous: *anonymous,
                    // WhatsApp allows at most 12 answers.
                    can_add_answer: *allow_add && !ended && options.len() < MAX_POLL_ANSWERS,
                    is_quiz: *quiz,
                    correct_answer: correct.clone().filter(|c| options.contains(c)),
                    ends_at_ms,
                }),
            }
        }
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
            responses,
            invite,
        } => {
            let ms = |at: &Option<i64>| at.and_then(|at| u64::try_from(at).ok());
            let now_ms = u64::try_from(chrono::Utc::now().timestamp_millis()).unwrap_or(0);
            // Over: past its end, or a day past its start when it has no end.
            let over = ms(ends_at_ms)
                .or_else(|| ms(starts_at_ms).map(|s| s.saturating_add(24 * 60 * 60 * 1000)))
                .is_some_and(|end| end < now_ms);
            // Named in `mentions::shown_body`, which knows people's names.
            let who = |wanted: StoredResponse| {
                let mut list: Vec<(&String, &StoredRsvp)> =
                    responses.iter().filter(|(_, r)| r.response == wanted).collect();
                list.sort_by_key(|(_, r)| r.at_ms);
                list.into_iter()
                    .map(|(jid, _)| estuary_base::api::types::Reactor {
                        user_id: jid.clone(),
                        name: jid.split('@').next().unwrap_or(jid).to_owned(),
                        avatar_url: Some(jid.clone()),
                    })
                    .collect()
            };
            MessageBody::Event {
                event: estuary_base::api::types::EventInfo {
                    name: name.clone(),
                    description: description.clone(),
                    starts_at_ms: ms(starts_at_ms),
                    ends_at_ms: ms(ends_at_ms),
                    place: place.clone(),
                    latitude: *latitude,
                    longitude: *longitude,
                    join_link: join_link.clone(),
                    is_call: *call,
                    canceled: *canceled,
                    going: who(StoredResponse::Going),
                    maybe: who(StoredResponse::Maybe),
                    not_going: who(StoredResponse::NotGoing),
                    // Set where the user's own id is known (the timeline).
                    own_response: None,
                    can_respond: !*invite && !*canceled && !over,
                    is_invite: *invite,
                },
            }
        }
        StoredBody::Pending => MessageBody::UnableToDecrypt {
            reason: UndecryptableReason::Waiting,
        },
        StoredBody::Location {
            latitude,
            longitude,
            name,
            address,
            live,
        } => MessageBody::Location {
            // WhatsApp's live locations update on the phone only: 0 = live, end unknown.
            live_until_ms: live.then_some(0),
            latitude: *latitude,
            longitude: *longitude,
            description: match (name, address) {
                (Some(name), Some(address)) => Some(format!("{name}\n{address}")),
                (name, address) => name.clone().or_else(|| address.clone()),
            },
        },
        StoredBody::Contacts { contacts } => MessageBody::Contact {
            contacts: contacts
                .iter()
                .map(|c| estuary_base::vcard::parse(&c.vcard, c.name.as_deref()))
                .collect(),
        },
        StoredBody::ViewOnce { .. } => super::view_once::message_body(body, at),
        StoredBody::Revoked => MessageBody::Redacted,
        StoredBody::Unsupported { kind } => MessageBody::Unsupported {
            event_type: kind.clone(),
        },
        StoredBody::Scheduled { at_ms } => MessageBody::Scheduled { at_ms: *at_ms },
        StoredBody::GroupInvite {
            group,
            name,
            expiration,
            caption,
            ..
        } => MessageBody::GroupInvite {
            group_id: group.clone(),
            name: name.clone(),
            caption: caption.clone(),
            expires_ms: (*expiration > 0).then(|| expiration.saturating_mul(1000)),
        },
        StoredBody::StickerPack {
            id: pack,
            name,
            publisher,
            count,
            animated,
            tray,
        } => MessageBody::StickerPack {
            id: pack.clone(),
            name: name.clone(),
            publisher: publisher.clone(),
            count: *count,
            animated: *animated,
            tray: tray.clone(),
            source: at.map(|(chat, id)| media_source(chat, id)).unwrap_or_default(),
        },
        // Shown as room events (timeline), never as a message.
        StoredBody::Group { .. } => MessageBody::Unsupported {
            event_type: "group".to_owned(),
        },
        StoredBody::Call { .. } => MessageBody::Unsupported {
            event_type: "call".to_owned(),
        },
    }
}

/// The message to keep for downloading its media later (the media key, direct path and hashes
/// live in it; URLs expire, these don't). `None` for messages without a file.
pub(crate) fn media_reference(message: &wa::Message, body: &StoredBody) -> Option<Vec<u8>> {
    use whatsapp_rust::protobuf::Message as _;
    match body {
        StoredBody::Media { kind, .. }
            if !matches!(kind, StoredMedia::Location | StoredMedia::Contact) =>
        {
            Some(message.get_base_message().encode_to_vec())
        }
        // View once: the file, for its one viewing (forgotten once opened).
        StoredBody::ViewOnce { kind: Some(_), .. } => {
            Some(message.get_base_message().encode_to_vec())
        }
        // Polls and events: the whole message, for the secret that votes and answers are
        // encrypted with.
        StoredBody::Poll { .. } | StoredBody::Event { .. } => Some(message.encode_to_vec()),
        StoredBody::StickerPack { .. } => Some(message.get_base_message().encode_to_vec()),
        _ => None,
    }
}

/// Chats we show: direct chats and groups. Status updates, broadcast lists, channels
/// (newsletters) and bots are left out for now.
pub(crate) fn is_supported_chat(jid: &Jid) -> bool {
    matches!(jid.server, Server::Pn | Server::Lid | Server::Group)
        && !jid.is_status_broadcast()
        && !jid.is_psa()
}

/// `+15551234567` for a phone-number JID, else the user part.
pub(crate) fn phone_label(jid: &Jid) -> String {
    if jid.server.is_pn_family() {
        format!("+{}", jid.user)
    } else {
        jid.user.to_string()
    }
}

/// Parses a WhatsApp username typed to start a chat: `@handle`, optionally followed by the
/// account's username key (digits), e.g. `@some.one 1234`. Returns the handle (lowercase, no
/// `@`) and the key. The server checks the rest (length, which handles exist).
pub(crate) fn parse_username(input: &str) -> Option<(String, Option<String>)> {
    let rest = input.trim().strip_prefix('@')?;
    let mut parts = rest.split_whitespace();
    let handle = parts.next()?;
    let key = parts.next();
    if parts.next().is_some()
        || handle.is_empty()
        || !handle
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '_')
        || !handle.chars().any(|c| c.is_ascii_alphabetic())
        || key.is_some_and(|k| !k.chars().all(|c| c.is_ascii_digit()))
    {
        return None;
    }
    Some((handle.to_ascii_lowercase(), key.map(str::to_owned)))
}

/// Parses what the user typed to start a chat: a phone number in international format (any
/// punctuation), or a `wa.me/<number>` link. Returns the digits.
pub(crate) fn parse_phone_number(input: &str) -> Option<String> {
    let input = input.trim();
    let number = input
        .strip_prefix("https://")
        .or_else(|| input.strip_prefix("http://"))
        .unwrap_or(input);
    let number = number
        .strip_prefix("wa.me/")
        .or_else(|| number.strip_prefix("api.whatsapp.com/send?phone="))
        .unwrap_or(number);
    let number = number.split(['?', '&', '/']).next().unwrap_or(number);
    if number
        .chars()
        .any(|c| !(c.is_ascii_digit() || " +-().".contains(c)))
    {
        return None;
    }
    let digits: String = number.chars().filter(char::is_ascii_digit).collect();
    // E.164: up to 15 digits; country codes never start with 0.
    (7..=15)
        .contains(&digits.len())
        .then_some(digits)
        .filter(|d| !d.starts_with('0'))
}

#[cfg(test)]
mod tests {
    #[test]
    fn field_numbers_say_the_kind_only() {
        let mut message = wa::Message::default();
        message.conversation = Some("hi".into());
        assert_eq!(super::field_numbers(&message), [1]);
        assert!(super::field_numbers(&wa::Message::default()).is_empty());
    }

    use super::*;

    #[test]
    fn parses_usernames_with_an_optional_key() {
        assert_eq!(parse_username("@Some.One"), Some(("some.one".into(), None)));
        assert_eq!(
            parse_username("  @some_one 1234 "),
            Some(("some_one".into(), Some("1234".into())))
        );
        assert_eq!(parse_username("some.one"), None);
        assert_eq!(parse_username("@1234"), None);
        assert_eq!(parse_username("@a b c"), None);
        assert_eq!(parse_username("@someone key"), None);
        assert_eq!(parse_username("@some-one"), None);
    }

    #[test]
    fn phone_numbers() {
        assert_eq!(
            parse_phone_number("+1 (555) 123-4567").as_deref(),
            Some("15551234567")
        );
        assert_eq!(
            parse_phone_number("https://wa.me/4915112345678?text=hi").as_deref(),
            Some("4915112345678")
        );
        assert_eq!(parse_phone_number("0151 1234567"), None);
        assert_eq!(parse_phone_number("12345"), None);
        assert_eq!(parse_phone_number("@alice:matrix.org"), None);
    }

    #[test]
    fn classifies_messages() {
        let text = whatsapp_rust::waproto::proto!(wa::Message {
            conversation: Some("hi".into()),
            ..Default::default()
        });
        assert_eq!(
            incoming(&text),
            Incoming::New(StoredBody::Text {
                text: "hi".into(),
                preview: None,
                mentions: Default::default(),
            })
        );

        let revoke = whatsapp_rust::waproto::proto!(wa::Message {
            protocol_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::ProtocolMessage {
                    r#type: Some(wa::message::protocol_message::Type::REVOKE),
                    key: MessageField::some(whatsapp_rust::waproto::proto!(wa::MessageKey {
                        id: Some("X".into()),
                        ..Default::default()
                    })),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        assert_eq!(incoming(&revoke), Incoming::Revoke { target: "X".into() });

        let reaction = whatsapp_rust::waproto::proto!(wa::Message {
            reaction_message: MessageField::some(Default::default()),
            ..Default::default()
        });
        assert_eq!(incoming(&reaction), Incoming::Ignore);
    }

    #[test]
    fn marks_video_notes_and_gifs() {
        let video = |gif: Option<bool>| {
            whatsapp_rust::waproto::proto!(wa::message::VideoMessage {
                mimetype: Some("video/mp4".into()),
                gif_playback: gif,
                ..Default::default()
            })
        };
        let note = whatsapp_rust::waproto::proto!(wa::Message {
            ptv_message: MessageField::some(video(None)),
            ..Default::default()
        });
        let info = media_info(&note).unwrap();
        assert!(info.round && !info.gif);
        let gif = whatsapp_rust::waproto::proto!(wa::Message {
            video_message: MessageField::some(video(Some(true))),
            ..Default::default()
        });
        let info = media_info(&gif).unwrap();
        assert!(info.gif && !info.round);
        let plain = whatsapp_rust::waproto::proto!(wa::Message {
            video_message: MessageField::some(video(Some(false))),
            ..Default::default()
        });
        let info = media_info(&plain).unwrap();
        assert!(!info.gif && !info.round);

        let source = media_source("chat", "id");
        assert_eq!(parse_media_source(&source), Some((false, "chat", "id")));
        let MessageBody::Media { media, kind, .. } = message_body(
            &StoredBody::Media {
                kind: StoredMedia::Video,
                caption: None,
                info: media_info(&note),
                mentions: Default::default(),
            },
            Some(("chat", "id")),
        ) else {
            panic!("not media");
        };
        assert_eq!(kind, MediaKind::Video);
        let media = media.unwrap();
        assert!(media.is_round && !media.is_gif);
        assert_eq!(media.source, source);
    }

    fn option(name: &str) -> wa::message::poll_creation_message::Option {
        whatsapp_rust::waproto::proto!(wa::message::poll_creation_message::Option {
            option_name: Some(name.into()),
            ..Default::default()
        })
    }

    fn secret(bytes: &[u8]) -> MessageField<wa::MessageContextInfo> {
        MessageField::some(whatsapp_rust::waproto::proto!(wa::MessageContextInfo {
            message_secret: Some(bytes.to_vec()),
            ..Default::default()
        }))
    }

    #[test]
    fn reads_newer_polls() {
        // An anonymous quiz in the newest poll message, closing at a set time (seconds).
        let quiz = whatsapp_rust::waproto::proto!(wa::message::PollCreationMessage {
            name: Some("Capital of France?".into()),
            options: vec![option("Lyon"), option("Paris")],
            selectable_options_count: Some(0),
            poll_type: Some(wa::message::PollType::QUIZ),
            correct_answer: MessageField::some(option("Paris")),
            end_time: Some(1_900_000_000),
            hide_participant_name: Some(true),
            ..Default::default()
        });
        let v6 = whatsapp_rust::waproto::proto!(wa::Message {
            poll_creation_message_v6: MessageField::some(quiz.clone()),
            ..Default::default()
        });
        let expected = StoredBody::Poll {
            question: "Capital of France?".into(),
            options: vec!["Lyon".into(), "Paris".into()],
            max_selections: 0,
            anonymous: true,
            allow_add: false,
            added_by: Default::default(),
            quiz: true,
            correct: Some("Paris".into()),
            ends_at_ms: Some(1_900_000_000_000),
        };
        assert_eq!(incoming(&v6), Incoming::New(expected.clone()));

        // The same poll wrapped (v4), its secret on the wrapper: found for its votes.
        let inner = whatsapp_rust::waproto::proto!(wa::Message {
            poll_creation_message: MessageField::some(quiz),
            ..Default::default()
        });
        let v4 = whatsapp_rust::waproto::proto!(wa::Message {
            poll_creation_message_v4: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::FutureProofMessage {
                    message: MessageField::some(inner),
                }
            )),
            message_context_info: secret(b"key"),
            ..Default::default()
        });
        assert_eq!(body(&v4), Some(expected.clone()));
        assert_eq!(message_secret(&v4).as_deref(), Some(&b"key"[..]));
        assert!(media_reference(&v4, &expected).is_some());

        // Shown with its kind; only counts, and closed after its end.
        let MessageBody::Poll {
            poll: Some(poll), ..
        } = message_body(&expected, None)
        else {
            panic!("not a poll");
        };
        assert!(poll.anonymous && poll.is_quiz && !poll.ended);
        assert_eq!(poll.max_selections, 1);
        assert_eq!(poll.correct_answer.as_deref(), Some("Paris"));
        let StoredBody::Poll {
            question,
            options,
            max_selections,
            anonymous,
            quiz,
            correct,
            ..
        } = expected
        else {
            unreachable!()
        };
        let closed = StoredBody::Poll {
            question,
            options,
            max_selections,
            anonymous,
            allow_add: false,
            added_by: Default::default(),
            quiz,
            correct,
            ends_at_ms: Some(1000),
        };
        let MessageBody::Poll {
            poll: Some(poll), ..
        } = message_body(&closed, None)
        else {
            panic!("not a poll");
        };
        assert!(poll.ended);

        // An answer someone added.
        let added = whatsapp_rust::waproto::proto!(wa::Message {
            poll_add_option_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::PollAddOptionMessage {
                    poll_creation_message_key: MessageField::some(whatsapp_rust::waproto::proto!(
                        wa::MessageKey {
                            id: Some("P".into()),
                            ..Default::default()
                        }
                    )),
                    add_option: MessageField::some(option("Marseille")),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        assert_eq!(
            incoming(&added),
            Incoming::PollOption {
                poll: "P".into(),
                option: "Marseille".into()
            }
        );
        // One whatsapp-rust couldn't open.
        let group: whatsapp_rust::Jid = "120363000000000000@g.us".parse().unwrap();
        let creator: whatsapp_rust::Jid = "15550001@s.whatsapp.net".parse().unwrap();
        let sealed = super::super::poll_answers::added_answer(&group, "P", &creator, &creator, true, &[3; 32], "Lyon").unwrap();
        assert!(matches!(incoming(&sealed), Incoming::SealedPollOption { poll, .. } if poll == "P"));
    }

    #[test]
    fn marks_what_it_cannot_show() {
        let invite = whatsapp_rust::waproto::proto!(wa::Message {
            group_invite_message: MessageField::some(Default::default()),
            ..Default::default()
        });
        assert_eq!(
            incoming(&invite),
            Incoming::New(unsupported("group_invite"))
        );
        let pack = whatsapp_rust::waproto::proto!(wa::Message {
            sticker_pack_message: MessageField::some(Default::default()),
            ..Default::default()
        });
        assert_eq!(incoming(&pack), Incoming::New(unsupported("sticker_pack")));

        // A status mention, whatever the status holds.
        let photo = whatsapp_rust::waproto::proto!(wa::Message {
            image_message: MessageField::some(Default::default()),
            ..Default::default()
        });
        let mention = whatsapp_rust::waproto::proto!(wa::Message {
            status_mention_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::FutureProofMessage {
                    message: MessageField::some(photo.clone()),
                }
            )),
            ..Default::default()
        });
        assert_eq!(
            incoming(&mention),
            Incoming::New(unsupported("status_mention"))
        );

        // A spoiler is shown as what it hides.
        let spoiler = whatsapp_rust::waproto::proto!(wa::Message {
            spoiler_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::FutureProofMessage {
                    message: MessageField::some(whatsapp_rust::waproto::proto!(wa::Message {
                        conversation: Some("boo".into()),
                        ..Default::default()
                    })),
                }
            )),
            ..Default::default()
        });
        assert!(matches!(
            incoming(&spoiler),
            Incoming::New(StoredBody::Text { .. })
        ));

        // A poll's final results, as text.
        let results = whatsapp_rust::waproto::proto!(wa::Message {
            poll_result_snapshot_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::PollResultSnapshotMessage {
                    name: Some("Lunch?".into()),
                    poll_votes: vec![
                        whatsapp_rust::waproto::proto!(
                            wa::message::poll_result_snapshot_message::PollVote {
                                option_name: Some("Pizza".into()),
                                option_vote_count: Some(3),
                            }
                        ),
                        whatsapp_rust::waproto::proto!(
                            wa::message::poll_result_snapshot_message::PollVote {
                                option_name: Some("Salad".into()),
                                option_vote_count: Some(1),
                            }
                        ),
                    ],
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        let Incoming::New(StoredBody::Text { text, .. }) = incoming(&results) else {
            panic!("not text");
        };
        assert_eq!(text, "📊 *Lunch?*\nPizza: 3 votes\nSalad: 1 vote");

        // Not messages of their own: keys, bare metadata, an event's cover photo, the HD copy
        // of a photo. An album's photo is one.
        let keys = whatsapp_rust::waproto::proto!(wa::Message {
            sender_key_distribution_message: MessageField::some(Default::default()),
            message_context_info: secret(b"x"),
            ..Default::default()
        });
        assert_eq!(incoming(&keys), Incoming::Ignore);
        let cover = whatsapp_rust::waproto::proto!(wa::Message {
            event_cover_image: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::FutureProofMessage {
                    message: MessageField::some(photo.clone()),
                }
            )),
            ..Default::default()
        });
        assert_eq!(incoming(&cover), Incoming::Ignore);
        let child = |link| {
            whatsapp_rust::waproto::proto!(wa::Message {
                associated_child_message: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::message::FutureProofMessage {
                        message: MessageField::some(photo.clone()),
                    }
                )),
                message_context_info: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::MessageContextInfo {
                        message_association: MessageField::some(whatsapp_rust::waproto::proto!(
                            wa::MessageAssociation {
                                association_type: Some(link),
                                ..Default::default()
                            }
                        )),
                        ..Default::default()
                    }
                )),
                ..Default::default()
            })
        };
        use wa::message_association::AssociationType;
        assert_eq!(
            incoming(&child(AssociationType::HD_IMAGE_DUAL_UPLOAD)),
            Incoming::Ignore
        );
        assert!(matches!(
            incoming(&child(AssociationType::MEDIA_ALBUM)),
            Incoming::New(StoredBody::Media {
                kind: StoredMedia::Image,
                ..
            })
        ));

        // An edit to something we can't show leaves the message as it was.
        let edit = whatsapp_rust::waproto::proto!(wa::Message {
            protocol_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::ProtocolMessage {
                    r#type: Some(wa::message::protocol_message::Type::MESSAGE_EDIT),
                    key: MessageField::some(whatsapp_rust::waproto::proto!(wa::MessageKey {
                        id: Some("X".into()),
                        ..Default::default()
                    })),
                    edited_message: MessageField::some(invite),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        assert_eq!(incoming(&edit), Incoming::Ignore);
    }

    #[test]
    fn plays_lottie_stickers_with_a_still_preview() {
        let sticker = |png: Option<Vec<u8>>| {
            whatsapp_rust::waproto::proto!(wa::Message {
                sticker_message: MessageField::some(whatsapp_rust::waproto::proto!(
                    wa::message::StickerMessage {
                        mimetype: Some("application/was".into()),
                        is_lottie: Some(true),
                        png_thumbnail: png,
                        ..Default::default()
                    }
                )),
                ..Default::default()
            })
        };
        let with_still = sticker(Some(vec![1, 2, 3]));
        let Some(StoredBody::Media { kind, info, .. }) = body(&with_still) else {
            panic!("not media");
        };
        assert_eq!(kind, StoredMedia::Sticker);
        let info = info.unwrap();
        assert_eq!(info.mimetype.as_deref(), Some(LOTTIE_TYPE));
        assert!(info.thumbnail);
        // Without a still picture: the animation alone.
        let Some(StoredBody::Media { info, .. }) = body(&sticker(None)) else {
            panic!("not media");
        };
        assert!(!info.unwrap().thumbnail);
    }
}
