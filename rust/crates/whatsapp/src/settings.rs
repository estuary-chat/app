//! A WhatsApp chat's details and group settings for the chat info screen: members and admins,
//! who may edit info / send / add people, approvals, disappearing messages, the invite link;
//! plus blocking and the user's own profile.

use std::sync::Arc;

use tracing::warn;

use whatsapp_rust::{
    Jid,
    wacore::iq::groups::{
        GroupDescription, GroupSubject, MemberAddMode, MembershipApprovalMode, ParticipantType,
    },
    wacore_binary::JidExt,
};

use super::{WhatsAppNetwork, person_label};
use estuary_base::{
    api::types::{
        ChatAbilities, ChatChange, ChatDetails, ChatMember, ChatRef, ChatRole, HistoryShare,
        MemberAction, MemberState, NetworkKind, NotificationLevel, OwnProfile,
    },
    error::CoreError,
};

/// How far back the messages shared with people added to a group go (WhatsApp: 14 days).
const SHARED_HISTORY_WINDOW_MS: i64 = 14 * 24 * 60 * 60 * 1000;

/// The most messages shared with people added to a group (WhatsApp: 100).
const SHARED_HISTORY_MAX: u32 = 100;

/// How long the details of a group the user left wait for WhatsApp, which seldom gives them.
const LEFT_GROUP_WAIT: std::time::Duration = std::time::Duration::from_secs(5);

fn jid_of(id: &str) -> Result<Jid, CoreError> {
    if !id.contains('@') {
        // A phone number from the people search.
        let digits: String = id.chars().filter(char::is_ascii_digit).collect();
        return format!("{digits}@s.whatsapp.net")
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("not a WhatsApp number: {e}")));
    }
    id.parse()
        .map_err(|e| CoreError::invalid_argument(format!("not a WhatsApp id: {e}")))
}

fn failed<E: std::fmt::Display>(action: &'static str) -> impl Fn(E) -> CoreError {
    move |e| CoreError::network(format!("{action}: {e}"))
}

impl WhatsAppNetwork {
    /// Whether the user is an admin of group `chat` (from its details, usually known already).
    pub(crate) async fn is_group_admin(&self, chat: &str) -> bool {
        let (Ok(client), Ok(jid)) = (self.client(), chat.parse::<Jid>()) else {
            return false;
        };
        match client.groups().fetch_metadata(&jid).await {
            Ok(meta) => meta.participants.iter().any(|p| {
                (self.is_own(&p.jid) || p.phone_number.as_ref().is_some_and(|pn| self.is_own(pn)))
                    && p.participant_type.is_admin()
            }),
            Err(_) => false,
        }
    }

    pub(crate) fn is_own(&self, jid: &Jid) -> bool {
        let Some(client) = self.client_opt() else {
            return false;
        };
        [client.pn(), client.lid()]
            .into_iter()
            .flatten()
            .any(|own| own.user == jid.user)
    }

