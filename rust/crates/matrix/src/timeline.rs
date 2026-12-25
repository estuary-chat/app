//! A Matrix room timeline (matrix-sdk-ui) behind [`NetworkTimeline`].

use std::{
    collections::HashSet,
    sync::{
        Arc, Mutex, PoisonError,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

use matrix_sdk::Room;

use async_trait::async_trait;
use futures_util::{StreamExt, future, stream, stream::BoxStream};
use matrix_sdk::ruma::{
    EventId, OwnedEventId, OwnedUserId, UserId, events::room::message::RoomMessageEventContent,
};
use matrix_sdk_ui::{
    eyeball_im::{Vector, VectorDiff},
    timeline::{EventTimelineItem, Profile, Timeline, TimelineDetails, TimelineItem},
};
use tokio::sync::broadcast::{
    self,
    error::{RecvError, TryRecvError},
};

use super::{
    convert::{self, Names},
    forward,
    people::{Learned, People, Person},
    private_reply,
};
use estuary_base::{
    api::types::{CuteEvent, FormattedText, ForwardSource, NetworkKind, TimelineDiff},
    error::CoreError,
    networks::NetworkTimeline,
    runtime,
};

/// Names the other chats that private replies in `diffs` quote from (rooms the user is in).
fn name_reply_chats(client: &matrix_sdk::Client, diffs: &mut [TimelineDiff]) {
    for diff in diffs {
        match diff {
            TimelineDiff::Append { items } | TimelineDiff::Reset { items } => {
                for item in items {
                    name_reply_chat(client, item);
                }
            }
            TimelineDiff::PushFront { item }
            | TimelineDiff::PushBack { item }
            | TimelineDiff::Insert { item, .. }
            | TimelineDiff::Set { item, .. } => name_reply_chat(client, item),
            _ => {}
        }
    }
}

/// Lets the user delete others' messages in `diffs`, where the room's power levels let them
/// (`allowed`: moderators and admins).
fn allow_deleting(diffs: &mut [TimelineDiff], allowed: bool) {
    use estuary_base::api::types::{EventContent, MessageBody, TimelineItem, TimelineItemContent};
    if !allowed {
        return;
    }
    let allow = |item: &mut TimelineItem| {
        if let TimelineItemContent::Event { event } = &mut item.content
            && event.event_id.is_some()
            && matches!(&event.content, EventContent::Message { body } if !matches!(body, MessageBody::Redacted))
        {
            event.can_delete = true;
        }
    };
    for diff in diffs {
        match diff {
            TimelineDiff::Append { items } | TimelineDiff::Reset { items } => {
                items.iter_mut().for_each(allow);
            }
            TimelineDiff::PushFront { item }
            | TimelineDiff::PushBack { item }
            | TimelineDiff::Insert { item, .. }
            | TimelineDiff::Set { item, .. } => allow(item),
            _ => {}
        }
    }
}

/// Whether the user may delete other people's messages in `room`.
async fn may_delete_others(room: &Room) -> bool {
    room.power_levels()
        .await
        .is_ok_and(|levels| levels.user_can_redact_event_of_other(room.own_user_id()))
}

fn name_reply_chat(client: &matrix_sdk::Client, item: &mut estuary_base::api::types::TimelineItem) {
    use estuary_base::api::types::TimelineItemContent;
    if let TimelineItemContent::Event { event } = &mut item.content
        && let Some(chat) = event
            .in_reply_to
            .as_mut()
            .and_then(|reply| reply.from_chat.as_mut())
        && chat.name.is_none()
        && let Ok(id) = matrix_sdk::ruma::RoomId::parse(&chat.id)
        && let Some(room) = client.get_room(&id)
    {
        chat.name = room.cached_display_name().map(|name| name.to_string());
    }
}

impl MatrixTimeline {
    /// Sends `answer` here as a private reply to message `event_id` of `from_chat` (see
    /// [`NetworkTimeline::send_private_reply`]).
    async fn private_reply(
        &self,
        answer: matrix_sdk::ruma::events::room::message::RoomMessageEventContentWithoutRelation,
        from_chat: String,
        event_id: String,
    ) -> Result<(), CoreError> {
        use matrix_sdk::ruma::events::room::message::{MessageFormat, MessageType};

        let (text, html) = match &answer.msgtype {
            MessageType::Text(text) => (
                text.body.clone(),
                text.formatted
                    .as_ref()
                    .filter(|f| f.format == MessageFormat::Html)
                    .map(|f| f.body.clone()),
            ),
            other => (other.body().to_owned(), None),
        };
        let (original, plain, html) = self
            .private_reply_text(&from_chat, &event_id, &text, html.as_deref())
            .await?;
        let mut content = RoomMessageEventContent::text_html(plain, html);
        content.mentions = answer.mentions.clone();
        self.timeline
            .send_with_extra_content(content.into(), Some(private_reply::extra(&original)))
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot send message: {e}")))
    }

    /// `text` (and its `html`) as a private reply to message `event_id` of `from_chat`: the
    /// message replied to, and the answer with the fallback quote above it (plain, HTML).
    async fn private_reply_text(
        &self,
        from_chat: &str,
        event_id: &str,
        text: &str,
        html: Option<&str>,
    ) -> Result<(private_reply::Original, String, String), CoreError> {
        let room_id = matrix_sdk::ruma::RoomId::parse(from_chat)
            .map_err(|e| CoreError::invalid_argument(format!("bad room id: {e}")))?;
        let target = EventId::parse(event_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
        let from = self
            .timeline
            .room()
            .client()
            .get_room(&room_id)
            .ok_or_else(|| CoreError::not_found("that chat"))?;
        let original = from
            .load_or_fetch_event(&target, None)
            .await
            .map_err(|e| CoreError::network(format!("cannot load the message: {e}")))?;
        let sender: Option<OwnedUserId> = original.raw().get_field("sender").ok().flatten();
        let excerpt = super::notify::message_of(&original).map_or_else(
            || "a message".to_owned(),
            |message| private_reply::excerpt(&message.body),
        );
        let original = private_reply::Original {
            room_id: room_id.to_string(),
            event_id: target.to_string(),
            sender: sender.as_ref().map(ToString::to_string),
        };
        let via = self.via(None);
        let mut via: Vec<&str> = via.iter().map(String::as_str).collect();
        if let Some(sender) = &sender
            && !via.contains(&sender.server_name().as_str())
        {
            via.push(sender.server_name().as_str());
        }
        let (plain, html) = private_reply::compose(text, html, &original, &excerpt, &via);
        Ok((original, plain, html))
    }

    /// The MSC4553 object for forwarding `source` (a message of a room this account is in), and
    /// its sender's name there (for an emote); `None` if it can't be read.
    async fn forward_object(
        &self,
        source: &ForwardSource,
    ) -> Option<(serde_json::Map<String, serde_json::Value>, Option<String>)> {
        if source.chat.network != NetworkKind::Matrix {
            return None;
        }
        let room_id = matrix_sdk::ruma::RoomId::parse(&source.chat.id).ok()?;
        let event_id = EventId::parse(&source.event_id).ok()?;
        let room = self.timeline.room().client().get_room(&room_id)?;
        let event = match room.load_or_fetch_event(&event_id, None).await {
            Ok(event) => event,
            Err(e) => {
                tracing::debug!("cannot load the message to forward: {e}");
                return None;
            }
        };
        let json: serde_json::Value = serde_json::from_str(event.raw().json().get()).ok()?;
        let object = forward::object(&json, &room_id)?;
        let actor = match object
            .get("sender")
            .and_then(serde_json::Value::as_str)
            .and_then(|sender| UserId::parse(sender).ok())
        {
            Some(sender) => room
                .get_member_no_sync(&sender)
                .await
                .ok()
                .flatten()
                .and_then(|member| member.display_name().map(ToOwned::to_owned)),
            None => None,
        };
        Some((object, actor))
    }

    /// Servers to name in a link to a message: the user's own (it is in the room) and, for a
    /// forward, the original sender's.
    fn via(&self, object: Option<&serde_json::Map<String, serde_json::Value>>) -> Vec<String> {
        let mut via: Vec<String> = self
            .own
            .iter()
            .map(|own| own.server_name().to_string())
            .collect();
        if let Some(server) = object
            .and_then(|object| object.get("sender"))
            .and_then(serde_json::Value::as_str)
            .and_then(|sender| UserId::parse(sender).ok())
            .map(|sender| sender.server_name().to_string())
            && !via.contains(&server)
        {
            via.push(server);
        }
        via
    }

    /// The send handle of a message not sent yet.
    async fn local_echo(
        &self,
        local_id: &str,
    ) -> Result<Option<matrix_sdk::send_queue::SendHandle>, CoreError> {
        Ok(self.timeline.items().await.iter().find_map(|item| {
            item.as_event()
                .filter(|e| e.transaction_id().map(|t| t.as_str()) == Some(local_id))
                .and_then(|e| e.local_echo_send_handle())
        }))
    }

    /// The timeline item of a (sent) event.
    async fn item(
        &self,
        event_id: &str,
    ) -> Result<matrix_sdk_ui::timeline::EventTimelineItem, CoreError> {
        let id = EventId::parse(event_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
        self.timeline
            .item_by_event_id(&id)
            .await
            .ok_or_else(|| CoreError::not_found("that message"))
    }
}

/// Someone "@" can mention, with what the search looks in.
struct Mentionable {
    member: estuary_base::api::types::Member,
    /// Their name and ID in lower case.
    sought: String,
}

/// How long the people "@" suggests are kept: each letter typed asks again, and reading a big
/// room's members from the store takes a while.
const MENTIONABLE_FRESH: Duration = Duration::from_secs(60);

pub(super) struct MatrixTimeline {
    timeline: Arc<Timeline>,
    own: Option<OwnedUserId>,
    /// Replies whose quoted event we already asked the server for.
    fetched: Arc<Mutex<HashSet<OwnedEventId>>>,
    /// Names of people on screen the items may lack (readers, reactors, senders the store
    /// doesn't know yet), looked up once.
    names: Arc<tokio::sync::Mutex<Names>>,
    /// Looks up people the store doesn't know.
    people: Arc<People>,
    reads: Arc<super::reads::Reads>,
    /// The user's latest pin change here, shown until the sync brings it back.
    pins: super::pins::Local,
    /// Keeps the room subscribed (for its pins) while the timeline is open.
    _subscription: Option<super::subscriptions::RoomSubscription>,
    /// Getting the room ready to send encrypted messages while the user types.
    prepare: Arc<Prepare>,
    /// The room's people for "@", and when they were read.
    mentionable: tokio::sync::Mutex<Option<(Instant, Arc<Vec<Mentionable>>)>>,
}

/// [`MatrixTimeline::prepare_encryption`]'s state: one run at a time, and when the last began.
#[derive(Default)]
struct Prepare {
    running: AtomicBool,
    started: Mutex<Option<Instant>>,
}

/// How often typing gets an encrypted room ready to send again. A run is quick once the room key
/// is shared with every device; it has real work after the key rotates or devices change.
const PREPARE_EVERY: Duration = Duration::from_secs(30);

fn has_name(profile: &TimelineDetails<Profile>) -> bool {
    matches!(profile, TimelineDetails::Ready(profile) if profile.display_name.is_some())
}

/// People `event` shows whose names it may lack: its sender and the sender of the message it
/// quotes or of its thread's latest reply (when the timeline has no name for them), whoever read
/// it and whoever reacted.
fn people_of(event: &EventTimelineItem) -> Vec<OwnedUserId> {
    let mut people = Vec::new();
    if !has_name(event.sender_profile()) {
        people.push(event.sender().to_owned());
    }
    if let Some(reply) = event.content().in_reply_to()
        && let TimelineDetails::Ready(quoted) = &reply.event
        && !has_name(&quoted.sender_profile)
    {
        people.push(quoted.sender.clone());
    }
    if let Some(message) = event.content().as_msglike()
        && let Some(summary) = &message.thread_summary
        && let TimelineDetails::Ready(latest) = &summary.latest_event
        && !has_name(&latest.sender_profile)
    {
        people.push(latest.sender.clone());
    }
    // Whom a private reply quotes.
    if let Some(raw) = event.original_json()
        && let Some(content) = convert::special_content(raw.json().get())
        && let Some(sender) = content
            .get(private_reply::KEY)
            .and_then(|reference| reference.get("sender"))
            .and_then(serde_json::Value::as_str)
            .and_then(|sender| UserId::parse(sender).ok())
    {
        people.push(sender);
    }
    people.extend(event.read_receipts().keys().cloned());
    people.extend(
        event
            .reactions()
            .values()
            .flat_map(|senders| senders.keys().cloned()),
    );
    // Who voted, for the poll's "View votes".
    if let Some(message) = event.content().as_msglike()
        && let matrix_sdk_ui::timeline::MsgLikeKind::Poll(poll) = &message.kind
    {
        let mut voters: Vec<OwnedUserId> = poll.results().votes.into_values().flatten().collect();
        voters.sort();
        voters.dedup();
        people.extend(voters);
    }
    people
}

/// Looks up the names and avatars of the people on `items` (see [`people_of`]) in the store, or
/// from an earlier lookup; those still without a name are looked up on the server in the
/// background (see [`People::request`]), and come back through [`refresh`].
async fn learn_names<'a>(
    room: &Room,
    people: &Arc<People>,
    names: &tokio::sync::Mutex<Names>,
    items: impl IntoIterator<Item = &'a Arc<TimelineItem>>,
) {
    let mut names = names.lock().await;
    let mut unknown: Vec<OwnedUserId> = items
        .into_iter()
        .filter_map(|item| item.as_event())
        .flat_map(people_of)
        .filter(|user| !names.contains_key(user))
        .collect();
    unknown.sort();
    unknown.dedup();
    if unknown.is_empty() {
        return;
    }
    // One read for everyone: a busy room's readers alone can be a hundred, and a whole member
    // each takes several reads of the encrypted store.
    let client = room.client();
    let profiles = client
        .state_store()
        .get_profiles(room.room_id(), &unknown)
        .await
        .unwrap_or_default();
    let mut found: Vec<(OwnedUserId, convert::Known)> = Vec::with_capacity(unknown.len());
    for user in &unknown {
        let mut known = match profiles.get(&**user) {
            Some(profile) => convert::Known {
                name: named(profile.content.displayname.as_deref()),
                avatar: profile.content.avatar_url.as_ref().map(ToString::to_string),
            },
            None => {
                let member = room.get_member_no_sync(user).await.ok().flatten();
                convert::Known {
                    name: named(member.as_ref().and_then(|m| m.display_name())),
                    avatar: member
                        .as_ref()
                        .and_then(|m| m.avatar_url().map(ToString::to_string)),
                }
            }
        };
        if known.name.is_none() {
            match people.cached(room.room_id(), user) {
                Some(person) => {
                    known.name = person.name;
                    known.avatar = known.avatar.or(person.avatar);
                }
                None => people.request(room, user),
            }
        }
        found.push((user.clone(), known));
    }
    names.extend(found);
}

fn named(name: Option<&str>) -> Option<String> {
    name.map(str::trim).filter(|name| !name.is_empty()).map(ToOwned::to_owned)
}

/// Takes the names found in the background (`first` and any others waiting) into `names`, and
/// returns the items of `items` that show any of those people, updated.
async fn refresh(
    first: Result<Learned, RecvError>,
    learned: &mut broadcast::Receiver<Learned>,
    room: &Room,
    people: &People,
    names: &tokio::sync::Mutex<Names>,
    items: &Vector<Arc<TimelineItem>>,
    own: Option<&UserId>,
) -> Vec<TimelineDiff> {
    let mut found = Vec::new();
    let mut lagged = false;
    let mut next = first;
    loop {
        match next {
            Ok(learned) => found.push(learned),
            Err(RecvError::Lagged(_)) => lagged = true,
            Err(RecvError::Closed) => break,
        }
        next = match learned.try_recv() {
            Ok(learned) => Ok(learned),
            Err(TryRecvError::Lagged(n)) => Err(RecvError::Lagged(n)),
            Err(TryRecvError::Empty | TryRecvError::Closed) => break,
        };
    }
    let mut names = names.lock().await;
    let mut found: Vec<(OwnedUserId, Person)> = found
        .into_iter()
        .filter(|learned| learned.room_id == room.room_id())
        .map(|learned| (learned.user_id, learned.person))
        .collect();
    if lagged {
        // Some were missed: take whatever the lookups found since.
        for (user, known) in names.iter() {
            if known.name.is_none()
                && let Some(person) = people.cached(room.room_id(), user)
            {
                found.push((user.clone(), person));
            }
        }
    }
    let mut changed = HashSet::new();
    for (user, person) in found {
        if let Some(known) = names.get_mut(&user)
            && known.name.is_none()
            && person.name.is_some()
        {
            known.name = person.name;
            known.avatar = known.avatar.take().or(person.avatar);
            changed.insert(user);
        }
    }
    if changed.is_empty() {
        return Vec::new();
    }
    let mut diffs = items
        .iter()
        .enumerate()
        .filter(|(_, item)| {
            item.as_event()
                .is_some_and(|event| people_of(event).iter().any(|user| changed.contains(user)))
        })
        .map(|(index, item)| TimelineDiff::Set {
            index: u32::try_from(index).unwrap_or(u32::MAX),
            item: convert::timeline_item(item, own, &names),
        })
        .collect::<Vec<_>>();
    name_reply_chats(&room.client(), &mut diffs);
    diffs
}

impl MatrixTimeline {
    /// Everyone else in the room, for "@" suggestions.
    async fn mentionable(&self) -> Result<Arc<Vec<Mentionable>>, CoreError> {
        use matrix_sdk::RoomMemberships;
        let mut known = self.mentionable.lock().await;
        if let Some((at, people)) = &*known
            && at.elapsed() < MENTIONABLE_FRESH
        {
            return Ok(people.clone());
        }
        let members = self
            .timeline
            .room()
            .members(RoomMemberships::JOIN)
            .await
            .map_err(|e| CoreError::network(format!("cannot load the members: {e}")))?;
        let people: Vec<Mentionable> = members
            .iter()
            .filter(|m| Some(m.user_id()) != self.own.as_deref())
            .map(|m| {
                let name = m
                    .display_name()
                    .map_or_else(|| m.user_id().localpart().to_owned(), ToOwned::to_owned);
                Mentionable {
                    sought: format!("{}\n{}", name.to_lowercase(), m.user_id().as_str().to_lowercase()),
                    member: estuary_base::api::types::Member {
                        user_id: m.user_id().to_string(),
                        name,
                        avatar_url: m.avatar_url().map(ToString::to_string),
                    },
                }
            })
            .collect();
        let people = Arc::new(people);
        *known = Some((Instant::now(), people.clone()));
        Ok(people)
    }

    pub(super) fn new(
        timeline: Timeline,
        own: Option<OwnedUserId>,
        reads: Arc<super::reads::Reads>,
        people: Arc<People>,
    ) -> Self {
        Self {
            timeline: Arc::new(timeline),
            own,
            reads,
            people,
            fetched: Arc::default(),
            names: Arc::default(),
            pins: super::pins::local(),
            _subscription: None,
            prepare: Arc::default(),
            mentionable: tokio::sync::Mutex::default(),
        }
    }

    /// While the user types, gets an encrypted room ready to send in: what a send does first
    /// (syncing the members, querying outdated device lists, making Olm sessions, sharing the room
    /// key with every device; `Room::prepare_encryption`, from our matrix-sdk fork). In a big room
    /// that is most of what makes a send slow; done while typing, the message goes out at once.
    /// In the background, one run at a time, at most every [`PREPARE_EVERY`]. Nothing is sent to
    /// the room, so it runs whether or not the user sends typing notices.
    fn prepare_encryption(&self) {
        let prepare = &self.prepare;
        if prepare.running.swap(true, Ordering::AcqRel) {
            return;
        }
        {
            let mut started = prepare.started.lock().unwrap_or_else(PoisonError::into_inner);
            if started.is_some_and(|at| at.elapsed() < PREPARE_EVERY) {
                prepare.running.store(false, Ordering::Release);
                return;
            }
            *started = Some(Instant::now());
        }
        let (room, prepare) = (self.timeline.room().clone(), self.prepare.clone());
        runtime::handle().spawn(async move {
            let began = Instant::now();
            match room.prepare_encryption().await {
                // Only when it had work to do: a quick run is the usual case.
                Ok(()) if began.elapsed() >= Duration::from_secs(1) => tracing::info!(
                    "encrypted room ready to send after {} ms",
                    began.elapsed().as_millis()
                ),
                Ok(()) => {}
                // The send does it again; offline this would repeat while typing.
                Err(e) => tracing::debug!(
                    "cannot get the room ready to send: {}",
                    estuary_base::error::error_chain(&e)
                ),
            }
            prepare.running.store(false, Ordering::Release);
        });
    }

    /// Keeps `subscription` (of this timeline's room) while the timeline is open.
    pub(super) fn holding(mut self, subscription: super::subscriptions::RoomSubscription) -> Self {
        self._subscription = Some(subscription);
        self
    }
}

/// Asks for the quoted event of replies whose quote isn't in the timeline; it arrives as a diff.
fn fetch_quotes<'a>(
    timeline: &Arc<Timeline>,
    fetched: &Mutex<HashSet<OwnedEventId>>,
    items: impl IntoIterator<Item = &'a Arc<TimelineItem>>,
) {
    for item in items {
        let Some(event) = item.as_event() else {
            continue;
        };
        let missing = event
            .content()
            .in_reply_to()
            .is_some_and(|reply| matches!(reply.event, TimelineDetails::Unavailable));
        let Some(id) = event.event_id().filter(|_| missing) else {
            continue;
        };
        if fetched
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(id.to_owned())
        {
            let (timeline, id) = (timeline.clone(), id.to_owned());
            runtime::handle().spawn(async move {
                let Ok(_slot) = QUOTES.acquire().await else {
                    return;
                };
                if let Err(e) = timeline.fetch_details_for_event(&id).await {
                    tracing::debug!("cannot load a quoted message: {e}");
                }
            });
        }
    }
}

/// Quoted messages fetched at once, at most: a chat full of replies would ask for dozens.
static QUOTES: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(4);

/// What a timeline subscription follows after its first items: the timeline's changes, and
/// names found in the background.
struct Updates {
    updates: BoxStream<'static, Vec<VectorDiff<Arc<TimelineItem>>>>,
    learned: broadcast::Receiver<Learned>,
    /// The items as the app has them, to update those showing someone whose name arrives.
    items: Vector<Arc<TimelineItem>>,
    timeline: Arc<Timeline>,
    fetched: Arc<Mutex<HashSet<OwnedEventId>>>,
    names: Arc<tokio::sync::Mutex<Names>>,
    people: Arc<People>,
    room: Room,
    own: Option<OwnedUserId>,
    /// Whether the user may delete others' messages (as the chat opened).
    deletes_others: bool,
}

impl Updates {
    /// The next changes for the app; `None` when the timeline is gone.
    async fn next(&mut self) -> Option<Vec<TimelineDiff>> {
        loop {
            tokio::select! {
                diffs = self.updates.next() => {
                    return Some(self.apply(diffs?).await);
                }
                first = self.learned.recv() => {
                    let mut diffs = refresh(
                        first,
                        &mut self.learned,
                        &self.room,
                        &self.people,
                        &self.names,
                        &self.items,
                        self.own.as_deref(),
                    )
                    .await;
                    if !diffs.is_empty() {
                        allow_deleting(&mut diffs, self.deletes_others);
                        return Some(diffs);
                    }
                }
            }
        }
    }

    async fn apply(&mut self, diffs: Vec<VectorDiff<Arc<TimelineItem>>>) -> Vec<TimelineDiff> {
        for diff in &diffs {
            fetch_quotes(&self.timeline, &self.fetched, diff_items(diff));
            diff.clone().apply(&mut self.items);
        }
        // Owned, so nothing borrowed through a fn item is held across the await.
        let items: Vec<Arc<TimelineItem>> = diffs
            .iter()
            .flat_map(|diff| diff_items(diff).into_iter().cloned())
            .collect();
        learn_names(&self.room, &self.people, &self.names, items.iter()).await;
        let names = self.names.lock().await;
        let mut diffs: Vec<TimelineDiff> = diffs
            .into_iter()
            .map(|diff| convert::timeline_diff(diff, self.own.as_deref(), &names))
            .collect();
        name_reply_chats(&self.room.client(), &mut diffs);
        allow_deleting(&mut diffs, self.deletes_others);
        diffs
    }
}

fn diff_items(diff: &VectorDiff<Arc<TimelineItem>>) -> Vec<&Arc<TimelineItem>> {
    match diff {
        VectorDiff::Append { values } | VectorDiff::Reset { values } => values.iter().collect(),
        VectorDiff::PushFront { value }
        | VectorDiff::PushBack { value }
        | VectorDiff::Insert { value, .. }
        | VectorDiff::Set { value, .. } => vec![value],
        _ => Vec::new(),
    }
}

#[async_trait]
impl NetworkTimeline for MatrixTimeline {
    async fn subscribe(&self) -> BoxStream<'static, Vec<TimelineDiff>> {
        let (initial, updates) = self.timeline.subscribe().await;
        // Before anyone is looked up, so no name found is missed.
        let learned = self.people.learned();
        fetch_quotes(&self.timeline, &self.fetched, initial.iter());
        let room = self.timeline.room().clone();
        learn_names(&room, &self.people, &self.names, initial.iter()).await;
        let own = self.own.clone();
        let deletes_others = may_delete_others(&room).await;
        let reset = {
            let names = self.names.lock().await;
            let mut reset = [TimelineDiff::Reset {
                items: initial
                    .iter()
                    .map(|item| convert::timeline_item(item, own.as_deref(), &names))
                    .collect(),
            }];
            name_reply_chats(&room.client(), &mut reset);
            allow_deleting(&mut reset, deletes_others);
            let [reset] = reset;
            reset
        };
        let state = Updates {
            updates: updates.boxed(),
            learned,
            items: initial,
            timeline: self.timeline.clone(),
            fetched: self.fetched.clone(),
            names: self.names.clone(),
            people: self.people.clone(),
            room,
            own,
            deletes_others,
        };
        stream::once(future::ready(vec![reset]))
            .chain(stream::unfold(state, |mut state| async move {
                let diffs = state.next().await?;
                Some((diffs, state))
            }))
            .boxed()
    }

    async fn paginate_backwards(&self, count: u16) -> Result<bool, CoreError> {
        self.timeline
            .paginate_backwards(count)
            .await
            .map_err(|e| CoreError::network(format!("cannot load older messages: {e}")))
    }

    async fn send_text(
        &self,
        body: String,
        mentions: Vec<estuary_base::api::types::Mention>,
    ) -> Result<(), CoreError> {
        // Queued with a local echo; delivery failures show up as the item's send state.
        let content: RoomMessageEventContent =
            super::outgoing::content(self.timeline.room(), &body, &mentions)
                .await
                .into();
        self.timeline
            .send(content.into())
            .await
            .map(|_handle| ())
            .map_err(|e| CoreError::network(format!("cannot send message: {e}")))
    }

    async fn send_reply(
        &self,
        body: String,
        in_reply_to: &str,
        mentions: Vec<estuary_base::api::types::Mention>,
    ) -> Result<(), CoreError> {
        let target = EventId::parse(in_reply_to)
            .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
        let content = super::outgoing::content(self.timeline.room(), &body, &mentions).await;
        self.timeline
            .send_reply(content, target)
            .await
            .map(|_handle| ())
            .map_err(|e| CoreError::network(format!("cannot send reply: {e}")))
    }

    async fn send_forwarded_text(
        &self,
        text: String,
        html: Option<String>,
        forwarded: bool,
    ) -> Result<(), CoreError> {
        self.send_forward(text, html, forwarded, None).await
    }

    async fn send_forward(
        &self,
        text: String,
        html: Option<String>,
        forwarded: bool,
        source: Option<ForwardSource>,
    ) -> Result<(), CoreError> {
        let object = if !forwarded {
            None
        } else {
            let found = match &source {
                Some(source) => self.forward_object(source).await,
                None => None,
            };
            Some(match found {
                Some((mut object, actor)) => {
                    // As the user sees it (edited, maybe).
                    forward::show_text(&mut object, &text, html.as_deref());
                    (object, actor)
                }
                // Not a Matrix message this account can read: the text as the original.
                None => (forward::object_without_origin(&text, html.as_deref()), None),
            })
        };
        let via = self.via(object.as_ref().map(|(object, _)| object));
        let via: Vec<&str> = via.iter().map(String::as_str).collect();
        super::message_info::send_forwarded_text(&self.timeline, text, html, object, &via).await
    }

    async fn message_info(
        &self,
        event_id: &str,
    ) -> Result<estuary_base::api::chat_info::MessageInfo, CoreError> {
        super::message_info::message_info(
            &self.timeline,
            self.own.as_deref(),
            &self.people,
            event_id,
        )
        .await
    }

    async fn mark_as_read(&self) -> Result<(), CoreError> {
        // Read at once in the inbox; the receipt follows (and is retried if it can't go now).
        let room = self.timeline.room().room_id().to_owned();
        let now = super::now_ms();
        let latest = self
            .timeline
            .items()
            .await
            .iter()
            .rev()
            .find_map(|item| item.as_event().map(|e| convert::millis(e.timestamp())))
            .unwrap_or(0);
        let event = self.timeline.latest_event_id().await;
        self.reads.mark(room.clone(), now.max(latest), event.clone());
        match self.timeline.mark_as_read(self.reads.receipt_type()).await {
            Ok(_) => {
                if let Some(event) = event {
                    self.reads.sent(&room, &event);
                }
            }
            Err(e) => tracing::debug!("read receipt not sent yet: {e}"),
        }
        Ok(())
    }

    async fn retry_send(&self, local_id: &str) -> Result<(), CoreError> {
        let handle = self
            .local_echo(local_id)
            .await?
            .ok_or_else(|| CoreError::not_found("that message"))?;
        handle
            .unwedge()
            .await
            .map_err(|e| CoreError::network(format!("cannot send it again: {e}")))
    }

    /// Removes the user's message that failed or is still being sent. Still queued (or failed),
    /// it's dropped; being sent right now, matrix-sdk deletes it on the server as soon as the
    /// server has it; just sent (its echo is on the way back), it's deleted like any sent
    /// message. The item disappears from the timeline at once in each case.
    async fn discard_send(&self, local_id: &str) -> Result<(), CoreError> {
        use matrix_sdk_ui::timeline::{Error, RedactError, TimelineEventItemId};
        let id = TimelineEventItemId::TransactionId(local_id.into());
        let mut attempts = 0;
        loop {
            match self.timeline.redact(&id, None).await {
                Ok(()) => return Ok(()),
                // Sent between looking it up and aborting it: next time it's a sent message.
                Err(Error::RedactError(RedactError::InvalidLocalEchoState)) if attempts < 3 => {
                    attempts += 1;
                    tokio::time::sleep(std::time::Duration::from_millis(300)).await;
                }
                Err(Error::RedactError(RedactError::ItemNotFound(_))) => {
                    return Err(CoreError::not_found("that message"));
                }
                Err(e) => return Err(CoreError::network(format!("cannot delete it: {e}"))),
            }
        }
    }

    async fn pin(&self, event_id: &str, pinned: bool) -> Result<(), CoreError> {
        let id = EventId::parse(event_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
        super::pins::set(self.timeline.room(), &self.pins, id, pinned).await
    }

    async fn pinned(&self) -> Result<Vec<estuary_base::api::types::PinnedMessage>, CoreError> {
        super::pins::list(self.timeline.room(), &self.timeline, &self.pins).await
    }

    fn pinned_updates(
        &self,
    ) -> Option<BoxStream<'static, Vec<estuary_base::api::types::PinnedMessage>>> {
        Some(super::pins::updates(
            self.timeline.room().clone(),
            self.timeline.clone(),
            &self.pins,
        ))
    }

    async fn event_source(&self, event_id: &str) -> Result<String, CoreError> {
        let item = self.item(event_id).await?;
        let raw = item
            .original_json()
            .ok_or_else(|| CoreError::not_found("the source of that message"))?;
        let value: serde_json::Value = serde_json::from_str(raw.json().get())
            .map_err(|e| CoreError::storage(e.to_string()))?;
        let mut source = serde_json::to_string_pretty(&value).unwrap_or_default();
        if let Some(edit) = item.latest_edit_json()
            && let Ok(edit) = serde_json::from_str::<serde_json::Value>(edit.json().get())
        {
            source.push_str("\n\n// Latest edit\n");
            source.push_str(&serde_json::to_string_pretty(&edit).unwrap_or_default());
        }
        Ok(source)
    }

    async fn edit_history(
        &self,
        event_id: &str,
    ) -> Result<Vec<estuary_base::api::types::EditVersion>, CoreError> {
        use matrix_sdk::{
            room::{IncludeRelations, RelationsOptions},
            ruma::{
                UInt,
                events::{
                    AnySyncMessageLikeEvent, AnySyncTimelineEvent, SyncMessageLikeEvent,
                    relation::RelationType, room::message::Relation,
                },
            },
        };
        let item = self.item(event_id).await?;
        let mut versions = Vec::new();
        // The first version.
        if let Some(raw) = item.original_json()
            && let Ok(AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::RoomMessage(
                SyncMessageLikeEvent::Original(original),
            ))) = raw.deserialize()
        {
            versions.push(estuary_base::api::types::EditVersion {
                body: convert::msgtype_body(&original.content.msgtype),
                timestamp_ms: convert::millis(original.origin_server_ts),
            });
        }
        let id = EventId::parse(event_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
        let options = RelationsOptions {
            include_relations: IncludeRelations::RelationsOfType(RelationType::Replacement),
            limit: Some(UInt::from(50u32)),
            ..Default::default()
        };
        let relations = self
            .timeline
            .room()
            .relations(id, options)
            .await
            .map_err(|e| CoreError::network(format!("cannot load the edits: {e}")))?;
        for event in relations.chunk {
            if let Ok(AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::RoomMessage(
                SyncMessageLikeEvent::Original(edit),
            ))) = event.raw().deserialize()
                && let Some(Relation::Replacement(replacement)) = edit.content.relates_to
            {
                versions.push(estuary_base::api::types::EditVersion {
                    body: convert::msgtype_body(&replacement.new_content.msgtype),
                    timestamp_ms: convert::millis(edit.origin_server_ts),
                });
            }
        }
        versions.sort_by_key(|v| v.timestamp_ms);
        Ok(versions)
    }

    async fn members(
        &self,
        query: &str,
        limit: usize,
    ) -> Result<Vec<estuary_base::api::types::Member>, CoreError> {
        let query = query.trim().trim_start_matches('@').to_lowercase();
        Ok(self
            .mentionable()
            .await?
            .iter()
            .filter(|person| query.is_empty() || person.sought.contains(&query))
            .take(limit)
            .map(|person| person.member.clone())
            .collect())
    }

    async fn vote(&self, poll_id: &str, answers: Vec<String>) -> Result<(), CoreError> {
        use matrix_sdk::ruma::events::poll::unstable_response::UnstablePollResponseEventContent;
        let id = EventId::parse(poll_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
        self.timeline
            .send(UnstablePollResponseEventContent::new(answers, id).into())
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot vote: {e}")))
    }

    async fn end_poll(&self, poll_id: &str) -> Result<(), CoreError> {
        use matrix_sdk::ruma::events::poll::unstable_end::UnstablePollEndEventContent;
        let id = EventId::parse(poll_id)
            .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
        self.timeline
            .send(UnstablePollEndEventContent::new("The poll has ended", id).into())
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot end the poll: {e}")))
    }

    async fn send_poll(
        &self,
        question: String,
        answers: Vec<String>,
        max_selections: u32,
        disclosed: bool,
        // Matrix polls have neither option.
        _allow_add_answers: bool,
        _ends_at_ms: Option<u64>,
        _anonymous: bool,
        _correct_answer: Option<String>,
    ) -> Result<(), CoreError> {
        use matrix_sdk::ruma::{
            UInt,
            events::poll::{
                start::PollKind,
                unstable_start::{
                    NewUnstablePollStartEventContent, UnstablePollAnswer, UnstablePollAnswers,
                    UnstablePollStartContentBlock, UnstablePollStartEventContent,
                },
            },
        };
        // Plain text for clients without polls.
        let fallback = std::iter::once(question.clone())
            .chain(
                answers
                    .iter()
                    .enumerate()
                    .map(|(i, a)| format!("{}. {a}", i + 1)),
            )
            .collect::<Vec<_>>()
            .join("\n");
        let answers = UnstablePollAnswers::try_from(
            answers
                .iter()
                .enumerate()
                .map(|(i, a)| UnstablePollAnswer::new(format!("answer-{i}"), a))
                .collect::<Vec<_>>(),
        )
        .map_err(|_| CoreError::invalid_argument("a poll needs 2 to 20 answers"))?;
        let mut block = UnstablePollStartContentBlock::new(question, answers);
        block.kind = if disclosed {
            PollKind::Disclosed
        } else {
            PollKind::Undisclosed
        };
        block.max_selections = UInt::from(max_selections);
        let content = UnstablePollStartEventContent::New(
            NewUnstablePollStartEventContent::plain_text(fallback, block),
        );
        self.timeline
            .send(content.into())
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot send the poll: {e}")))
    }

    async fn image_packs(&self) -> Result<Vec<estuary_base::api::types::ImagePack>, CoreError> {
        super::extras::image_packs(self.timeline.room()).await
    }

    async fn send_sticker(
        &self,
        image: estuary_base::api::types::PackImage,
    ) -> Result<(), CoreError> {
        super::extras::send_sticker(&self.timeline, image).await
    }

    async fn send_media(
        &self,
        upload: estuary_base::api::types::MediaUpload,
    ) -> Result<(), CoreError> {
        use matrix_sdk::{
            attachment::{
                AttachmentInfo, BaseAudioInfo, BaseFileInfo, BaseImageInfo, BaseVideoInfo,
                Thumbnail,
            },
            ruma::{
                UInt,
                events::room::message::{MessageType, TextMessageEventContent},
            },
        };
        use matrix_sdk_ui::timeline::{AttachmentConfig, AttachmentSource};

        use estuary_base::api::types::MediaKind;

        let read = |e: std::io::Error| CoreError::storage(format!("cannot read the file: {e}"));
        let bytes = tokio::fs::read(&upload.path).await.map_err(read)?;
        let size = UInt::try_from(bytes.len() as u64).ok();
        let uint = |v: Option<u32>| v.map(UInt::from);
        let duration = upload.duration_ms.map(std::time::Duration::from_millis);
        let info = match upload.kind {
            MediaKind::Image | MediaKind::Sticker => AttachmentInfo::Image(BaseImageInfo {
                height: uint(upload.height),
                width: uint(upload.width),
                size,
                ..Default::default()
            }),
            MediaKind::Video => AttachmentInfo::Video(BaseVideoInfo {
                duration,
                height: uint(upload.height),
                width: uint(upload.width),
                size,
                ..Default::default()
            }),
            MediaKind::Audio if upload.is_voice => AttachmentInfo::Voice(BaseAudioInfo {
                duration,
                size,
                waveform: Some(upload.waveform.clone()),
            }),
            MediaKind::Audio => AttachmentInfo::Audio(BaseAudioInfo {
                duration,
                size,
                waveform: None,
            }),
            MediaKind::File | MediaKind::Location => AttachmentInfo::File(BaseFileInfo { size }),
        };
        let thumbnail = match &upload.thumbnail_path {
            Some(path) => {
                let data = tokio::fs::read(path).await.map_err(read)?;
                Some(Thumbnail {
                    size: UInt::try_from(data.len() as u64).unwrap_or_default(),
                    data,
                    content_type: mime::IMAGE_JPEG,
                    height: UInt::from(upload.thumbnail_height.unwrap_or_default()),
                    width: UInt::from(upload.thumbnail_width.unwrap_or_default()),
                })
            }
            None => None,
        };
        // A private reply ("Reply privately"): a message of another room, quoted in the caption
        // as for text (Matrix has no reply across rooms).
        let private_from = upload
            .reply_from_chat
            .clone()
            .filter(|from| from.as_str() != self.timeline.room().room_id().as_str());
        let in_reply_to = match &upload.reply_to {
            Some(id) if private_from.is_none() => Some(
                EventId::parse(id)
                    .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?,
            ),
            _ => None,
        };
        // A file forwarded from a Matrix message: MSC4553, with Extera's fallback as the caption.
        // From elsewhere: Estuary's old mark (there is no original to embed).
        let forward = match &upload.forward_source {
            Some(source) if upload.forwarded => self.forward_object(source).await,
            _ => None,
        };
        let (caption, mentions, extra_content) = match forward {
            Some((object, _)) => {
                let via = self.via(Some(&object));
                let via: Vec<&str> = via.iter().map(String::as_str).collect();
                let (plain, html) = forward::caption(&object, &via);
                let mut extra = serde_json::Map::new();
                extra.insert(forward::KEY.to_owned(), serde_json::Value::Object(object));
                (
                    Some(TextMessageEventContent::html(plain, html)),
                    None,
                    Some(extra),
                )
            }
            None => {
                // Written like a text message: Markdown, with the people tagged linked.
                let (caption, mentions) = match upload.caption.filter(|c| !c.trim().is_empty()) {
                    Some(text) => {
                        let content = super::outgoing::content(
                            self.timeline.room(),
                            &text,
                            &upload.caption_mentions,
                        )
                        .await;
                        let caption = match content.msgtype {
                            MessageType::Text(text) => text,
                            other => TextMessageEventContent::plain(other.body()),
                        };
                        (Some(caption), content.mentions)
                    }
                    None => (None, None),
                };
                match (&private_from, &upload.reply_to) {
                    (Some(from), Some(target)) => {
                        use matrix_sdk::ruma::events::room::message::MessageFormat;
                        let (text, html) = caption.as_ref().map_or_else(Default::default, |c| {
                            let html = c
                                .formatted
                                .as_ref()
                                .filter(|f| f.format == MessageFormat::Html)
                                .map(|f| f.body.clone());
                            (c.body.clone(), html)
                        });
                        let (original, plain, html) = self
                            .private_reply_text(from, target, &text, html.as_deref())
                            .await?;
                        (
                            Some(TextMessageEventContent::html(plain, html)),
                            mentions,
                            Some(private_reply::extra(&original)),
                        )
                    }
                    _ => (
                        caption,
                        mentions,
                        upload.forwarded.then(super::message_info::forwarded_marker),
                    ),
                }
            }
        };
        let config = AttachmentConfig {
            info: Some(info),
            thumbnail,
            caption,
            mentions,
            in_reply_to,
            extra_content,
            ..Default::default()
        };
        let mime = upload
            .mimetype
            .parse::<mime::Mime>()
            .unwrap_or(mime::APPLICATION_OCTET_STREAM);
        self.timeline
            .send_attachment(
                AttachmentSource::Data {
                    bytes,
                    filename: upload.filename,
                },
                mime,
                config,
            )
            .use_send_queue()
            .await
            .map_err(|e| CoreError::network(format!("cannot send the file: {e}")))
    }

    async fn send_location(
        &self,
        latitude: f64,
        longitude: f64,
        description: Option<String>,
    ) -> Result<(), CoreError> {
        use matrix_sdk::ruma::events::room::message::{
            LocationMessageEventContent, MessageType, RoomMessageEventContent,
        };
        let geo_uri = format!("geo:{latitude},{longitude}");
        let body = description.unwrap_or_else(|| format!("Location was shared at {geo_uri}"));
        let content = RoomMessageEventContent::new(MessageType::Location(
            LocationMessageEventContent::new(body, geo_uri),
        ));
        self.timeline
            .send(content.into())
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot share the place: {e}")))
    }

    /// Matrix has no contact messages: the card goes as a `.vcf` file, which phones import.
    async fn send_contact(&self, name: String, vcard: String) -> Result<(), CoreError> {
        use matrix_sdk::{
            attachment::{AttachmentInfo, BaseFileInfo},
            ruma::UInt,
        };
        use matrix_sdk_ui::timeline::{AttachmentConfig, AttachmentSource};

        let bytes = vcard.into_bytes();
        let size = UInt::new(bytes.len() as u64);
        let safe: String = name
            .chars()
            .map(|c| {
                if c.is_alphanumeric() || c == ' ' || c == '-' {
                    c
                } else {
                    '_'
                }
            })
            .collect();
        let config = AttachmentConfig {
            info: Some(AttachmentInfo::File(BaseFileInfo { size })),
            ..Default::default()
        };
        let mime = "text/vcard"
            .parse::<mime::Mime>()
            .unwrap_or(mime::TEXT_PLAIN);
        self.timeline
            .send_attachment(
                AttachmentSource::Data {
                    bytes,
                    filename: format!("{}.vcf", safe.trim()),
                },
                mime,
                config,
            )
            .use_send_queue()
            .await
            .map_err(|e| CoreError::network(format!("cannot share the contact: {e}")))
    }

    async fn send_private_reply(
        &self,
        body: String,
        mentions: Vec<estuary_base::api::types::Mention>,
        from_chat: String,
        event_id: String,
    ) -> Result<(), CoreError> {
        let answer = super::outgoing::content(self.timeline.room(), &body, &mentions).await;
        self.private_reply(answer, from_chat, event_id).await
    }

    async fn send_private_reply_formatted(
        &self,
        text: FormattedText,
        mentions: Vec<estuary_base::api::types::Mention>,
        from_chat: String,
        event_id: String,
    ) -> Result<(), CoreError> {
        let answer = super::outgoing::formatted(self.timeline.room(), &text, &mentions).await;
        self.private_reply(answer, from_chat, event_id).await
    }

    async fn send_formatted(
        &self,
        text: FormattedText,
        in_reply_to: Option<&str>,
        mentions: Vec<estuary_base::api::types::Mention>,
    ) -> Result<(), CoreError> {
        let content = super::outgoing::formatted(self.timeline.room(), &text, &mentions).await;
        match in_reply_to {
            Some(event_id) => {
                let target = EventId::parse(event_id)
                    .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
                self.timeline
                    .send_reply(content, target)
                    .await
                    .map(drop)
                    .map_err(|e| CoreError::network(format!("cannot send reply: {e}")))
            }
            None => {
                let content: RoomMessageEventContent = content.into();
                self.timeline
                    .send(content.into())
                    .await
                    .map(drop)
                    .map_err(|e| CoreError::network(format!("cannot send message: {e}")))
            }
        }
    }

    async fn edit_formatted(
        &self,
        event_id: &str,
        text: FormattedText,
        mentions: Vec<estuary_base::api::types::Mention>,
    ) -> Result<(), CoreError> {
        let item = self.item(event_id).await?;
        // The edit keeps the mentions, room links and custom emoji still in the text.
        let mut mentions = mentions;
        if let Some(message) = item.content().as_message() {
            super::outgoing::keep_references(message.msgtype(), &text.body, &mut mentions);
        }
        let content = super::outgoing::formatted(self.timeline.room(), &text, &mentions).await;
        self.timeline
            .edit(
                &item.identifier(),
                matrix_sdk::room::edit::EditedContent::RoomMessage(content),
            )
            .await
            .map_err(|e| CoreError::network(format!("cannot edit the message: {e}")))
    }

    async fn send_cute_event(&self, event: CuteEvent) -> Result<(), CoreError> {
        let content: RoomMessageEventContent = super::outgoing::cute_event(event).into();
        self.timeline
            .send(content.into())
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot send it: {e}")))
    }

    async fn toggle_reaction(&self, event_id: &str, key: &str) -> Result<(), CoreError> {
        let item = self.item(event_id).await?;
        // A custom emoji (MSC4027): the picture is the key; its shortcode goes along, for
        // clients that show it as text.
        let extra = if key.starts_with("mxc://") {
            super::extras::image_packs(self.timeline.room())
                .await
                .unwrap_or_default()
                .into_iter()
                .flat_map(|pack| pack.images)
                .find(|image| image.url == key)
                .map(|image| {
                    let shortcode = serde_json::Value::String(format!(":{}:", image.shortcode));
                    serde_json::Map::from_iter([
                        ("shortcode".to_owned(), shortcode.clone()),
                        ("com.beeper.reaction.shortcode".to_owned(), shortcode),
                    ])
                })
        } else {
            None
        };
        self.timeline
            .toggle_reaction_with_extra_content(&item.identifier(), key, extra)
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot react: {e}")))
    }

    async fn edit(
        &self,
        event_id: &str,
        body: String,
        mentions: Vec<estuary_base::api::types::Mention>,
    ) -> Result<(), CoreError> {
        let item = self.item(event_id).await?;
        // The edit keeps the mentions, room links and custom emoji still in the text.
        let mut mentions = mentions;
        if let Some(message) = item.content().as_message() {
            super::outgoing::keep_references(message.msgtype(), &body, &mut mentions);
        }
        let content = super::outgoing::content(self.timeline.room(), &body, &mentions).await;
        self.timeline
            .edit(
                &item.identifier(),
                matrix_sdk::room::edit::EditedContent::RoomMessage(content),
            )
            .await
            .map_err(|e| CoreError::network(format!("cannot edit the message: {e}")))
    }

    async fn delete(&self, event_id: &str) -> Result<(), CoreError> {
        let item = self.item(event_id).await?;
        self.timeline
            .redact(&item.identifier(), None)
            .await
            .map_err(|e| CoreError::network(format!("cannot delete the message: {e}")))
    }

    async fn set_typing(&self, typing: bool) -> Result<(), CoreError> {
        if typing {
            self.prepare_encryption();
        }
        if typing && !self.reads.sends_typing() {
            return Ok(());
        }
        self.timeline
            .room()
            .typing_notice(typing)
            .await
            .map_err(|e| CoreError::network(format!("cannot send typing: {e}")))
    }

    fn typing(&self) -> BoxStream<'static, Vec<String>> {
        let room = self.timeline.room().clone();
        let own = self.own.clone();
        let (guard, rx) = room.subscribe_to_typing_notifications();
        stream::unfold((rx, guard, room), move |(mut rx, guard, room)| {
            let own = own.clone();
            async move {
                loop {
                    match rx.recv().await {
                        Ok(users) => {
                            let mut names = Vec::new();
                            for user in users.iter().filter(|u| Some(*u) != own.as_ref()) {
                                let name = match room.get_member_no_sync(user).await {
                                    Ok(Some(member)) => {
                                        member.display_name().map(ToOwned::to_owned)
                                    }
                                    _ => None,
                                };
                                names.push(name.unwrap_or_else(|| user.localpart().to_owned()));
                            }
                            return Some((names, (rx, guard, room)));
                        }
                        Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => {}
                        Err(tokio::sync::broadcast::error::RecvError::Closed) => return None,
                    }
                }
            }
        })
        .boxed()
    }
}
