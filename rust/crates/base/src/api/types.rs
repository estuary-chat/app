//! Unified, network-agnostic types. The UI only ever sees these, never backend types.
//!
//! Human-readable text for structured values (state changes, media kinds, …) is produced in
//! Kotlin from string resources, so it can be localised; the core only sends data.

/// Which network a chat or account belongs to.
#[derive(
    Debug, Clone, Copy, PartialEq, Eq, Hash, serde::Serialize, serde::Deserialize, estuary_ffi::Enum,
)]
#[serde(rename_all = "snake_case")]
pub enum NetworkKind {
    Matrix,
    WhatsApp,
}

/// Identifies a chat across all accounts.
#[derive(Debug, Clone, PartialEq, Eq, Hash, estuary_ffi::Record)]
pub struct ChatRef {
    /// The local id of the account the chat belongs to ([`Account::id`]).
    pub account_id: String,
    pub network: NetworkKind,
    /// Network-specific id (a Matrix room id, a WhatsApp JID).
    pub id: String,
}

/// One row of the unified inbox.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ChatSummary {
    pub chat: ChatRef,
    pub name: String,
    /// Network-specific avatar reference (Matrix: `mxc://…`). Not downloadable yet (milestone 6).
    pub avatar_url: Option<String>,
    pub is_direct: bool,
    /// Time of the latest event, if known.
    pub last_activity_ms: Option<u64>,
    pub unread_count: u32,
    pub mention_count: u32,
    pub is_marked_unread: bool,
    /// Matrix: the favourite tag. WhatsApp: pinned.
    pub is_favourite: bool,
    /// Matrix: the low-priority tag. WhatsApp: archived.
    pub is_low_priority: bool,
    /// Muted: no notifications (shown with a mark in the chat list).
    pub is_muted: bool,
    pub preview: Option<ChatPreview>,
    /// Set while this is an invitation the user hasn't accepted or declined yet.
    pub invite: Option<ChatInvite>,
    /// A WhatsApp channel the user follows: posts from its admins, read-only (never direct).
    #[uniffi(default = false)]
    pub is_channel: bool,
}

/// A group of chats: a Matrix space (WhatsApp communities may follow).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct SpaceSummary {
    /// The space itself (a Matrix room id).
    pub space: ChatRef,
    pub name: String,
    pub avatar_url: Option<String>,
    pub member_count: u64,
    /// Ids of the chats and spaces in the space (direct children for top-level spaces, all
    /// descendants for sub-spaces), of the same account, joined or not.
    pub chat_ids: Vec<String>,
    /// How many of those are chats the user has joined.
    pub joined_chat_count: u32,
    /// `false` for a space inside another space.
    pub is_top_level: bool,
    /// The latest activity in any joined chat in the space, sub-spaces included (Unix ms).
    pub last_activity_ms: Option<u64>,
    /// Joined chats in the space (sub-spaces included) with unread messages, muted ones not
    /// counted.
    pub unread_chat_count: u32,
    /// Joined chats in the space (sub-spaces included) where the user is mentioned.
    pub mention_chat_count: u32,
}

/// Who invited the user to a chat.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Record)]
pub struct ChatInvite {
    pub inviter_id: Option<String>,
    pub inviter_name: Option<String>,
}

/// The latest event of a chat, for the inbox row.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Record)]
pub struct ChatPreview {
    pub sender_name: Option<String>,
    pub is_own: bool,
    pub content: EventContent,
    /// The user's message, still being sent (the chat list shows it with dots).
    #[serde(default)]
    #[uniffi(default = false)]
    pub is_sending: bool,
}

/// A signed-in account. There can be several per network.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct Account {
    /// Stable local id, chosen when the account was added.
    pub id: String,
    pub network: NetworkKind,
    /// The account's address on its network: a Matrix user ID, or a WhatsApp phone number in
    /// international format (`+…`).
    pub user_id: String,
    /// The user's own display name / WhatsApp push name, when known.
    pub display_name: Option<String>,
    pub connection: ConnectionState,
    pub details: AccountDetails,
}

/// Network-specific facts about an account, for the settings screen.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum AccountDetails {
    Matrix {
        device_id: String,
        homeserver_url: String,
    },
    WhatsApp {
        /// This linked device's number on the account (the phone itself is device 0).
        device_id: u32,
    },
}

/// What became of the recent messages offered to people added to a group (WhatsApp's history
/// sharing). They're added either way.
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum HistoryShare {
    /// Sent to them.
    Shared,
    /// WhatsApp doesn't let this device share history in this group (its settings for the
    /// account or the group, or the user isn't allowed to).
    NotAllowed,
    /// There were no recent messages that can be shared (text from the last two weeks).
    Nothing,
    /// They couldn't be sent.
    NotSent,
}

/// Health of a network's live connection.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum ConnectionState {
    Connecting,
    Connected,
    /// No connectivity; the core retries by itself.
    Offline,
    /// The network ended the session (e.g. WhatsApp unlinked this device). Nothing is retried;
    /// the user signs in (relinks) again. Stored chats are kept.
    SignedOut {
        message: String,
    },
    Error {
        message: String,
    },
}

/// A QR code as a square of modules, row by row; `true` is a dark module. Draw it with a quiet
/// zone of four modules around it.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct QrMatrix {
    pub size: u32,
    pub modules: Vec<bool>,
}

/// Progress of linking a WhatsApp account, from [`crate::api::EstuaryCore::whatsapp_begin_link`].
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum WhatsAppLinkEvent {
    /// Scan with WhatsApp on the phone: Settings › Linked devices › Link a device. A fresh code
    /// replaces this one when it expires.
    QrCode { qr: QrMatrix, expires_in_ms: u64 },
    /// The phone accepted; Estuary is finishing the setup.
    Pairing,
    /// Done: the account has been added.
    Linked { account: Account },
    /// Linking stopped. Start again with a new link.
    Failed { message: String },
}

/// What a homeserver supports, from [`crate::api::MatrixLogin::homeserver`].
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct MatrixHomeserver {
    pub url: String,
    pub supports_password: bool,
    /// OAuth 2.0 via the Matrix Authentication Service (MAS).
    pub supports_oauth: bool,
    /// Signing in with a QR code from another session
    /// ([`crate::api::EstuaryCore::matrix_login_with_qr_code`]).
    pub supports_qr_login: bool,
}

// --- Timeline ----------------------------------------------------------------------------------

/// One entry of a chat timeline.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct TimelineItem {
    /// Stable across updates of the same item; use as the list key.
    pub id: String,
    pub content: TimelineItemContent,
}

