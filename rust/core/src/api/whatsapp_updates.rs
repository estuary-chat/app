//! WhatsApp Status and Channels, shown in the Chats list (Settings › WhatsApp › Status /
//! WhatsApp Channels, both off until turned on; see `estuary_whatsapp::set_updates`).
//!
//! Status updates are listed across all WhatsApp accounts ([`EstuaryCore::whatsapp_statuses`],
//! again whenever a [`StatusListener`] is told). Followed channels are chats
//! (`ChatSummary::is_channel`) with a timeline like any other; these add their links, details,
//! following and unfollowing.

use std::sync::Arc;

use futures_util::StreamExt;

use super::types::{
    ChannelDetails, ChatRef, MediaUpload, NetworkKind, StatusAudience, StatusAuthor,
    StatusListener,
};
use super::whatsapp_extra::whatsapp;
use super::{EstuaryCore, task::TaskHandle};
use crate::{error::CoreError, runtime};

#[uniffi::export]
impl EstuaryCore {
    /// Whether WhatsApp's Status and Channels are wanted (all accounts). Call it before `start`
    /// with the saved preference, and whenever it changes. Off, status updates aren't kept and
    /// channels aren't fetched or listed.
    pub fn set_whatsapp_updates(&self, status: bool, channels: bool) {
        let (_, channels_on) = estuary_whatsapp::set_updates(status, channels);
        let networks = self.shared.accounts.subscribe().borrow().clone();
        for network in &networks {
            if let Ok(whatsapp) = whatsapp(network) {
                whatsapp.updates_changed(channels_on);
            }
        }
    }

    /// The status updates of the last day, by author, of every WhatsApp account: each account's
    /// own first, then those with unseen updates, latest first.
    pub async fn whatsapp_statuses(&self) -> Result<Vec<StatusAuthor>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let networks = shared.accounts.subscribe().borrow().clone();
            let mut all = Vec::new();
            for network in &networks {
                if let Ok(whatsapp) = whatsapp(network) {
                    match whatsapp.statuses().await {
                        Ok(authors) => all.extend(authors),
                        Err(e) => tracing::warn!("cannot read WhatsApp status updates: {e}"),
                    }
                }
            }
            // Own updates first (each account's), then unseen ones, latest first.
            let latest = |a: &StatusAuthor| a.updates.last().map_or(0, |u| u.timestamp_ms);
            all.sort_by(|a, b| {
                b.is_own
                    .cmp(&a.is_own)
                    .then(a.all_seen.cmp(&b.all_seen))
                    .then(latest(b).cmp(&latest(a)))
            });
            Ok(all)
        })
        .await
    }

    /// Tells `listener` whenever status updates came, went or were seen (and once at the start).
    pub fn subscribe_whatsapp_statuses(&self, listener: Arc<dyn StatusListener>) -> Arc<TaskHandle> {
        let shared = self.shared.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut list = shared.accounts.subscribe();
            loop {
                let networks = list.borrow_and_update().clone();
                let mut changes = futures_util::stream::select_all(
                    networks
                        .iter()
                        .filter_map(|n| whatsapp(n).ok().map(|w| w.status_changes())),
                );
                listener.on_statuses_changed();
                loop {
                    tokio::select! {
                        changed = list.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                        Some(()) = changes.next() => listener.on_statuses_changed(),
                    }
                }
            }
        }))
    }

    /// The user saw update `id` by `author_id`: it's marked seen, and its author told unless the
    /// user doesn't send read receipts.
    pub async fn whatsapp_mark_status_seen(
        &self,
        account_id: String,
        author_id: String,
        id: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.mark_status_seen(&author_id, &id).await
        })
        .await
    }

    /// Who sees the account's status updates, as set on the phone.
    pub async fn whatsapp_status_audience(
        &self,
        account_id: String,
    ) -> Result<StatusAudience, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.status_audience()
        })
        .await
    }

    /// Posts a text status update: `text` on a `background_argb` background (0xAARRGGBB) in
    /// `font` (WhatsApp's `FontType` numbers, 0–10), to whoever the phone's status privacy names.
    pub async fn whatsapp_post_text_status(
        &self,
        account_id: String,
        text: String,
        background_argb: u32,
        font: i32,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?
                .post_text_status(text, background_argb, font)
                .await
        })
        .await
    }

    /// Posts a photo or video status update (prepared as for a message, with its caption).
    pub async fn whatsapp_post_media_status(
        &self,
        account_id: String,
        upload: MediaUpload,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.post_media_status(upload).await
        })
        .await
    }

    /// Deletes the user's update `id` for everyone who got it.
    pub async fn whatsapp_delete_status(
        &self,
        account_id: String,
        id: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.delete_status(&id).await
        })
        .await
    }

    /// Reacts to update `id` by `author_id` with `emoji` (its author is told).
    pub async fn whatsapp_react_to_status(
        &self,
        account_id: String,
        author_id: String,
        id: String,
        emoji: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?
                .react_to_status(&author_id, &id, &emoji)
                .await
        })
        .await
    }

    /// Answers update `id` by `author_id` with `text`, in the user's chat with them (quoting it).
    pub async fn whatsapp_reply_to_status(
        &self,
        account_id: String,
        author_id: String,
        id: String,
        text: String,
    ) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?
                .reply_to_status(&author_id, &id, text)
                .await
        })
        .await
    }

    /// The channel a link (`https://whatsapp.com/channel/…`) leads to, without following it.
    pub async fn whatsapp_channel_preview(
        &self,
        account_id: String,
        link: String,
    ) -> Result<ChannelDetails, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.channel_preview(&link).await
        })
        .await
    }

    /// A channel's details (followed or not): description, followers, link.
    pub async fn whatsapp_channel_details(
        &self,
        chat: ChatRef,
    ) -> Result<ChannelDetails, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            whatsapp(&network)?.channel_details(&chat.id).await
        })
        .await
    }

    /// Follows channel `channel_id`: it becomes a chat (returned), with its newest posts.
    pub async fn whatsapp_follow_channel(
        &self,
        account_id: String,
        channel_id: String,
    ) -> Result<ChatRef, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&account_id)?;
            whatsapp(&network)?.follow_channel(&channel_id).await?;
            Ok(ChatRef {
                account_id,
                network: NetworkKind::WhatsApp,
                id: channel_id,
            })
        })
        .await
    }

    /// Stops following a channel: its chat goes.
    pub async fn whatsapp_unfollow_channel(&self, chat: ChatRef) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            whatsapp(&network)?.unfollow_channel(&chat.id).await
        })
        .await
    }
}
