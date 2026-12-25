//! Details of single messages: whether they were forwarded (WhatsApp's forwarding score in the
//! message's context), and "Message info": who received and read the user's messages.

use whatsapp_rust::prelude::{MessageExt, MessageField, wa};

use super::{
    messages::{MessageStore, ReceiptRow, Status},
    person_label,
};
use estuary_base::{
    api::{chat_info::MessageInfo, types::ReadReceipt},
    error::CoreError,
};

/// The context of `base` (an unwrapped message): replies, mentions and forwarding live there.
fn context(base: &wa::Message) -> Option<&wa::ContextInfo> {
    [
        base.extended_text_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.image_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.video_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.ptv_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.audio_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.document_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.sticker_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.contact_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.contacts_array_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.location_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.live_location_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.poll_creation_message
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.poll_creation_message_v2
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.poll_creation_message_v3
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.poll_creation_message_v5
            .as_option()
            .and_then(|m| m.context_info.as_option()),
        base.poll_creation_message_v6
            .as_option()
            .and_then(|m| m.context_info.as_option()),
    ]
    .into_iter()
    .flatten()
    .next()
}

/// WhatsApp's forwarding score of `message`: how often it was forwarded, 0 if it wasn't.
pub(crate) fn forwarding_score(message: &wa::Message) -> u32 {
    let Some(context) = context(message.get_base_message()) else {
        return 0;
    };
    match (context.forwarding_score, context.is_forwarded) {
        (Some(score), _) if score > 0 => score,
        (_, Some(true)) => 1,
        _ => 0,
    }
}

/// Makes a plain text an extended one, which can carry a context (mentions, a quote, …).
pub(crate) fn extend_text(message: &mut wa::Message) {
    if let Some(text) = message.conversation.take() {
        message.extended_text_message = MessageField::some(whatsapp_rust::waproto::proto!(
            wa::message::ExtendedTextMessage {
                text: Some(text),
                ..Default::default()
            }
        ));
    }
}

/// Marks `message` (one being sent) as forwarded: WhatsApp shows "Forwarded" above it.
pub(crate) fn mark_forwarded(message: &mut wa::Message) {
    extend_text(message);
    let contexts = [
        message
            .extended_text_message
            .as_option_mut()
            .map(|m| &mut m.context_info),
        message
            .image_message
            .as_option_mut()
            .map(|m| &mut m.context_info),
        message
            .video_message
            .as_option_mut()
            .map(|m| &mut m.context_info),
        message
            .ptv_message
            .as_option_mut()
            .map(|m| &mut m.context_info),
        message
            .audio_message
            .as_option_mut()
            .map(|m| &mut m.context_info),
        message
            .document_message
            .as_option_mut()
            .map(|m| &mut m.context_info),
        message
            .sticker_message
            .as_option_mut()
            .map(|m| &mut m.context_info),
        message
            .contact_message
            .as_option_mut()
            .map(|m| &mut m.context_info),
        message
            .location_message
            .as_option_mut()
            .map(|m| &mut m.context_info),
    ];
    for context in contexts.into_iter().flatten() {
        let context = context.get_or_insert_default();
        context.is_forwarded = Some(true);
        context.forwarding_score = Some(context.forwarding_score.unwrap_or(0).max(1));
    }
}

/// When message `id` of `chat` was sent and edited, who it reached and who read it.
pub(crate) async fn message_info(
    store: &MessageStore,
    chat: &str,
    id: &str,
) -> Result<MessageInfo, CoreError> {
    let info = store
        .message_receipts(chat, id)
        .await?
        .ok_or_else(|| CoreError::not_found("that message"))?;
    let person = |row: &ReceiptRow| ReadReceipt {
        user_id: row.reader.clone(),
        name: row
            .name
            .clone()
            .or_else(|| Some(person_label(row.phone.as_deref(), &row.reader))),
        avatar_url: Some(row.phone.clone().unwrap_or_else(|| row.reader.clone())),
        timestamp_ms: u64::try_from(row.timestamp_ms).ok(),
    };
    let mut read_by: Vec<ReadReceipt> = info.read.iter().map(person).collect();
    // Who read it is listed there only.
    let mut delivered_to: Vec<ReadReceipt> = info
        .delivered
        .iter()
        .filter(|d| !info.read.iter().any(|r| r.reader == d.reader))
        .map(person)
        .collect();
    // Direct chats: messages from before deliveries were recorded still have their tick, so
    // the other person shows (without a time).
    let is_group = chat.ends_with("@g.us");
    if info.from_me && !is_group && read_by.is_empty() && delivered_to.is_empty() {
        let shown = match info.status {
            Status::Read => Some(&mut read_by),
            Status::Delivered => Some(&mut delivered_to),
            _ => None,
        };
        if let Some(list) = shown {
            let phone = store
                .phone_of(chat)
                .await
                .ok()
                .flatten()
                .map(|digits| format!("{digits}@s.whatsapp.net"));
            let name = store.contact_name(chat).await.ok().flatten();
            list.push(ReadReceipt {
                user_id: chat.to_owned(),
                name: name.or_else(|| Some(person_label(phone.as_deref(), chat))),
                avatar_url: Some(phone.unwrap_or_else(|| chat.to_owned())),
                timestamp_ms: None,
            });
        }
    }
    Ok(MessageInfo {
        sent_ms: u64::try_from(info.timestamp_ms).unwrap_or_default(),
        edited_ms: info.edited_ms.and_then(|ms| u64::try_from(ms).ok()),
        read_by,
        delivered_to,
        // WhatsApp sends receipts to the sender only.
        tracks_delivery: info.from_me,
        history_shared_by: None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn forwarding_round_trip() {
        let mut text = whatsapp_rust::waproto::proto!(wa::Message {
            conversation: Some("hi".into()),
            ..Default::default()
        });
        assert_eq!(forwarding_score(&text), 0);
        mark_forwarded(&mut text);
        assert!(text.conversation.is_none());
        assert_eq!(forwarding_score(&text), 1);

        let mut image = whatsapp_rust::waproto::proto!(wa::Message {
            image_message: MessageField::some(whatsapp_rust::waproto::proto!(
                wa::message::ImageMessage {
                    context_info: MessageField::some(whatsapp_rust::waproto::proto!(
                        wa::ContextInfo {
                            forwarding_score: Some(4),
                            is_forwarded: Some(true),
                            ..Default::default()
                        }
                    )),
                    ..Default::default()
                }
            )),
            ..Default::default()
        });
        assert_eq!(forwarding_score(&image), 4);
        mark_forwarded(&mut image);
        assert_eq!(forwarding_score(&image), 4);
    }
}