// UniFFI can't box enum fields; items are short-lived, so the size difference is harmless.
#[allow(clippy::large_enum_variant)]
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum TimelineItemContent {
    Event {
        event: TimelineEvent,
    },
    DateDivider {
        timestamp_ms: u64,
    },
    ReadMarker,
    /// The very beginning of the chat; no more history to load.
    TimelineStart,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct TimelineEvent {
    /// Network event id; `None` while a local message is still being sent.
    pub event_id: Option<String>,
    pub sender_id: String,
    pub sender_name: Option<String>,
    /// The sender's tag in the group (WhatsApp member tags), shown by their name.
    pub sender_label: Option<String>,
    pub is_own: bool,
    pub timestamp_ms: u64,
    pub content: EventContent,
    pub is_edited: bool,
    pub send_state: SendState,
    /// The message this one replies to.
    pub in_reply_to: Option<ReplyPreview>,
    /// Whether [`crate::api::ChatTimeline::send_reply`] can quote this event.
    pub can_reply: bool,
    /// Others whose latest read message this is, most recent first.
    pub read_by: Vec<ReadReceipt>,
    /// Reactions, one group per emoji, in the order they were first given.
    pub reactions: Vec<ReactionGroup>,
    /// The user can change its text ([`crate::api::ChatTimeline::edit`]).
    pub can_edit: bool,
    /// The user can delete it for everyone ([`crate::api::ChatTimeline::delete`]).
    pub can_delete: bool,
    /// The sender's avatar, for [`crate::api::EstuaryCore::load_avatar`].
    pub sender_avatar: Option<String>,
    /// Replies in a thread started at this message (Matrix; WhatsApp announcements).
    pub thread: Option<ThreadInfo>,
    /// The thread this message is a reply in (its first message's event id); the chat itself
    /// leaves these out, the thread shows them.
    pub thread_root: Option<String>,
    /// Id of a message not sent yet, for `retry_send` / `discard_send` when sending failed.
    pub local_id: Option<String>,
    /// The link preview the sender attached (WhatsApp). Matrix previews come from
    /// [`crate::api::EstuaryCore::link_preview`].
    pub link_preview: Option<LinkPreview>,
    /// The sender forwarded it from another chat (shown as "Forwarded").
    pub is_forwarded: bool,
    /// Mentions the user (or everyone), or replies to one of their messages; never their own.
    /// The chat's "next mention" button goes through these.
    pub mentions_you: bool,
    /// Where a forwarded message came from, when the sender said (Matrix, MSC4553): tapping
    /// "Forwarded" opens it there.
    #[uniffi(default = None)]
    pub forwarded_from: Option<ForwardOrigin>,
    /// How many saw it, where the network says (WhatsApp channel posts fetched from the server).
    #[uniffi(default = None)]
    pub views: Option<u64>,
}

/// The original of a forwarded message: its chat (a Matrix room id) and event id.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ForwardOrigin {
    pub chat_id: String,
    pub event_id: String,
    /// Who sent the original (a Matrix user id), if known.
    #[uniffi(default = None)]
    pub sender_id: Option<String>,
}

/// A message to forward, as the forwarding chat knows it (see
/// [`crate::api::ChatTimeline::forward_text`] and [`MediaUpload::forward_source`]).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ForwardSource {
    pub chat: ChatRef,
    pub event_id: String,
}

/// A thread's summary on its first message (Matrix threads; replies to WhatsApp announcements).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ThreadInfo {
    pub replies: u32,
    pub latest_sender: Option<String>,
    pub latest_text: Option<String>,
}

/// Someone mentioned in a message being sent: their id and the text standing for them in the
/// body (e.g. "@Alice").
///
/// On Matrix, `user_id` can also be a room (`#alias:server` or `!id`; `text` e.g. "#Room
/// name"), sent as a link to it but not as a mention, or a custom emoji's `mxc://` URL (`text`
/// its ":shortcode:"), sent as the image.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct Mention {
    pub user_id: String,
    pub text: String,
}

/// A text message as the composer wrote it.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct FormattedText {
    /// The text: Matrix's plain `body`; on WhatsApp, the text with WhatsApp's markers.
    pub body: String,
    /// Matrix: the formatting as HTML (`formatted_body`), sent as it is (people and rooms in
    /// it are linked as in Markdown messages).
    #[uniffi(default = None)]
    pub html: Option<String>,
    /// Matrix, without `html`: `body` is Markdown, made into HTML; else it's plain text.
    #[uniffi(default = false)]
    pub markdown: bool,
    /// Matrix: an action ("/me waves", `m.emote`) rather than a message.
    #[uniffi(default = false)]
    pub emote: bool,
}

/// FluffyChat's "cute events" (`/hug`, `/googly`, `/cuddle`): a message of their own kind that
/// FluffyChat animates (MSC3935).
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum CuteEvent {
    Hug,
    GooglyEyes,
    Cuddle,
}

/// A member of a chat.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct Member {
    pub user_id: String,
    pub name: String,
    pub avatar_url: Option<String>,
}

/// A pinned message.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct PinnedMessage {
    pub event_id: String,
    pub sender_name: Option<String>,
    pub body: Option<MessageBody>,
    pub timestamp_ms: Option<u64>,
}

/// What someone may do in a chat.
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum ChatRole {
    /// Matrix room creator (room version 12+), WhatsApp group creator.
    Owner,
    Admin,
    Moderator,
    Member,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum MemberState {
    Joined,
    Invited,
    Banned,
    /// Asked to join (Matrix knock, WhatsApp membership request).
    Requested,
}

/// Someone in a chat, with their role.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ChatMember {
    pub user_id: String,
    pub name: String,
    pub avatar_url: Option<String>,
    pub role: ChatRole,
    /// Matrix power level (WhatsApp: 100 owner, 50 admin, 0 member).
    pub level: i64,
    pub state: MemberState,
    /// The tag they gave themselves in the group (WhatsApp member tags).
    pub label: Option<String>,
    /// The user themselves.
    pub is_own: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum NotificationLevel {
    All,
    /// Matrix only.
    MentionsAndKeywords,
    Mute,
}

/// Who may join a Matrix room.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum JoinRule {
    Public,
    Knock,
    Invite,
    /// Members of these spaces (room ids) may join.
    Restricted {
        spaces: Vec<String>,
    },
    /// Members of these spaces may ask to join.
    KnockRestricted {
        spaces: Vec<String>,
    },
}

/// Who may read a Matrix room's history.
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum HistoryVisibility {
    /// Anyone, even without joining.
    WorldReadable,
    /// All members, also messages from before they joined.
    Shared,
    /// From when they were invited.
    Invited,
    /// From when they joined.
    Joined,
}

/// A Matrix room's power levels: what level each action needs.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct PowerLevels {
    pub users_default: i64,
    pub events_default: i64,
    pub state_default: i64,
    pub invite: i64,
    pub kick: i64,
    pub ban: i64,
    pub redact: i64,
    /// For "@room" mentions.
    pub room_notification: i64,
    /// Levels set for specific event types (e.g. "m.room.name").
    pub events: Vec<PowerRequirement>,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct PowerRequirement {
    pub key: String,
    pub level: i64,
}

/// Which servers may take part in a Matrix room.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ServerAcl {
    pub allow: Vec<String>,
    pub deny: Vec<String>,
    pub allow_ip_literals: bool,
}

/// What the user may change in a chat (so the app only offers what's allowed).
#[derive(Debug, Clone, Default, PartialEq, estuary_ffi::Record)]
pub struct ChatAbilities {
    pub send: bool,
    pub rename: bool,
    pub change_topic: bool,
    pub change_avatar: bool,
    pub invite: bool,
    pub kick: bool,
    pub ban: bool,
    pub change_roles: bool,
    pub change_join_rule: bool,
    pub change_history: bool,
    pub change_guest_access: bool,
    pub enable_encryption: bool,
    pub change_aliases: bool,
    pub change_server_acl: bool,
    pub upgrade: bool,
    pub pin: bool,
    pub delete_others: bool,
    /// WhatsApp group settings (edit info, send messages, add members, approvals, timer).
    pub change_group_settings: bool,
    /// Spaces and communities: add and remove rooms (groups).
    pub manage_rooms: bool,
}

