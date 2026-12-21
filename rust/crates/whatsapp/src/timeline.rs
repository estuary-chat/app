//! A WhatsApp chat timeline, read from our message store.
//!
//! The timeline shows a window of the newest messages that grows backwards with pagination. On
//! every store change for the chat the window is rebuilt and diffed against what the UI has.

use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, Mutex, PoisonError, Weak},
};

use async_trait::async_trait;
use chrono::{Local, TimeZone};
use futures_util::{StreamExt, stream::BoxStream};
use tokio::sync::{broadcast::error::RecvError, mpsc, watch};
use whatsapp_rust::Jid;

use super::{
    WhatsAppNetwork,
    mentions::{self, MentionNames},
    messages::{
        MessageRow, MessageStore, PollVoteRow, ReactionRow, ReceiptRow, Status, StoredBody,
    },
    person_label,
};
use estuary_base::{
    api::types::{
        EventContent, MessageBody, PersonPresence, ReactionGroup, Reactor, ReadReceipt,
        ReplyPreview, SendState, TypingActivity,
        StateChange,
        TimelineDiff, TimelineEvent, TimelineItem, TimelineItemContent,
    },
    error::CoreError,
    networks::{NetworkTimeline, diff::diff_items},
    runtime,
};

/// Messages shown when a chat opens.
const INITIAL_MESSAGES: usize = 50;

pub(crate) struct WhatsAppTimeline {
    network: Weak<WhatsAppNetwork>,
    store: MessageStore,
    chat: String,
    is_group: bool,
    /// A WhatsApp channel: posts with WhatsApp's counts, older ones fetched from its server.
    is_channel: bool,
    window: Arc<Mutex<Window>>,
    /// Bumped when the window grows, so subscribers rebuild.
    reload: watch::Sender<u64>,
    /// Groups: the user is an admin, so they may delete others' messages for everyone.
    admin: Arc<std::sync::atomic::AtomicBool>,
}

/// The oldest message shown, `(timestamp, rowid)`, or `None` before anything is loaded.
#[derive(Default)]
struct Window {
    start: Option<(i64, i64)>,
    reached_start: bool,
}

impl WhatsAppTimeline {
    /// Older messages from the phone (on-demand history sync), with whether more may follow.
    /// `None` if the phone can't be asked or sends nothing within a while.
    async fn history_from_phone(
        &self,
        start: (i64, i64),
        count: u16,
    ) -> Option<(Vec<MessageRow>, bool)> {
        const WAIT: std::time::Duration = std::time::Duration::from_secs(20);
        let network = self.network.upgrade()?;
        let mut changes = self.store.changes();
        match network.request_history(&self.chat).await {
            Ok(true) => {}
            Ok(false) => return None,
            Err(e) => {
                tracing::warn!("{e}");
                return None;
            }
        }
        let deadline = tokio::time::Instant::now() + WAIT;
        loop {
            match tokio::time::timeout_at(deadline, changes.recv()).await {
                Ok(Ok(chat)) if *chat == *self.chat => {
                    // History is imported in batches; let this one finish.
                    tokio::time::sleep(std::time::Duration::from_millis(500)).await;
                    let (rows, _) = self
                        .store
                        .page(&self.chat, Some(start), usize::from(count))
                        .await
                        .ok()?;
                    if !rows.is_empty() {
                        // The phone may have more: keep offering to load.
                        return Some((rows, true));
                    }
                }
                Ok(Ok(_) | Err(tokio::sync::broadcast::error::RecvError::Lagged(_))) => {}
                Ok(Err(tokio::sync::broadcast::error::RecvError::Closed)) | Err(_) => return None,
            }
        }
    }

    pub(crate) async fn open(
        network: Weak<WhatsAppNetwork>,
        store: MessageStore,
        chat: &str,
    ) -> Result<Arc<Self>, CoreError> {
        let is_group = chat
            .parse::<Jid>()
            .map(|jid| whatsapp_rust::wacore_binary::JidExt::is_group(&jid))
            .unwrap_or(false);
        let timeline = Arc::new(Self {
            network,
            store,
            chat: chat.to_owned(),
            is_group,
            is_channel: super::channels::is_channel(chat),
            window: Arc::default(),
            reload: watch::channel(0).0,
            admin: Arc::default(),
        });
        // Whether the user is one of the group's admins (from its details, usually known
        // already): then their menu offers to delete anyone's message.
        if is_group && !timeline.is_channel {
            let weak = Arc::downgrade(&timeline);
            runtime::handle().spawn(async move {
                let Some(timeline) = weak.upgrade() else {
                    return;
                };
                let Ok(network) = timeline.network() else {
                    return;
                };
                if network.is_group_admin(&timeline.chat).await {
                    timeline
                        .admin
                        .store(true, std::sync::atomic::Ordering::Relaxed);
                    timeline.reload.send_modify(|n| *n = n.wrapping_add(1));
                }
            });
        }
        Ok(timeline)
    }

