//! A Matrix room's details and settings for the chat info screen: who may do what (power
//! levels), access (join rule, history, guests, directory, addresses, server ACL), members and
//! moderation, plus the user's own profile, blocking (ignoring) and reports.

use matrix_sdk::{
    Client, Room, RoomMemberships,
    notification_settings::RoomNotificationMode,
    ruma::{
        Int, OwnedRoomAliasId, OwnedRoomId, OwnedUserId, UserId,
        api::client::room::Visibility,
        events::{
            StateEventType, SyncStateEvent,
            room::{
                guest_access::{GuestAccess, RoomGuestAccessEventContent},
                history_visibility::HistoryVisibility as Visibility2,
                join_rules::{AllowRule, JoinRule as SdkJoinRule, Restricted},
                member::MembershipState,
                power_levels::{RoomPowerLevels, RoomPowerLevelsEventContent, UserPowerLevel},
                avatar::RoomAvatarEventContent,
                server_acl::RoomServerAclEventContent,
            },
        },
    },
};

use estuary_base::{
    api::types::{
        ChatAbilities, ChatChange, ChatDetails, ChatMember, ChatRef, ChatRole, HistoryVisibility,
        JoinRule, MemberAction, MemberState, NetworkKind, NotificationLevel, OwnProfile,
        PowerLevels, PowerRequirement, ServerAcl,
    },
    error::CoreError,
};

fn failed(action: &str) -> impl Fn(matrix_sdk::Error) -> CoreError + '_ {
    move |e| CoreError::network(format!("{action}: {e}"))
}

pub(super) fn level_of(level: UserPowerLevel) -> i64 {
    match level {
        UserPowerLevel::Infinite => i64::MAX,
        UserPowerLevel::Int(level) => i64::from(level),
        _ => 0,
    }
}

pub(super) fn role_of(level: i64) -> ChatRole {
    match level {
        i64::MAX => ChatRole::Owner,
        100.. => ChatRole::Admin,
        50.. => ChatRole::Moderator,
        _ => ChatRole::Member,
    }
}

fn int(level: i64) -> Int {
    Int::try_from(level.clamp(-(1 << 52), 1 << 52)).unwrap_or_default()
}

/// How long the chat's details wait for whether it's in the server's room directory.
const DIRECTORY_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(3);