/// Everything the chat info screen shows.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ChatDetails {
    pub chat: ChatRef,
    pub name: String,
    pub topic: Option<String>,
    pub avatar_url: Option<String>,
    pub is_direct: bool,
    /// A Matrix space or a WhatsApp community.
    pub is_space: bool,
    pub is_encrypted: bool,
    pub member_count: u64,
    pub own_role: ChatRole,
    pub own_level: i64,
    pub can: ChatAbilities,
    pub notifications: NotificationLevel,
    /// The other person of a direct chat, and whether the user blocked them.
    pub peer_id: Option<String>,
    pub peer_blocked: Option<bool>,
    pub created_ms: Option<u64>,
    // Matrix rooms.
    pub room_version: Option<String>,
    pub canonical_alias: Option<String>,
    pub alt_aliases: Vec<String>,
    pub join_rule: Option<JoinRule>,
    pub history_visibility: Option<HistoryVisibility>,
    pub guest_access: Option<bool>,
    pub in_directory: Option<bool>,
    pub power_levels: Option<PowerLevels>,
    pub server_acl: Option<ServerAcl>,
    // WhatsApp groups.
    pub only_admins_send: Option<bool>,
    pub only_admins_edit_info: Option<bool>,
    pub only_admins_add: Option<bool>,
    pub approval_required: Option<bool>,
    /// Disappearing messages timer, 0 when off.
    pub disappearing_seconds: Option<u32>,
    /// WhatsApp: a muted chat's notifications come back then (Unix ms); `None` when muted until
    /// unmuted, or not muted.
    #[uniffi(default = None)]
    pub muted_until_ms: Option<i64>,
    /// WhatsApp groups: members may report messages to the admins.
    #[uniffi(default = None)]
    pub admin_reports: Option<bool>,
    /// WhatsApp groups: messages forwarded many times can't be sent here.
    #[uniffi(default = None)]
    pub restrict_forwarded: Option<bool>,
    /// WhatsApp groups: people added see recent messages.
    #[uniffi(default = None)]
    pub history_for_new_members: Option<bool>,
    /// WhatsApp groups: only admins may share the invite link.
    #[uniffi(default = None)]
    pub only_admins_share_link: Option<bool>,
    /// WhatsApp: the other person's username (without the `@`), if they have one.
    #[uniffi(default = None)]
    pub peer_username: Option<String>,
    /// The chat has a picture of its own (Matrix: the room's `m.room.avatar`; WhatsApp: a
    /// group's), which `ChatChange::RemoveAvatar` takes away. A direct chat without one shows
    /// the other person's own picture.
    #[uniffi(default = false)]
    pub has_own_avatar: bool,
    /// The user isn't in it any more (a WhatsApp group they left or were removed from): it can
    /// be read, but nothing can be sent.
    #[uniffi(default = false)]
    pub has_left: bool,
    /// Its messages are answered in threads, by everyone, even where only admins may post (a
    /// WhatsApp community's announcements).
    #[uniffi(default = false)]
    pub answers_in_threads: bool,
}

/// A change to a chat's details or settings.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum ChatChange {
    Name {
        name: String,
    },
    Topic {
        topic: String,
    },
    /// A picture file (JPEG or PNG; square works best).
    Avatar {
        path: String,
        mimetype: String,
    },
    RemoveAvatar,
    Notifications {
        level: NotificationLevel,
    },
    JoinRule {
        rule: JoinRule,
    },
    HistoryVisibility {
        visibility: HistoryVisibility,
    },
    GuestAccess {
        allowed: bool,
    },
    Directory {
        listed: bool,
    },
    EnableEncryption,
    /// Main address ("#room:server"); the alias is created if needed. `None` removes it.
    CanonicalAlias {
        alias: Option<String>,
    },
    /// The level needed for `key` ("invite", "events_default", "m.room.name", …).
    PowerRequirement {
        key: String,
        level: i64,
    },
    ServerAcl {
        acl: ServerAcl,
    },
    /// Replaces the room with a new one of `version`.
    Upgrade {
        version: String,
    },
    OnlyAdminsSend {
        on: bool,
    },
    OnlyAdminsEditInfo {
        on: bool,
    },
    OnlyAdminsAdd {
        on: bool,
    },
    ApprovalRequired {
        on: bool,
    },
    Disappearing {
        seconds: u32,
    },
    /// WhatsApp: no notifications until `until_ms` (Unix ms), or (`None`) until unmuted.
    MuteUntil {
        until_ms: Option<i64>,
    },
    /// WhatsApp groups: members may report messages to the admins.
    AdminReports {
        on: bool,
    },
    /// WhatsApp groups: messages forwarded many times can't be sent.
    RestrictForwarded {
        on: bool,
    },
    /// WhatsApp groups: people added see recent messages.
    HistoryForNewMembers {
        on: bool,
    },
    /// WhatsApp groups: only admins may share the invite link.
    OnlyAdminsShareLink {
        on: bool,
    },
    /// Spaces and communities: add rooms (groups) the user is in.
    AddRooms {
        chat_ids: Vec<String>,
    },
    /// Spaces and communities: take rooms (groups) out; they carry on on their own.
    RemoveRooms {
        chat_ids: Vec<String>,
    },
    /// Matrix spaces: show a room to members as suggested.
    Suggested {
        chat_id: String,
        suggested: bool,
    },
    /// Matrix: the user's own name in this room only (`/myroomnick`).
    OwnName {
        name: String,
    },
    /// Matrix: a direct chat with `user_id` (a member), or (`None`) not a direct chat any more.
    MarkDirect {
        user_id: Option<String>,
    },
    /// Matrix: the next message starts a new encryption session (`/discardsession`), as if
    /// someone had joined or left.
    DiscardRoomKey,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum MemberAction {
    Kick {
        reason: Option<String>,
    },
    Ban {
        reason: Option<String>,
    },
    Unban,
    /// Admin, moderator or member (WhatsApp: admin or member).
    SetRole {
        role: ChatRole,
    },
    /// A Matrix power level.
    SetLevel {
        level: i64,
    },
    /// Let someone who asked to join in (or not).
    AnswerRequest {
        approve: bool,
    },
}

/// The user's own profile on an account.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct OwnProfile {
    pub name: Option<String>,
    pub avatar_url: Option<String>,
    /// WhatsApp "About"; Matrix status message (presence).
    pub about: Option<String>,
    /// WhatsApp: the user's username (without the `@`), if they set one.
    #[uniffi(default = None)]
    pub username: Option<String>,
    /// WhatsApp: the key others need to find the user by [`Self::username`], if it has one.
    #[uniffi(default = None)]
    pub username_key: Option<String>,
}

/// One version of an edited message, oldest first.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct EditVersion {
    pub body: MessageBody,
    pub timestamp_ms: u64,
}

/// Everyone who reacted with one emoji.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ReactionGroup {
    pub key: String,
    pub count: u32,
    /// Names of who reacted.
    pub senders: Vec<String>,
    /// Who reacted, in the same order as `senders`.
    pub reactors: Vec<Reactor>,
    /// The user is one of them.
    pub is_own: bool,
}

/// Someone who reacted (or voted in a poll).
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Record)]
pub struct Reactor {
    pub user_id: String,
    pub name: String,
    pub avatar_url: Option<String>,
}

/// Someone who has read up to a message.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ReadReceipt {
    pub user_id: String,
    pub name: Option<String>,
    pub avatar_url: Option<String>,
    pub timestamp_ms: Option<u64>,
}

/// The message a reply quotes, as far as it is known.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ReplyPreview {
    pub event_id: String,
    pub sender_id: Option<String>,
    pub sender_name: Option<String>,
    pub is_own: bool,
    /// `None` while the quoted message hasn't been loaded (or can't be).
    pub content: Option<EventContent>,
    /// A private reply: the other chat the quoted message is in (tapping the quote opens it
    /// there). `None` for a reply to a message of this chat.
    #[uniffi(default = None)]
    pub from_chat: Option<ReplyChat>,
}

/// The chat a privately answered message is in.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ReplyChat {
    /// Its id (a Matrix room id, or a WhatsApp group JID).
    pub id: String,
    /// Its name, if the user is in it.
    #[uniffi(default = None)]
    pub name: Option<String>,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Enum)]
pub enum EventContent {
    Message { body: MessageBody },
    State { change: StateChange },
}

/// Why a message can't be read (yet).
#[derive(
    Debug,
    Clone,
    Copy,
    Default,
    PartialEq,
    Eq,
    serde::Serialize,
    serde::Deserialize,
    estuary_ffi::Enum,
)]
pub enum UndecryptableReason {
    /// Its key should still come, or nobody knows why it doesn't.
    #[default]
    Waiting,
    /// Sent before the user was in the chat.
    BeforeJoining,
    /// Sent before this device signed in: verifying it brings the keys.
    NeedsVerification,
    /// Sent before this device signed in, and the account's keys aren't backed up.
    NoBackup,
    /// The sender only shares keys with verified devices, and this one isn't.
    OnlyVerifiedDevices,
    /// The sender's app didn't share the key with this device.
    NotShared,
    /// The sender was verified, and their identity changed since.
    SenderChanged,
    /// Sent from a device its owner didn't verify.
    SenderUnverified,
    Malformed,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Enum)]