    fn network(&self) -> Result<Arc<WhatsAppNetwork>, CoreError> {
        self.network
            .upgrade()
            .ok_or_else(|| CoreError::not_signed_in("this WhatsApp account was removed"))
    }
}

/// Loads the window's messages; loads the newest page first if nothing is loaded yet.
async fn load(
    store: &MessageStore,
    chat: &str,
    window: &Mutex<Window>,
) -> Result<Vec<MessageRow>, CoreError> {
    let start = window.lock().unwrap_or_else(PoisonError::into_inner).start;
    match start {
        Some(start) => store.since(chat, start).await,
        None => {
            let (rows, more) = store.page(chat, None, INITIAL_MESSAGES).await?;
            let mut window = window.lock().unwrap_or_else(PoisonError::into_inner);
            window.start = rows.first().map(|row| (row.timestamp_ms, row.rowid));
            window.reached_start = !more;
            Ok(rows)
        }
    }
}

#[async_trait]
impl NetworkTimeline for WhatsAppTimeline {
    async fn subscribe(&self) -> BoxStream<'static, Vec<TimelineDiff>> {
        let (tx, rx) = mpsc::channel(16);
        let (store, chat, window, is_group) = (
            self.store.clone(),
            self.chat.clone(),
            self.window.clone(),
            self.is_group,
        );
        let admin = self.admin.clone();
        let mut reload = self.reload.subscribe();
        let is_channel = self.is_channel;
        // An open channel: its newest posts are fetched and its counts kept live.
        let live = if is_channel {
            self.network
                .upgrade()
                .map(|network| network.follow_open_channel(&self.chat))
        } else {
            None
        };
        let own = match self.network.upgrade() {
            Some(network) => network.own_id().await.ok(),
            None => None,
        };
        // The user's phone-number and LID user parts: mentions use either.
        let own_users: Vec<String> = self
            .network
            .upgrade()
            .and_then(|network| network.client_opt())
            .map(|client| {
                [client.pn(), client.lid()]
                    .into_iter()
                    .flatten()
                    .map(|jid| jid.user.to_string())
                    .collect()
            })
            .unwrap_or_default();
        let task = runtime::spawn_guarded(async move {
            let mut changes = store.changes();
            let mut items: Vec<TimelineItem> = Vec::new();
            let mut first = true;
            loop {
                match load(&store, &chat, &window).await {
                    Ok(rows) => {
                        // Who read our messages, so the items can say "seen by".
                        let own_ids: Vec<String> = rows
                            .iter()
                            .filter(|r| r.from_me)
                            .map(|r| r.id.clone())
                            .collect();
                        let receipts = if own_ids.is_empty() {
                            Vec::new()
                        } else {
                            store
                                .read_receipts(&chat, own_ids)
                                .await
                                .unwrap_or_default()
                        };
                        let ids: Vec<String> = rows.iter().map(|r| r.id.clone()).collect();
                        let reactions = store.reactions(&chat, ids).await.unwrap_or_default();
                        let polls: Vec<String> = rows
                            .iter()
                            .filter(|r| matches!(r.body, StoredBody::Poll { .. }))
                            .map(|r| r.id.clone())
                            .collect();
                        let votes = if polls.is_empty() {
                            Vec::new()
                        } else {
                            store.poll_votes(&chat, polls).await.unwrap_or_default()
                        };
                        // Who the messages (and the ones they quote) mention, to name them.
                        let wanted = mentions::wanted(rows.iter().flat_map(|r| {
                            std::iter::once(&r.body)
                                .chain(r.reply_to.as_ref().and_then(|q| q.body.as_ref()))
                        }));
                        let mut names = mentions::names_for(&store, wanted).await;
                        if is_group {
                            names.member_labels =
                                store.member_labels(&chat).await.unwrap_or_default();
                        }
                        let mut new_items = build_items(
                            &chat,
                            &rows,
                            is_group,
                            &receipts,
                            &reactions,
                            own.as_deref(),
                            &names,
                        );
                        count_votes(&mut new_items, &votes, own.as_deref());
                        mark_own_answers(&mut new_items, own.as_deref());
                        if admin.load(std::sync::atomic::Ordering::Relaxed) {
                            allow_admin_delete(&mut new_items);
                        }
                        mark_mentions_you(&mut new_items, &rows, &own_users);
                        if is_channel {
                            let ids = rows.iter().map(|r| r.id.clone()).collect();
                            let counts = store.post_counts(&chat, ids).await.unwrap_or_default();
                            super::channels::apply_counts(&mut new_items, &counts);
                        }
                        let diffs = if first {
                            vec![TimelineDiff::Reset {
                                items: new_items.clone(),
                            }]
                        } else {
                            diff_items(&items, &new_items)
                        };
                        first = false;
                        items = new_items;
                        if !diffs.is_empty() && tx.send(diffs).await.is_err() {
                            return;
                        }
                    }
                    Err(e) => tracing::warn!("cannot load WhatsApp messages: {e}"),
                }
                // Wait until this chat changes.
                loop {
                    tokio::select! {
                        change = changes.recv() => match change {
                            Ok(changed) if *changed == *chat => break,
                            Ok(_) => {}
                            Err(RecvError::Lagged(_)) => break,
                            Err(RecvError::Closed) => return,
                        },
                        changed = reload.changed() => {
                            if changed.is_err() { return; }
                            break;
                        }
                    }
                }
            }
        });
        // The stream owns the tasks: dropping it (the UI closed the chat) stops them.
        futures_util::stream::unfold((rx, task, live), |(mut rx, task, live)| async move {
            rx.recv().await.map(|diffs| (diffs, (rx, task, live)))
        })
        .boxed()
    }

    async fn paginate_backwards(&self, count: u16) -> Result<bool, CoreError> {
        let start = {
            let window = self.window.lock().unwrap_or_else(PoisonError::into_inner);
            if window.reached_start {
                return Ok(true);
            }
            window.start
        };
        let Some(start) = start else {
            return Ok(true);
        };
        let (mut rows, mut more) = self
            .store
            .page(&self.chat, Some(start), usize::from(count))
            .await?;
        if rows.is_empty() && !more && self.is_channel {
            // Everything stored is shown: a channel's server has older posts.
            let network = self.network()?;
            let before = self.store.oldest_server_id(&self.chat).await?;
            if network.fetch_posts(&self.chat, before).await? > 0 {
                (rows, more) = self
                    .store
                    .page(&self.chat, Some(start), usize::from(count))
                    .await?;
                // There may be more on the server.
                more |= !rows.is_empty();
            }
        } else if rows.is_empty() && !more {
            // Everything stored is shown: ask the phone for older messages and wait for them.
            if let Some((older, more_older)) = self.history_from_phone(start, count).await {
                rows = older;
                more = more_older;
            }
        }
        {
            let mut window = self.window.lock().unwrap_or_else(PoisonError::into_inner);
            if let Some(first) = rows.first() {
                window.start = Some((first.timestamp_ms, first.rowid));
            }
            window.reached_start = !more;
        }
        self.reload.send_modify(|n| *n = n.wrapping_add(1));
        Ok(!more)
    }

    async fn send_text(
        &self,
        body: String,
        mentions: Vec<estuary_base::api::types::Mention>,
    ) -> Result<(), CoreError> {
        self.network()?
            .send_text(&self.chat, body, None, &mentions)
            .await
    }

    async fn send_reply(
        &self,
        body: String,
        in_reply_to: &str,
        mentions: Vec<estuary_base::api::types::Mention>,
    ) -> Result<(), CoreError> {
        self.network()?
            .send_text(&self.chat, body, Some(in_reply_to), &mentions)
            .await
    }

    async fn send_forwarded_text(
        &self,
        text: String,
        _html: Option<String>,
        forwarded: bool,
    ) -> Result<(), CoreError> {
        // WhatsApp's own markup is in the text already; there is no HTML to send.
        self.network()?
            .send_text_as(&self.chat, text, None, &[], forwarded)
            .await
    }

    async fn message_info(
        &self,
        event_id: &str,
    ) -> Result<estuary_base::api::chat_info::MessageInfo, CoreError> {
        super::message_info::message_info(&self.store, &self.chat, event_id).await
    }

    async fn retry_send(&self, local_id: &str) -> Result<(), CoreError> {
        self.network()?.retry_send(&self.chat, local_id).await
    }

    /// Deletes our message that failed or is still being sent (see `outgoing`). `local_id` is
    /// the message's id.
    async fn discard_send(&self, local_id: &str) -> Result<(), CoreError> {
        match self.network.upgrade() {
            Some(network) => network.discard_send(&self.chat, local_id).await,
            None => self.store.delete_message(&self.chat, local_id).await,
        }
    }

    async fn pin_for(&self, event_id: &str, seconds: Option<u64>) -> Result<(), CoreError> {
        self.network()?.pin_for(&self.chat, event_id, seconds).await
    }

    async fn pin(&self, event_id: &str, pinned: bool) -> Result<(), CoreError> {
        self.network()?.pin(&self.chat, event_id, pinned).await
    }

    async fn pinned(&self) -> Result<Vec<estuary_base::api::types::PinnedMessage>, CoreError> {
        self.network()?.pinned(&self.chat).await
    }

    async fn edit_history(
        &self,
        event_id: &str,
    ) -> Result<Vec<estuary_base::api::types::EditVersion>, CoreError> {
        self.network()?.edit_history(&self.chat, event_id).await
    }

    async fn members(
        &self,
        query: &str,
        limit: usize,
    ) -> Result<Vec<estuary_base::api::types::Member>, CoreError> {
        self.network()?.members(&self.chat, query, limit).await
    }

    async fn mark_as_read(&self) -> Result<(), CoreError> {
        self.network()?.mark_read(&self.chat).await
    }

    async fn vote(&self, poll_id: &str, answers: Vec<String>) -> Result<(), CoreError> {
        self.network()?.vote(&self.chat, poll_id, answers).await
    }

    async fn send_poll(
        &self,
        question: String,
        answers: Vec<String>,
        max_selections: u32,
        _disclosed: bool,
        allow_add_answers: bool,
        ends_at_ms: Option<u64>,
        anonymous: bool,
        correct_answer: Option<String>,
    ) -> Result<(), CoreError> {
        self.network()?
            .send_poll(
                &self.chat,
                question,
                answers,
                max_selections,
                super::PollExtras {
                    allow_add: allow_add_answers,
                    ends_at_ms,
                    anonymous,
                    correct: correct_answer,
                },
            )
            .await
    }

    async fn add_poll_answer(&self, poll_id: &str, answer: String) -> Result<(), CoreError> {
        self.network()?
            .add_poll_answer(&self.chat, poll_id, answer)
            .await
    }

    async fn send_event(&self, event: estuary_base::api::types::NewEvent) -> Result<(), CoreError> {
        self.network()?.send_event(&self.chat, event).await
    }

    async fn respond_to_event(
        &self,
        event_id: &str,
        response: estuary_base::api::types::EventResponse,
    ) -> Result<(), CoreError> {
        self.network()?
            .respond_to_event(&self.chat, event_id, response)
            .await
    }

    async fn send_media(
        &self,
        upload: estuary_base::api::types::MediaUpload,
    ) -> Result<(), CoreError> {
        self.network()?.send_media(&self.chat, upload).await
    }

    async fn send_location(
        &self,
        latitude: f64,
        longitude: f64,
        description: Option<String>,
    ) -> Result<(), CoreError> {
        self.network()?
            .send_location(&self.chat, latitude, longitude, description)
            .await
    }

    async fn send_contact(&self, name: String, vcard: String) -> Result<(), CoreError> {
        self.network()?.send_contact(&self.chat, name, vcard).await
    }

    /// WhatsApp has no mentions in direct chats, where private replies go.
    async fn send_private_reply(
        &self,
        body: String,
        _mentions: Vec<estuary_base::api::types::Mention>,
        from_chat: String,
        event_id: String,
    ) -> Result<(), CoreError> {
        self.network()?
            .send_private_reply(&self.chat, body, &from_chat, &event_id)
            .await
    }

    async fn toggle_reaction(&self, event_id: &str, key: &str) -> Result<(), CoreError> {
        self.network()?
            .toggle_reaction(&self.chat, event_id, key)
            .await
    }

    async fn edit(
        &self,
        event_id: &str,
        body: String,
        _mentions: Vec<estuary_base::api::types::Mention>,
    ) -> Result<(), CoreError> {
        self.network()?.edit_text(&self.chat, event_id, body).await
    }

    async fn delete(&self, event_id: &str) -> Result<(), CoreError> {
        self.network()?.revoke(&self.chat, event_id).await
    }

    async fn set_typing(&self, typing: bool) -> Result<(), CoreError> {
        self.network()?.send_typing(&self.chat, typing).await
    }

    async fn set_recording(&self, recording: bool) -> Result<(), CoreError> {
        self.network()?.send_recording(&self.chat, recording).await
    }

    fn typing(&self) -> BoxStream<'static, Vec<String>> {
        self.typing_activity()
            .map(|activity| {
                let mut names = activity.typing;
                names.extend(activity.recording);
                names.sort();
                names
            })
            .boxed()
    }

    fn typing_activity(&self) -> BoxStream<'static, TypingActivity> {
        /// WhatsApp repeats "typing" while it lasts; without an update it has stopped.
        const EXPIRY: std::time::Duration = std::time::Duration::from_secs(25);
        let Ok(network) = self.network() else {
            return futures_util::stream::empty().boxed();
        };
        network.chat_opened(&self.chat);
        let rx = network.typing_updates();
        // Closes the chat (presence) when the stream is dropped.
        struct Open(Weak<WhatsAppNetwork>);
        impl Drop for Open {
            fn drop(&mut self) {
                if let Some(network) = self.0.upgrade() {
                    network.chat_closed();
                }
            }
        }
        // By sender: their name, whether they record, and since when.
        type Active = HashMap<String, (String, bool, std::time::Instant)>;
        let state = (
            rx,
            Open(self.network.clone()),
            self.chat.clone(),
            Active::new(),
            TypingActivity::default(),
        );
        futures_util::stream::unfold(
            state,
            |(mut rx, open, chat, mut active, mut last)| async move {
                loop {
                    match tokio::time::timeout(std::time::Duration::from_secs(5), rx.recv()).await {
                        Ok(Ok(update)) if update.chat == chat => {
                            if update.composing {
                                active.insert(
                                    update.sender,
                                    (update.name, update.recording, std::time::Instant::now()),
                                );
                            } else {
                                active.remove(&update.sender);
                            }
                        }
                        Ok(Ok(_) | Err(RecvError::Lagged(_))) | Err(_) => {}
                        Ok(Err(RecvError::Closed)) => return None,
                    }
                    active.retain(|_, (_, _, since)| since.elapsed() < EXPIRY);
                    let mut now = TypingActivity::default();
                    for (name, recording, _) in active.values() {
                        if *recording {
                            now.recording.push(name.clone());
                        } else {
                            now.typing.push(name.clone());
                        }
                    }
                    now.typing.sort();
                    now.recording.sort();
                    if now != last {
                        last = now.clone();
                        return Some((now, (rx, open, chat, active, last)));
                    }
                }
            },
        )
        .boxed()
    }

    fn presence(&self) -> BoxStream<'static, PersonPresence> {
        if self.is_group || self.is_channel {
            return futures_util::stream::empty().boxed();
        }
        let Ok(network) = self.network() else {
            return futures_util::stream::empty().boxed();
        };
        let (now, rx) = network.presence_of(&self.chat);
        let chat = self.chat.clone();
        let changes = futures_util::stream::unfold(rx, move |mut rx| {
            let chat = chat.clone();
            async move {
                loop {
                    match rx.recv().await {
                        Ok((of, presence)) if of == chat => return Some((presence, rx)),
                        Ok(_) | Err(RecvError::Lagged(_)) => {}
                        Err(RecvError::Closed) => return None,
                    }
                }
            }
        });
        futures_util::stream::iter(now).chain(changes).boxed()
    }
}