pub(super) async fn details(
    client: &Client,
    room: &Room,
    account_id: &str,
) -> Result<ChatDetails, CoreError> {
    let own = client
        .user_id()
        .ok_or_else(|| CoreError::not_signed_in("not signed in"))?
        .to_owned();
    let levels = room.power_levels().await.ok();
    let own_level = levels.as_ref().map_or(0, |l| level_of(l.for_user(&own)));
    let state = |kind: StateEventType| {
        levels
            .as_ref()
            .is_some_and(|l| l.user_can_send_state(&own, kind))
    };
    let can = ChatAbilities {
        send: levels.as_ref().is_none_or(|l| {
            l.user_can_send_message(
                &own,
                matrix_sdk::ruma::events::MessageLikeEventType::RoomMessage,
            )
        }),
        rename: state(StateEventType::RoomName),
        change_topic: state(StateEventType::RoomTopic),
        change_avatar: state(StateEventType::RoomAvatar),
        invite: levels.as_ref().is_some_and(|l| l.user_can_invite(&own)),
        kick: levels.as_ref().is_some_and(|l| l.user_can_kick(&own)),
        ban: levels.as_ref().is_some_and(|l| l.user_can_ban(&own)),
        change_roles: state(StateEventType::RoomPowerLevels),
        change_join_rule: state(StateEventType::RoomJoinRules),
        change_history: state(StateEventType::RoomHistoryVisibility),
        change_guest_access: state(StateEventType::RoomGuestAccess),
        enable_encryption: state(StateEventType::RoomEncryption),
        change_aliases: state(StateEventType::RoomCanonicalAlias),
        change_server_acl: state(StateEventType::RoomServerAcl),
        upgrade: state(StateEventType::RoomTombstone),
        pin: state(StateEventType::RoomPinnedEvents),
        delete_others: levels
            .as_ref()
            .is_some_and(|l| l.user_can_redact_event_of_other(&own)),
        change_group_settings: false,
        manage_rooms: room.is_space() && state(StateEventType::SpaceChild),
    };
    let is_direct = room.is_direct().await.unwrap_or(false);
    let peer = if is_direct {
        room.direct_targets()
            .into_iter()
            .find_map(|target| target.as_user_id().map(ToOwned::to_owned))
    } else {
        None
    };
    let peer_blocked = match &peer {
        Some(user) => Some(client.is_user_ignored(user).await),
        None => None,
    };
    let server_acl = match room
        .get_state_event_static::<RoomServerAclEventContent>()
        .await
    {
        Ok(Some(raw)) => match raw.deserialize() {
            Ok(matrix_sdk::deserialized_responses::SyncOrStrippedState::Sync(
                SyncStateEvent::Original(event),
            )) => Some(ServerAcl {
                allow: event.content.allow.clone(),
                deny: event.content.deny.clone(),
                allow_ip_literals: event.content.allow_ip_literals,
            }),
            _ => None,
        },
        _ => None,
    };
    // The room's own picture, as opposed to the one the server picks for a direct chat (the
    // other person's).
    let has_own_avatar = match room.get_state_event_static::<RoomAvatarEventContent>().await {
        Ok(Some(raw)) => matches!(
            raw.deserialize(),
            Ok(matrix_sdk::deserialized_responses::SyncOrStrippedState::Sync(
                SyncStateEvent::Original(event),
            )) if event.content.url.is_some()
        ),
        _ => false,
    };
    Ok(ChatDetails {
        chat: ChatRef {
            account_id: account_id.to_owned(),
            network: NetworkKind::Matrix,
            id: room.room_id().to_string(),
        },
        name: room
            .cached_display_name()
            .map(|n| n.to_string())
            .unwrap_or_else(|| room.room_id().to_string()),
        topic: room.topic(),
        is_space: room.is_space(),
        avatar_url: room.avatar_url().map(|u| u.to_string()),
        is_direct,
        is_encrypted: room
            .latest_encryption_state()
            .await
            .is_ok_and(|s| s.is_encrypted()),
        member_count: room.joined_members_count(),
        own_role: role_of(own_level),
        own_level,
        can,
        notifications: match room.notification_mode().await {
            Some(RoomNotificationMode::Mute) => NotificationLevel::Mute,
            Some(RoomNotificationMode::MentionsAndKeywordsOnly) => {
                NotificationLevel::MentionsAndKeywords
            }
            _ => NotificationLevel::All,
        },
        peer_id: peer.map(|p| p.to_string()),
        peer_blocked,
        created_ms: None,
        room_version: room.version().map(|v| v.to_string()),
        canonical_alias: room.canonical_alias().map(|a| a.to_string()),
        alt_aliases: room.alt_aliases().iter().map(ToString::to_string).collect(),
        join_rule: room.join_rule().map(|rule| join_rule_of(&rule)),
        history_visibility: room.history_visibility().map(|h| match h {
            Visibility2::WorldReadable => HistoryVisibility::WorldReadable,
            Visibility2::Invited => HistoryVisibility::Invited,
            Visibility2::Joined => HistoryVisibility::Joined,
            _ => HistoryVisibility::Shared,
        }),
        guest_access: Some(room.guest_access() == GuestAccess::CanJoin),
        // The one thing here only the server knows, and only the access screen's switch needs:
        // the rest doesn't wait long for it.
        in_directory: tokio::time::timeout(
            DIRECTORY_TIMEOUT,
            room.privacy_settings().get_room_visibility(),
        )
        .await
        .ok()
        .and_then(Result::ok)
        .map(|v| v == Visibility::Public),
        power_levels: levels.map(|l| power_levels_of(&l)),
        server_acl,
        only_admins_send: None,
        only_admins_edit_info: None,
        only_admins_add: None,
        approval_required: None,
        disappearing_seconds: None,
        muted_until_ms: None,
        admin_reports: None,
        restrict_forwarded: None,
        history_for_new_members: None,
        only_admins_share_link: None,
        peer_username: None,
        has_own_avatar,
        has_left: false,
        answers_in_threads: false,
    })
}