    pub(crate) async fn chat_details_impl(&self, chat: &str) -> Result<ChatDetails, CoreError> {
        let jid = jid_of(chat)?;
        let summary = self
            .chats
            .borrow()
            .as_ref()
            .and_then(|chats| chats.iter().find(|c| c.chat.id == chat).cloned());
        let mute_end = self.store.mute_end(chat).await.unwrap_or(None);
        let muted =
            mute_end.is_some_and(|end| end == -1 || end > chrono::Utc::now().timestamp_millis());
        let mut details = ChatDetails {
            chat: ChatRef {
                account_id: self.handle.id().to_string(),
                network: NetworkKind::WhatsApp,
                id: chat.to_owned(),
            },
            name: summary
                .as_ref()
                .map_or_else(|| person_label(None, chat), |s| s.name.clone()),
            topic: None,
            avatar_url: summary.as_ref().and_then(|s| s.avatar_url.clone()),
            is_direct: !jid.is_group(),
            is_space: false,
            is_encrypted: true,
            member_count: 2,
            own_role: ChatRole::Member,
            own_level: 0,
            can: ChatAbilities {
                send: true,
                pin: true,
                ..Default::default()
            },
            notifications: if muted {
                NotificationLevel::Mute
            } else {
                NotificationLevel::All
            },
            peer_id: None,
            peer_blocked: None,
            created_ms: None,
            room_version: None,
            canonical_alias: None,
            alt_aliases: Vec::new(),
            join_rule: None,
            history_visibility: None,
            guest_access: None,
            in_directory: None,
            power_levels: None,
            server_acl: None,
            only_admins_send: None,
            only_admins_edit_info: None,
            only_admins_add: None,
            approval_required: None,
            disappearing_seconds: None,
            muted_until_ms: mute_end.filter(|end| muted && *end > 0),
            admin_reports: None,
            restrict_forwarded: None,
            history_for_new_members: None,
            only_admins_share_link: None,
            peer_username: None,
            has_own_avatar: jid.is_group() && summary.as_ref().is_some_and(|s| s.avatar_url.is_some()),
            has_left: false,
            answers_in_threads: false,
        };
        if self.store.left_ms(chat).await?.is_some() {
            return Ok(self.left_group_details(details, &jid).await);
        }
        let client = self.client()?;
        if !jid.is_group() {
            details.peer_id = Some(chat.to_owned());
            details.peer_blocked = client.blocking().is_blocked(&jid).await.ok();
            details.disappearing_seconds = Some(self.chat_timer_seconds(chat).await);
            // Their About, where a group has its description (if their privacy lets us see it).
            let wire = match self.store.phone_of(chat).await.ok().flatten() {
                Some(digits) => format!("{digits}@s.whatsapp.net").parse().unwrap_or(jid),
                None => jid,
            };
            // Their username too, if they have one.
            let info = client
                .contacts()
                .get_user_info(std::slice::from_ref(&wire))
                .await
                .ok()
                .and_then(|mut infos| infos.drain().next().map(|(_, info)| info));
            details.peer_username = info
                .as_ref()
                .and_then(|info| info.username.as_ref())
                .map(ToString::to_string);
            details.topic = info
                .and_then(|info| info.status)
                .map(|about| about.trim().to_owned())
                .filter(|about| !about.is_empty());
            return Ok(details);
        }
        let meta = client
            .groups()
            .fetch_metadata(&jid)
            .await
            .map_err(failed("cannot load the group"))?;
        let own = meta.participants.iter().find(|p| {
            self.is_own(&p.jid) || p.phone_number.as_ref().is_some_and(|pn| self.is_own(pn))
        });
        let own_type = own.map(|p| p.participant_type);
        let admin = own_type.as_ref().is_some_and(ParticipantType::is_admin);
        let adds_open = matches!(meta.member_add_mode, Some(MemberAddMode::AllMemberAdd));
        details.own_role = match own_type {
            Some(ParticipantType::SuperAdmin) => ChatRole::Owner,
            Some(ParticipantType::Admin) => ChatRole::Admin,
            _ => ChatRole::Member,
        };
        details.own_level = match details.own_role {
            ChatRole::Owner => 100,
            ChatRole::Admin => 50,
            _ => 0,
        };
        details.can = ChatAbilities {
            send: !meta.is_announcement || admin,
            rename: !meta.is_locked || admin,
            change_topic: !meta.is_locked || admin,
            change_avatar: !meta.is_locked || admin,
            invite: admin || adds_open,
            kick: admin,
            change_roles: admin,
            change_group_settings: admin,
            manage_rooms: admin && meta.is_parent_group,
            pin: true,
            ..Default::default()
        };
        details.is_space = meta.is_parent_group;
        // A community's announcement group: whoever can't write there can still answer.
        details.answers_in_threads = meta.is_default_sub_group;
        details.topic = meta.description.clone().filter(|d| !d.is_empty());
        details.member_count = meta.participants.len() as u64;
        if meta.is_parent_group {
            // A community's own group lists only its admins: its size is its announcement
            // group's, recorded with the groups list.
            if let Ok(communities) = self.store.communities().await
                && let Some(count) = communities
                    .iter()
                    .find(|c| c.jid == chat)
                    .and_then(|c| c.member_count)
            {
                details.member_count = details.member_count.max(u64::from(count));
            }
        }
        details.created_ms = meta.creation_time.map(|s| s * 1000);
        details.only_admins_send = Some(meta.is_announcement);
        details.only_admins_edit_info = Some(meta.is_locked);
        details.only_admins_add = Some(!adds_open);
        details.approval_required = Some(meta.membership_approval);
        details.admin_reports = Some(meta.allow_admin_reports);
        details.restrict_forwarded = Some(meta.no_frequently_forwarded);
        details.history_for_new_members = Some(meta.has_group_history);
        details.only_admins_share_link = Some(!matches!(
            meta.member_link_mode,
            Some(whatsapp_rust::wacore::iq::groups::MemberLinkMode::AllMemberLink)
        ));
        details.disappearing_seconds = Some(
            meta.ephemeral
                .as_ref()
                .and_then(|e| e.expiration)
                .unwrap_or(0),
        );
        if let Some(subject) = meta.subject.clone().filter(|s| !s.is_empty()) {
            details.name = subject;
        }
        Ok(details)
    }

