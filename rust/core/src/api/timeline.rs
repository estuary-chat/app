use std::sync::Arc;

use futures_util::StreamExt;

use super::{
    TaskHandle,
    types::{
        CuteEvent, EditVersion, FormattedText, MediaUpload, Member, Mention, PinnedListener,
        PinnedMessage, PresenceListener, TimelineListener, TypingActivityListener,
        TypingListener,
    },
};
use crate::{error::CoreError, networks::NetworkTimeline, runtime};

/// Events loaded per backward pagination.
const PAGINATION_EVENTS: u16 = 30;

/// An open chat timeline. Close it (Kotlin `close()`) when the chat screen goes away.
#[derive(uniffi::Object)]
pub struct ChatTimeline {
    /// Also used by the API's other modules (e.g. `chat_info`).
    pub(super) inner: Arc<dyn NetworkTimeline>,
    /// `(account, chat)`: the chat its files are noted under (see `storage`).
    chat: (String, String),
}

impl ChatTimeline {
    pub(crate) fn new(inner: Arc<dyn NetworkTimeline>, chat: &super::types::ChatRef) -> Arc<Self> {
        Arc::new(Self {
            inner,
            chat: (chat.account_id.clone(), chat.id.clone()),
        })
    }
}

#[uniffi::export]
impl ChatTimeline {
    /// Streams the items: first a `Reset` with the current items, then incremental diffs.
    pub fn subscribe(&self, listener: Arc<dyn TimelineListener>) -> Arc<TaskHandle> {
        let inner = self.inner.clone();
        let (account, chat) = self.chat.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut updates = inner.subscribe().await;
            while let Some(diffs) = updates.next().await {
                super::storage::note_media(&account, &chat, &diffs);
                listener.on_diffs(diffs);
            }
        }))
    }

    /// Loads older messages. Returns `true` once the start of the chat has been reached.
    pub async fn paginate_backwards(&self) -> Result<bool, CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.paginate_backwards(PAGINATION_EVENTS).await }).await
    }

    /// Sends a message (Markdown on Matrix). `mentions` are the people tagged in it. It appears
    /// immediately as a local echo.
    pub async fn send_text(&self, body: String, mentions: Vec<Mention>) -> Result<(), CoreError> {
        if body.trim().is_empty() {
            return Err(CoreError::invalid_argument("message is empty"));
        }
        let inner = self.inner.clone();
        runtime::run(async move { inner.send_text(body, mentions).await }).await
    }

    /// Sends a reply to the event `in_reply_to`, which quotes it.
    pub async fn send_reply(
        &self,
        body: String,
        in_reply_to: String,
        mentions: Vec<Mention>,
    ) -> Result<(), CoreError> {
        if body.trim().is_empty() {
            return Err(CoreError::invalid_argument("message is empty"));
        }
        let inner = self.inner.clone();
        runtime::run(async move { inner.send_reply(body, &in_reply_to, mentions).await }).await
    }

    /// Sends a message as the composer wrote it (see `FormattedText`): with its formatting as
    /// HTML (Matrix), as an action (`/me`), and as a reply to `in_reply_to` if given. It appears
    /// immediately as a local echo.
    pub async fn send_formatted(
        &self,
        text: FormattedText,
        in_reply_to: Option<String>,
        mentions: Vec<Mention>,
    ) -> Result<(), CoreError> {
        check_not_empty(&text)?;
        let inner = self.inner.clone();
        runtime::run(async move {
            inner
                .send_formatted(text, in_reply_to.as_deref(), mentions)
                .await
        })
        .await
    }

    /// Replaces the text of the user's message `event_id` with `text` (see `send_formatted`).
    pub async fn edit_formatted(
        &self,
        event_id: String,
        text: FormattedText,
        mentions: Vec<Mention>,
    ) -> Result<(), CoreError> {
        check_not_empty(&text)?;
        let inner = self.inner.clone();
        runtime::run(async move { inner.edit_formatted(&event_id, text, mentions).await }).await
    }

    /// "Reply privately" (see `send_private_reply`) with `text` as the composer wrote it.
    pub async fn send_private_reply_formatted(
        &self,
        text: FormattedText,
        mentions: Vec<Mention>,
        from_chat: String,
        event_id: String,
    ) -> Result<(), CoreError> {
        check_not_empty(&text)?;
        let inner = self.inner.clone();
        runtime::run(async move {
            inner
                .send_private_reply_formatted(text, mentions, from_chat, event_id)
                .await
        })
        .await
    }

    /// Sends one of FluffyChat's cute events (`/hug`, `/googly`, `/cuddle`; Matrix).
    pub async fn send_cute_event(&self, event: CuteEvent) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.send_cute_event(event).await }).await
    }

    /// Sends a message whose sending failed again.
    pub async fn retry_send(&self, local_id: String) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.retry_send(&local_id).await }).await
    }

    /// Removes a message whose sending failed.
    pub async fn discard_send(&self, local_id: String) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.discard_send(&local_id).await }).await
    }

    /// Pins or unpins a message for everyone in the chat.
    /// Pins a message for `seconds` (WhatsApp: 86400, 604800 or 2592000), or (`None`) until
    /// unpinned. Other networks pin until unpinned.
    pub async fn pin_for(&self, event_id: String, seconds: Option<u64>) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.pin_for(&event_id, seconds).await }).await
    }

    pub async fn pin(&self, event_id: String, pinned: bool) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.pin(&event_id, pinned).await }).await
    }

    /// The pinned messages.
    pub async fn pinned(&self) -> Result<Vec<PinnedMessage>, CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.pinned().await }).await
    }

    /// Streams the pinned messages, oldest pin first: the current ones, then the whole list
    /// again whenever it changes. Matrix follows changes live (pins made in other apps or by
    /// other people, edits and deletions of pinned messages, and `pin` here). Other networks send
    /// the list once: read it again with `pinned` after `pin`.
    pub fn subscribe_pinned(&self, listener: Arc<dyn PinnedListener>) -> Arc<TaskHandle> {
        let inner = self.inner.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            match inner.pinned_updates() {
                Some(mut updates) => {
                    while let Some(pinned) = updates.next().await {
                        listener.on_pinned(pinned);
                    }
                }
                None => match inner.pinned().await {
                    Ok(pinned) => listener.on_pinned(pinned),
                    Err(e) => tracing::debug!("cannot load the pinned messages: {e}"),
                },
            }
        }))
    }

    /// The message's source (JSON), for "view source".
    pub async fn event_source(&self, event_id: String) -> Result<String, CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.event_source(&event_id).await }).await
    }

    /// All versions of an edited message, oldest first.
    pub async fn edit_history(&self, event_id: String) -> Result<Vec<EditVersion>, CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.edit_history(&event_id).await }).await
    }

    /// Members matching `query` (name or id), for mentions; at most `limit`.
    pub async fn members(&self, query: String, limit: u32) -> Result<Vec<Member>, CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.members(&query, limit as usize).await }).await
    }

    pub async fn mark_as_read(&self) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.mark_as_read().await }).await
    }

    /// Votes in poll `poll_id` for `answers` (ids from `PollAnswer`); replaces an earlier vote.
    pub async fn vote(&self, poll_id: String, answers: Vec<String>) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.vote(&poll_id, answers).await }).await
    }

    /// Ends the user's poll (see `PollInfo::can_end`).
    pub async fn end_poll(&self, poll_id: String) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.end_poll(&poll_id).await }).await
    }

    /// Adds `answer` to poll `poll_id`, where everyone may (see `PollInfo::can_add_answer`).
    pub async fn add_poll_answer(&self, poll_id: String, answer: String) -> Result<(), CoreError> {
        let answer = answer.trim().to_owned();
        if answer.is_empty() {
            return Err(CoreError::invalid_argument("the answer is empty"));
        }
        let inner = self.inner.clone();
        runtime::run(async move { inner.add_poll_answer(&poll_id, answer).await }).await
    }

    /// Sets up an event in the chat (WhatsApp): a name and a start are needed.
    pub async fn send_event(&self, event: super::types::NewEvent) -> Result<(), CoreError> {
        let mut event = event;
        event.name = event.name.trim().to_owned();
        if event.name.is_empty() {
            return Err(CoreError::invalid_argument("the event needs a name"));
        }
        if event.ends_at_ms.is_some_and(|end| end < event.starts_at_ms) {
            return Err(CoreError::invalid_argument("the event ends before it starts"));
        }
        let trimmed = |text: Option<String>| text.map(|t| t.trim().to_owned()).filter(|t| !t.is_empty());
        event.description = trimmed(event.description);
        event.place = trimmed(event.place);
        event.join_link = trimmed(event.join_link);
        let inner = self.inner.clone();
        runtime::run(async move { inner.send_event(event).await }).await
    }

    /// Answers event `event_id`: going, maybe, or not.
    pub async fn respond_to_event(
        &self,
        event_id: String,
        response: super::types::EventResponse,
    ) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.respond_to_event(&event_id, response).await }).await
    }

    /// Starts a poll with 2 to 12 answers. WhatsApp only: `allow_add_answers`, everyone in the
    /// chat may add answers; `ends_at_ms`, voting closes then (Unix ms, in the future);
    /// `anonymous`, voters' names are hidden; `correct_answer`, a quiz with this right answer.
    #[allow(clippy::too_many_arguments)]
    pub async fn send_poll(
        &self,
        question: String,
        answers: Vec<String>,
        max_selections: u32,
        disclosed: bool,
        allow_add_answers: bool,
        ends_at_ms: Option<u64>,
        anonymous: bool,
        correct_answer: Option<String>,
    ) -> Result<(), CoreError> {
        let answers: Vec<String> = answers
            .into_iter()
            .map(|a| a.trim().to_owned())
            .filter(|a| !a.is_empty())
            .collect();
        if question.trim().is_empty() || !(2..=12).contains(&answers.len()) {
            return Err(CoreError::invalid_argument(
                "a poll needs a question and 2 to 12 answers",
            ));
        }
        let correct_answer = correct_answer.map(|a| a.trim().to_owned());
        if correct_answer.as_ref().is_some_and(|a| !answers.contains(a)) {
            return Err(CoreError::invalid_argument("the quiz's right answer isn't one of its answers"));
        }
        // A quiz has one answer per person.
        let max = if correct_answer.is_some() {
            1
        } else {
            max_selections.clamp(1, u32::try_from(answers.len()).unwrap_or(1))
        };
        let inner = self.inner.clone();
        runtime::run(async move {
            inner
                .send_poll(
                    question.trim().to_owned(),
                    answers,
                    max,
                    disclosed,
                    allow_add_answers,
                    ends_at_ms,
                    anonymous,
                    correct_answer,
                )
                .await
        })
        .await
    }

    /// Shares a place (`description`: its name or address, if any).
    pub async fn send_location(
        &self,
        latitude: f64,
        longitude: f64,
        description: Option<String>,
    ) -> Result<(), CoreError> {
        if !(-90.0..=90.0).contains(&latitude) || !(-180.0..=180.0).contains(&longitude) {
            return Err(CoreError::invalid_argument("not a place on Earth"));
        }
        let description = description
            .map(|d| d.trim().to_owned())
            .filter(|d| !d.is_empty());
        let inner = self.inner.clone();
        runtime::run(async move { inner.send_location(latitude, longitude, description).await })
            .await
    }

    /// Replies here (a direct chat) to message `event_id` of group `from_chat`: "Reply
    /// privately" (WhatsApp natively; Matrix in Estuary's format, see the Matrix network).
    pub async fn send_private_reply(
        &self,
        body: String,
        mentions: Vec<Mention>,
        from_chat: String,
        event_id: String,
    ) -> Result<(), CoreError> {
        let body = body.trim().to_owned();
        if body.is_empty() {
            return Err(CoreError::invalid_argument("nothing to send"));
        }
        let inner = self.inner.clone();
        runtime::run(async move {
            inner
                .send_private_reply(body, mentions, from_chat, event_id)
                .await
        })
        .await
    }

    /// Image packs usable here (Matrix custom stickers and emoji).
    pub async fn image_packs(&self) -> Result<Vec<super::types::ImagePack>, CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.image_packs().await }).await
    }

    /// Sends a sticker from an image pack.
    pub async fn send_sticker(&self, image: super::types::PackImage) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.send_sticker(image).await }).await
    }

    /// Shares a contact: `name` and their `phones`.
    pub async fn send_contact(&self, name: String, phones: Vec<String>) -> Result<(), CoreError> {
        let phones: Vec<String> = phones
            .into_iter()
            .map(|p| p.trim().to_owned())
            .filter(|p| !p.is_empty())
            .collect();
        let name = match name.trim() {
            "" => phones
                .first()
                .cloned()
                .ok_or_else(|| CoreError::invalid_argument("a contact needs a name or a number"))?,
            name => name.to_owned(),
        };
        let vcard = crate::vcard::build(&name, &phones);
        let inner = self.inner.clone();
        runtime::run(async move { inner.send_contact(name, vcard).await }).await
    }

    /// Sends a file the app prepared. Pictures and videos show at once (as being sent).
    pub async fn send_media(&self, upload: MediaUpload) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.send_media(upload).await }).await
    }

    /// Adds the user's reaction `key` (an emoji) to `event_id`, or removes it if it's there.
    pub async fn toggle_reaction(&self, event_id: String, key: String) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.toggle_reaction(&event_id, &key).await }).await
    }

    /// Replaces the text of the user's message `event_id` (see `TimelineEvent::can_edit`).
    pub async fn edit(
        &self,
        event_id: String,
        body: String,
        mentions: Vec<Mention>,
    ) -> Result<(), CoreError> {
        if body.trim().is_empty() {
            return Err(CoreError::invalid_argument("message is empty"));
        }
        let inner = self.inner.clone();
        runtime::run(async move { inner.edit(&event_id, body, mentions).await }).await
    }

    /// Deletes the user's message `event_id` for everyone (see `TimelineEvent::can_delete`).
    pub async fn delete(&self, event_id: String) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.delete(&event_id).await }).await
    }

    /// Tells the others whether the user is typing. Call with `false` when they stop or send.
    pub async fn set_typing(&self, typing: bool) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.set_typing(typing).await }).await
    }

    /// Streams the names of the others typing in this chat.
    pub fn subscribe_typing(&self, listener: Arc<dyn TypingListener>) -> Arc<TaskHandle> {
        let inner = self.inner.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut typing = inner.typing();
            while let Some(names) = typing.next().await {
                listener.on_typing(names);
            }
        }))
    }

    /// Tells the others whether the user is recording a voice message (WhatsApp; elsewhere
    /// nothing). Call with `false` when the recording ends.
    pub async fn set_recording(&self, recording: bool) -> Result<(), CoreError> {
        let inner = self.inner.clone();
        runtime::run(async move { inner.set_recording(recording).await }).await
    }

    /// Like [`Self::subscribe_typing`], telling typing from recording a voice message. Use one
    /// of the two.
    pub fn subscribe_typing_activity(
        &self,
        listener: Arc<dyn TypingActivityListener>,
    ) -> Arc<TaskHandle> {
        let inner = self.inner.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut activity = inner.typing_activity();
            while let Some(activity) = activity.next().await {
                listener.on_typing_activity(activity);
            }
        }))
    }

    /// Direct chats: whether the other person is online or when they last were, on every
    /// change. Networks without presence never call `listener`.
    pub fn subscribe_presence(&self, listener: Arc<dyn PresenceListener>) -> Arc<TaskHandle> {
        let inner = self.inner.clone();
        TaskHandle::new(runtime::handle().spawn(async move {
            let mut presence = inner.presence();
            while let Some(presence) = presence.next().await {
                listener.on_presence(presence);
            }
        }))
    }
}

/// Refuses a message with nothing in it.
fn check_not_empty(text: &FormattedText) -> Result<(), CoreError> {
    let html_empty = text.html.as_deref().is_none_or(|html| html.trim().is_empty());
    if text.body.trim().is_empty() && html_empty {
        return Err(CoreError::invalid_argument("message is empty"));
    }
    Ok(())
}
