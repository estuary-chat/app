//! What the user does to chats and messages on the phone (or another linked device), done here
//! too: starring a message, deleting one for themselves, clearing or deleting a chat. And
//! clearing or deleting a chat from Estuary, synced to the phone. The deleting ones only with
//! [`set_sync_deletes`] on.

use std::sync::atomic::{AtomicBool, Ordering};

use whatsapp_rust::{
    Jid,
    types::events::{ClearChatUpdate, DeleteChatUpdate, DeleteMessageForMeUpdate, StarUpdate},
};

use super::{WhatsAppNetwork, mentions};
use estuary_base::{
    api::types::{ChatRef, NetworkKind, StarredMessage},
    error::CoreError,
    networks::StarChange,
};
use tracing::{info, warn};

/// Whether clearing and deleting go between Estuary and the phone.
static SYNC_DELETES: AtomicBool = AtomicBool::new(false);

/// Whether chats cleared or deleted, and messages deleted for the user, on the phone are here
/// too, and Estuary may clear or delete chats on the phone (Preferences; the same for every
/// account). Off by default while Estuary is in testing: a mistake there deletes messages.
/// Changes the phone makes while it's off aren't applied later.
pub fn set_sync_deletes(on: bool) {
    SYNC_DELETES.store(on, Ordering::Relaxed);
}

fn syncing_deletes() -> bool {
    SYNC_DELETES.load(Ordering::Relaxed)
}

impl WhatsAppNetwork {
    /// A message starred or unstarred on the phone: Estuary's starred messages follow, for the
    /// messages it has.
    pub(crate) async fn on_star_update(&self, update: &StarUpdate) {
        let chat = match self.chat_id_of(&update.chat_jid).await {
            Ok(chat) => chat,
            Err(e) => {
                warn!("cannot place a WhatsApp star: {e}");
                return;
            }
        };
        let id = update.message_id.clone();
        let change = if update.action.starred.unwrap_or(false) {
            match self.starred_copy(&chat, &id, update.from_me).await {
                Ok(Some(message)) => StarChange::Starred(Box::new(message)),
                // Not here (older than what was synced): nothing to star.
                Ok(None) => return,
                Err(e) => {
                    warn!("cannot read a message starred on the phone: {e}");
                    return;
                }
            }
        } else {
            StarChange::Unstarred {
                chat_id: chat,
                event_id: id,
            }
        };
        let _ = self.star_changes.send(change);
    }

    /// What Estuary keeps of a starred message (see `StarredMessage`); `None` if it isn't here.
    async fn starred_copy(
        &self,
        chat: &str,
        id: &str,
        from_me: bool,
    ) -> Result<Option<StarredMessage>, CoreError> {
        let Some((body, timestamp_ms, sender)) = self.store.message_body(chat, id).await? else {
            return Ok(None);
        };
        let names = mentions::names_for(&self.store, mentions::wanted([&body])).await;
        let chat_name = match self.store.chat(chat).await? {
            Some(row) => row.name,
            None => None,
        };
        Ok(Some(StarredMessage {
            chat: ChatRef {
                account_id: self.handle.id().to_string(),
                network: NetworkKind::WhatsApp,
                id: chat.to_owned(),
            },
            chat_name,
            event_id: id.to_owned(),
            sender_name: if from_me {
                None
            } else {
                self.store.contact_name(&sender).await.ok().flatten()
            },
            is_own: from_me,
            timestamp_ms: u64::try_from(timestamp_ms).unwrap_or(0),
            body: mentions::shown_body(&body, Some((chat, id)), &names),
        }))
    }

    /// A message deleted for the user on the phone: gone here too.
    pub(crate) async fn on_delete_for_me_update(&self, update: &DeleteMessageForMeUpdate) {
        if !syncing_deletes() {
            info!("kept a message deleted for the user on the phone (syncing deletions is off)");
            return;
        }
        let result = match self.chat_id_of(&update.chat_jid).await {
            Ok(chat) => self.store.delete_message(&chat, &update.message_id).await,
            Err(e) => Err(e),
        };
        if let Err(e) = result {
            warn!("cannot delete a message deleted on the phone: {e}");
        }
    }

    /// A chat cleared on the phone: its messages up to then go here too.
    pub(crate) async fn on_clear_chat_update(&self, update: &ClearChatUpdate) {
        let upto = range_end(
            update.action.message_range.as_option(),
            update.timestamp.as_millis(),
        );
        self.apply_clear(&update.jid, upto, false).await;
    }

    /// A chat deleted on the phone: its messages up to then go here too, and the chat.
    pub(crate) async fn on_delete_chat_update(&self, update: &DeleteChatUpdate) {
        let upto = range_end(
            update.action.message_range.as_option(),
            update.timestamp.as_millis(),
        );
        self.apply_clear(&update.jid, upto, true).await;
    }