    /// `details` of a group the user left or was removed from. Nothing can be done in it any
    /// more. WhatsApp usually refuses what else there is to know, and there may be no connection:
    /// then it's what is known here.
    async fn left_group_details(&self, mut details: ChatDetails, jid: &Jid) -> ChatDetails {
        details.has_left = true;
        details.can = ChatAbilities::default();
        details.member_count = 0;
        details.disappearing_seconds = Some(self.chat_timer_seconds(&details.chat.id).await);
        let Some(client) = self.client_opt() else {
            return details;
        };
        let groups = client.groups();
        if let Ok(Ok(meta)) = tokio::time::timeout(LEFT_GROUP_WAIT, groups.fetch_metadata(jid)).await
        {
            details.topic = meta.description.clone().filter(|d| !d.is_empty());
            details.member_count = meta.participants.len() as u64;
            details.created_ms = meta.creation_time.map(|s| s * 1000);
            details.answers_in_threads = meta.is_default_sub_group;
            if let Some(subject) = meta.subject.clone().filter(|s| !s.is_empty()) {
                details.name = subject;
            }
        }
        details
    }

    pub(crate) async fn chat_members_impl(&self, chat: &str) -> Result<Vec<ChatMember>, CoreError> {
        let jid = jid_of(chat)?;
        // Who is in a group the user left, WhatsApp no longer says.
        if !jid.is_group() || self.store.left_ms(chat).await?.is_some() {
            return Ok(Vec::new());
        }
        let client = self.client()?;
        let meta = client
            .groups()
            .fetch_metadata(&jid)
            .await
            .map_err(failed("cannot load the members"))?;
        let mut members = Vec::with_capacity(meta.participants.len());
        let labels = self.store.member_labels(chat).await.unwrap_or_default();
        let asked: Vec<_> = meta
            .participants
            .iter()
            .map(|p| (&p.jid, p.phone_number.as_ref()))
            .collect();
        let people = self.identities(&asked).await?;
        for (p, person) in meta.participants.iter().zip(people) {
            let own = self.is_own(&p.jid);
            let name = if own {
                self.account
                    .borrow()
                    .display_name
                    .clone()
                    .unwrap_or_else(|| "You".to_owned())
            } else {
                person.name.unwrap_or_else(|| {
                    person_label(
                        p.phone_number.as_ref().map(ToString::to_string).as_deref(),
                        &p.jid.to_string(),
                    )
                })
            };
            let (role, level) = match p.participant_type {
                ParticipantType::SuperAdmin => (ChatRole::Owner, 100),
                ParticipantType::Admin => (ChatRole::Admin, 50),
                _ => (ChatRole::Member, 0),
            };
            // Their tag: as last set (stored from their messages), else as WhatsApp lists it.
            let label = labels.get(&person.id).cloned().or_else(|| {
                p.details
                    .as_ref()
                    .and_then(|d| d.participant_label.as_ref())
                    .map(|l| l.trim().to_owned())
                    .filter(|l| !l.is_empty())
            });
            members.push((
                own,
                ChatMember {
                    user_id: p.jid.to_string(),
                    name,
                    avatar_url: Some(p.phone_number.as_ref().unwrap_or(&p.jid).to_string()),
                    role,
                    level,
                    state: MemberState::Joined,
                    label,
                    is_own: own,
                },
            ));
        }
        // People asking to join (only admins can see them).
        if let Ok(requests) = client.groups().get_membership_requests(&jid).await {
            let asked: Vec<_> = requests.iter().map(|request| (&request.jid, None)).collect();
            let people = self.identities(&asked).await?;
            for (request, person) in requests.iter().zip(people) {
                let name = person
                    .name
                    .unwrap_or_else(|| person_label(None, &request.jid.to_string()));
                members.push((
                    false,
                    ChatMember {
                        user_id: request.jid.to_string(),
                        name,
                        avatar_url: Some(request.jid.to_string()),
                        role: ChatRole::Member,
                        level: 0,
                        state: MemberState::Requested,
                        label: None,
                        is_own: false,
                    },
                ));
            }
        }
        members.sort_by(|(own_a, a), (own_b, b)| {
            own_b
                .cmp(own_a)
                .then(b.level.cmp(&a.level))
                .then(a.name.to_lowercase().cmp(&b.name.to_lowercase()))
        });
        Ok(members.into_iter().map(|(_, m)| m).collect())
    }

