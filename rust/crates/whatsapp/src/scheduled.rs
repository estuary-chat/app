//! WhatsApp's scheduled messages (new in whatsapp-rust 0.9). A scheduled message reaches the
//! people in the chat sealed: at the time its sender chose, WhatsApp's server sends everyone its
//! key. Until then nobody can read it, Estuary included (the key isn't on the device).
//!
//! - Others' scheduled messages: kept until revealed, then stored like any message, dated then.
//!   Meanwhile a placeholder ("a scheduled message, at …") shows where it came, which WhatsApp
//!   itself doesn't show. It doesn't notify, count as unread or move the chat up: the message
//!   does all that when it's revealed.
//! - The user's own: scheduled here ([`WhatsAppNetwork::schedule_text`]) or on the phone (its
//!   copy here comes with the key), listed per chat and called off until they go out; stored as
//!   sent when they do. Estuary's own "send later" (the app sends it then) is separate.

use std::sync::Arc;

use whatsapp_rust::{
    Jid, MessageRef, ScheduledAcknowledgement, ScheduledMessage,
    prelude::{MessageBuilderExt as _, MessageInfo, wa},
    protobuf::Message as _,
    types::events::{ScheduledMessagePosted, ScheduledMessageRevealed},
    wacore_binary::JidExt as _,
};

use super::{
    WhatsAppNetwork,
    convert::{self, Incoming},
    mentions,
    messages::{ScheduledOutRow, SealedRow},
};
use estuary_base::error::CoreError;
use tracing::{info, warn};

/// One of the user's messages WhatsApp holds until its time.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HeldMessage {
    pub id: String,
    /// Unix ms.
    pub at_ms: i64,
    pub text: String,
}

impl WhatsAppNetwork {
    /// Keeps `message` if it's a sealed scheduled message (`true`): it shows when revealed.
    pub(crate) async fn keep_if_sealed(self: &Arc<Self>, info: &MessageInfo, message: &wa::Message) -> bool {
        let Some(sealed) = ScheduledMessage::from_message(message) else {
            return false;
        };
        let meta = info.meta_info.as_ref().and_then(|meta| meta.scheduled.as_ref());
        // 0 when the stanza doesn't say (others' come without it): "arrives later".
        let at_ms = meta
            .and_then(|meta| i64::try_from(meta.scheduled_at).ok())
            .map_or(0, |seconds| seconds.saturating_mul(1000));
        info!(
            has_time = at_ms > 0,
            own = info.source.is_from_me,
            "a scheduled WhatsApp message came, sealed until its time"
        );
        // The user's own, scheduled on the phone: its copy here has the key, to list it.
        if info.source.is_from_me {
            let key = meta.and_then(|meta| meta.reveal_key.as_ref());
            if let Some(Ok(opened)) = key.map(|key| sealed.open(key)) {
                let row = ScheduledOutRow {
                    chat: info.source.chat.to_non_ad().to_string(),
                    id: info.id.to_string(),
                    reveal_key_id: sealed.reveal_key_id().to_owned(),
                    at_ms,
                    text: text_of(&opened),
                    message: opened.encode_to_vec(),
                };
                if let Err(e) = self.store.put_scheduled_out(row).await {
                    warn!("cannot keep a WhatsApp message scheduled on the phone: {e}");
                }
                return true;
            }
        }
        let row = SealedRow {
            reveal_key_id: sealed.reveal_key_id().to_owned(),
            chat: info.source.chat.to_non_ad().to_string(),
            sender: info.source.sender.to_string(),
            sender_alt: info.source.sender_alt.as_ref().map(ToString::to_string),
            from_me: info.source.is_from_me,
            id: info.id.to_string(),
            push_name: info.push_name.to_string(),
            timestamp_ms: info.timestamp.as_millis(),
            message: message.encode_to_vec(),
        };
        if let Err(e) = self.store.put_sealed(row).await {
            warn!("cannot keep a scheduled WhatsApp message: {e}");
            return true;
        }
        if !info.source.is_from_me {
            let placeholder = Incoming::New(super::messages::StoredBody::Scheduled { at_ms });
            if let Err(e) = self.ingest(info, placeholder, None, None, 0, false, None).await {
                warn!("cannot show a scheduled WhatsApp message as waiting: {e}");
            }
        }
        true
    }