/// Timeline items for `rows` (oldest first): messages, with a date divider before each new day.
/// `names`: who the messages mention.
fn build_items(
    chat: &str,
    rows: &[MessageRow],
    is_group: bool,
    receipts: &[ReceiptRow],
    reactions: &[ReactionRow],
    own: Option<&str>,
    names: &MentionNames,
) -> Vec<TimelineItem> {
    let mut reactions_of: HashMap<&str, Vec<ReactionGroup>> = HashMap::new();
    for reaction in reactions {
        let groups = reactions_of.entry(reaction.target.as_str()).or_default();
        let name = reaction
            .name
            .clone()
            .unwrap_or_else(|| person_label(reaction.phone.as_deref(), &reaction.sender));
        let is_own = own == Some(reaction.sender.as_str());
        let reactor = Reactor {
            user_id: reaction.sender.clone(),
            name: name.clone(),
            avatar_url: Some(
                reaction
                    .phone
                    .clone()
                    .unwrap_or_else(|| reaction.sender.clone()),
            ),
        };
        match groups.iter_mut().find(|g| g.key == reaction.emoji) {
            Some(group) => {
                group.count += 1;
                group.senders.push(name);
                group.reactors.push(reactor);
                group.is_own |= is_own;
            }
            None => groups.push(ReactionGroup {
                key: reaction.emoji.clone(),
                count: 1,
                senders: vec![name],
                reactors: vec![reactor],
                is_own,
            }),
        }
    }
    // Each reader shows once, on the newest message they have read (like Matrix receipts).
    let mut newest: HashMap<&str, &ReceiptRow> = HashMap::new();
    let position: HashMap<&str, usize> = rows
        .iter()
        .enumerate()
        .map(|(i, r)| (r.id.as_str(), i))
        .collect();
    for receipt in receipts {
        let Some(&at) = position.get(receipt.id.as_str()) else {
            continue;
        };
        let entry = newest.entry(receipt.reader.as_str()).or_insert(receipt);
        if position
            .get(entry.id.as_str())
            .is_some_and(|&current| at > current)
        {
            *entry = receipt;
        }
    }
    let mut read_by: HashMap<&str, Vec<ReadReceipt>> = HashMap::new();
    for receipt in newest.values() {
        read_by
            .entry(receipt.id.as_str())
            .or_default()
            .push(ReadReceipt {
                user_id: receipt.reader.clone(),
                name: receipt
                    .name
                    .clone()
                    .or_else(|| Some(person_label(receipt.phone.as_deref(), &receipt.reader))),
                avatar_url: Some(
                    receipt
                        .phone
                        .clone()
                        .unwrap_or_else(|| receipt.reader.clone()),
                ),
                timestamp_ms: u64::try_from(receipt.timestamp_ms).ok(),
            });
    }
    for readers in read_by.values_mut() {
        readers.sort_by_key(|r| std::cmp::Reverse(r.timestamp_ms));
    }

    let mut items = Vec::with_capacity(rows.len() + 8);
    let mut current_day = None;
    // Item ids must be unique; a message stored twice (see `insert_tx`) shows once.
    let mut shown = HashSet::with_capacity(rows.len());
    for row in rows {
        if !shown.insert(row.id.as_str()) {
            continue;
        }
        let day = Local
            .timestamp_millis_opt(row.timestamp_ms)
            .single()
            .map(|time| time.date_naive());
        if day.is_some() && day != current_day {
            current_day = day;
            items.push(TimelineItem {
                id: format!("day:{}", day.map(|d| d.to_string()).unwrap_or_default()),
                content: TimelineItemContent::DateDivider {
                    timestamp_ms: millis(row.timestamp_ms),
                },
            });
        }
        items.push(TimelineItem {
            id: format!("wa:{}", row.id),
            content: TimelineItemContent::Event {
                event: event(
                    chat,
                    row,
                    is_group,
                    read_by.remove(row.id.as_str()).unwrap_or_default(),
                    reactions_of.remove(row.id.as_str()).unwrap_or_default(),
                    names,
                ),
            },
        });
    }
    items
}