pub enum MessageBody {
    /// `html`: formatting as a safe HTML subset (sanitized; never scripts or arbitrary tags),
    /// when the message has any. Otherwise show `text` (with links made clickable).
    Text {
        text: String,
        #[serde(default)]
        html: Option<String>,
    },
    Emote {
        text: String,
        #[serde(default)]
        html: Option<String>,
    },
    Notice {
        text: String,
        #[serde(default)]
        html: Option<String>,
    },
    /// A file. `caption` is the text sent with it (may be empty), `caption_html` the same with its
    /// formatting and mentions (sanitized), if it has any; `media` says how to fetch it.
    Media {
        kind: MediaKind,
        caption: String,
        #[serde(default)]
        media: Option<MediaInfo>,
        #[serde(default)]
        caption_html: Option<String>,
    },
    Poll {
        question: String,
        #[serde(default)]
        poll: Option<PollInfo>,
    },
    /// A place, to show with a link to a maps app. `description`: its name or address.
    Location {
        latitude: f64,
        longitude: f64,
        #[serde(default)]
        description: Option<String>,
        /// A live location: shared until then (Unix ms); the place is the latest one known.
        #[serde(default)]
        live_until_ms: Option<u64>,
    },
    /// Shared contact cards.
    Contact {
        contacts: Vec<ContactCard>,
    },
    Redacted,
    UnableToDecrypt {
        #[serde(default)]
        reason: UndecryptableReason,
    },
    Unsupported {
        event_type: String,
    },
    /// A sticker pack someone shared (WhatsApp), to add to the user's stickers. `source` loads
    /// the pack's file (a zip of WebP stickers and `tray`, its icon).
    StickerPack {
        id: String,
        name: String,
        publisher: Option<String>,
        count: u32,
        animated: bool,
        tray: Option<String>,
        source: String,
    },
    /// An event set up in the chat (WhatsApp), to answer.
    Event {
        event: EventInfo,
    },
    /// A scheduled WhatsApp message still sealed: it shows at `at_ms` (Unix ms; 0 if unknown).
    /// Only with `EstuaryCore::set_whatsapp_show_waiting_scheduled` on.
    Scheduled {
        at_ms: i64,
    },
    /// An invitation to join a WhatsApp group, sent in the chat (not a link): accepted with
    /// `EstuaryCore::whatsapp_accept_invite`.
    GroupInvite {
        group_id: String,
        name: String,
        caption: Option<String>,
        /// When it stops working (Unix ms), if it says.
        expires_ms: Option<i64>,
    },
}

/// A web page's title, description and picture, shown under a message with its link.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Record)]
pub struct LinkPreview {
    pub url: String,
    pub title: Option<String>,
    pub description: Option<String>,
    pub site_name: Option<String>,
    /// The picture to load with `load_avatar` (Matrix: an `mxc://` URL).
    pub image_url: Option<String>,
    /// A small JPEG of the page sent along with the message (WhatsApp).
    pub image: Option<Vec<u8>>,
}

/// One number from the phone's contacts.
#[derive(Debug, Clone, PartialEq, Eq, estuary_ffi::Record)]
pub struct PhonebookEntry {
    /// International format: "+" and digits ("+919876543210").
    pub number: String,
    pub name: String,
}

/// Whether the other person of a direct chat is online, or when they last were (WhatsApp, as
/// their privacy allows: neither when they hide it).
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Record)]
pub struct PersonPresence {
    pub online: bool,
    /// Unix ms; `None` while online, or when they don't share it.
    pub last_seen_ms: Option<i64>,
}

/// Who is typing in a chat and who is recording a voice message there (names).
#[derive(Debug, Clone, Default, PartialEq, Eq, estuary_ffi::Record)]
pub struct TypingActivity {
    pub typing: Vec<String>,
    pub recording: Vec<String>,
}

/// What others learn about the user on one account.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct AccountPrefs {
    /// Others see when the user has read their messages (Matrix: private receipts when off).
    pub send_read_receipts: bool,
    /// Others see when the user is typing.
    pub send_typing: bool,
}

/// A WhatsApp privacy setting.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, estuary_ffi::Enum)]
pub enum PrivacyKey {
    LastSeen,
    Online,
    ProfilePhoto,
    About,
    Groups,
    ReadReceipts,
    Calls,
}

/// Who may see (or do) it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, estuary_ffi::Enum)]
pub enum PrivacyChoice {
    Everyone,
    Contacts,
    /// My contacts except a list (kept as it is; edited on the phone).
    ContactsExcept,
    Nobody,
    /// Online: the same people as Last seen.
    MatchLastSeen,
    /// Calls: people the user knows.
    Known,
    /// Read receipts: on.
    On,
    /// Read receipts: off.
    Off,
    /// A value this app doesn't know.
    Unknown,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct PrivacySetting {
    pub key: PrivacyKey,
    pub value: PrivacyChoice,
    /// The values it can take.
    pub options: Vec<PrivacyChoice>,
}

/// What a chat's member profile shows.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct UserInfo {
    pub user_id: String,
    pub name: Option<String>,
    pub avatar_url: Option<String>,
    /// WhatsApp About; Matrix status message.
    pub about: Option<String>,
    /// WhatsApp: their number (`+…`).
    pub phone: Option<String>,
    /// WhatsApp: their username (without the `@`), if they have one.
    #[uniffi(default = None)]
    pub username: Option<String>,
    /// Their role in the chat it was opened from.
    pub role: Option<ChatRole>,
    /// Matrix power level there.
    pub level: Option<i64>,
    pub is_blocked: bool,
    /// WhatsApp business accounts: what their business profile says.
    #[uniffi(default = None)]
    pub business: Option<BusinessInfo>,
    /// WhatsApp: saved in the user's contacts (their phone's address book).
    #[uniffi(default = false)]
    pub is_contact: bool,
}

/// A WhatsApp business's profile.
#[derive(Debug, Clone, PartialEq, Eq, estuary_ffi::Record)]
pub struct BusinessInfo {
    /// What kind of business ("Restaurant", …), if it says.
    pub category: Option<String>,
    pub description: Option<String>,
    pub email: Option<String>,
    pub website: Option<String>,
    pub address: Option<String>,
}

/// A call someone started in a chat (Matrix: an `m.rtc.notification`), to ring or notify.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct IncomingCall {
    pub chat: ChatRef,
    pub chat_name: String,
    /// The chat's picture (an `avatar_url` for `load_avatar`); for a direct chat, the caller's.
    pub chat_avatar: Option<String>,
    pub is_direct: bool,
    pub caller_id: String,
    pub caller_name: Option<String>,
    /// The notification's event, to decline it.
    pub event_id: String,
    /// Ring (direct chats, and WhatsApp group calls the user is rung into); else just a
    /// notification that a call started.
    pub ring: bool,
    pub video: bool,
    /// When ringing should stop (Unix ms).
    pub expires_ms: u64,
}

/// What the app needs to connect to a call's media server (LiveKit) after joining it.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct CallConnection {
    /// The LiveKit server (`wss://…`).
    pub server_url: String,
    /// The access token for it.
    pub token: String,
    /// This device in the call (`@user:server:DEVICE`), as other members name its media.
    pub participant_id: String,
    /// The key this device encrypts its media with (raw bytes), or `None` when the call isn't
    /// end-to-end encrypted (rooms without encryption).
    pub own_key: Option<Vec<u8>>,
    /// Relay servers for the media: the homeserver's TURN servers (may be empty).
    pub ice_servers: Vec<IceServer>,
}