    /// A scheduled message's time came: opened and stored as it is (replacing its placeholder),
    /// dated then. The user's own: stored as sent.
    pub(crate) async fn on_scheduled_revealed(self: &Arc<Self>, revealed: &ScheduledMessageRevealed) {
        let row = match self.store.take_sealed(&revealed.reveal_key_id).await {
            Ok(Some(row)) => row,
            Ok(None) => {
                self.post_own(Some(&revealed.reveal_key_id)).await;
                return;
            }
            Err(e) => {
                warn!("cannot read a scheduled WhatsApp message: {e}");
                return;
            }
        };
        let opened = wa::Message::decode_from_slice(&row.message)
            .ok()
            .and_then(|sealed| {
                ScheduledMessage::from_message(&sealed).map(|s| s.open(&revealed.reveal_key))
            });
        let message = match opened {
            Some(Ok(message)) => message,
            Some(Err(e)) => {
                warn!("cannot open a scheduled WhatsApp message: {e}");
                return;
            }
            None => return,
        };
        let parse = |jid: &str| jid.parse::<Jid>().ok();
        let (Some(chat), Some(sender)) = (parse(&row.chat), parse(&row.sender)) else {
            return;
        };
        let shown_ms = revealed
            .scheduled_at
            .and_then(|s| i64::try_from(s).ok())
            .map_or_else(|| chrono::Utc::now().timestamp_millis(), |s| s.saturating_mul(1000));
        let mut info = message_info(chat, sender, row.from_me, &row.id, shown_ms.max(row.timestamp_ms));
        info.source.sender_alt = row.sender_alt.as_deref().and_then(parse);
        info.push_name = row.push_name.as_str().into();
        info!("a scheduled WhatsApp message was revealed");
        self.on_message(&info, &message).await;
    }

    /// WhatsApp posted (or failed to post) one of the user's scheduled messages.
    pub(crate) async fn on_scheduled_posted(self: &Arc<Self>, posted: &ScheduledMessagePosted) {
        if posted.was_posted() {
            self.post_own(Some(&posted.reveal_key_id)).await;
        } else {
            warn!(status = %posted.status, "WhatsApp didn't post a scheduled message");
        }
    }

    /// One of the user's held messages went out: stored as sent, dated when it went.
    async fn post_own(self: &Arc<Self>, reveal_key_id: Option<&str>) {
        let row = match self.store.take_scheduled_out(None, reveal_key_id).await {
            Ok(Some(row)) => row,
            Ok(None) => return,
            Err(e) => {
                warn!("cannot read a scheduled WhatsApp message: {e}");
                return;
            }
        };
        let (Ok(message), Ok(chat), Some(own)) = (
            wa::Message::decode_from_slice(&row.message),
            row.chat.parse::<Jid>(),
            self.client_opt().and_then(|client| client.pn().or_else(|| client.lid())),
        ) else {
            return;
        };
        let info = message_info(chat, own.to_non_ad(), true, &row.id, row.at_ms);
        info!("a scheduled WhatsApp message of the user's went out");
        self.on_message(&info, &message).await;
    }