/// Fills in polls' vote counts, the user's own choice, and who voted for what (an anonymous
/// poll's too: each vote comes from its voter; the app keeps them hidden unless asked).
fn count_votes(items: &mut [TimelineItem], votes: &[PollVoteRow], own: Option<&str>) {
    if votes.is_empty() {
        return;
    }
    for item in items {
        let TimelineItemContent::Event { event } = &mut item.content else {
            continue;
        };
        let EventContent::Message {
            body: MessageBody::Poll {
                poll: Some(poll), ..
            },
        } = &mut event.content
        else {
            continue;
        };
        let Some(id) = event.event_id.as_deref() else {
            continue;
        };
        let mut voters = 0;
        for vote in votes
            .iter()
            .filter(|v| v.poll == id && !v.options.is_empty())
        {
            voters += 1;
            let reactor = Reactor {
                user_id: vote.voter.clone(),
                name: vote
                    .name
                    .clone()
                    .unwrap_or_else(|| person_label(vote.phone.as_deref(), &vote.voter)),
                avatar_url: Some(vote.phone.clone().unwrap_or_else(|| vote.voter.clone())),
            };
            for answer in &mut poll.answers {
                if vote.options.contains(&answer.id) {
                    answer.votes += 1;
                    answer.is_own_vote |= Some(vote.voter.as_str()) == own;
                    // Also in an anonymous poll: the app shows them only when asked.
                    answer.voters.push(reactor.clone());
                }
            }
        }
        poll.voters = voters;
    }
}

