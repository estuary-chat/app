//! Group events in the chat: people added, joining, leaving or removed, made admins or no longer
//! admins, a new subject or description, the group created. They come as WhatsApp's group
//! notifications ([`Event::GroupUpdate`](whatsapp_rust::prelude::Event)) and are stored as
//! [`StoredBody::Group`] messages, with who made the change as the sender, so the chat shows
//! them where they happened, like WhatsApp's own "Alice added Bob".

use tracing::warn;
use whatsapp_rust::{
    Jid,
    types::events::{ChatThemeUpdate, GroupUpdate},
    wacore::stanza::groups::{GroupNotificationAction, GroupParticipantInfo},
    wacore_binary::JidExt as _,
};

use super::{
    WhatsAppNetwork,
    messages::{NewMessage, Status, StoredBody, StoredGroupEvent},
};
use estuary_base::api::types::{MembershipChange, StateChange};

/// The event `update` stands for, if the chat shows it.
pub(crate) fn event_of(update: &GroupUpdate) -> Option<StoredGroupEvent> {
    let actor = update
        .participant_pn
        .as_ref()
        .or(update.participant.as_ref())
        .map(|jid| jid.to_non_ad().to_string());
    // Whether the change was made by the only person it's about (joining or leaving themselves).
    let by_themselves = |people: &[String]| {
        actor
            .as_ref()
            .is_none_or(|actor| people.len() == 1 && &people[0] == actor)
    };
    Some(match &*update.action {
        GroupNotificationAction::Add { participants, .. } => {
            let people = people(participants);
            if people.is_empty() {
                return None;
            }
            if by_themselves(&people) {
                StoredGroupEvent::Joined { people }
            } else {
                StoredGroupEvent::Added { people }
            }
        }
        GroupNotificationAction::Remove { participants, .. } => {
            let people = people(participants);
            if people.is_empty() {
                return None;
            }
            if by_themselves(&people) {
                StoredGroupEvent::Left { people }
            } else {
                StoredGroupEvent::Removed { people }
            }
        }
        GroupNotificationAction::Promote { participants, .. } => StoredGroupEvent::Promoted {
            people: non_empty(people(participants))?,
        },
        GroupNotificationAction::Demote { participants, .. } => StoredGroupEvent::Demoted {
            people: non_empty(people(participants))?,
        },
        GroupNotificationAction::Subject { subject, .. } => StoredGroupEvent::Renamed {
            subject: subject.trim().to_owned(),
        },
        GroupNotificationAction::Description { description, .. } => StoredGroupEvent::Described {
            description: description
                .as_deref()
                .map(str::trim)
                .filter(|d| !d.is_empty())
                .map(ToOwned::to_owned),
        },
        GroupNotificationAction::Create { .. } => StoredGroupEvent::Created,
        _ => return None,
    })
}

fn non_empty(people: Vec<String>) -> Option<Vec<String>> {
    (!people.is_empty()).then_some(people)
}

/// The people of a notification, by phone-number JID when known, else LID (each once).
fn people(participants: &[GroupParticipantInfo]) -> Vec<String> {
    let mut people: Vec<String> = Vec::new();
    for participant in participants {
        let jid = participant
            .phone_number
            .as_ref()
            .unwrap_or(&participant.jid)
            .to_non_ad()
            .to_string();
        if !people.contains(&jid) {
            people.push(jid);
        }
    }
    people
}

/// The room event to show for `event`, naming people with `name` (by JID).
pub(crate) fn state_change(event: &StoredGroupEvent, name: impl Fn(&str) -> String) -> StateChange {
    let names = |people: &[String]| {
        people
            .iter()
            .map(|jid| name(jid))
            .collect::<Vec<_>>()
            .join(", ")
    };
    let membership = |people: &[String], change| StateChange::Membership {
        user: names(people),
        change,
    };
    match event {
        StoredGroupEvent::Added { people } => membership(people, MembershipChange::Added),
        StoredGroupEvent::Joined { people } => membership(people, MembershipChange::Joined),
        StoredGroupEvent::Left { people } => membership(people, MembershipChange::Left),
        StoredGroupEvent::Removed { people } => membership(people, MembershipChange::Kicked),
        StoredGroupEvent::Promoted { people } => StateChange::AdminChanged {
            user: names(people),
            admin: true,
        },
        StoredGroupEvent::Demoted { people } => StateChange::AdminChanged {
            user: names(people),
            admin: false,
        },
        StoredGroupEvent::Renamed { subject } => StateChange::RoomNameChanged {
            name: (!subject.is_empty()).then(|| subject.clone()),
        },
        StoredGroupEvent::Described { description } => StateChange::RoomTopicChanged {
            topic: description.clone(),
        },
        StoredGroupEvent::Created => StateChange::RoomCreated,
        StoredGroupEvent::ThemeChanged { by, cleared } => StateChange::ChatThemeChanged {
            user: name(by),
            cleared: *cleared,
        },
    }
}