fn join_rule_of(rule: &SdkJoinRule) -> JoinRule {
    let spaces = |r: &Restricted| {
        r.allow
            .iter()
            .filter_map(|a| match a {
                AllowRule::RoomMembership(m) => Some(m.room_id.to_string()),
                _ => None,
            })
            .collect()
    };
    match rule {
        SdkJoinRule::Public => JoinRule::Public,
        SdkJoinRule::Knock => JoinRule::Knock,
        SdkJoinRule::Restricted(r) => JoinRule::Restricted { spaces: spaces(r) },
        SdkJoinRule::KnockRestricted(r) => JoinRule::KnockRestricted { spaces: spaces(r) },
        _ => JoinRule::Invite,
    }
}

fn power_levels_of(levels: &RoomPowerLevels) -> PowerLevels {
    PowerLevels {
        users_default: i64::from(levels.users_default),
        events_default: i64::from(levels.events_default),
        state_default: i64::from(levels.state_default),
        invite: i64::from(levels.invite),
        kick: i64::from(levels.kick),
        ban: i64::from(levels.ban),
        redact: i64::from(levels.redact),
        room_notification: i64::from(levels.notifications.room),
        events: levels
            .events
            .iter()
            .map(|(kind, level)| PowerRequirement {
                key: kind.to_string(),
                level: i64::from(*level),
            })
            .collect(),
    }
}