/// The user may add answers to their own poll (not a quiz) even when others may not, as on
/// WhatsApp.
fn creator_may_add(mut body: MessageBody, own: bool) -> MessageBody {
    if own
        && let MessageBody::Poll {
            poll: Some(poll), ..
        } = &mut body
        && !poll.ended
        && !poll.is_quiz
        && poll.answers.len() < super::convert::MAX_POLL_ANSWERS
    {
        poll.can_add_answer = true;
    }
    body
}

/// Marks the user's own answer to each event in `items`.
/// A group admin may delete others' messages for everyone too (not those already deleted, nor
/// placeholders and notices).
fn allow_admin_delete(items: &mut [TimelineItem]) {
    for item in items {
        let TimelineItemContent::Event { event } = &mut item.content else {
            continue;
        };
        let deletable = matches!(
            &event.content,
            EventContent::Message { body } if !matches!(
                body,
                MessageBody::Redacted
                    | MessageBody::UnableToDecrypt
                    | MessageBody::Unsupported { .. }
                    | MessageBody::Scheduled { .. }
            )
        );
        if !event.is_own && deletable && event.event_id.is_some() {
            event.can_delete = true;
        }
    }
}

fn mark_own_answers(items: &mut [TimelineItem], own: Option<&str>) {
    let Some(own) = own else {
        return;
    };
    for item in items {
        let TimelineItemContent::Event { event } = &mut item.content else {
            continue;
        };
        let EventContent::Message {
            body: MessageBody::Event { event },
        } = &mut event.content
        else {
            continue;
        };
        event.own_response = own_answer(event, own);
    }
}

