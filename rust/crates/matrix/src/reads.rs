//! "Mark as read" that shows at once and isn't lost offline.
//!
//! matrix-sdk lowers a room's unread count only when the server echoes the read receipt back
//! through sync, so the inbox would lag behind the user, and a receipt that fails to send
//! (offline) would be dropped. Here a read chat shows as read right away (until a newer message
//! arrives), and the latest unsent receipt per room is kept, saved (so it survives the app being
//! closed) and sent again later. One entry per room: a newer read replaces the older one, so
//! this never grows past the number of rooms.

use std::{
    collections::HashMap,
    sync::{
        Mutex, PoisonError,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

use matrix_sdk::{
    Client, Room,
    ruma::{
        EventId, OwnedEventId, OwnedRoomId, api::client::receipt::create_receipt::v3::ReceiptType,
        events::receipt::ReceiptThread,
    },
};
use serde::{Deserialize, Serialize};
use tokio::sync::Notify;
use tracing::{debug, warn};

use super::index::MessageIndex;
use estuary_base::api::types::ChatSummary;

struct Read {
    /// Messages up to this time count as read.
    until_ms: u64,
    /// The receipt to send, until it is sent.
    unsent: Option<OwnedEventId>,
}

#[derive(Default)]
pub(super) struct Reads {
    rooms: Mutex<HashMap<OwnedRoomId, Read>>,
    /// The inbox should be redrawn.
    pub(super) changed: Notify,
    /// A read was marked, its receipt maybe not sent yet ([`Self::resend`]).
    marked: Notify,
    /// The user turned read receipts off: receipts are private (only their own devices see
    /// them).
    private_receipts: AtomicBool,
    /// The user turned typing notifications off.
    no_typing: AtomicBool,
}

const META_RECEIPTS: &str = "send_read_receipts";
const META_TYPING: &str = "send_typing";
/// The receipts still to send ([`Unsent`]s, JSON).
const META_UNSENT: &str = "unsent_reads";

/// How long a receipt just marked has to go out by itself before it's saved and sent again.
const GRACE: Duration = Duration::from_secs(5);
/// Between tries of the receipts that can't be sent.
const RETRY: Duration = Duration::from_secs(25);

/// A receipt that couldn't be sent yet, as saved.
#[derive(Serialize, Deserialize)]
struct Unsent {
    room: OwnedRoomId,
    event: OwnedEventId,
    until_ms: u64,
}

/// The account's privacy choices (kept with the message index).
impl Reads {
    pub(super) fn receipt_type(&self) -> ReceiptType {
        if self.private_receipts.load(Ordering::Relaxed) {
            ReceiptType::ReadPrivate
        } else {
            ReceiptType::Read
        }
    }

    pub(super) fn sends_typing(&self) -> bool {
        !self.no_typing.load(Ordering::Relaxed)
    }

    pub(super) fn prefs(&self) -> estuary_base::api::types::AccountPrefs {
        estuary_base::api::types::AccountPrefs {
            send_read_receipts: !self.private_receipts.load(Ordering::Relaxed),
            send_typing: self.sends_typing(),
        }
    }

    fn apply_prefs(&self, prefs: &estuary_base::api::types::AccountPrefs) {
        self.private_receipts
            .store(!prefs.send_read_receipts, Ordering::Relaxed);
        self.no_typing.store(!prefs.send_typing, Ordering::Relaxed);
    }

    pub(super) async fn load_prefs(&self, index: &super::index::MessageIndex) {
        let on = |v: Option<String>| v.as_deref() != Some("0");
        let receipts = on(index.meta(META_RECEIPTS).await.ok().flatten());
        let typing = on(index.meta(META_TYPING).await.ok().flatten());
        self.apply_prefs(&estuary_base::api::types::AccountPrefs {
            send_read_receipts: receipts,
            send_typing: typing,
        });
    }

    pub(super) async fn save_prefs(
        &self,
        index: &super::index::MessageIndex,
        prefs: estuary_base::api::types::AccountPrefs,
    ) -> Result<(), estuary_base::error::CoreError> {
        self.apply_prefs(&prefs);
        let flag = |on: bool| if on { "1" } else { "0" }.to_owned();
        index
            .set_meta(META_RECEIPTS, flag(prefs.send_read_receipts))
            .await?;
        index.set_meta(META_TYPING, flag(prefs.send_typing)).await
    }
}

impl Reads {
    /// The user read `room` up to `until_ms` (receipt for `event` not sent yet).
    pub(super) fn mark(&self, room: OwnedRoomId, until_ms: u64, event: Option<OwnedEventId>) {
        self.lock().insert(
            room,
            Read {
                until_ms,
                unsent: event,
            },
        );
        self.changed.notify_one();
        self.marked.notify_one();
    }

    /// The receipt for `event` of `room` reached the server (one for a newer event, marked
    /// meanwhile, still has to).
    pub(super) fn sent(&self, room: &OwnedRoomId, event: &EventId) {
        if let Some(read) = self.lock().get_mut(room)
            && read.unsent.as_deref() == Some(event)
        {
            read.unsent = None;
        }
    }

    /// Sends `event`'s receipt for `room` (read up to there); if it can't go now, it stays with
    /// the unsent ones ([`Self::resend`]).
    pub(super) async fn send(&self, room: &Room, event: OwnedEventId) {
        let id = room.room_id().to_owned();
        match room
            .send_single_receipt(
                self.receipt_type(),
                ReceiptThread::Unthreaded,
                event.clone(),
            )
            .await
        {
            Ok(()) => self.sent(&id, &event),
            Err(e) => debug!("read receipt not sent yet: {e}"),
        }
    }

    /// Shows rooms read here as read, and forgets reads the server caught up with or that a
    /// newer message made stale.
    pub(super) fn apply(&self, rows: &mut [ChatSummary]) {
        let mut rooms = self.lock();
        if rooms.is_empty() {
            return;
        }
        for row in rows {
            let Ok(id) = OwnedRoomId::try_from(row.chat.id.as_str()) else {
                continue;
            };
            let Some(read) = rooms.get(&id) else {
                continue;
            };
            let newer = row.last_activity_ms.is_some_and(|at| at > read.until_ms);
            let confirmed = row.unread_count == 0 && !row.is_marked_unread;
            if !newer {
                row.unread_count = 0;
                row.mention_count = 0;
                row.is_marked_unread = false;
            }
            if read.unsent.is_none() && (confirmed || newer) {
                rooms.remove(&id);
            }
        }
    }

    /// Sends the receipts that failed before (saved by an earlier run too), now and then, until
    /// each one goes through. With none waiting, it sleeps until a read is marked: no timer while
    /// every receipt went through.
    pub(super) async fn resend(&self, client: Client, index: MessageIndex) {
        let mut saved = self.load_unsent(&index).await;
        loop {
            if self.unsent().is_empty() {
                if saved {
                    save_unsent(&index, &[]).await;
                    saved = false;
                }
                self.marked.notified().await;
                tokio::time::sleep(GRACE).await;
            }
            let unsent = self.unsent();
            if unsent.is_empty() {
                continue;
            }
            save_unsent(&index, &unsent).await;
            saved = true;
            for read in unsent {
                match client.get_room(&read.room) {
                    Some(room) => self.send(&room, read.event).await,
                    None => {
                        self.lock().remove(&read.room);
                    }
                }
            }
            if !self.unsent().is_empty() {
                tokio::time::sleep(RETRY).await;
            }
        }
    }

    fn unsent(&self) -> Vec<Unsent> {
        self.lock()
            .iter()
            .filter_map(|(room, read)| {
                Some(Unsent {
                    room: room.clone(),
                    event: read.unsent.clone()?,
                    until_ms: read.until_ms,
                })
            })
            .collect()
    }

    /// Takes up the receipts an earlier run couldn't send; whether there were any.
    async fn load_unsent(&self, index: &MessageIndex) -> bool {
        let saved: Vec<Unsent> = index
            .meta(META_UNSENT)
            .await
            .ok()
            .flatten()
            .and_then(|json| serde_json::from_str(&json).ok())
            .unwrap_or_default();
        if saved.is_empty() {
            return false;
        }
        {
            let mut rooms = self.lock();
            for read in saved {
                // Read again since the app started: that one is newer.
                rooms.entry(read.room).or_insert(Read {
                    until_ms: read.until_ms,
                    unsent: Some(read.event),
                });
            }
        }
        self.changed.notify_one();
        true
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, HashMap<OwnedRoomId, Read>> {
        self.rooms.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

async fn save_unsent(index: &MessageIndex, unsent: &[Unsent]) {
    let json = serde_json::to_string(unsent).unwrap_or_else(|_| "[]".to_owned());
    if let Err(e) = index.set_meta(META_UNSENT, json).await {
        warn!("cannot save the read receipts still to send: {e}");
    }
}

#[cfg(test)]
mod tests {
    use matrix_sdk::ruma::{event_id, room_id};

    use super::*;

    #[test]
    fn a_receipt_sent_late_leaves_the_newer_one_waiting() {
        let reads = Reads::default();
        let room = room_id!("!a:example.org").to_owned();
        reads.mark(room.clone(), 1, Some(event_id!("$old").to_owned()));
        reads.mark(room.clone(), 2, Some(event_id!("$new").to_owned()));
        reads.sent(&room, event_id!("$old"));
        let unsent = reads.unsent();
        assert_eq!(unsent.len(), 1);
        assert_eq!(unsent[0].event, "$new");
        reads.sent(&room, event_id!("$new"));
        assert!(reads.unsent().is_empty());
    }
}