    /// Has WhatsApp hold `text` (with `mentions`) and send it to `chat` at `at_ms` (Unix ms),
    /// even while Estuary is closed. Fails where WhatsApp doesn't offer scheduling to the
    /// account (it's being rolled out) or the time is out of its range.
    pub async fn schedule_text(
        &self,
        chat: &str,
        text: String,
        mention_list: &[estuary_base::api::types::Mention],
        at_ms: i64,
    ) -> Result<(), CoreError> {
        let to: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        let (text, stored_mentions) = mentions::outgoing(text, mention_list, to.is_group());
        let message = if stored_mentions.is_empty() {
            wa::Message::text(text.clone())
        } else {
            let mut context = wa::ContextInfo::default();
            mentions::apply(&mut context, &stored_mentions);
            wa::Message::text_with_context(text.clone(), context)
        };
        let send_at = u64::try_from(at_ms.div_euclid(1000))
            .map_err(|_| CoreError::invalid_argument("that time is in the past"))?;
        let client = self.client()?;
        let mut prepared = client
            .scheduled()
            .prepare(to, message.clone(), send_at)
            .map_err(scheduling_failed)?;
        let id = prepared
            .message_ref()
            .map_err(|e| CoreError::invalid_argument(format!("cannot schedule it: {e}")))?
            .id()
            .to_string();
        // Kept before it's published, so it can be called off whatever becomes of the answer.
        self.store
            .put_scheduled_out(ScheduledOutRow {
                chat: chat.to_owned(),
                id: id.clone(),
                reveal_key_id: prepared.reveal_key_id().to_owned(),
                at_ms: i64::try_from(prepared.scheduled_at())
                    .map_or(at_ms, |s| s.saturating_mul(1000)),
                text: text.clone(),
                message: message.encode_to_vec(),
            })
            .await?;
        let result = prepared.publish().await;
        let refused = match result {
            Ok(sent) => match sent.acknowledgement {
                ScheduledAcknowledgement::Rejected { code } => Some(format!("WhatsApp refused it ({code})")),
                _ => None,
            },
            Err(e) => Some(scheduling_failed(e).to_string()),
        };
        if let Some(reason) = refused {
            let _ = self.store.take_scheduled_out(Some((chat, &id)), None).await;
            return Err(CoreError::network(reason));
        }
        info!("scheduled a WhatsApp message on WhatsApp's server");
        Ok(())
    }

    /// The user's messages WhatsApp holds in `chat`, soonest first.
    pub async fn held_messages(&self, chat: &str) -> Result<Vec<HeldMessage>, CoreError> {
        Ok(self
            .store
            .scheduled_out(chat)
            .await?
            .into_iter()
            .map(|row| HeldMessage {
                id: row.id,
                at_ms: row.at_ms,
                text: row.text,
            })
            .collect())
    }

    /// Calls off held message `id` of `chat` (here and on the phone): nobody gets it.
    pub async fn unschedule(&self, chat: &str, id: &str) -> Result<(), CoreError> {
        let rows = self.store.scheduled_out(chat).await?;
        let row = rows
            .iter()
            .find(|row| row.id == id)
            .ok_or_else(|| CoreError::not_found("that scheduled message"))?;
        let to: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        let target = MessageRef::new(&to, super::message_id(id)?, None, true)
            .map_err(|e| CoreError::invalid_argument(format!("cannot address it: {e}")))?;
        let result = self
            .client()?
            .scheduled()
            .unschedule(&target, &row.reveal_key_id)
            .await
            .map_err(scheduling_failed)?;
        if let ScheduledAcknowledgement::Rejected { code } = result.acknowledgement {
            return Err(CoreError::network(format!("WhatsApp refused to call it off ({code})")));
        }
        self.store.take_scheduled_out(Some((chat, id)), None).await.map(drop)
    }
}

fn scheduling_failed(e: whatsapp_rust::ScheduledError) -> CoreError {
    use whatsapp_rust::ScheduledError;
    match e {
        ScheduledError::Disabled | ScheduledError::MediaDisabled => CoreError::unsupported(
            "WhatsApp doesn't offer scheduling to this account yet: use Estuary's own",
        ),
        ScheduledError::OutsideWindow { .. } => {
            CoreError::invalid_argument(format!("WhatsApp can't schedule for then ({e})"))
        }
        other => CoreError::network(format!("cannot schedule it on WhatsApp: {other}")),
    }
}

/// What a message says, to list it.
fn text_of(message: &wa::Message) -> String {
    convert::body(message)
        .map(|body| convert::quote_text(&body))
        .unwrap_or_default()
}

/// What `on_message` needs to know about a message no stanza brought (one revealed or posted).
fn message_info(chat: Jid, sender: Jid, from_me: bool, id: &str, at_ms: i64) -> MessageInfo {
    let mut info = MessageInfo::default();
    info.source.is_group = chat.is_group();
    info.source.chat = chat;
    info.source.sender = sender;
    info.source.is_from_me = from_me;
    info.id = id.into();
    if let Some(at) = whatsapp_rust::Timestamp::from_millis(at_ms) {
        info.timestamp = at;
    }
    info
}