/// `own`'s answer to `event`, if they gave one.
pub(crate) fn own_answer(
    event: &estuary_base::api::types::EventInfo,
    own: &str,
) -> Option<estuary_base::api::types::EventResponse> {
    use estuary_base::api::types::EventResponse;
    let has = |list: &[Reactor]| list.iter().any(|r| r.user_id == own);
    if has(&event.going) {
        Some(EventResponse::Going)
    } else if has(&event.maybe) {
        Some(EventResponse::Maybe)
    } else if has(&event.not_going) {
        Some(EventResponse::NotGoing)
    } else {
        None
    }
}

/// Flags the messages that mention the user (by phone number or LID, or everyone) or reply to
/// one of their messages, as WhatsApp's @ button goes through them.
fn mark_mentions_you(items: &mut [TimelineItem], rows: &[MessageRow], own_users: &[String]) {
    let mentioning: HashSet<&str> = rows
        .iter()
        .filter(|row| !row.from_me)
        .filter(|row| {
            let replies_to_me = row.reply_to.as_ref().is_some_and(|reply| reply.from_me);
            let mentioned = mentions::text_of(&row.body).is_some_and(|(_, mentions)| {
                mentions.everyone
                    || mentions.people.iter().any(|jid| {
                        let user = jid.split('@').next().unwrap_or_default();
                        own_users.iter().any(|own| own == user)
                    })
            });
            replies_to_me || mentioned
        })
        .map(|row| row.id.as_str())
        .collect();
    if mentioning.is_empty() {
        return;
    }
    for item in items {
        if let TimelineItemContent::Event { event } = &mut item.content
            && event
                .event_id
                .as_deref()
                .is_some_and(|id| mentioning.contains(id))
        {
            event.mentions_you = true;
        }
    }
}