pub(super) async fn members(client: &Client, room: &Room) -> Result<Vec<ChatMember>, CoreError> {
    let members = room
        .members(
            RoomMemberships::JOIN
                | RoomMemberships::INVITE
                | RoomMemberships::BAN
                | RoomMemberships::KNOCK,
        )
        .await
        .map_err(failed("cannot load the members"))?;
    let own = client.user_id();
    let mut list: Vec<ChatMember> = members
        .iter()
        .map(|m| {
            let level = level_of(m.power_level());
            ChatMember {
                label: None,
                is_own: own == Some(m.user_id()),
                user_id: m.user_id().to_string(),
                name: m
                    .display_name()
                    .map_or_else(|| m.user_id().localpart().to_owned(), ToOwned::to_owned),
                avatar_url: m.avatar_url().map(ToString::to_string),
                role: role_of(level),
                level,
                state: match m.membership() {
                    MembershipState::Invite => MemberState::Invited,
                    MembershipState::Ban => MemberState::Banned,
                    MembershipState::Knock => MemberState::Requested,
                    _ => MemberState::Joined,
                },
            }
        })
        .collect();
    // Admins first, then by name; the user first of all.
    list.sort_by(|a, b| {
        (Some(b.user_id.as_str()) == own.map(|u| u.as_str()))
            .cmp(&(Some(a.user_id.as_str()) == own.map(|u| u.as_str())))
            .then(b.level.cmp(&a.level))
            .then(a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });
    Ok(list)
}

pub(super) async fn change(
    client: &Client,
    room: &Room,
    change: ChatChange,
) -> Result<(), CoreError> {
    match change {
        ChatChange::Name { name } => room
            .set_name(name)
            .await
            .map(drop)
            .map_err(failed("cannot rename")),
        ChatChange::Topic { topic } => room
            .set_room_topic(&topic)
            .await
            .map(drop)
            .map_err(failed("cannot change the topic")),
        ChatChange::Avatar { path, mimetype } => {
            let data = tokio::fs::read(&path)
                .await
                .map_err(|e| CoreError::storage(format!("cannot read the picture: {e}")))?;
            let mime = mimetype.parse::<mime::Mime>().unwrap_or(mime::IMAGE_JPEG);
            room.upload_avatar(&mime, data, None)
                .await
                .map(drop)
                .map_err(failed("cannot change the picture"))
        }
        ChatChange::RemoveAvatar => room
            .remove_avatar()
            .await
            .map(drop)
            .map_err(failed("cannot remove the picture")),
        ChatChange::Notifications { level } => {
            let settings = client.notification_settings().await;
            let mode = match level {
                NotificationLevel::All => RoomNotificationMode::AllMessages,
                NotificationLevel::MentionsAndKeywords => {
                    RoomNotificationMode::MentionsAndKeywordsOnly
                }
                NotificationLevel::Mute => RoomNotificationMode::Mute,
            };
            settings
                .set_room_notification_mode(room.room_id(), mode)
                .await
                .map_err(|e| CoreError::network(format!("cannot change notifications: {e}")))
        }
        ChatChange::JoinRule { rule } => {
            let allow = |spaces: Vec<String>| -> Vec<AllowRule> {
                spaces
                    .iter()
                    .filter_map(|s| OwnedRoomId::try_from(s.as_str()).ok())
                    .map(AllowRule::room_membership)
                    .collect()
            };
            let rule = match rule {
                JoinRule::Public => SdkJoinRule::Public,
                JoinRule::Knock => SdkJoinRule::Knock,
                JoinRule::Invite => SdkJoinRule::Invite,
                JoinRule::Restricted { spaces } => {
                    SdkJoinRule::Restricted(Restricted::new(allow(spaces)))
                }
                JoinRule::KnockRestricted { spaces } => {
                    SdkJoinRule::KnockRestricted(Restricted::new(allow(spaces)))
                }
            };
            room.privacy_settings()
                .update_join_rule(rule)
                .await
                .map_err(failed("cannot change who can join"))
        }
        ChatChange::HistoryVisibility { visibility } => {
            let visibility = match visibility {
                HistoryVisibility::WorldReadable => Visibility2::WorldReadable,
                HistoryVisibility::Shared => Visibility2::Shared,
                HistoryVisibility::Invited => Visibility2::Invited,
                HistoryVisibility::Joined => Visibility2::Joined,
            };
            room.privacy_settings()
                .update_room_history_visibility(visibility)
                .await
                .map_err(failed("cannot change who can read the history"))
        }
        ChatChange::GuestAccess { allowed } => room
            .send_state_event(RoomGuestAccessEventContent::new(if allowed {
                GuestAccess::CanJoin
            } else {
                GuestAccess::Forbidden
            }))
            .await
            .map(drop)
            .map_err(failed("cannot change guest access")),
        ChatChange::Directory { listed } => room
            .privacy_settings()
            .update_room_visibility(if listed {
                Visibility::Public
            } else {
                Visibility::Private
            })
            .await
            .map_err(failed("cannot change the directory listing")),
        ChatChange::EnableEncryption => room
            .enable_encryption()
            .await
            .map_err(failed("cannot turn on encryption")),
        ChatChange::CanonicalAlias { alias } => {
            let alias = match alias.filter(|a| !a.trim().is_empty()) {
                Some(alias) => {
                    let alias = OwnedRoomAliasId::try_from(alias.trim()).map_err(|e| {
                        CoreError::invalid_argument(format!("not a room address: {e}"))
                    })?;
                    // Creates the address on the server if it doesn't exist yet.
                    let _ = room
                        .privacy_settings()
                        .publish_room_alias_in_room_directory(&alias)
                        .await;
                    Some(alias)
                }
                None => None,
            };
            let alt = room.alt_aliases();
            room.privacy_settings()
                .update_canonical_alias(alias, alt)
                .await
                .map_err(failed("cannot change the address"))
        }
        ChatChange::PowerRequirement { key, level } => {
            let levels = room
                .power_levels()
                .await
                .map_err(|e| CoreError::network(e.to_string()))?;
            let mut content = RoomPowerLevelsEventContent::try_from(levels)
                .map_err(|e| CoreError::storage(format!("cannot read the permissions: {e}")))?;
            let level = int(level);
            match key.as_str() {
                "users_default" => content.users_default = level,
                "events_default" => content.events_default = level,
                "state_default" => content.state_default = level,
                "invite" => content.invite = level,
                "kick" => content.kick = level,
                "ban" => content.ban = level,
                "redact" => content.redact = level,
                "notifications.room" => content.notifications.room = level,
                event_type => {
                    content.events.insert(event_type.into(), level);
                }
            }
            room.send_state_event(content)
                .await
                .map(drop)
                .map_err(failed("cannot change the permissions"))
        }
        ChatChange::ServerAcl { acl } => room
            .send_state_event(RoomServerAclEventContent::new(
                acl.allow_ip_literals,
                acl.allow,
                acl.deny,
            ))
            .await
            .map(drop)
            .map_err(failed("cannot change the server list")),
        ChatChange::Upgrade { version } => {
            use matrix_sdk::ruma::{RoomVersionId, api::client::room::upgrade_room};
            let version = RoomVersionId::try_from(version.trim())
                .map_err(|e| CoreError::invalid_argument(format!("not a room version: {e}")))?;
            client
                .send(upgrade_room::v3::Request::new(
                    room.room_id().to_owned(),
                    version,
                ))
                .await
                .map(drop)
                .map_err(|e| CoreError::network(format!("cannot upgrade the room: {e}")))
        }
        ChatChange::AddRooms { chat_ids } => set_children(room, &chat_ids, true).await,
        ChatChange::RemoveRooms { chat_ids } => set_children(room, &chat_ids, false).await,
        ChatChange::Suggested { chat_id, suggested } => {
            let via = own_server(room)?;
            room.send_state_event_raw(
                "m.space.child",
                &chat_id,
                serde_json::json!({ "via": [via], "suggested": suggested }),
            )
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot change it: {e}")))
        }
        ChatChange::OwnName { name } => set_own_room_name(client, room, name.trim()).await,
        ChatChange::MarkDirect { user_id: Some(user) } => {
            let user = UserId::parse(user.trim())
                .map_err(|e| CoreError::invalid_argument(format!("bad user id: {e}")))?;
            let member = room
                .get_member_no_sync(&user)
                .await
                .map_err(failed("cannot look them up"))?;
            if member.is_none() {
                return Err(CoreError::invalid_argument(format!(
                    "{user} isn't in this room"
                )));
            }
            client
                .account()
                .mark_as_dm(room.room_id(), &[user])
                .await
                .map_err(failed("cannot mark it as a direct chat"))
        }
        ChatChange::MarkDirect { user_id: None } => room
            .set_is_direct(false)
            .await
            .map_err(failed("cannot mark it as a group")),
        ChatChange::DiscardRoomKey => room
            .discard_room_key()
            .await
            .map_err(failed("cannot start a new encryption session")),
        ChatChange::OnlyAdminsSend { .. }
        | ChatChange::OnlyAdminsEditInfo { .. }
        | ChatChange::OnlyAdminsAdd { .. }
        | ChatChange::ApprovalRequired { .. }
        | ChatChange::Disappearing { .. }
        | ChatChange::MuteUntil { .. }
        | ChatChange::AdminReports { .. }
        | ChatChange::RestrictForwarded { .. }
        | ChatChange::HistoryForNewMembers { .. }
        | ChatChange::OnlyAdminsShareLink { .. } => Err(CoreError::unsupported("a WhatsApp setting")),
    }
}

/// Sets the user's own name in `room` only: their membership event again, with the name changed
/// (their picture there kept).
async fn set_own_room_name(client: &Client, room: &Room, name: &str) -> Result<(), CoreError> {
    use matrix_sdk::ruma::events::room::member::RoomMemberEventContent;

    if name.is_empty() {
        return Err(CoreError::invalid_argument("give a name"));
    }
    let own = client
        .user_id()
        .ok_or_else(|| CoreError::not_found("the account's user"))?
        .to_owned();
    let member = room
        .get_member_no_sync(&own)
        .await
        .map_err(failed("cannot read your membership"))?
        .ok_or_else(|| CoreError::not_found("your membership of this room"))?;
    let mut content = RoomMemberEventContent::new(MembershipState::Join);
    content.avatar_url = member.avatar_url().map(ToOwned::to_owned);
    content.displayname = Some(name.to_owned());
    room.send_state_event_for_key(&own, content)
        .await
        .map(drop)
        .map_err(failed("cannot change your name here"))
}

/// The user's server, which is in every room they're in (rooms' own IDs may name none).
fn own_server(room: &Room) -> Result<String, CoreError> {
    room.client()
        .user_id()
        .map(|u| u.server_name().to_string())
        .ok_or_else(|| CoreError::not_found("the account's server"))
}

/// Puts rooms `ids` into space `space`, or takes them out: the space's `m.space.child` events,
/// and the rooms' `m.space.parent` where the user may change it.
pub(super) async fn set_children(space: &Room, ids: &[String], add: bool) -> Result<(), CoreError> {
    if !space.is_space() {
        return Err(CoreError::invalid_argument("that isn't a space"));
    }
    let via = own_server(space)?;
    let client = space.client();
    for id in ids {
        let child = if add {
            serde_json::json!({ "via": [via] })
        } else {
            serde_json::json!({})
        };
        space
            .send_state_event_raw("m.space.child", id, child)
            .await
            .map_err(|e| CoreError::network(format!("cannot change the space's rooms: {e}")))?;
        let parent = if add {
            serde_json::json!({ "via": [via], "canonical": true })
        } else {
            serde_json::json!({})
        };
        if let Ok(room_id) = matrix_sdk::ruma::RoomId::parse(id)
            && let Some(room) = client.get_room(&room_id)
        {
            // Optional (needs power in that room too); the space's own event is what counts.
            let _ = room
                .send_state_event_raw("m.space.parent", space.room_id().as_str(), parent)
                .await;
        }
    }
    Ok(())
}

pub(super) async fn member_action(
    room: &Room,
    user: &str,
    action: MemberAction,
) -> Result<(), CoreError> {
    let user = OwnedUserId::try_from(user)
        .map_err(|e| CoreError::invalid_argument(format!("bad user id: {e}")))?;
    match action {
        MemberAction::Kick { reason } => room
            .kick_user(&user, reason.as_deref())
            .await
            .map_err(failed("cannot remove them")),
        MemberAction::Ban { reason } => room
            .ban_user(&user, reason.as_deref())
            .await
            .map_err(failed("cannot ban them")),
        MemberAction::Unban => room
            .unban_user(&user, None)
            .await
            .map_err(failed("cannot unban them")),
        MemberAction::SetRole { role } => {
            set_level(
                room,
                &user,
                match role {
                    ChatRole::Owner | ChatRole::Admin => 100,
                    ChatRole::Moderator => 50,
                    ChatRole::Member => 0,
                },
            )
            .await
        }
        MemberAction::SetLevel { level } => set_level(room, &user, level).await,
        MemberAction::AnswerRequest { approve } => {
            if approve {
                room.invite_user_by_id(&user)
                    .await
                    .map_err(failed("cannot let them in"))
            } else {
                room.kick_user(&user, None)
                    .await
                    .map_err(failed("cannot decline"))
            }
        }
    }
}

async fn set_level(room: &Room, user: &UserId, level: i64) -> Result<(), CoreError> {
    room.update_power_levels(vec![(user, int(level))])
        .await
        .map(drop)
        .map_err(failed("cannot change their role"))
}

pub(super) async fn invite(room: &Room, users: Vec<String>) -> Result<(), CoreError> {
    for user in users {
        let user = OwnedUserId::try_from(user.as_str())
            .map_err(|e| CoreError::invalid_argument(format!("bad user id: {e}")))?;
        room.invite_user_by_id(&user)
            .await
            .map_err(failed("cannot invite"))?;
    }
    Ok(())
}

pub(super) fn invite_link(room: &Room) -> String {
    let target = room
        .canonical_alias()
        .map_or_else(|| room.room_id().to_string(), |a| a.to_string());
    format!("https://matrix.to/#/{target}")
}

pub(super) async fn block(client: &Client, user: &str, blocked: bool) -> Result<(), CoreError> {
    let user = OwnedUserId::try_from(user)
        .map_err(|e| CoreError::invalid_argument(format!("bad user id: {e}")))?;
    let account = client.account();
    if blocked {
        account
            .ignore_user(&user)
            .await
            .map_err(failed("cannot block them"))
    } else {
        account
            .unignore_user(&user)
            .await
            .map_err(failed("cannot unblock them"))
    }
}

pub(super) async fn report(
    room: &Room,
    event_id: Option<String>,
    reason: String,
) -> Result<(), CoreError> {
    match event_id {
        Some(id) => {
            let id = matrix_sdk::ruma::OwnedEventId::try_from(id.as_str())
                .map_err(|e| CoreError::invalid_argument(format!("bad event id: {e}")))?;
            room.report_content(id, Some(reason))
                .await
                .map(drop)
                .map_err(failed("cannot report it"))
        }
        None => room
            .report_room(reason)
            .await
            .map(drop)
            .map_err(failed("cannot report the room")),
    }
}

pub(super) async fn own_profile(client: &Client) -> Result<OwnProfile, CoreError> {
    use matrix_sdk::ruma::api::client::presence::get_presence;
    let account = client.account();
    // The presence status message (servers may have presence off: then there's none).
    let status = match client.user_id() {
        Some(user) => client
            .send(get_presence::v3::Request::new(user.to_owned()))
            .await
            .ok()
            .and_then(|r| r.status_msg)
            .filter(|s| !s.trim().is_empty()),
        None => None,
    };
    Ok(OwnProfile {
        name: account.get_display_name().await.ok().flatten(),
        avatar_url: account
            .get_avatar_url()
            .await
            .ok()
            .flatten()
            .map(|u| u.to_string()),
        about: status,
        username: None,
        username_key: None,
    })
}

pub(super) async fn set_own_profile(
    client: &Client,
    name: Option<String>,
    avatar: Option<String>,
    status: Option<String>,
) -> Result<(), CoreError> {
    use matrix_sdk::ruma::{api::client::presence::set_presence, presence::PresenceState};
    let account = client.account();
    if let Some(status) = status
        && let Some(user) = client.user_id()
    {
        let mut request = set_presence::v3::Request::new(user.to_owned(), PresenceState::Online);
        request.status_msg = Some(status.trim().to_owned()).filter(|s| !s.is_empty());
        client
            .send(request)
            .await
            .map(drop)
            .map_err(|e| CoreError::network(format!("cannot change your status: {e}")))?;
    }
    if let Some(name) = name {
        account
            .set_display_name(Some(name.trim()))
            .await
            .map_err(failed("cannot change your name"))?;
    }
    match avatar.as_deref() {
        Some("") => account
            .set_avatar_url(None)
            .await
            .map_err(failed("cannot remove your picture"))?,
        Some(path) => {
            let data = tokio::fs::read(path)
                .await
                .map_err(|e| CoreError::storage(format!("cannot read the picture: {e}")))?;
            account
                .upload_avatar(&mime::IMAGE_JPEG, data)
                .await
                .map(drop)
                .map_err(failed("cannot change your picture"))?;
        }
        None => {}
    }
    Ok(())
}