/// A STUN or TURN server.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct IceServer {
    pub urls: Vec<String>,
    pub username: Option<String>,
    pub credential: Option<String>,
}

/// One device in a call.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct CallParticipant {
    /// `@user:server:DEVICE`, the media's participant name.
    pub participant_id: String,
    pub user_id: String,
    pub name: Option<String>,
    pub avatar_url: Option<String>,
    pub is_own: bool,
}

/// A WhatsApp group invite link (`chat.whatsapp.com/…`), looked at before joining.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct WhatsAppInvite {
    /// The group's name.
    pub name: String,
    pub description: Option<String>,
    /// How many people are in it, if WhatsApp says.
    pub member_count: Option<u32>,
    /// A community rather than a group.
    pub is_community: bool,
    /// An admin has to approve whoever joins with the link.
    pub needs_approval: bool,
    /// The group, if the user is in it already (it opens instead of joining).
    pub joined: Option<ChatRef>,
}

/// Where a WhatsApp contact QR or business message link led.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct OpenedWhatsAppLink {
    /// The chat with the person (made if new).
    pub chat: ChatSummary,
    /// The message a business link suggests, for the composer.
    pub text: Option<String>,
}

/// The room a Matrix link points at (or the room of the message it points at), to show the link
/// by name like other Matrix clients do. Unknown fields are `None`, e.g. for a private room the
/// user is not in.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct RoomReference {
    /// The room's ID (for a link with an alias: once resolved).
    pub room_id: Option<String>,
    pub name: Option<String>,
    /// For `load_avatar`.
    pub avatar_url: Option<String>,
    /// The user is in the room (opening it won't join it).
    pub is_joined: bool,
    /// For a link to a message the user can read: who sent it and how it starts.
    pub sender_id: Option<String>,
    pub sender_name: Option<String>,
    pub sender_avatar_url: Option<String>,
    pub excerpt: Option<String>,
}

/// The person a Matrix link points at, as they appear in the chat the link was sent in (or as
/// their profile says).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct PersonReference {
    pub user_id: String,
    pub name: Option<String>,
    /// For `load_avatar`.
    pub avatar_url: Option<String>,
}

/// Someone the user blocked (Matrix: ignores).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct BlockedPerson {
    pub user_id: String,
    pub name: Option<String>,
}

/// A message the user starred, as it was then.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct StarredMessage {
    pub chat: ChatRef,
    pub chat_name: Option<String>,
    pub event_id: String,
    pub sender_name: Option<String>,
    pub is_own: bool,
    pub timestamp_ms: u64,
    pub body: MessageBody,
}

/// What a chat's gallery lists.
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum GalleryKind {
    /// Pictures and videos.
    Media,
    /// Documents and audio.
    Files,
    /// Messages with web links.
    Links,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct GalleryItem {
    pub event_id: String,
    pub sender_name: Option<String>,
    pub is_own: bool,
    pub timestamp_ms: u64,
    pub body: MessageBody,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct GalleryPage {
    pub items: Vec<GalleryItem>,
    /// Pass back for older items; `None` at the start of the chat.
    pub next: Option<String>,
}

/// One thread of a Matrix room, for the room's list of threads.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ThreadSummary {
    pub root_event_id: String,
    pub root_sender_name: Option<String>,
    pub root_body: Option<MessageBody>,
    pub root_ms: u64,
    pub reply_count: u64,
    pub latest_sender_name: Option<String>,
    pub latest_body: Option<MessageBody>,
    pub latest_ms: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ThreadPage {
    pub threads: Vec<ThreadSummary>,
    pub next: Option<String>,
}

/// A Matrix image pack to manage: the user's own, or a room's.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct EditablePack {
    /// Its pictures (empty while there are none).
    pub pack: ImagePack,
    /// The user may change it (their own; a room's if they may change its settings).
    pub can_edit: bool,
    /// A room's pack the user uses in every chat.
    pub used_everywhere: bool,
}

/// A picture to add to the user's own Matrix sticker pack ("Save as sticker", or one picked).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum StickerSource {
    /// Already on the server (a sticker or photo someone sent).
    Mxc {
        url: String,
        mimetype: Option<String>,
        width: Option<u32>,
        height: Option<u32>,
        size: Option<u64>,
    },
    /// A file on the phone, uploaded first.
    File {
        path: String,
        mimetype: String,
        width: Option<u32>,
        height: Option<u32>,
    },
}

/// One picture of an image pack (Matrix custom stickers and emoji).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct PackImage {
    pub shortcode: String,
    /// `mxc://` URL (load with `load_avatar`).
    pub url: String,
    pub body: Option<String>,
    pub mimetype: Option<String>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub size: Option<u64>,
    pub is_sticker: bool,
    pub is_emoticon: bool,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ImagePack {
    pub id: String,
    pub name: String,
    pub avatar_url: Option<String>,
    pub images: Vec<PackImage>,
}

/// A shared contact: the name and numbers from its vCard, and the card itself (to add it to the
/// address book).
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Record)]
pub struct ContactCard {
    pub name: String,
    pub phones: Vec<String>,
    /// The numbers that are on WhatsApp (digits only), to message them there.
    pub whatsapp_ids: Vec<String>,
    pub vcard: String,
}

/// A file to send, prepared by the app (compressed, with a JPEG thumbnail for pictures and
/// videos).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct MediaUpload {
    pub path: String,
    /// The name shown to others.
    pub filename: String,
    pub mimetype: String,
    pub kind: MediaKind,
    #[uniffi(default = None)]
    pub caption: Option<String>,
    /// The people (and rooms, custom emoji) tagged in the caption, as for a text message.
    #[uniffi(default = [])]
    pub caption_mentions: Vec<Mention>,
    #[uniffi(default = None)]
    pub width: Option<u32>,
    #[uniffi(default = None)]
    pub height: Option<u32>,
    #[uniffi(default = None)]
    pub duration_ms: Option<u64>,
    #[uniffi(default = false)]
    pub is_voice: bool,
    /// Voice note loudness, 0.0 to 1.0 (about 64 samples).
    pub waveform: Vec<f32>,
    #[uniffi(default = None)]
    pub thumbnail_path: Option<String>,
    #[uniffi(default = None)]
    pub thumbnail_width: Option<u32>,
    #[uniffi(default = None)]
    pub thumbnail_height: Option<u32>,
    /// Event id of the message this replies to.
    #[uniffi(default = None)]
    pub reply_to: Option<String>,
    /// With `reply_to`: the chat that message is in when it isn't this one, a reply sent
    /// privately from a group ("Reply privately"), as `send_private_reply` sends text.
    #[uniffi(default = None)]
    pub reply_from_chat: Option<String>,
    /// A file forwarded from another chat, to be marked "Forwarded" (WhatsApp shows it
    /// natively; on Matrix only Estuary does).
    #[uniffi(default = false)]
    pub forwarded: bool,
    /// With `forwarded`: the message the file is forwarded from. Matrix then says where it
    /// came from (MSC4553), when the original is a Matrix message this account can read.
    #[uniffi(default = None)]
    pub forward_source: Option<ForwardSource>,
    /// WhatsApp: a photo or video the recipient can open only once.
    #[uniffi(default = false)]
    pub view_once: bool,
}

/// An event someone set up in a chat (a WhatsApp group's party, meeting, call): when and where,
/// and who is coming.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Record)]
pub struct EventInfo {
    pub name: String,
    pub description: Option<String>,
    /// When it starts and ends (Unix ms), if set.
    pub starts_at_ms: Option<u64>,
    pub ends_at_ms: Option<u64>,
    /// Where: a place's name or address, and its coordinates if known.
    pub place: Option<String>,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
    /// A link to join it (a call, a meeting).
    pub join_link: Option<String>,
    /// It is a call (WhatsApp's "scheduled call" events).
    pub is_call: bool,
    pub canceled: bool,
    /// Who said they're going, might go, or can't.
    pub going: Vec<Reactor>,
    pub maybe: Vec<Reactor>,
    pub not_going: Vec<Reactor>,
    /// The user's own answer.
    pub own_response: Option<EventResponse>,
    /// The user may answer (`ChatTimeline::respond_to_event`).
    pub can_respond: bool,
    /// An invite to an event kept outside the chat (WhatsApp's events now): answered in
    /// WhatsApp, and its answers can't be seen here.
    #[serde(default)]
    #[uniffi(default = false)]
    pub is_invite: bool,
}