    pub(crate) async fn change_chat_impl(
        self: &Arc<Self>,
        chat: &str,
        change: ChatChange,
    ) -> Result<(), CoreError> {
        let jid = jid_of(chat)?;
        let client = self.client()?;
        let groups = client.groups();
        let group_only = || {
            if jid.is_group() {
                Ok(())
            } else {
                Err(CoreError::unsupported("only for groups"))
            }
        };
        match change {
            ChatChange::Name { name } => {
                group_only()?;
                let subject = GroupSubject::new(name.trim())
                    .map_err(|e| CoreError::invalid_argument(e.to_string()))?;
                groups
                    .set_subject(jid, subject)
                    .await
                    .map(drop)
                    .map_err(failed("cannot rename"))?;
                self.store.set_chat_name(chat, name.trim()).await
            }
            ChatChange::Topic { topic } => {
                group_only()?;
                let description = if topic.trim().is_empty() {
                    None
                } else {
                    Some(
                        GroupDescription::new(topic.trim())
                            .map_err(|e| CoreError::invalid_argument(e.to_string()))?,
                    )
                };
                groups
                    .set_description(jid, description, Default::default())
                    .await
                    .map(drop)
                    .map_err(failed("cannot change the description"))
            }
            ChatChange::Avatar { path, .. } => {
                group_only()?;
                let data = tokio::fs::read(&path)
                    .await
                    .map_err(|e| CoreError::storage(format!("cannot read the picture: {e}")))?;
                groups
                    .set_profile_picture(jid, data)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change the picture"))
            }
            ChatChange::RemoveAvatar => {
                group_only()?;
                groups
                    .remove_profile_picture(jid)
                    .await
                    .map(drop)
                    .map_err(failed("cannot remove the picture"))
            }
            ChatChange::MuteUntil { until_ms } => self.mute_until(chat, until_ms).await,
            ChatChange::Notifications { level } => match level {
                NotificationLevel::All => {
                    super::Network::set_muted(self.as_ref(), chat, false).await
                }
                NotificationLevel::Mute => {
                    super::Network::set_muted(self.as_ref(), chat, true).await
                }
                NotificationLevel::MentionsAndKeywords => Err(CoreError::unsupported(
                    "WhatsApp has no mentions-only setting",
                )),
            },
            ChatChange::OnlyAdminsSend { on } => {
                group_only()?;
                groups
                    .set_announce(jid, on)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change who can send"))
            }
            ChatChange::OnlyAdminsEditInfo { on } => {
                group_only()?;
                groups
                    .set_locked(jid, on)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change who can edit"))
            }
            ChatChange::OnlyAdminsAdd { on } => {
                group_only()?;
                let mode = if on {
                    MemberAddMode::AdminAdd
                } else {
                    MemberAddMode::AllMemberAdd
                };
                groups
                    .set_member_add_mode(jid, mode)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change who can add"))
            }
            ChatChange::ApprovalRequired { on } => {
                group_only()?;
                let mode = if on {
                    MembershipApprovalMode::On
                } else {
                    MembershipApprovalMode::Off
                };
                groups
                    .set_membership_approval(jid, mode)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change approvals"))
            }
            ChatChange::AdminReports { on } => {
                group_only()?;
                groups
                    .set_allow_admin_reports(jid.clone(), on)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change admin reports"))
            }
            ChatChange::RestrictForwarded { on } => {
                group_only()?;
                groups
                    .set_no_frequently_forwarded(jid.clone(), on)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change forwarding"))
            }
            ChatChange::HistoryForNewMembers { on } => {
                group_only()?;
                groups
                    .set_group_history(jid.clone(), on)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change the history for new members"))
            }
            ChatChange::OnlyAdminsShareLink { on } => {
                group_only()?;
                use whatsapp_rust::wacore::iq::groups::MemberLinkMode;
                let mode = if on {
                    MemberLinkMode::AdminLink
                } else {
                    MemberLinkMode::AllMemberLink
                };
                groups
                    .set_member_link_mode(&jid, mode)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change who can share the link"))
            }
            ChatChange::Disappearing { seconds } => {
                if !jid.is_group() {
                    return self.set_direct_timer(chat, seconds).await;
                }
                groups
                    .set_ephemeral(jid, seconds)
                    .await
                    .map_err(failed("cannot change disappearing messages"))?;
                self.note_timer(chat, seconds, chrono::Utc::now().timestamp_millis())
                    .await;
                Ok(())
            }
            ChatChange::AddRooms { chat_ids } => {
                let subgroups = chat_ids
                    .iter()
                    .map(|id| jid_of(id))
                    .collect::<Result<Vec<_>, _>>()?;
                let linked = client
                    .community()
                    .link_subgroups(jid, &subgroups)
                    .await
                    .map_err(failed("cannot add the groups"))?;
                self.sync_groups().await;
                match linked.failed_groups.len() {
                    0 => Ok(()),
                    n => Err(CoreError::network(format!(
                        "{n} of the groups couldn't be added (you must be an admin of a group to add it)"
                    ))),
                }
            }
            ChatChange::RemoveRooms { chat_ids } => {
                let subgroups = chat_ids
                    .iter()
                    .map(|id| jid_of(id))
                    .collect::<Result<Vec<_>, _>>()?;
                let unlinked = client
                    .community()
                    .unlink_subgroups(jid, &subgroups, false)
                    .await
                    .map_err(failed("cannot remove the groups"))?;
                self.sync_groups().await;
                match unlinked.failed_groups.len() {
                    0 => Ok(()),
                    n => Err(CoreError::network(format!(
                        "{n} of the groups couldn't be removed"
                    ))),
                }
            }
            _ => Err(CoreError::unsupported("not a WhatsApp setting")),
        }
    }

