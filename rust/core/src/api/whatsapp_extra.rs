//! WhatsApp extras: view-once media, disappearing messages' default timer, whether link
//! previews go out with sent links, WhatsApp links that need a lookup (contact QR codes,
//! business message links, group invites), and people's phone numbers (for calls).
//!
//! Each chat's disappearing-messages timer is part of the chat info (`ChatDetails::
//! disappearing_seconds`, changed with `ChatChange::Disappearing`), for direct chats as for
//! groups.

use std::{path::PathBuf, sync::Arc};

use super::types::{OpenedWhatsAppLink, WhatsAppInvite};
use super::{EstuaryCore, cache_name, write_file};
use crate::{
    error::CoreError,
    networks::{Network, whatsapp::WhatsAppNetwork},
    runtime,
};

pub(super) fn whatsapp(network: &Arc<dyn Network>) -> Result<&WhatsAppNetwork, CoreError> {
    network
        .as_any()
        .downcast_ref::<WhatsAppNetwork>()
        .ok_or_else(|| CoreError::unsupported("only WhatsApp accounts have this"))
}

/// One of the user's WhatsApp messages that WhatsApp holds until its time.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WhatsAppHeldMessage {
    pub id: String,
    /// When it goes out (Unix ms).
    pub at_ms: i64,
    pub text: String,
}

#[uniffi::export]
impl EstuaryCore {
    /// Whether clearing and deleting WhatsApp chats (and messages deleted for the user) go
    /// between Estuary and the phone, both ways. Off until the user turns it on (Preferences);
    /// call it before `start` with the saved preference and when it changes.
    pub fn set_whatsapp_sync_deletes(&self, enabled: bool) {
        estuary_whatsapp::set_sync_deletes(enabled);
    }