/// An answer to an event.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize, estuary_ffi::Enum)]
pub enum EventResponse {
    Going,
    Maybe,
    NotGoing,
}

/// An event to set up (`ChatTimeline::send_event`).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct NewEvent {
    pub name: String,
    pub description: Option<String>,
    /// Unix ms; must be set.
    pub starts_at_ms: u64,
    pub ends_at_ms: Option<u64>,
    /// A place's name or address.
    pub place: Option<String>,
    pub join_link: Option<String>,
}

/// An event in one of the user's chats, for the list of all of them.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ChatEvent {
    pub chat: ChatRef,
    pub chat_name: String,
    /// The event message's id, to open the chat at.
    pub event_id: String,
    /// Who set it up.
    pub sender_name: String,
    pub is_own: bool,
    pub event: EventInfo,
}

/// A poll's answers and votes.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Record)]
pub struct PollInfo {
    pub answers: Vec<PollAnswer>,
    /// How many answers one person may pick.
    pub max_selections: u32,
    /// Votes are visible before the poll ends. A Matrix poll that isn't still has its votes
    /// counted here (each is in the room): the app shows them only when the user asks.
    pub disclosed: bool,
    /// How many people voted.
    pub voters: u32,
    pub ended: bool,
    /// The user may end it (their own poll, still open).
    pub can_end: bool,
    /// The creator hid voters' names (a WhatsApp poll): the app shows only how many picked each
    /// answer, and who voted only when the user asks for it (each vote still comes from its
    /// voter, so `PollAnswer::voters` is filled as usual).
    #[serde(default)]
    #[uniffi(default = false)]
    pub anonymous: bool,
    /// The user may add an answer (`ChatTimeline::add_poll_answer`): a WhatsApp poll, still
    /// open, whose creator lets everyone add answers or is the user.
    #[serde(default)]
    #[uniffi(default = false)]
    pub can_add_answer: bool,
    /// A quiz (WhatsApp): one answer is right, see `correct_answer`.
    #[serde(default)]
    #[uniffi(default = false)]
    pub is_quiz: bool,
    /// A quiz's right answer (a `PollAnswer::id`), to mark once the user has answered or the
    /// quiz is over. `None` if unknown or not a quiz.
    #[serde(default)]
    #[uniffi(default = None)]
    pub correct_answer: Option<String>,
    /// When voting closes on its own (Unix ms); after it, `ended` is set.
    #[serde(default)]
    #[uniffi(default = None)]
    pub ends_at_ms: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Record)]
pub struct PollAnswer {
    /// What to pass to `ChatTimeline::vote`.
    pub id: String,
    pub text: String,
    pub votes: u32,
    /// The user picked it.
    pub is_own_vote: bool,
    /// Who picked it, for "who voted" (also in anonymous and undisclosed polls: the app shows
    /// them only when the user asks).
    #[serde(default)]
    pub voters: Vec<Reactor>,
    /// Who added this answer after the poll was sent (WhatsApp polls that let everyone add).
    #[serde(default)]
    #[uniffi(default = None)]
    pub added_by: Option<Reactor>,
}

/// What the app needs to show and fetch a message's file. `source` and `thumbnail` are opaque:
/// pass them to [`crate::api::EstuaryCore::load_media`] with the chat's account id.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Record)]
pub struct MediaInfo {
    pub source: String,
    pub thumbnail: Option<String>,
    pub mimetype: Option<String>,
    pub filename: Option<String>,
    pub size: Option<u64>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub duration_ms: Option<u64>,
    /// A voice message (recorded in the app) rather than an audio file.
    pub is_voice: bool,
    /// Loudness samples of a voice message, 0.0 to 1.0.
    pub waveform: Vec<f32>,
    /// A round video note (WhatsApp), shown as a circle.
    #[serde(default)]
    pub is_round: bool,
    /// A video that plays like a GIF: looping, muted, without controls (WhatsApp sends GIFs as
    /// such videos).
    #[serde(default)]
    #[uniffi(default = false)]
    pub is_gif: bool,
    /// Can be opened only once (WhatsApp "view once").
    #[serde(default)]
    pub view_once: bool,
}

#[derive(
    Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize, estuary_ffi::Enum,
)]
pub enum MediaKind {
    Image,
    Video,
    Audio,
    File,
    Sticker,
    Location,
}

/// A change of room or member state, rendered as a one-line notice.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize, estuary_ffi::Enum)]
pub enum StateChange {
    Membership {
        user: String,
        change: MembershipChange,
    },
    DisplayNameChanged {
        user: String,
        new_name: Option<String>,
    },
    AvatarChanged {
        user: String,
    },
    /// Made an admin (`admin`), or no longer one (WhatsApp groups).
    AdminChanged {
        user: String,
        admin: bool,
    },
    RoomCreated,
    RoomNameChanged {
        name: Option<String>,
    },
    RoomTopicChanged {
        topic: Option<String>,
    },
    RoomAvatarChanged,
    /// Changed the chat's shared look (WhatsApp's chat themes), or removed it (`cleared`).
    ChatThemeChanged {
        user: String,
        cleared: bool,
    },
    EncryptionEnabled,
    /// A call, from before calls had details (only in what older versions stored); see
    /// [`StateChange::CallLog`].
    Call,
    /// A call in the chat, one entry per call: who made it is the event's sender (`is_own`: the
    /// user). Matrix: someone started the room's call; WhatsApp: its call log.
    CallLog {
        video: bool,
        outcome: CallOutcome,
        /// How long an answered call lasted (seconds), when known.
        #[serde(default)]
        duration_secs: Option<u32>,
    },
    Other {
        event_type: String,
    },
}

/// How a call went.
#[derive(
    Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize, estuary_ffi::Enum,
)]
pub enum CallOutcome {
    /// Started (Matrix: join it while it lasts).
    Started,
    /// Talked.
    Answered,
    /// Answered on another of the user's devices.
    AnsweredElsewhere,
    /// Not answered: missed (by the user), or no answer (to the user's call).
    Missed,
    Declined,
    /// Couldn't connect.
    Failed,
}

#[derive(
    Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize, estuary_ffi::Enum,
)]
pub enum MembershipChange {
    Joined,
    /// Added by someone else (WhatsApp groups).
    Added,
    Left,
    Invited,
    InvitationAccepted,
    InvitationRejected,
    InvitationRevoked,
    Kicked,
    Banned,
    Unbanned,
    Knocked,
    Other,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum SendState {
    Sent,
    Sending,
    Failed { error: String },
}

/// Incremental change to a timeline's list of items. Apply in order.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum TimelineDiff {
    Reset { items: Vec<TimelineItem> },
    Append { items: Vec<TimelineItem> },
    PushFront { item: TimelineItem },
    PushBack { item: TimelineItem },
    PopFront,
    PopBack,
    Insert { index: u32, item: TimelineItem },
    Set { index: u32, item: TimelineItem },
    Remove { index: u32 },
    Truncate { length: u32 },
    Clear,
}

// --- Inbox and search --------------------------------------------------------------------------

/// Direct chats or groups, for [`InboxQuery::kind`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum ChatKind {
    People,
    Groups,
    /// WhatsApp channels the user follows.
    Channels,
}