    pub(crate) async fn member_action_impl(
        &self,
        chat: &str,
        user: &str,
        action: MemberAction,
    ) -> Result<(), CoreError> {
        let jid = jid_of(chat)?;
        let user = jid_of(user)?;
        let groups_client = self.client()?;
        let groups = groups_client.groups();
        let people = std::slice::from_ref(&user);
        // Mention search fetches the members again.
        self.forget_group_members(chat);
        match action {
            MemberAction::Kick { .. } | MemberAction::Ban { .. } => groups
                .remove_participants(jid, people)
                .await
                .map(drop)
                .map_err(failed("cannot remove them")),
            MemberAction::Unban => Err(CoreError::unsupported("WhatsApp has no bans")),
            MemberAction::SetRole { role } => {
                if matches!(role, ChatRole::Admin | ChatRole::Owner) {
                    groups
                        .promote_participants(jid, people)
                        .await
                        .map(drop)
                        .map_err(failed("cannot make them admin"))
                } else {
                    groups
                        .demote_participants(jid, people)
                        .await
                        .map(drop)
                        .map_err(failed("cannot change their role"))
                }
            }
            MemberAction::SetLevel { level } => {
                if level >= 50 {
                    groups
                        .promote_participants(jid, people)
                        .await
                        .map(drop)
                        .map_err(failed("cannot make them admin"))
                } else {
                    groups
                        .demote_participants(jid, people)
                        .await
                        .map(drop)
                        .map_err(failed("cannot change their role"))
                }
            }
            MemberAction::AnswerRequest { approve } => {
                if approve {
                    groups
                        .approve_membership_requests(jid, people)
                        .await
                        .map(drop)
                        .map_err(failed("cannot let them in"))
                } else {
                    groups
                        .reject_membership_requests(jid, people)
                        .await
                        .map(drop)
                        .map_err(failed("cannot decline"))
                }
            }
        }
    }