    async fn apply_clear(&self, jid: &Jid, upto_ms: i64, forget: bool) {
        if !syncing_deletes() {
            info!(deleted = forget, "kept a chat cleared on the phone (syncing deletions is off)");
            return;
        }
        let result = match self.chat_id_of(jid).await {
            Ok(chat) => self.store.clear_chat(&chat, upto_ms, forget).await,
            Err(e) => Err(e),
        };
        match result {
            Ok(true) => info!(deleted = forget, "applied a chat cleared on the phone"),
            Ok(false) => {}
            Err(e) => warn!("cannot clear a chat cleared on the phone: {e}"),
        }
    }

    /// Asks the phone to send all of the account's history again (WhatsApp's on-demand full
    /// history sync, new in whatsapp-rust 0.9): it arrives like the history sent when linking,
    /// over minutes, and fills in what's missing here. The phone decides whether it can.
    pub async fn request_full_history_impl(&self) -> Result<(), CoreError> {
        let id = self
            .client()?
            .request_full_history_sync(None, None)
            .await
            .map_err(|e| CoreError::network(format!("cannot ask the phone for the history: {e}")))?;
        info!(request = %id, "asked the phone for the full WhatsApp history");
        Ok(())
    }

    /// The phone's answer to [`Self::request_full_history_impl`] (logged; the history itself
    /// comes as history syncs).
    pub(crate) fn on_full_history_answer(
        &self,
        answer: &whatsapp_rust::types::events::FullHistorySyncOnDemandResponse,
    ) {
        info!(code = ?answer.response_code, "the phone answered the full WhatsApp history request");
    }

    /// Mutes the chat until `until_ms` (Unix ms), or (`None`) until unmuted, here and on the
    /// phone.
    pub(crate) async fn mute_until(&self, chat: &str, until_ms: Option<i64>) -> Result<(), CoreError> {
        let jid = self.wire_chat(chat).await?;
        let client = self.client()?;
        let actions = client.chat_actions();
        let result = match until_ms {
            Some(until) => actions.mute_chat_until(&jid, until).await,
            None => actions.mute_chat(&jid).await,
        };
        result.map_err(|e| CoreError::network(format!("cannot change notifications: {e}")))?;
        self.store.set_muted(chat, Some(until_ms.unwrap_or(-1))).await
    }

    /// Clears the chat (keeping starred messages on the phone, as its default does), or deletes
    /// it, here and on the phone.
    pub(crate) async fn clear_chat_impl(&self, chat: &str, delete_chat: bool) -> Result<(), CoreError> {
        if !syncing_deletes() {
            return Err(CoreError::unsupported(
                "clearing and deleting WhatsApp chats is off (Settings › Preferences)",
            ));
        }
        let jid: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        let now = chrono::Utc::now().timestamp_millis();
        let last = self.store.last_message_ms(chat).await?.unwrap_or(now);
        // The messages it covers: everything up to the newest one here, so the phone deletes the
        // same (a message newer than that stays, on both).
        let range =
            whatsapp_rust::message_range(last.div_euclid(1000), None, []);
        let client = self.client()?;
        let actions = client.chat_actions();
        let result = if delete_chat {
            actions.delete_chat(&jid, true, Some(range)).await
        } else {
            let options = whatsapp_rust::ClearChatOptions::default()
                .with_media(whatsapp_rust::MediaDeletion::Delete);
            actions
                .clear_chat_with_options(&jid, options, Some(range))
                .await
        };
        result.map_err(|e| CoreError::network(format!("cannot clear the chat on the phone: {e}")))?;
        self.store.clear_chat(chat, last, delete_chat).await.map(drop)
    }
}

/// The last message a clear or delete covers (Unix ms): its message range's, else (an action
/// without one) everything until it was done, `done_ms`.
fn range_end(
    range: Option<&whatsapp_rust::waproto::whatsapp::sync_action_value::SyncActionMessageRange>,
    done_ms: i64,
) -> i64 {
    range
        .and_then(|range| range.last_message_timestamp)
        .filter(|seconds| *seconds > 0)
        .map_or(done_ms, |seconds| seconds.saturating_mul(1000))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_clear_covers_its_range_or_everything_until_then() {
        let mut range =
            whatsapp_rust::waproto::whatsapp::sync_action_value::SyncActionMessageRange::default();
        assert_eq!(range_end(None, 5_000), 5_000);
        assert_eq!(range_end(Some(&range), 5_000), 5_000);
        range.last_message_timestamp = Some(3);
        assert_eq!(range_end(Some(&range), 5_000), 3_000);
    }
}