/// Which chats an inbox subscription shows. All conditions apply together.
#[derive(Debug, Clone, Default, PartialEq, estuary_ffi::Record)]
pub struct InboxQuery {
    /// Only chats of this network.
    #[uniffi(default = None)]
    pub network: Option<NetworkKind>,
    /// Only chats with unread messages, chats marked unread, and invitations.
    #[uniffi(default = false)]
    pub unread_only: bool,
    /// Only direct chats, or only groups.
    #[uniffi(default = None)]
    pub kind: Option<ChatKind>,
    #[uniffi(default = false)]
    pub favourites_only: bool,
    #[uniffi(default = false)]
    pub low_priority_only: bool,
    #[uniffi(default = false)]
    pub invites_only: bool,
    /// Only chats in this space (see [`SpaceSummary::chat_ids`]).
    #[uniffi(default = None)]
    pub space: Option<ChatRef>,
    /// Only chats of this account.
    #[uniffi(default = None)]
    pub account_id: Option<String>,
    /// Only these chats (e.g. a space's direct children).
    #[uniffi(default = None)]
    pub chat_ids: Option<Vec<String>>,
    /// Only chats whose name contains this, ignoring case and accents (WhatsApp chats also by
    /// phone number).
    #[uniffi(default = None)]
    pub name: Option<String>,
    /// Favourites (Matrix tag / WhatsApp pin) come first, after invitations; else they're sorted
    /// with the other chats.
    #[uniffi(default = false)]
    pub favourites_first: bool,
}

/// A sticker pack fetched by its link (see `EstuaryCore::import_sticker_pack`): its stickers and
/// icon are files in the folder it was fetched into.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ImportedStickerPack {
    pub id: String,
    pub name: String,
    pub publisher: Option<String>,
    /// The pack's icon: a file name in the folder, if it has one.
    pub tray: Option<String>,
    /// The stickers' file names in the folder, in the pack's order (WebP, or WhatsApp's animated
    /// `.was` for Lottie packs).
    pub stickers: Vec<String>,
}

/// A chat list (WhatsApp's custom lists: folders the user makes, synced with their other devices).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ChatList {
    pub account_id: String,
    pub id: String,
    pub name: String,
    /// Its chats (ids on [`Self::account_id`]), in no particular order.
    pub chat_ids: Vec<String>,
}

/// The first chats matching an [`InboxQuery`].
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct InboxPage {
    /// Invitations first, then the most recently active first.
    pub chats: Vec<ChatSummary>,
    /// How many chats match in total; more than `chats` holds when the page is limited.
    pub total: u32,
}

/// Whether the user is in a chat listed in a space.
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum Membership {
    Joined,
    Invited,
    NotJoined,
}

/// A room or sub-space inside a space, joined or not.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct SpaceChild {
    pub chat: ChatRef,
    pub name: String,
    pub topic: Option<String>,
    pub avatar_url: Option<String>,
    pub member_count: u64,
    /// Matrix: the space shows it to members first.
    pub suggested: bool,
    pub is_space: bool,
    /// Rooms in it, for sub-spaces.
    pub children_count: u64,
    pub membership: Membership,
}

/// The children of a space loaded so far.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct SpaceChildren {
    pub children: Vec<SpaceChild>,
    pub loading: bool,
    /// All children are loaded.
    pub complete: bool,
}

/// Someone to start a chat with, from [`crate::api::EstuaryCore::search_people`].
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct PersonResult {
    pub account_id: String,
    pub network: NetworkKind,
    /// What to pass to `start_chat`: a Matrix user ID or a phone number.
    pub address: String,
    pub display_name: Option<String>,
    pub avatar_url: Option<String>,
}

/// A room or group to create.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct NewRoom {
    pub name: String,
    #[uniffi(default = None)]
    pub topic: Option<String>,
    /// Matrix: anyone can join and it is listed in the server's directory.
    #[uniffi(default = false)]
    pub is_public: bool,
    /// Matrix: the local part of a public address (`#name:server`).
    #[uniffi(default = None)]
    pub address: Option<String>,
    /// A Matrix space, or a WhatsApp community.
    #[uniffi(default = false)]
    pub is_space: bool,
    /// People to invite (Matrix user IDs, phone numbers).
    #[uniffi(default = [])]
    pub invite: Vec<String>,
    /// The space (community) to create it in.
    #[uniffi(default = None)]
    pub parent: Option<String>,
    /// Matrix: end-to-end encrypted (private rooms; public ones never are).
    #[uniffi(default = true)]
    pub encrypted: bool,
    /// Matrix: a direct chat with the one person invited (a name isn't needed).
    #[uniffi(default = false)]
    pub is_direct: bool,
}

/// A public room in a Matrix server's room directory.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct DirectoryRoom {
    pub id: String,
    pub alias: Option<String>,
    pub name: Option<String>,
    pub topic: Option<String>,
    pub avatar_url: Option<String>,
    pub member_count: u64,
    pub is_space: bool,
    /// The server whose directory listed it; join through it.
    pub server: String,
    /// The user is in it already (open it rather than join).
    #[uniffi(default = false)]
    pub is_joined: bool,
}

/// One page of a room directory search.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct DirectoryPage {
    pub rooms: Vec<DirectoryRoom>,
    /// Pass as `since` for the next page; `None` at the end.
    pub next_batch: Option<String>,
}

/// A piece of a search result's text; `highlighted` parts matched the search.
#[derive(Debug, Clone, PartialEq, Eq, estuary_ffi::Record)]
pub struct TextSpan {
    pub text: String,
    pub highlighted: bool,
}

/// A message found by [`crate::api::EstuaryCore::search_messages`].
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct MessageSearchHit {
    pub chat: ChatSummary,
    pub event_id: String,
    pub sender_id: String,
    pub sender_name: Option<String>,
    pub is_own: bool,
    pub timestamp_ms: u64,
    /// The part of the message around the matched words (on one line).
    pub snippet: Vec<TextSpan>,
}

/// One page of message search results, newest first.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct MessageSearchPage {
    pub hits: Vec<MessageSearchHit>,
    /// Pass as `before_ms` for the next (older) page; `None` when there are no more.
    pub next_before_ms: Option<u64>,
}

// --- The project's site ---------------------------------------------------------------------------

/// Widgets of one kind that Estuary's site offers for Matrix rooms.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct GalleryGroup {
    pub title: String,
    pub widgets: Vec<GalleryWidget>,
}

/// A widget Estuary's site offers.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct GalleryWidget {
    /// Its short name on the site ("ludo").
    pub name: String,
    pub title: String,
    pub about: String,
    /// For games: how many can play, in words.
    pub players: Option<String>,
    /// SVG path data in a `0 -960 960 960` box.
    pub icon: Option<String>,
    /// What to add to the room, with the placeholders clients fill in.
    pub address: String,
    /// A page to try it on.
    pub page: Option<String>,
}

// --- Matrix verification and recovery ----------------------------------------------------------

/// Whether this device is verified (cross-signed by the user).
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum DeviceVerification {
    /// Not known yet (still asking the server, or offline).
    Unknown,
    /// The account never set up encryption: it has no cross-signing identity to verify with.
    NoIdentity,
    Verified,
    Unverified,
}

/// Another of the user's sessions, as far as encryption goes.
#[derive(Debug, Clone, PartialEq, Eq, estuary_ffi::Record)]
pub struct OtherDevice {
    pub device_id: String,
    /// What the device calls itself, like "Element on Windows".
    pub name: Option<String>,
    /// Verified by the user (signed with the account's identity).
    pub verified: bool,
}

/// Whether the account's secrets and message keys are backed up behind a recovery key.
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum RecoveryStatus {
    Unknown,
    /// Set up, and this device has every secret.
    Enabled,
    /// Not set up.
    Disabled,
    /// Set up, but this device is missing secrets: enter the recovery key.
    Incomplete,
}

#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct SecurityState {
    pub verification: DeviceVerification,
    pub recovery: RecoveryStatus,
    /// Another verified session exists that could verify this one.
    pub can_verify_with_other_device: bool,
    /// The user's other sessions that can read encrypted messages. Empty while `verification`
    /// is `Unknown`.
    pub other_devices: Vec<OtherDevice>,
}

