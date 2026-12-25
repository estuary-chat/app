//! Disappearing messages.
//!
//! - **Each chat's timer** (off, 24 hours, 7 days, 90 days) is stored in the message store
//!   (`MessageStore::chat_timer`). It comes from history sync, the timer messages either person
//!   sends in a direct chat, group info and its change notifications, and the timer of incoming
//!   messages; the latest setting wins. The user sets it in a chat's info (direct chats here,
//!   groups through group settings).
//! - **Sending** in such a chat carries the timer (`ContextInfo.expiration`), so the message
//!   disappears on the other side too.
//! - **Here**, a message with a timer gets its expiry; [`sweep_expired`] deletes messages whose
//!   time is up.
//! - **The default timer for new chats** is an account setting on WhatsApp's server. When the
//!   user starts a direct chat that has no timer yet, it gets that one (as on the phone).

use std::time::Duration;

use tracing::warn;
use whatsapp_rust::{
    Jid,
    prelude::SendOptions,
    usync::{
        UsyncContext, UsyncMode, UsyncProtocol, UsyncProtocolKind, UsyncProtocolResult, UsyncQuery,
        UsyncUser,
    },
    wacore_binary::JidExt,
};

use super::{
    WhatsAppNetwork,
    messages::{META_DEFAULT_TIMER, MessageStore},
};
use estuary_base::error::CoreError;

/// How often expired messages are looked for, at most this far apart (a new message never
/// disappears in less than a day).
const SWEEP_EVERY: Duration = Duration::from_secs(5 * 60);

fn now_ms() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

fn is_group(chat: &str) -> bool {
    chat.parse::<Jid>().is_ok_and(|jid| jid.is_group())
}

impl WhatsAppNetwork {
    /// How to send message `id` (already stored) in `chat`: with its id and, in a chat with a
    /// timer, the timer (the message then disappears here too).
    pub(super) async fn send_options(&self, chat: &str, id: &str) -> SendOptions {
        let mut options = SendOptions::default();
        if let Ok(id) = whatsapp_rust::MessageId::new(id) {
            options = options.with_message_id(id);
        }
        let seconds = self.timer_for_send(chat, id).await;
        if seconds == 0 {
            return options;
        }
        let at = now_ms().saturating_add(i64::from(seconds) * 1000);
        if let Err(e) = self.store.set_expiry(chat, id, at).await {
            warn!("cannot store when a WhatsApp message disappears: {e}");
        }
        options.with_ephemeral_expiration(seconds)
    }

    /// The timer to send with in `chat`; a new direct chat gets the default timer first.
    async fn timer_for_send(&self, chat: &str, id: &str) -> u32 {
        match self.store.chat_timer(chat).await {
            Ok(Some((seconds, _))) => return seconds,
            Ok(None) => {}
            Err(e) => {
                warn!("cannot read a WhatsApp chat's timer: {e}");
                return 0;
            }
        }
        if is_group(chat)
            || matches!(
                self.store.has_own_messages(chat, id).await,
                Ok(true) | Err(_)
            )
        {
            return 0;
        }
        let default = self
            .store
            .meta(META_DEFAULT_TIMER)
            .await
            .ok()
            .flatten()
            .and_then(|v| v.parse::<u32>().ok())
            .unwrap_or(0);
        if default == 0 {
            return 0;
        }
        // Tell the other person's devices, as the phone does when it starts a chat this way.
        if let Err(e) = self.set_direct_timer(chat, default).await {
            warn!("cannot turn on disappearing messages in a new WhatsApp chat: {e}");
        }
        default
    }

    /// A message in `chat`, sent at `sent_ms`, disappears after `seconds`. Its timer is also the
    /// chat's, unless a later setting is known.
    pub(super) async fn note_expiration(&self, chat: &str, id: &str, sent_ms: i64, seconds: u32) {
        if seconds == 0 {
            return;
        }
        let at = sent_ms.saturating_add(i64::from(seconds) * 1000);
        if let Err(e) = self.store.set_expiry(chat, id, at).await {
            warn!("cannot store when a WhatsApp message disappears: {e}");
        }
        self.note_timer(chat, seconds, sent_ms).await;
    }

    /// `chat`'s timer was set to `seconds` at `at_ms`.
    pub(super) async fn note_timer(&self, chat: &str, seconds: u32, at_ms: i64) {
        if let Err(e) = self.store.set_chat_timer(chat, seconds, at_ms).await {
            warn!("cannot store a WhatsApp chat's timer: {e}");
        }
    }

