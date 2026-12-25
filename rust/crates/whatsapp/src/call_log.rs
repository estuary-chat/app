//! Calls in chats: one entry per call ([`StoredBody::Call`], shown as a room event), from the
//! calls this device saw (offers that rang, calls made or answered here; see `calls`) and from
//! WhatsApp's own call history: calls taken on the phone (synced through app state) and the
//! history from when this device was linked. The same call from several places is one entry (id
//! `call-<call id>`); the latest record of it wins.

use estuary_base::api::types::{CallOutcome, StateChange};
use tracing::warn;
use whatsapp_rust::{
    Jid,
    prelude::wa::{self, call_log_record::CallResult},
};

use super::{
    WhatsAppNetwork,
    messages::{NewMessage, Status, StoredBody},
};

/// One call, to put in its chat.
#[derive(Debug, Clone)]
pub(crate) struct CallEntry {
    pub(crate) call_id: String,
    /// The chat: the other person, or the group of a group call.
    pub(crate) chat: String,
    pub(crate) is_group: bool,
    /// Who made it; `None`: the user.
    pub(crate) caller: Option<String>,
    pub(crate) video: bool,
    pub(crate) outcome: CallOutcome,
    pub(crate) duration_secs: Option<u32>,
    /// When it started (Unix ms).
    pub(crate) at_ms: i64,
}

/// A call's room event, for its stored body.
pub(crate) fn state_change(body: &StoredBody) -> Option<StateChange> {
    match body {
        StoredBody::Call {
            video,
            outcome,
            duration_secs,
        } => Some(StateChange::CallLog {
            video: *video,
            outcome: *outcome,
            duration_secs: *duration_secs,
        }),
        _ => None,
    }
}

/// How a call in WhatsApp's history went; `None` for calls that haven't happened yet.
fn outcome_of(result: Option<CallResult>, duration_secs: Option<u32>) -> Option<CallOutcome> {
    Some(match result? {
        CallResult::CONNECTED => CallOutcome::Answered,
        CallResult::REJECTED => CallOutcome::Declined,
        CallResult::ACCEPTEDELSEWHERE => CallOutcome::AnsweredElsewhere,
        // The caller gave up, or nobody answered.
        CallResult::MISSED | CallResult::CANCELLED | CallResult::ABANDONED => CallOutcome::Missed,
        CallResult::FAILED | CallResult::UNAVAILABLE | CallResult::INVALID => CallOutcome::Failed,
        // Still going on: answered if it already lasted, else started.
        CallResult::ONGOING if duration_secs.is_some_and(|d| d > 0) => CallOutcome::Answered,
        CallResult::ONGOING => CallOutcome::Started,
        _ => return None,
    })
}

impl WhatsAppNetwork {
    /// Puts a call in its chat (or updates its entry).
    pub(crate) async fn log_call(&self, entry: CallEntry) {
        let Ok(own) = self.own_id().await else {
            return;
        };
        let from_me = entry.caller.is_none();
        let sender = entry.caller.unwrap_or(own);
        let message = NewMessage {
            chat: entry.chat.clone(),
            id: format!("call-{}", entry.call_id),
            sender: sender.clone(),
            sender_name: None,
            from_me,
            timestamp_ms: entry.at_ms,
            body: StoredBody::Call {
                video: entry.video,
                outcome: entry.outcome,
                duration_secs: entry.duration_secs.filter(|d| *d > 0),
            },
            media: None,
            status: Status::Sent,
            wire_chat: entry.chat,
            wire_sender: sender,
            is_group: entry.is_group,
            reply_to: None,
            forwarded: 0,
            thread_root: None,
        };
        if let Err(e) = self.store.put_call(message).await {
            warn!("cannot keep a WhatsApp call in its chat: {e}");
        }
    }

    /// A call from WhatsApp's history: `creator` made it (`from_me`: the user) at `at_ms`.
    /// `call_id`: its id when known apart from the record.
    pub(crate) async fn log_recorded_call(
        &self,
        record: &wa::CallLogRecord,
        call_id: Option<&str>,
        creator: Option<&Jid>,
        from_me: Option<bool>,
        at_ms: Option<i64>,
    ) {
        let Some(call_id) = call_id
            .map(ToOwned::to_owned)
            .or_else(|| record.call_id.clone())
            .filter(|id| !id.is_empty())
        else {
            return;
        };
        let Some(from_me) = from_me else {
            return;
        };
        let duration_secs = record.duration.and_then(|d| u32::try_from(d).ok());
        let Some(outcome) = outcome_of(record.call_result, duration_secs) else {
            return;
        };
        let at_ms = at_ms
            .or_else(|| record.start_time.map(|s| s.saturating_mul(1000)))
            .unwrap_or_else(|| chrono::Utc::now().timestamp_millis());
        let group = record
            .group_jid
            .as_deref()
            .filter(|g| !g.is_empty())
            .and_then(|g| g.parse::<Jid>().ok());
        let caller = match (from_me, creator) {
            (true, _) => None,
            (false, Some(creator)) => match self.identity(creator, None).await {
                Ok(id) => Some(id),
                Err(_) => return,
            },
            (false, None) => return,
        };
        let (chat, is_group) = if let Some(group) = group {
            (group.to_non_ad().to_string(), true)
        } else if let Some(caller) = &caller {
            (caller.clone(), false)
        } else {
            // The user's call: the person they called is among the participants.
            let Ok(own) = self.own_id().await else {
                return;
            };
            let mut peer = None;
            for jid in record
                .participants
                .iter()
                .filter_map(|p| p.user_jid.as_deref()?.parse::<Jid>().ok())
            {
                if let Ok(id) = self.identity(&jid, None).await
                    && id != own
                {
                    peer = Some(id);
                    break;
                }
            }
            let Some(peer) = peer else {
                return;
            };
            (peer, false)
        };
        self.log_call(CallEntry {
            call_id,
            chat,
            is_group,
            caller,
            video: record.is_video.unwrap_or(false),
            outcome,
            duration_secs,
            at_ms,
        })
        .await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn outcomes_of_recorded_calls() {
        assert_eq!(
            outcome_of(Some(CallResult::CONNECTED), Some(91)),
            Some(CallOutcome::Answered)
        );
        assert_eq!(
            outcome_of(Some(CallResult::CANCELLED), None),
            Some(CallOutcome::Missed)
        );
        assert_eq!(
            outcome_of(Some(CallResult::ACCEPTEDELSEWHERE), None),
            Some(CallOutcome::AnsweredElsewhere)
        );
        assert_eq!(outcome_of(Some(CallResult::UPCOMING), None), None);
        assert_eq!(outcome_of(None, None), None);
    }
}