/// One of the seven emojis to compare.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct VerificationEmoji {
    pub symbol: String,
    /// English name of the emoji.
    pub description: String,
}

/// Where an emoji verification with another session is.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum VerificationPhase {
    /// Waiting for the other session.
    Waiting,
    /// The other session asks to verify this one; accept to continue.
    Incoming,
    /// Check these are the same, in the same order, on the other session.
    CompareEmojis {
        emojis: Vec<VerificationEmoji>,
    },
    /// Confirmed here; waiting for the other session to confirm.
    Confirmed,
    Done,
    Cancelled {
        reason: String,
    },
}

/// What the homeserver needs before a Matrix identity reset goes through.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Enum)]
pub enum IdentityResetAuth {
    /// Nothing more: the reset is done.
    Done,
    /// The account password.
    Password,
    /// Approval in the browser at `url` (Matrix Authentication Service), then confirm.
    Approve { url: String },
}

/// A message from someone else that just arrived and should be notified (the network's mute
/// and mention settings already applied). History is never reported.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct IncomingMessage {
    pub chat: ChatRef,
    pub chat_name: String,
    /// The chat's picture (an `avatar_url` for `load_avatar`); for a direct chat without one, the
    /// other person's.
    pub chat_avatar: Option<String>,
    pub is_direct: bool,
    pub event_id: String,
    pub sender_id: String,
    pub sender_name: Option<String>,
    /// The sender's picture (an `avatar_url` for `load_avatar`).
    pub sender_avatar: Option<String>,
    pub body: MessageBody,
    pub timestamp_ms: u64,
    /// Mentions the user (or matches a keyword).
    pub is_mention: bool,
}

/// Where a network's server sends push notifications for this device (a Matrix pusher).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct PushTarget {
    /// The push gateway's name for the app: Firebase or UnifiedPush delivery.
    pub app_id: String,
    /// The device's push address: a Firebase installation id, or a UnifiedPush endpoint.
    pub pushkey: String,
    /// The push gateway the server calls (`…/_matrix/push/v1/notify`).
    pub gateway_url: String,
    /// How the device is named in the account's list of pushers.
    pub device_name: String,
}

/// A message was deleted (for everyone) after it arrived, so a notification showing it can drop it.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct RemovedMessage {
    pub chat: ChatRef,
    pub event_id: String,
}

/// Someone else just reacted to one of the user's messages (never history, never the user's own
/// reactions; muted chats left out).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct IncomingReaction {
    pub chat: ChatRef,
    pub chat_name: String,
    /// The chat's picture (an `avatar_url` for `load_avatar`); for a direct chat without one, the
    /// other person's.
    pub chat_avatar: Option<String>,
    pub is_direct: bool,
    /// Unique per reaction (Matrix: the reaction's event id).
    pub reaction_id: String,
    /// The user's message reacted to.
    pub event_id: String,
    pub sender_id: String,
    pub sender_name: Option<String>,
    /// The sender's picture (an `avatar_url` for `load_avatar`).
    pub sender_avatar: Option<String>,
    /// The reaction: an emoji (on Matrix it can be any text).
    pub key: String,
    /// The message reacted to, for an excerpt (`None` if it isn't known).
    pub body: Option<MessageBody>,
    pub timestamp_ms: u64,
}

// --- WhatsApp Status and Channels -----------------------------------------------------------------

/// One WhatsApp status update (a story): text on a colour, or a photo or video, kept 24 hours.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct StatusUpdate {
    pub account_id: String,
    /// Who posted it (a WhatsApp user id; the user's own for theirs).
    pub author_id: String,
    pub id: String,
    pub is_own: bool,
    pub timestamp_ms: u64,
    /// Text, or a photo or video with its caption, as in messages (load files with `load_media`).
    pub body: MessageBody,
    /// A text update's background colour (0xAARRGGBB) and font (WhatsApp's `FontType` numbers, 0–10).
    pub background_argb: Option<u32>,
    pub font: Option<i32>,
    pub seen: bool,
    /// The user's own: who saw it, latest first.
    pub viewers: Vec<StatusViewer>,
}

/// Someone who saw one of the user's status updates.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct StatusViewer {
    pub user_id: String,
    pub name: String,
    pub avatar_url: Option<String>,
    pub timestamp_ms: u64,
    /// Their reaction to it, if they sent one.
    pub reaction: Option<String>,
}

/// Someone's status updates of the last 24 hours (oldest first): a circle in the Chats list.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct StatusAuthor {
    pub account_id: String,
    pub user_id: String,
    pub name: String,
    pub avatar_url: Option<String>,
    pub is_own: bool,
    pub updates: Vec<StatusUpdate>,
    /// Every update seen (the user's own count as seen).
    pub all_seen: bool,
}

/// Who sees the user's status updates, as set in WhatsApp on their phone.
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum StatusAudience {
    /// The phone hasn't said yet: nothing can be posted until it has.
    Unknown,
    MyContacts,
    /// The user's contacts except `count` of them.
    ContactsExcept { count: u32 },
    /// Only `count` people.
    OnlyShareWith { count: u32 },
    /// Close friends or a custom list, which Estuary can't send to: post those from the phone.
    Unsupported,
}

/// A WhatsApp channel, as its link or its chat info shows it.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct ChannelDetails {
    pub account_id: String,
    /// Its id (`…@newsletter`), also the chat's id once followed.
    pub id: String,
    pub name: String,
    pub description: Option<String>,
    pub followers: u64,
    pub verified: bool,
    /// For `load_avatar`.
    pub avatar_url: Option<String>,
    /// Its link (`https://whatsapp.com/channel/…`), to share.
    pub link: Option<String>,
    pub following: bool,
    pub muted: bool,
}

/// What kind of room widget it is, for how the app opens it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, estuary_ffi::Enum)]
pub enum WidgetKind {
    /// A web page the app shows (with the widget API).
    Custom,
    /// A Jitsi meeting: opened in Jitsi Meet or the browser ([`RoomWidget::external_url`]).
    Jitsi,
    /// An Element Call widget: the app joins those calls itself, so it isn't listed.
    Call,
}

/// A widget in a Matrix room, from the room's
/// `im.vector.modular.widgets` (or `m.widget`) state.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct RoomWidget {
    /// The widget's id (its state key).
    pub id: String,
    pub name: Option<String>,
    pub kind: WidgetKind,
    /// The widget's `type` as sent (`m.custom`, `m.etherpad`, `jitsi`…).
    pub widget_type: String,
    /// The URL as stored, placeholders (`$matrix_user_id`…) and all: its host is what the app
    /// shows as where the widget comes from.
    pub url: String,
    /// Who added (or last changed) it.
    pub sender_id: Option<String>,
    /// For Jitsi: the meeting's own page.
    pub external_url: Option<String>,
    /// For a widget of Element's integration manager: the manager (its host), where the user is
    /// signed in, once they agree, for it to work.
    pub integration_manager: Option<String>,
}

/// A policy of an integration manager the user accepts by signing in there.
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct IntegrationPolicy {
    pub name: String,
    pub url: String,
}

/// What the app tells a widget about itself (the URL's `$org.matrix.msc2873.*` placeholders) and
/// where its page is hosted (`parentUrl`, which widgets post their messages to).
#[derive(Debug, Clone, PartialEq, estuary_ffi::Record)]
pub struct WidgetClient {
    /// `chat.estuary.android`, `chat.estuary.desktop`.
    pub client_id: String,
    /// `light` or `dark`.
    pub theme: String,
    /// The app's colours (`$chat.estuary.client_colors`): 29 of its Material scheme's, as
    /// `RRGGBB` joined with dots, in the order our widgets read them.
    pub colors: String,
    /// A language tag (`en-GB`).
    pub language: String,
    /// The page that holds the widget's frame.
    pub parent_url: String,
}