    /// Has WhatsApp hold `text` and send it to `chat` at `at_ms` (Unix ms), even while Estuary
    /// is closed (WhatsApp's scheduled messages). Fails where WhatsApp doesn't offer it to the
    /// account yet: Estuary's own scheduling is the other way.
    pub async fn whatsapp_schedule_message(
        &self,
        chat: super::types::ChatRef,
        text: String,
        mentions: Vec<super::types::Mention>,
        at_ms: i64,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            whatsapp(&network)?
                .schedule_text(&chat.id, text, &mentions, at_ms)
                .await
        })
        .await
    }

    /// The user's messages WhatsApp holds in `chat` (scheduled here or on the phone), soonest
    /// first.
    pub async fn whatsapp_held_messages(
        &self,
        chat: super::types::ChatRef,
    ) -> Result<Vec<WhatsAppHeldMessage>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            Ok(whatsapp(&network)?
                .held_messages(&chat.id)
                .await?
                .into_iter()
                .map(|held| WhatsAppHeldMessage {
                    id: held.id,
                    at_ms: held.at_ms,
                    text: held.text,
                })
                .collect())
        })
        .await
    }

    /// Calls off held message `id` of `chat`, here and on the phone.
    pub async fn whatsapp_unschedule(
        &self,
        chat: super::types::ChatRef,
        id: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            whatsapp(&network)?.unschedule(&chat.id, &id).await
        })
        .await
    }
    /// Whether links sent on WhatsApp get a preview of the page (fetched on the device). On by
    /// default; it applies to all accounts until the app sets it again.
    pub fn set_send_link_previews(&self, enabled: bool) {
        crate::og::set_sending_previews(enabled);
    }

    /// The 60-digit security code of the user's chat with `user_id`, in groups of five, to
    /// compare with the one their phone shows ("Verify security code").
    pub async fn whatsapp_security_code(
        &self,
        account_id: String,
        user_id: String,
    ) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.security_code_impl(&user_id).await
        })
        .await
    }

    /// Joins the group that message `event_id` of `chat` invites to (a WhatsApp invite card,
    /// `MessageBody::GroupInvite`) and returns it, to open.
    pub async fn whatsapp_accept_invite(
        &self,
        chat: super::types::ChatRef,
        event_id: String,
    ) -> Result<super::types::ChatSummary, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            whatsapp(&network)?
                .accept_invite_impl(&chat.id, &event_id)
                .await
        })
        .await
    }

    /// Asks the phone of WhatsApp account `account_id` to send all of its history again (it
    /// arrives over the next minutes, while the phone is online). The phone may decline.
    pub async fn whatsapp_request_full_history(&self, account_id: String) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.request_full_history_impl().await
        })
        .await
    }

    /// Saves `user_id` in the user's contacts as `name` (synced to the phone's address book),
    /// or renames them there.
    pub async fn whatsapp_save_contact(
        &self,
        account_id: String,
        user_id: String,
        name: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.save_contact_impl(&user_id, &name).await
        })
        .await
    }

    /// Downloads a view-once photo or video (`MediaInfo::source` of media with `view_once`) for
    /// its one viewing and returns the file's path. Show it, then call
    /// [`Self::whatsapp_close_view_once`] when it is closed: that marks it opened (also for the
    /// sender) and deletes the file. Fails if it was opened already or can't be opened here.
    pub async fn whatsapp_open_view_once(
        &self,
        account_id: String,
        source: String,
    ) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            let bytes = whatsapp(&network)?.open_view_once(&source).await?;
            let (dir, path) = view_once_file(&shared.cache_dir, &account_id, &source);
            write_file(&dir, &path, &bytes).await?;
            Ok(path.to_string_lossy().into_owned())
        })
        .await
    }

    /// The view-once message opened with [`Self::whatsapp_open_view_once`] was seen and closed:
    /// it can't be opened again, its sender learns it was opened, and the file is deleted.
    pub async fn whatsapp_close_view_once(
        &self,
        account_id: String,
        source: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let (_, path) = view_once_file(&shared.cache_dir, &account_id, &source);
            let _ = tokio::fs::remove_file(&path).await;
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.close_view_once(&source).await
        })
        .await
    }

    /// The WhatsApp account's timer for new one-to-one chats, in seconds (0: off; WhatsApp
    /// offers 24 hours, 7 days and 90 days). The last one known while offline.
    pub async fn whatsapp_default_timer(&self, account_id: String) -> Result<u32, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.default_timer().await
        })
        .await
    }

    /// Sets the WhatsApp account's timer for new one-to-one chats (seconds, 0: off). Chats that
    /// exist keep theirs.
    pub async fn set_whatsapp_default_timer(
        &self,
        account_id: String,
        seconds: u32,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.set_default_timer(seconds).await
        })
        .await
    }

    /// Opens the chat a WhatsApp contact QR link (`https://wa.me/qr/<code>`) or business message
    /// link (`https://wa.me/message/<code>`) leads to, made if new, with the message a business
    /// link suggests (for the composer). `start_chat` takes these links too, without the message.
    pub async fn whatsapp_open_link(
        &self,
        account_id: String,
        link: String,
    ) -> Result<OpenedWhatsAppLink, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?
                .open_coded_link(&link)
                .await?
                .ok_or_else(|| CoreError::invalid_argument("not a WhatsApp QR or message link"))
        })
        .await
    }

    /// What a `chat.whatsapp.com` invite link leads to, without joining. Join with `start_chat`.
    pub async fn whatsapp_invite_preview(
        &self,
        account_id: String,
        link: String,
    ) -> Result<WhatsAppInvite, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.invite_preview(&link).await
        })
        .await
    }

    /// The phone number (`+…`) of the WhatsApp person `user_id` (a phone-number or LID JID, e.g.
    /// a direct chat's id), if known. From what's stored; no network.
    pub async fn whatsapp_phone_number(
        &self,
        account_id: String,
        user_id: String,
    ) -> Result<Option<String>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.phone_number(&user_id).await
        })
        .await
    }
}

/// Where a view-once file is kept while it is viewed: `(directory, file)`.
fn view_once_file(
    cache_dir: &std::path::Path,
    account_id: &str,
    source: &str,
) -> (PathBuf, PathBuf) {
    let dir = cache_dir.join("view_once");
    let path = dir.join(cache_name(&format!("{account_id}\u{1f}{source}")));
    (dir, path)
}