    pub(crate) async fn invite_impl(
        &self,
        chat: &str,
        users: Vec<String>,
    ) -> Result<(), CoreError> {
        let jid = jid_of(chat)?;
        let people: Vec<Jid> = users.iter().map(|u| jid_of(u)).collect::<Result<_, _>>()?;
        self.forget_group_members(chat);
        self.client()?
            .groups()
            .add_participants(jid, &people)
            .await
            .map(drop)
            .map_err(failed("cannot add them"))
    }

    /// Adds people to a group and shares its recent messages with them, as WhatsApp offers when
    /// adding people (its server decides how many and how far back: about 100 messages from the
    /// last 14 days). Only plain text that isn't disappearing goes; the adding stands even if
    /// the sharing doesn't happen.
    pub(crate) async fn invite_sharing_history_impl(
        &self,
        chat: &str,
        users: Vec<String>,
    ) -> Result<HistoryShare, CoreError> {
        use whatsapp_rust::prelude::wa;
        let jid = jid_of(chat)?;
        if !jid.is_group() {
            self.invite_impl(chat, users).await?;
            return Ok(HistoryShare::NotAllowed);
        }
        let people: Vec<Jid> = users.iter().map(|u| jid_of(u)).collect::<Result<_, _>>()?;
        let since_ms = chrono::Utc::now().timestamp_millis() - SHARED_HISTORY_WINDOW_MS;
        let messages = self
            .store
            .shareable_history(chat, since_ms, SHARED_HISTORY_MAX)
            .await?;
        if messages.is_empty() {
            self.invite_impl(chat, users).await?;
            return Ok(HistoryShare::Nothing);
        }
        let history: Vec<wa::WebMessageInfo> = messages
            .into_iter()
            .map(|m| {
                let mut key = wa::MessageKey::default();
                key.remote_jid = Some(jid.to_string());
                key.from_me = Some(m.from_me);
                key.id = Some(m.id);
                if !m.from_me {
                    key.participant = Some(m.wire_sender.clone());
                }
                let mut message = wa::Message::default();
                message.conversation = Some(m.text);
                let mut info = wa::WebMessageInfo::default();
                info.key = key.into();
                info.message = message.into();
                info.message_timestamp = u64::try_from(m.timestamp_ms / 1000).ok();
                info.status = Some(if m.from_me {
                    wa::web_message_info::Status::SERVER_ACK
                } else {
                    wa::web_message_info::Status::DELIVERY_ACK
                });
                if !m.from_me {
                    info.participant = Some(m.wire_sender);
                }
                info
            })
            .collect();
        self.forget_group_members(chat);
        let result = self
            .client()?
            .groups()
            .add_participants_with_history(jid, &people, &people, &history)
            .await
            .map_err(failed("cannot add them"))?;
        tracing::info!(outcome = ?result.history_share, "shared a WhatsApp group's recent messages");
        use whatsapp_rust::{GroupHistoryShareOutcome as Outcome, GroupHistorySkipReason as Skip};
        Ok(match result.history_share {
            Outcome::Shared { .. } => HistoryShare::Shared,
            Outcome::Skipped(Skip::SharingDisabled | Skip::SenderNotAuthorized | Skip::UnsupportedGroup) => {
                HistoryShare::NotAllowed
            }
            _ => HistoryShare::NotSent,
        })
    }

