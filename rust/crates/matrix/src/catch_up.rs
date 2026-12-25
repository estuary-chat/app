//! Chats sliding sync brings too little of.
//!
//! The room list gets one event per room. When that one isn't a message (someone joined, a
//! setting changed) or can't be decrypted, matrix-sdk has no latest message for the room, so the
//! chat had no preview and no time and sank to the end of the list. That is how a chat started
//! on another device a few days ago seemed to be missing. Such a chat takes its newest event's
//! time, and once a session a page of its history is fetched, in which the latest message is
//! usually found.
//!
//! Rooms the user is in that sync hasn't brought at all are asked for by name.

use std::{
    collections::HashSet,
    sync::{Arc, LazyLock, Mutex, PoisonError},
    time::Duration,
};

use matrix_sdk::{
    Client, Room, RoomState,
    ruma::{OwnedEventId, OwnedRoomId, api::client::membership::joined_rooms},
};
use matrix_sdk_ui::sync_service::{State, SyncService};
use tokio::sync::Semaphore;
use tracing::{debug, info};

use super::{convert, subscriptions::RoomSubscriptions};
use estuary_base::runtime;

/// How much history a chat without a latest message gets.
const PAGE: u16 = 20;

/// Chats (own user and room) whose history was asked for since the app started.
static FILLED: LazyLock<Mutex<HashSet<(String, OwnedRoomId)>>> = LazyLock::new(Mutex::default);
/// A few at a time: a new sign-in may have many.
static SLOTS: Semaphore = Semaphore::const_new(2);

/// How long the room list has to bring every room before the missing ones are looked for.
const SETTLE: Duration = Duration::from_secs(60);
/// How often they are looked for.
const EVERY: Duration = Duration::from_secs(12 * 60 * 60);
/// How long a missing room stays subscribed: until sync brought it.
const HOLD: Duration = Duration::from_secs(120);

/// The newest event of `room` the event cache has, of any kind: its ID and time.
pub(super) async fn newest_event(room: &Room) -> Option<(OwnedEventId, u64)> {
    let client = room.client();
    let (cache, _guards) = client.event_cache()?.room(room.room_id()).await.ok()?;
    let events = cache.events().await.ok()?;
    events.iter().rev().find_map(|event| {
        Some((
            event.event_id()?.to_owned(),
            convert::millis(event.timestamp()?),
        ))
    })
}

/// Fetches a page of `room`'s history, once a session, in the background. matrix-sdk finds the
/// latest message in it, which updates the room list.
pub(super) fn fill_once(room: &Room) {
    let key = (room.own_user_id().to_string(), room.room_id().to_owned());
    if !FILLED
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .insert(key)
    {
        return;
    }
    let room = room.clone();
    runtime::handle().spawn(async move {
        let Ok(_slot) = SLOTS.acquire().await else {
            return;
        };
        let client = room.client();
        let Some(cache) = client.event_cache() else {
            return;
        };
        let Ok((cache, _guards)) = cache.room(room.room_id()).await else {
            return;
        };
        if let Err(e) = cache.pagination().run_backwards_once(PAGE).await {
            debug!("cannot fetch a quiet chat's history: {e}");
        }
    });
}

/// Looks now and then for rooms the user is in that sync hasn't brought, and subscribes to them
/// until it does.
pub(super) async fn find_missing_rooms(
    client: Client,
    sync: Arc<SyncService>,
    subscriptions: Arc<RoomSubscriptions>,
) {
    let mut states = sync.state();
    loop {
        while !matches!(states.get(), State::Running) {
            if states.next().await.is_none() {
                return;
            }
        }
        tokio::time::sleep(SETTLE).await;
        match client.send(joined_rooms::v3::Request::new()).await {
            Ok(response) => {
                let missing: Vec<OwnedRoomId> = response
                    .joined_rooms
                    .into_iter()
                    .filter(|id| {
                        client
                            .get_room(id)
                            .is_none_or(|room| room.state() != RoomState::Joined)
                    })
                    .collect();
                if !missing.is_empty() {
                    info!(
                        rooms = missing.len(),
                        "asking for rooms sync hasn't brought"
                    );
                    let _held: Vec<_> = missing.iter().map(|id| subscriptions.hold(id)).collect();
                    tokio::time::sleep(HOLD).await;
                }
            }
            Err(e) => debug!("cannot list the joined rooms: {e}"),
        }
        tokio::time::sleep(EVERY).await;
    }
}
