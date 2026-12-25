//! Our messages on their way out, and deleting one that is stuck being sent.
//!
//! Every send stores its message first (the bubble shows at once, as being sent), registers it
//! here with [`WhatsAppNetwork::start_send`], and sends it through [`WhatsAppNetwork::send_out`]
//! (or reports an earlier failure, like an upload's, with [`WhatsAppNetwork::finish_send`]).
//!
//! The user can delete such a message while it is being sent
//! ([`WhatsAppNetwork::discard_send`], the app's "discard" for failed messages too). It
//! disappears at once. If it hasn't gone out yet (a file still uploading, a link preview still
//! loading) it never does; if it is already on its way and arrives, it is deleted for everyone
//! right after, the same way as "delete for everyone". That deletion is kept in the store until
//! it reaches WhatsApp, so being offline or the app stopping doesn't lose it: it is retried after
//! every connect ([`WhatsAppNetwork::revoke_pending`]).
//!
//! A message whose send was cut short by the app stopping stays "being sent" in the store, with
//! nothing sending it any more. When the store opens, such messages are marked failed
//! ([`INTERRUPTED`]): the user can retry (with the same id, so nobody gets it twice) or discard.

use std::collections::HashMap;
use std::sync::Mutex as StdMutex;

use tracing::warn;
use whatsapp_rust::{
    Jid,
    prelude::{SendOptions, wa},
};

use super::{WhatsAppNetwork, locked, messages::Status};
use estuary_base::error::CoreError;

/// Why a message left "being sent" by an earlier run of the app failed.
pub(crate) const INTERRUPTED: &str = "Not sent: Estuary stopped while sending it";

/// WhatsApp lets senders delete a message for everyone for about two and a half days; a deletion
/// still waiting after this long is given up.
const REVOKE_WINDOW_MS: i64 = 60 * 60 * 60 * 1000;

/// Our messages being sent right now, by `(chat, id)`: `true` once the user deleted one.
pub(crate) type Sending = StdMutex<HashMap<(String, String), bool>>;

/// One of our messages being sent, from [`WhatsAppNetwork::start_send`]. Dropping it (an error
/// returned early) forgets the send; the message then counts as not sent.
pub(crate) struct Outgoing<'a> {
    sending: &'a Sending,
    key: (String, String),
}

impl Outgoing<'_> {
    /// The user deleted the message since it was registered.
    fn deleted(&self) -> bool {
        locked(self.sending).get(&self.key).copied().unwrap_or(false)
    }

    /// Ends the send; whether the user deleted the message meanwhile.
    fn finish(self) -> bool {
        locked(self.sending).remove(&self.key).unwrap_or(false)
    }
}

impl Drop for Outgoing<'_> {
    fn drop(&mut self) {
        locked(self.sending).remove(&self.key);
    }
}