    pub(crate) async fn leave_impl(&self, chat: &str) -> Result<(), CoreError> {
        let jid = jid_of(chat)?;
        if !jid.is_group() {
            return Err(CoreError::unsupported("only groups can be left"));
        }
        self.client()?
            .groups()
            .leave(jid)
            .await
            .map_err(failed("cannot leave"))?;
        self.note_left(chat).await;
        // Leaving a community leaves its groups too: the list of groups says which.
        let communities = self.store.communities().await.unwrap_or_default();
        if communities.iter().any(|community| community.jid == chat)
            && let Some(this) = self.me.upgrade()
        {
            estuary_base::runtime::handle().spawn(async move { this.sync_groups().await });
        }
        Ok(())
    }

    pub(crate) async fn invite_link_impl(
        &self,
        chat: &str,
        reset: bool,
    ) -> Result<String, CoreError> {
        let jid = jid_of(chat)?;
        let link = self
            .client()?
            .groups()
            .get_invite_link(jid, reset)
            .await
            .map_err(failed("cannot get the invite link"))?;
        Ok(if link.starts_with("http") {
            link
        } else {
            format!("https://chat.whatsapp.com/{link}")
        })
    }

    pub(crate) async fn block_impl(&self, user: &str, blocked: bool) -> Result<(), CoreError> {
        let jid = jid_of(user)?;
        let client = self.client()?;
        let blocking = client.blocking();
        if blocked {
            blocking
                .block(&jid)
                .await
                .map_err(failed("cannot block them"))
        } else {
            blocking
                .unblock(&jid)
                .await
                .map_err(failed("cannot unblock them"))
        }
    }

    pub(crate) async fn own_profile_impl(&self) -> Result<OwnProfile, CoreError> {
        let account = self.account.borrow().clone();
        // The user's username and its key, if they set one (in the phone app: linked devices
        // can't set them).
        let own_username = match self.client_opt() {
            Some(client) => match client.mex().get_username().await {
                Ok(found) => found,
                Err(e) => {
                    warn!("cannot read your WhatsApp username: {e}");
                    None
                }
            },
            None => None,
        };
        let (username, username_key) = match own_username {
            Some(own) => (own.username.filter(|u| !u.is_empty()), own.key.filter(|k| !k.is_empty())),
            None => (None, None),
        };
        Ok(OwnProfile {
            name: account.display_name.clone(),
            avatar_url: self
                .client_opt()
                .and_then(|c| c.pn())
                .map(|pn| pn.to_non_ad().to_string()),
            about: None,
            username,
            username_key,
        })
    }

    pub(crate) async fn set_own_profile_impl(
        &self,
        name: Option<String>,
        avatar: Option<String>,
        about: Option<String>,
    ) -> Result<(), CoreError> {
        let client = self.client()?;
        let profile = client.profile();
        if let Some(name) = name.filter(|n| !n.trim().is_empty()) {
            let outcome = profile
                .set_push_name(name.trim())
                .await
                .map_err(failed("cannot change your name"))?;
            // The name is changed; only telling the user's other devices failed (they catch up).
            if let whatsapp_rust::PushNameOutcome::SyncPending { source } = outcome {
                warn!("your WhatsApp name changed, but not yet on your other devices: {source}");
            }
        }
        if let Some(about) = about {
            profile
                .set_status_text(about.trim())
                .await
                .map_err(failed("cannot change your About"))?;
        }
        match avatar.as_deref() {
            Some("") => {
                profile
                    .remove_profile_picture()
                    .await
                    .map(drop)
                    .map_err(failed("cannot remove your picture"))?;
            }
            Some(path) => {
                let data = tokio::fs::read(path)
                    .await
                    .map_err(|e| CoreError::storage(format!("cannot read the picture: {e}")))?;
                profile
                    .set_profile_picture(data)
                    .await
                    .map(drop)
                    .map_err(failed("cannot change your picture"))?;
            }
            None => {}
        }
        self.refresh_account().await;
        Ok(())
    }
}