    /// `chat`'s timer in seconds (0: off or unknown).
    pub(crate) async fn chat_timer_seconds(&self, chat: &str) -> u32 {
        match self.store.chat_timer(chat).await {
            Ok(timer) => timer.map_or(0, |(seconds, _)| seconds),
            Err(e) => {
                warn!("cannot read a WhatsApp chat's timer: {e}");
                0
            }
        }
    }

    /// Sets the timer of direct chat `chat` for both people (0: off).
    pub(crate) async fn set_direct_timer(&self, chat: &str, seconds: u32) -> Result<(), CoreError> {
        let to = self.wire_chat(chat).await?;
        self.client()?
            .set_chat_disappearing_timer(to, seconds)
            .await
            .map_err(|e| CoreError::network(format!("cannot change disappearing messages: {e}")))?;
        self.note_timer(chat, seconds, now_ms()).await;
        Ok(())
    }

    /// The account's timer for new chats (seconds, 0: off), from WhatsApp's server; the last one
    /// known while offline.
    pub async fn default_timer(&self) -> Result<u32, CoreError> {
        match self.fetch_default_timer().await {
            Ok(seconds) => {
                self.keep_default_timer(seconds).await;
                Ok(seconds)
            }
            Err(e) => match self.store.meta(META_DEFAULT_TIMER).await? {
                Some(stored) => Ok(stored.parse().unwrap_or(0)),
                None => Err(e),
            },
        }
    }

    async fn keep_default_timer(&self, seconds: u32) {
        let kept = self.store.set_meta(META_DEFAULT_TIMER, seconds.to_string());
        if let Err(e) = kept.await {
            warn!("cannot store WhatsApp state: {e}");
        }
    }

    async fn fetch_default_timer(&self) -> Result<u32, CoreError> {
        let client = self.client()?;
        let own = client
            .pn()
            .ok_or_else(|| CoreError::network("WhatsApp isn't connected yet"))?;
        let query = UsyncQuery::new(
            UsyncMode::Query,
            UsyncContext::Interactive,
            vec![UsyncProtocol::DisappearingMode],
            vec![UsyncUser::from_jid(own.to_non_ad())],
        )
        .map_err(|e| CoreError::invalid_argument(e.to_string()))?;
        let response = client
            .query_usync(query)
            .await
            .map_err(|e| CoreError::network(format!("cannot read the default timer: {e}")))?;
        Ok(response
            .users
            .iter()
            .find_map(
                |user| match user.protocol(UsyncProtocolKind::DisappearingMode) {
                    Some(UsyncProtocolResult::DisappearingMode(outcome)) => {
                        outcome.value().map(|mode| mode.duration_seconds)
                    }
                    _ => None,
                },
            )
            .unwrap_or(0))
    }

    /// Sets the account's timer for new chats (0: off).
    pub async fn set_default_timer(&self, seconds: u32) -> Result<(), CoreError> {
        self.client()?
            .set_default_disappearing_mode(seconds)
            .await
            .map_err(|e| CoreError::network(format!("cannot change the default timer: {e}")))?;
        self.store
            .set_meta(META_DEFAULT_TIMER, seconds.to_string())
            .await
    }

    /// Reads the default timer again (after connecting), for new chats. Returns whether WhatsApp
    /// said what it is.
    pub(super) async fn refresh_default_timer(&self) -> bool {
        match self.fetch_default_timer().await {
            Ok(seconds) => {
                self.keep_default_timer(seconds).await;
                true
            }
            Err(e) => {
                warn!("cannot read WhatsApp's default timer: {e}");
                false
            }
        }
    }
}

/// Deletes messages whose time is up, now and whenever the next one is due.
pub(super) async fn sweep_expired(store: MessageStore) {
    loop {
        let now = now_ms();
        let next = match store.delete_expired(now).await {
            Ok(next) => next,
            Err(e) => {
                warn!("cannot delete disappearing WhatsApp messages: {e}");
                None
            }
        };
        let wait = next.map_or(SWEEP_EVERY, |at| {
            let ms = u64::try_from(at.saturating_sub(now)).unwrap_or(0);
            Duration::from_millis(ms).clamp(Duration::from_secs(1), SWEEP_EVERY)
        });
        tokio::time::sleep(wait).await;
    }
}