/// WhatsApp lets senders edit a message for 15 minutes.
const EDIT_WINDOW_MS: i64 = 15 * 60 * 1000;

fn event(
    chat: &str,
    row: &MessageRow,
    is_group: bool,
    read_by: Vec<ReadReceipt>,
    reactions: Vec<ReactionGroup>,
    names: &MentionNames,
) -> TimelineEvent {
    let sent = matches!(row.status, Status::Sent | Status::Delivered | Status::Read);
    // Group events and calls are shown, but there is nothing to delete; nor to answer in a
    // scheduled message's placeholder.
    let shown = !matches!(
        row.body,
        StoredBody::Pending
            | StoredBody::Scheduled { .. }
            | StoredBody::Revoked
            | StoredBody::Group { .. }
            | StoredBody::Call { .. }
    );
    let sender_name = if row.from_me {
        None
    } else if is_group {
        Some(
            row.sender_name
                .clone()
                .unwrap_or_else(|| person_label(row.sender_phone.as_deref(), &row.sender)),
        )
    } else {
        row.sender_name.clone()
    };
    TimelineEvent {
        // Channel posts get theirs from `channels::apply_counts`.
        views: None,
        is_forwarded: row.forwarded > 0,
        // Set by `mark_mentions_you`, which knows the user's ids.
        mentions_you: false,
        forwarded_from: None,
        event_id: Some(row.id.clone()),
        sender_id: row.sender.clone(),
        sender_label: (is_group && !row.from_me)
            .then(|| names.member_labels.get(&row.sender).cloned())
            .flatten(),
        sender_name,
        is_own: row.from_me,
        timestamp_ms: millis(row.timestamp_ms),
        content: match &row.body {
            StoredBody::Group { event } => EventContent::State {
                change: super::group_events::state_change(event, |jid| names.label_of(jid)),
            },
            StoredBody::Call { .. } => EventContent::State {
                change: super::call_log::state_change(&row.body).unwrap_or(StateChange::Call),
            },
            body => EventContent::Message {
                body: creator_may_add(
                    mentions::shown_body(body, Some((chat, &row.id)), names),
                    row.from_me,
                ),
            },
        },
        is_edited: row.edited,
        send_state: match row.status {
            Status::Sending => SendState::Sending,
            Status::Failed => SendState::Failed {
                error: row.error.clone().unwrap_or_default(),
            },
            _ => SendState::Sent,
        },
        in_reply_to: row.reply_to.as_ref().map(|reply| ReplyPreview {
            event_id: reply.id.clone(),
            sender_id: reply.sender.clone(),
            sender_name: if reply.from_me {
                None
            } else {
                row.reply_sender_name.clone().or_else(|| {
                    reply
                        .sender
                        .as_deref()
                        .map(|sender| person_label(None, sender))
                })
            },
            is_own: reply.from_me,
            content: reply.body.as_ref().map(|body| EventContent::Message {
                body: mentions::shown_body(body, None, names),
            }),
            // "Reply privately": the group the quoted message is in, to open it there.
            from_chat: reply.chat.as_ref().map(|group| estuary_base::api::types::ReplyChat {
                id: group.clone(),
                name: None,
            }),
        }),
        can_reply: !matches!(row.status, Status::Sending | Status::Failed) && shown,
        read_by,
        reactions,
        can_edit: row.from_me
            && sent
            && matches!(row.body, StoredBody::Text { .. })
            && chrono::Utc::now().timestamp_millis() - row.timestamp_ms < EDIT_WINDOW_MS,
        can_delete: row.from_me && sent && shown,
        thread: None,
        thread_root: None,
        local_id: matches!(row.status, Status::Sending | Status::Failed).then(|| row.id.clone()),
        link_preview: match &row.body {
            StoredBody::Text {
                preview: Some(p), ..
            } => Some(estuary_base::api::types::LinkPreview {
                url: p.url.clone(),
                title: p.title.clone(),
                description: p.description.clone(),
                site_name: None,
                image_url: None,
                image: p.thumbnail.clone(),
            }),
            _ => None,
        },
        sender_avatar: (!row.from_me).then(|| {
            row.sender_phone
                .clone()
                .unwrap_or_else(|| row.sender.clone())
        }),
    }
}

