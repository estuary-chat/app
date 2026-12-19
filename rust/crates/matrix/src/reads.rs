//! "Mark as read" that shows at once and isn't lost offline.
//!
//! matrix-sdk lowers a room's unread count only when the server echoes the read receipt back
//! through sync, so the inbox would lag behind the user, and a receipt that fails to send
//! (offline) would be dropped. Here a read chat shows as read right away (until a newer message
//! arrives), and the latest unsent receipt per room is kept and sent again later. One entry per
//! room: a newer read replaces the older one, so this never grows past the number of rooms.

use std::{
    collections::HashMap,
    sync::{
        Mutex, PoisonError,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

use matrix_sdk::{
    Client,
    ruma::{
        OwnedEventId, OwnedRoomId, api::client::receipt::create_receipt::v3::ReceiptType,
        events::receipt::ReceiptThread,
    },
};
use tokio::sync::Notify;
use tracing::debug;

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

    /// The receipt for `room` reached the server.
    pub(super) fn sent(&self, room: &OwnedRoomId) {
        if let Some(read) = self.lock().get_mut(room) {
            read.unsent = None;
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

    /// Sends the receipts that failed before, now and then, until each one goes through. With
    /// none waiting, it sleeps until a read is marked: no timer while every receipt went through.
    pub(super) async fn resend(&self, client: Client) {
        loop {
            let waiting = self.lock().values().any(|read| read.unsent.is_some());
            if !waiting {
                self.marked.notified().await;
            }
            tokio::time::sleep(Duration::from_secs(30)).await;
            let unsent: Vec<(OwnedRoomId, OwnedEventId)> = self
                .lock()
                .iter()
                .filter_map(|(room, read)| read.unsent.clone().map(|e| (room.clone(), e)))
                .collect();
            for (room_id, event) in unsent {
                let Some(room) = client.get_room(&room_id) else {
                    self.lock().remove(&room_id);
                    continue;
                };
                match room
                    .send_single_receipt(self.receipt_type(), ReceiptThread::Unthreaded, event)
                    .await
                {
                    Ok(()) => self.sent(&room_id),
                    Err(e) => debug!("read receipt still not sent: {e}"),
                }
            }
        }
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, HashMap<OwnedRoomId, Read>> {
        self.rooms.lock().unwrap_or_else(PoisonError::into_inner)
    }
}