impl WhatsAppNetwork {
    /// Registers our message `id` of `chat`, just stored as being sent.
    pub(crate) fn start_send(&self, chat: &str, id: &str) -> Outgoing<'_> {
        let key = (chat.to_owned(), id.to_owned());
        locked(&self.sending).insert(key.clone(), false);
        Outgoing {
            sending: &self.sending,
            key,
        }
    }

    /// Sends `message` to `to` (our message `outgoing`, stored as being sent) and records how it
    /// went. `what` names it in an error ("message", "file").
    pub(crate) async fn send_out(
        &self,
        outgoing: Outgoing<'_>,
        to: &Jid,
        message: wa::Message,
        options: SendOptions,
        what: &str,
    ) -> Result<(), CoreError> {
        let (chat, id) = outgoing.key.clone();
        if outgoing.deleted() {
            // Deleted before it went out: it never does.
            drop(outgoing);
            return self.forget_revoke(&chat, &id).await;
        }
        let sent = self
            .put_on_wire(to, (&chat, &id), message, options)
            .await;
        if sent.is_ok() {
            // Writing in a chat reads it: what that owes goes out too.
            self.send_receipts_later();
        }
        self.finish_send(outgoing, sent, what).await
    }

    /// Sends our stored message `(chat, id)`: `message`, or what it goes out as (see `comments`).
    /// The error is why not, as the message keeps it.
    async fn put_on_wire(
        &self,
        to: &Jid,
        stored: (&str, &str),
        message: wa::Message,
        options: SendOptions,
    ) -> Result<(), String> {
        let client = self.client().map_err(|e| e.to_string())?;
        let (message, options) = self
            .as_sent(&client, to, stored, message, options)
            .await
            .map_err(|e| e.to_string())?;
        client
            .send(whatsapp_rust::SendRequest::new(to, message).with_options(options))
            .await
            .map(drop)
            .map_err(|e| e.to_string())
    }

    /// Records the outcome of sending our message `outgoing`: sent, or why not.
    pub(crate) async fn finish_send(
        &self,
        outgoing: Outgoing<'_>,
        sent: Result<(), String>,
        what: &str,
    ) -> Result<(), CoreError> {
        let (chat, id) = outgoing.key.clone();
        // The status before the send stops counting as in flight: a deletion until then sees it
        // in flight (and is handled below), one after sees its final status.
        let recorded = match &sent {
            Ok(()) => self.store.set_status(&chat, &id, Status::Sent, None).await,
            Err(error) => {
                self.store
                    .set_status(&chat, &id, Status::Failed, Some(error.clone()))
                    .await
            }
        };
        if outgoing.finish() {
            // Deleted on its way: gone from everyone's chat too if it arrived.
            return match sent {
                Ok(()) => {
                    self.unsend(&chat, &id).await;
                    Ok(())
                }
                Err(_) => self.forget_revoke(&chat, &id).await,
            };
        }
        recorded?;
        sent.map_err(|e| CoreError::network(format!("{what} not sent: {e}")))
    }

    /// Deletes our message `id` of `chat` that failed or is still being sent (see the module
    /// documentation): at once here, and for everyone if it went out or still goes out.
    pub(crate) async fn discard_send(&self, chat: &str, id: &str) -> Result<(), CoreError> {
        let key = (chat.to_owned(), id.to_owned());
        if locked(&self.sending).contains_key(&key) {
            // It may still go out. Kept before the send can see the deletion, so the send's end
            // (or the next run of the app, should this one stop first) finds it.
            let now = chrono::Utc::now().timestamp_millis();
            self.store.add_pending_revoke(chat, id, now).await?;
            let in_flight = match locked(&self.sending).get_mut(&key) {
                Some(deleted) => {
                    *deleted = true;
                    true
                }
                None => false,
            };
            if in_flight {
                return self.store.delete_message(chat, id).await;
            }
            // The send ended meanwhile: its status says how.
            self.forget_revoke(chat, id).await?;
        }
        if matches!(
            self.store.own_status(chat, id).await?,
            Some(Status::Sent | Status::Delivered | Status::Read)
        ) {
            self.unsend_now_or_later(chat, id).await?;
        }
        self.store.delete_message(chat, id).await
    }

    /// Deletes for everyone, now or after the next connect, our message `id` of `chat` that went
    /// out although the user had deleted it (see [`Self::discard_send`]).
    async fn unsend_now_or_later(&self, chat: &str, id: &str) -> Result<(), CoreError> {
        let now = chrono::Utc::now().timestamp_millis();
        self.store.add_pending_revoke(chat, id, now).await?;
        self.unsend(chat, id).await;
        Ok(())
    }

    /// Sends the deletion kept for our message `id` of `chat`; keeps it for after the next
    /// connect if WhatsApp can't be reached.
    async fn unsend(&self, chat: &str, id: &str) {
        match self.revoke_on_wire(chat, id).await {
            Ok(()) => {
                if let Err(e) = self.forget_revoke(chat, id).await {
                    warn!("cannot forget a sent WhatsApp deletion: {e}");
                }
            }
            Err(e) => warn!("cannot delete a WhatsApp message yet, retrying later: {e}"),
        }
    }

    async fn forget_revoke(&self, chat: &str, id: &str) -> Result<(), CoreError> {
        self.store.remove_pending_revoke(chat, id).await
    }

    /// Sends the deletions still waiting (see the module documentation). After a connect.
    pub(crate) async fn revoke_pending(&self) {
        let pending = match self.store.pending_revokes().await {
            Ok(pending) => pending,
            Err(e) => {
                warn!("cannot read the WhatsApp deletions to send: {e}");
                return;
            }
        };
        let now = chrono::Utc::now().timestamp_millis();
        for (chat, id, at_ms) in pending {
            if now - at_ms > REVOKE_WINDOW_MS {
                warn!("giving up deleting a WhatsApp message for everyone: too late");
                let _ = self.forget_revoke(&chat, &id).await;
                continue;
            }
            match self.revoke_on_wire(&chat, &id).await {
                Ok(()) => {
                    let _ = self.forget_revoke(&chat, &id).await;
                }
                Err(e) => {
                    // Offline again, most likely: the next connect retries.
                    warn!("cannot delete a WhatsApp message yet, retrying later: {e}");
                    return;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_send_ends_once_and_reports_deletion() {
        let sending = Sending::default();
        let key = ("chat".to_owned(), "id".to_owned());
        let outgoing = Outgoing {
            sending: &sending,
            key: key.clone(),
        };
        locked(&sending).insert(key.clone(), false);
        assert!(!outgoing.deleted());
        *locked(&sending).get_mut(&key).unwrap() = true;
        assert!(outgoing.deleted());
        assert!(outgoing.finish());
        assert!(locked(&sending).is_empty());

        // Dropped early (an error): forgotten, so a deletion then sees it as not in flight.
        locked(&sending).insert(key.clone(), false);
        drop(Outgoing {
            sending: &sending,
            key,
        });
        assert!(locked(&sending).is_empty());
    }
}