fn millis(ms: i64) -> u64 {
    u64::try_from(ms).unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(id: &str, timestamp_ms: i64) -> MessageRow {
        MessageRow {
            rowid: 1,
            id: id.into(),
            sender: "15551234567@s.whatsapp.net".into(),
            sender_name: None,
            sender_phone: None,
            from_me: false,
            timestamp_ms,
            body: StoredBody::Text {
                text: id.into(),
                preview: None,
                mentions: Default::default(),
            },
            edited: false,
            status: Status::Received,
            error: None,
            reply_to: None,
            reply_sender_name: None,
            forwarded: 0,
        }
    }

    #[test]
    fn date_dividers_and_group_sender_names() {
        const DAY: i64 = 86_400_000;
        let rows = [
            row("a", 10 * DAY + 1000),
            row("b", 10 * DAY + 2000),
            row("c", 12 * DAY),
        ];
        let items = build_items(
            "g@g.us",
            &rows,
            true,
            &[],
            &[],
            None,
            &MentionNames::default(),
        );
        let kinds: Vec<_> = items
            .iter()
            .map(|i| match &i.content {
                TimelineItemContent::DateDivider { .. } => "day",
                _ => "msg",
            })
            .collect();
        // Days in local time: the first two messages may straddle midnight only if the test
        // machine's offset puts 1 s apart on two days, which no real offset does.
        assert_eq!(kinds, ["day", "msg", "msg", "day", "msg"]);
        let TimelineItemContent::Event { event } = &items[1].content else {
            panic!("expected a message");
        };
        assert_eq!(event.sender_name.as_deref(), Some("+15551234567"));
        assert_eq!(event.send_state, SendState::Sent);
    }
}