impl WhatsAppNetwork {
    /// Keeps group notification `update` in its chat, if it's an event the chat shows.
    pub(super) async fn record_group_event(&self, update: &GroupUpdate) {
        let Some(event) = event_of(update) else {
            return;
        };
        let chat = update.group_jid.to_non_ad().to_string();
        let actor: Option<Jid> = update
            .participant_pn
            .clone()
            .or_else(|| update.participant.clone())
            .map(|jid| jid.to_non_ad());
        let own = self.client_opt().map(|client| [client.pn(), client.lid()]);
        let from_me = actor.as_ref().is_some_and(|actor| {
            own.iter()
                .flatten()
                .flatten()
                .any(|own| own.user == actor.user)
        });
        let sender = match &actor {
            Some(actor) => match self.identity(actor, None).await {
                Ok(id) => id,
                Err(_) => actor.to_string(),
            },
            None => chat.clone(),
        };
        let timestamp_ms = update.timestamp.as_millis();
        // The same notification can arrive again (offline delivery): the same id each time.
        let id = format!(
            "group-{}-{}",
            update
                .notification_id
                .clone()
                .unwrap_or_else(|| timestamp_ms.to_string()),
            update.action_index
        );
        let message = NewMessage {
            chat: chat.clone(),
            id,
            sender: sender.clone(),
            sender_name: update.notify.clone().filter(|n| !n.trim().is_empty()),
            from_me,
            timestamp_ms,
            body: StoredBody::Group { event },
            media: None,
            status: Status::Sent,
            wire_chat: chat,
            wire_sender: actor.map_or(sender, |actor| actor.to_string()),
            is_group: true,
            reply_to: None,
            forwarded: 0,
            thread_root: None,
        };
        if let Err(e) = self.store.insert(message, false).await {
            warn!("cannot keep a WhatsApp group event: {e}");
        }
    }

    /// Someone set or removed the chat's shared theme: a line in the chat, as WhatsApp shows.
    /// The theme itself (WhatsApp's own colour schemes and wallpapers) isn't applied.
    pub(super) async fn record_theme_change(&self, update: &ChatThemeUpdate) {
        let chat = match self.chat_id_of(&update.chat).await {
            Ok(chat) => chat,
            Err(e) => {
                warn!("cannot place a WhatsApp chat theme change: {e}");
                return;
            }
        };
        let actor = update.sender.to_non_ad();
        let sender = match self.identity(&actor, None).await {
            Ok(id) => id,
            Err(_) => actor.to_string(),
        };
        let message = NewMessage {
            chat,
            // The same change can arrive again: its message's id each time.
            id: format!("theme-{}", update.message_id),
            sender: sender.clone(),
            sender_name: None,
            from_me: update.is_from_me,
            timestamp_ms: update.timestamp.as_millis(),
            body: StoredBody::Group {
                event: StoredGroupEvent::ThemeChanged {
                    by: sender,
                    cleared: update.clear_theme,
                },
            },
            media: None,
            status: Status::Sent,
            wire_chat: update.chat.to_non_ad().to_string(),
            wire_sender: actor.to_string(),
            is_group: update.chat.is_group(),
            reply_to: None,
            forwarded: 0,
            thread_root: None,
        };
        if let Err(e) = self.store.insert(message, false).await {
            warn!("cannot keep a WhatsApp chat theme change: {e}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn theme_changes_name_who_made_them() {
        let name = |jid: &str| jid.split('@').next().unwrap_or(jid).to_owned();
        let event = StoredGroupEvent::ThemeChanged {
            by: "111@s.whatsapp.net".into(),
            cleared: true,
        };
        assert_eq!(event.people(), ["111@s.whatsapp.net".to_owned()]);
        assert_eq!(
            state_change(&event, name),
            StateChange::ChatThemeChanged {
                user: "111".into(),
                cleared: true
            }
        );
    }

    #[test]
    fn shows_events_as_room_events() {
        let name = |jid: &str| jid.split('@').next().unwrap_or(jid).to_owned();
        let people = vec!["111@s.whatsapp.net".to_owned(), "222@lid".to_owned()];
        assert_eq!(
            state_change(
                &StoredGroupEvent::Added {
                    people: people.clone()
                },
                name
            ),
            StateChange::Membership {
                user: "111, 222".into(),
                change: MembershipChange::Added
            }
        );
        assert_eq!(
            state_change(&StoredGroupEvent::Removed { people }, name),
            StateChange::Membership {
                user: "111, 222".into(),
                change: MembershipChange::Kicked
            }
        );
        assert_eq!(
            state_change(
                &StoredGroupEvent::Promoted {
                    people: vec!["333@s.whatsapp.net".into()]
                },
                name
            ),
            StateChange::AdminChanged {
                user: "333".into(),
                admin: true
            }
        );
        assert_eq!(
            state_change(&StoredGroupEvent::Described { description: None }, name),
            StateChange::RoomTopicChanged { topic: None }
        );
    }

    #[test]
    fn events_are_stored_as_json() {
        let body = StoredBody::Group {
            event: StoredGroupEvent::Left {
                people: vec!["1@s.whatsapp.net".into()],
            },
        };
        let json = serde_json::to_string(&body).unwrap();
        assert_eq!(
            json,
            r#"{"type":"group","event":{"change":"left","people":["1@s.whatsapp.net"]}}"#
        );
        assert_eq!(serde_json::from_str::<StoredBody>(&json).unwrap(), body);
    }
}
