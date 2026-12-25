//! Messaging backends. Each network implements [`Network`] (one signed-in account) and
//! [`NetworkTimeline`], plus [`crate::accounts::Backend`] to restore saved accounts. Everything
//! above this module (the API and the inbox index) only uses these traits and the unified types in
//! [`crate::api::types`].

pub mod diff;

use std::sync::Arc;

use async_trait::async_trait;
use futures_util::{StreamExt, stream::BoxStream};
use tokio::sync::watch;

use crate::{
    api::types::{
        Account, ChatChange, ChatDetails, ChatList, ImportedStickerPack, ChatMember, ChatSummary, CuteEvent, DirectoryPage,
        EditVersion, FormattedText, ForwardSource, IncomingCall, IncomingMessage, IncomingReaction, MediaUpload, Member,
        RemovedMessage,
        MemberAction, Mention, NetworkKind, NewRoom, OwnProfile, PersonResult, PinnedMessage,
        SpaceChildren, TimelineDiff,
    },
    error::CoreError,
    search::{MessageMatch, MessageQuery},
};

/// A space as a network reports it; [`crate::inbox`] turns it into a
/// [`crate::api::types::SpaceSummary`].
#[derive(Debug, Clone, PartialEq)]
pub struct NetworkSpace {
    pub id: String,
    pub name: String,
    pub avatar_url: Option<String>,
    pub member_count: u64,
    /// Chats and spaces in the space: direct children for top-level spaces, all descendants for
    /// sub-spaces.
    pub children: Vec<String>,
    pub is_top_level: bool,
}

/// A message starred or unstarred somewhere else (WhatsApp: on the phone), for Estuary's
/// starred messages to follow.
#[derive(Debug, Clone, PartialEq)]
pub enum StarChange {
    Starred(Box<crate::api::types::StarredMessage>),
    Unstarred { chat_id: String, event_id: String },
}

/// One signed-in account on one network.
#[async_trait]
pub trait Network: Send + Sync {
    /// The account's local id (see [`crate::accounts`]); part of every [`ChatRef`] it produces.
    ///
    /// [`ChatRef`]: crate::api::types::ChatRef
    fn id(&self) -> &Arc<str>;

    fn kind(&self) -> NetworkKind;

    /// For network-specific API calls (e.g. relinking WhatsApp) on an account from the registry.
    fn as_any(&self) -> &dyn std::any::Any;

    /// The account's description, updated when e.g. its connection state changes.
    fn account(&self) -> watch::Receiver<Account>;

    /// Ends the session on the server (best effort) and stops everything. Local data is then
    /// deleted by the registry.
    async fn sign_out(&self);

    /// Stops syncing and closes connections without ending the session.
    async fn shutdown(&self);

    /// Snapshots of all of this account's chats (joined ones and invitations), in any order.
    /// Yields the current list as soon as it is loaded, then again on every change. Every
    /// snapshot is complete: chats missing from it are gone.
    fn chats(&self) -> BoxStream<'static, Vec<ChatSummary>>;

    /// Snapshots of this account's spaces, like [`Self::chats`]. Networks without spaces yield
    /// nothing.
    fn spaces(&self) -> BoxStream<'static, Vec<NetworkSpace>> {
        futures_util::stream::empty().boxed()
    }

    /// The bytes of a message's file or thumbnail (`source` from [`MediaInfo`]).
    ///
    /// [`MediaInfo`]: crate::api::types::MediaInfo
    async fn load_media(&self, _source: &str) -> Result<Vec<u8>, CoreError> {
        Err(CoreError::unsupported("files can't be downloaded here"))
    }

    /// A small avatar image for `avatar` (a chat's or person's `avatar_url`), `None` if they have
    /// none.
    async fn load_avatar(&self, _avatar: &str) -> Result<Option<Vec<u8>>, CoreError> {
        Ok(None)
    }

    /// The avatar `avatar` at full size, for viewing it on its own.
    async fn load_full_avatar(&self, avatar: &str) -> Result<Option<Vec<u8>>, CoreError> {
        self.load_avatar(avatar).await
    }

    /// The chat's details, settings and what the user may change.
    async fn chat_details(&self, _chat_id: &str) -> Result<ChatDetails, CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// Everyone in the chat (also invited, banned, and people asking to join).
    async fn chat_members(&self, _chat_id: &str) -> Result<Vec<ChatMember>, CoreError> {
        Ok(Vec::new())
    }

    async fn change_chat(&self, _chat_id: &str, _change: ChatChange) -> Result<(), CoreError> {
        Err(CoreError::unsupported("this can't be changed here"))
    }

    async fn member_action(
        &self,
        _chat_id: &str,
        _user_id: &str,
        _action: MemberAction,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// Invites (Matrix) or adds (WhatsApp) people.
    async fn invite(&self, _chat_id: &str, _user_ids: Vec<String>) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    async fn leave(&self, _chat_id: &str) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// A link others can join with (`reset`: a new one, the old one stops working).
    async fn invite_link(&self, _chat_id: &str, _reset: bool) -> Result<String, CoreError> {
        Err(CoreError::unsupported("no invite link here"))
    }

    /// Blocks (Matrix: ignores) a person, or unblocks them.
    async fn block(&self, _user_id: &str, _blocked: bool) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// A member's profile, seen from chat `chat_id`.
    async fn user_info(
        &self,
        _chat_id: &str,
        user_id: &str,
    ) -> Result<crate::api::types::UserInfo, CoreError> {
        Ok(crate::api::types::UserInfo {
            user_id: user_id.to_owned(),
            name: None,
            avatar_url: None,
            about: None,
            phone: None,
            username: None,
            role: None,
            level: None,
            is_blocked: false,
            business: None,
            is_contact: false,
        })
    }

    /// The direct chat with `user_id` (created if needed), e.g. a group member.
    async fn open_direct(&self, user_id: &str) -> Result<ChatSummary, CoreError> {
        self.start_chat(user_id).await
    }

    /// The people the user blocked (Matrix: ignores).
    async fn blocked(&self) -> Result<Vec<crate::api::types::BlockedPerson>, CoreError> {
        Ok(Vec::new())
    }

    /// Marks a chat as unread (or not), on the server / phone so other apps follow.
    async fn set_marked_unread(&self, _chat_id: &str, _unread: bool) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// Marks everything in a chat as read, without opening it. It counts as read at once (the
    /// next [`Self::chats`] says so); the read receipts follow in the background, and those that
    /// can't be sent now are kept and sent later.
    async fn mark_chat_read(&self, chat_id: &str) -> Result<(), CoreError>;

    /// Names from the phone's contacts (see `Core::set_phonebook`).
    async fn set_phonebook(
        &self,
        _entries: &[crate::api::types::PhonebookEntry],
    ) -> Result<(), CoreError> {
        Ok(())
    }

    /// Read receipts and typing notifications on this account.
    async fn prefs(&self) -> Result<crate::api::types::AccountPrefs, CoreError> {
        Ok(crate::api::types::AccountPrefs {
            send_read_receipts: true,
            send_typing: true,
        })
    }

    async fn set_prefs(&self, _prefs: crate::api::types::AccountPrefs) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// WhatsApp privacy settings (who sees last seen, photo, …).
    async fn privacy(&self) -> Result<Vec<crate::api::types::PrivacySetting>, CoreError> {
        Ok(Vec::new())
    }

    async fn set_privacy(
        &self,
        _key: crate::api::types::PrivacyKey,
        _value: crate::api::types::PrivacyChoice,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// Stars a message on the network too (WhatsApp syncs stars to the phone).
    async fn star(&self, _chat_id: &str, _event_id: &str, _starred: bool) -> Result<(), CoreError> {
        Ok(())
    }

    /// Deletes a message for the user only. `Ok(false)`: the network can't, hide it locally.
    async fn delete_for_me(&self, _chat_id: &str, _event_id: &str) -> Result<bool, CoreError> {
        Ok(false)
    }

    /// Messages starred or unstarred elsewhere, as it happens. Networks that don't sync stars
    /// say nothing.
    fn star_changes(&self) -> BoxStream<'static, StarChange> {
        futures_util::stream::empty().boxed()
    }

    /// Deletes the chat's messages for the user (WhatsApp: synced to the phone), keeping the
    /// chat; `delete_chat`: the chat goes from the list too (a new message brings it back).
    async fn clear_chat(&self, _chat_id: &str, _delete_chat: bool) -> Result<(), CoreError> {
        Err(CoreError::unsupported("chats can't be cleared here"))
    }

    /// The files of all chats' messages as `(chat, media source)`, main files and thumbnails, to
    /// tell which chat a downloaded file is from. Empty if the network can't list them.
    async fn media_sources(&self) -> Vec<(String, String)> {
        Vec::new()
    }

    /// A page of the chat's pictures and videos, files or links, newest first.
    async fn gallery(
        &self,
        _chat_id: &str,
        _kind: crate::api::types::GalleryKind,
        _from: Option<String>,
        _limit: u32,
    ) -> Result<crate::api::types::GalleryPage, CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// A page of the room's threads, most recently active first.
    async fn thread_list(
        &self,
        _chat_id: &str,
        _from: Option<String>,
    ) -> Result<crate::api::types::ThreadPage, CoreError> {
        Err(CoreError::unsupported("this chat has no threads"))
    }

    /// A preview of `url` (Matrix: made by the homeserver; not in encrypted rooms unless
    /// `allow_encrypted`, so the server doesn't learn their links).
    async fn link_preview(
        &self,
        _chat_id: &str,
        _url: &str,
        _allow_encrypted: bool,
    ) -> Result<Option<crate::api::types::LinkPreview>, CoreError> {
        Ok(None)
    }

    /// Starts sharing the user's live location for `duration_ms`.
    async fn start_live_location(
        &self,
        _chat_id: &str,
        _duration_ms: u64,
        _description: Option<String>,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported("live location can't be shared here"))
    }

    /// The next place of a live location being shared.
    async fn update_live_location(
        &self,
        _chat_id: &str,
        _latitude: f64,
        _longitude: f64,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported("live location can't be shared here"))
    }

    async fn stop_live_location(&self, _chat_id: &str) -> Result<(), CoreError> {
        Ok(())
    }

    /// Reports a message (or with `None`, the whole chat) to the server's admins.
    async fn report(
        &self,
        _chat_id: &str,
        _event_id: Option<String>,
        _reason: String,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported(
            "reporting isn't available for this network",
        ))
    }

    async fn own_profile(&self) -> Result<OwnProfile, CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// Changes the user's name, picture (a file; `Some("")` removes it) or About.
    async fn set_own_profile(
        &self,
        _name: Option<String>,
        _avatar: Option<String>,
        _about: Option<String>,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// Whether the chat is muted (no notifications).
    async fn is_muted(&self, _chat_id: &str) -> Result<bool, CoreError> {
        Ok(false)
    }

    /// Mutes or unmutes the chat, on the server / phone so other apps follow.
    async fn set_muted(&self, _chat_id: &str, _muted: bool) -> Result<(), CoreError> {
        Err(CoreError::unsupported("muting isn't supported here"))
    }

    /// New messages from others to notify, as they arrive (never history).
    fn incoming(&self) -> BoxStream<'static, IncomingMessage> {
        futures_util::stream::empty().boxed()
    }

    /// New reactions of others to the user's messages, to notify as they arrive (never history,
    /// nothing from muted chats).
    fn incoming_reactions(&self) -> BoxStream<'static, IncomingReaction> {
        futures_util::stream::empty().boxed()
    }

    /// Messages deleted for everyone as it happens, so their notifications can go.
    fn removed_messages(&self) -> BoxStream<'static, RemovedMessage> {
        futures_util::stream::empty().boxed()
    }

    /// The chats the network itself has locked (WhatsApp's chat lock), as chat ids: now and
    /// whenever that changes. Networks without a chat lock never report any.
    fn locked_chats(&self) -> BoxStream<'static, Vec<String>> {
        futures_util::stream::empty().boxed()
    }

    /// Adds people to a group and shares its recent messages with them (WhatsApp's history
    /// sharing); where that isn't possible, only adds them, and says why.
    async fn invite_sharing_history(
        &self,
        chat_id: &str,
        user_ids: Vec<String>,
    ) -> Result<crate::api::types::HistoryShare, CoreError> {
        self.invite(chat_id, user_ids).await?;
        Ok(crate::api::types::HistoryShare::NotAllowed)
    }

    /// Has the network's server push to this device at `target` (`None`: not at all), replacing
    /// the addresses it registered before (`replaces`: another id, or the other kind of push).
    /// The account's other devices keep theirs. Networks without push do nothing.
    async fn set_push(
        &self,
        _target: Option<crate::api::types::PushTarget>,
        _replaces: Vec<String>,
    ) -> Result<(), CoreError> {
        Ok(())
    }

    /// Sets the user's own tag in a group (WhatsApp member tags); empty removes it.
    async fn set_member_label(&self, _chat_id: &str, _label: &str) -> Result<(), CoreError> {
        Err(CoreError::unsupported("member tags aren't supported here"))
    }

    /// Locks or unlocks a chat on the network too, where it has a chat lock (else nothing).
    async fn set_chat_locked(&self, _chat_id: &str, _locked: bool) -> Result<(), CoreError> {
        Ok(())
    }

    /// Calls others start in the user's chats, to ring or notify, as they arrive.
    fn incoming_calls(&self) -> BoxStream<'static, IncomingCall> {
        futures_util::stream::empty().boxed()
    }

    /// The chats (IDs) with a call going on: now, then on every change.
    fn active_calls(&self) -> BoxStream<'static, Vec<String>> {
        futures_util::stream::empty().boxed()
    }

    /// The group chats (IDs) the user shares with person `user_id`, for their profile.
    async fn common_chats(&self, _user_id: &str) -> Result<Vec<String>, CoreError> {
        Ok(Vec::new())
    }

    /// Who's typing, in any chat, for the chat list: the chat's ID and the names of those typing
    /// there (none once they stop), as it changes. A typing state nobody repeats lapses after
    /// about 30 seconds.
    fn chat_typing(&self) -> BoxStream<'static, (String, Vec<String>)> {
        futures_util::stream::empty().boxed()
    }

    /// Avatars (`avatar_url`s) whose picture changed (set or removed), as they change, when the
    /// URL stays the same (WhatsApp's are the person's or group's id). Matrix's URL changes with
    /// the picture, so it says nothing.
    fn avatar_changes(&self) -> BoxStream<'static, String> {
        futures_util::stream::empty().boxed()
    }

    /// The device's network changed: reconnect now instead of waiting for a timeout or backoff.
    async fn reconnect(&self) {}

    /// Messages whose text matches `query`, newest first. Networks without a message index find
    /// nothing.
    async fn search_messages(&self, _query: &MessageQuery) -> Result<Vec<MessageMatch>, CoreError> {
        Ok(Vec::new())
    }

    /// Events in the account's chats that haven't ended by `after_ms` (Unix ms), soonest first.
    async fn upcoming_events(
        &self,
        _after_ms: u64,
    ) -> Result<Vec<crate::api::types::ChatEvent>, CoreError> {
        Ok(Vec::new())
    }

    async fn open_timeline(&self, chat_id: &str) -> Result<Arc<dyn NetworkTimeline>, CoreError>;

    /// A thread's own timeline (Matrix; the replies to a WhatsApp announcement).
    async fn open_thread(
        &self,
        _chat_id: &str,
        _root_event_id: &str,
    ) -> Result<Arc<dyn NetworkTimeline>, CoreError> {
        Err(CoreError::unsupported("this network has no threads"))
    }

    /// Opens the existing chat with, or starts a new one for, a network-specific `address`
    /// (Matrix: user ID, room alias/ID or matrix.to link; WhatsApp: phone number, invite link).
    async fn start_chat(&self, address: &str) -> Result<ChatSummary, CoreError>;

    /// Accepts (joins) or declines an invitation to `chat_id`.
    async fn respond_to_invite(&self, chat_id: &str, accept: bool) -> Result<(), CoreError>;

    /// Marks a chat as a favourite (Matrix tag, WhatsApp pin) or not.
    async fn set_favourite(&self, _chat_id: &str, _favourite: bool) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available on this network"))
    }

    /// Marks a chat as low priority (Matrix tag, WhatsApp archive) or not.
    async fn set_low_priority(&self, _chat_id: &str, _low: bool) -> Result<(), CoreError> {
        Err(CoreError::unsupported("not available on this network"))
    }

    /// Fetches the sticker pack a link leads to (WhatsApp: `https://wa.me/stickerpack/<id>`) into
    /// the folder `dir`: its stickers and icon as files.
    async fn import_sticker_pack(
        &self,
        _link: &str,
        _dir: &str,
    ) -> Result<ImportedStickerPack, CoreError> {
        Err(CoreError::unsupported("this network has no sticker pack links"))
    }

    /// The user's chat lists (WhatsApp custom lists), in their order. Empty if the network has
    /// none.
    async fn chat_lists(&self) -> Result<Vec<ChatList>, CoreError> {
        Ok(Vec::new())
    }

    /// Makes a new chat list; returns its id.
    async fn create_chat_list(&self, _name: &str) -> Result<String, CoreError> {
        Err(CoreError::unsupported("this network has no chat lists"))
    }

    /// Renames a chat list.
    async fn rename_chat_list(&self, _list_id: &str, _name: &str) -> Result<(), CoreError> {
        Err(CoreError::unsupported("this network has no chat lists"))
    }

    /// Deletes a chat list (not its chats).
    async fn delete_chat_list(&self, _list_id: &str) -> Result<(), CoreError> {
        Err(CoreError::unsupported("this network has no chat lists"))
    }

    /// Puts a chat in a chat list, or takes it out.
    async fn set_in_chat_list(
        &self,
        _list_id: &str,
        _chat_id: &str,
        _member: bool,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported("this network has no chat lists"))
    }

    /// Browses the rooms and sub-spaces of a space, joined or not.
    async fn open_space(&self, _space_id: &str) -> Result<Arc<dyn NetworkSpaceView>, CoreError> {
        Err(CoreError::unsupported("this network has no spaces"))
    }

    /// People matching `query` to start a chat with (directory, contacts).
    async fn search_people(&self, _query: &str) -> Result<Vec<PersonResult>, CoreError> {
        Ok(Vec::new())
    }

    /// Creates a room or group (or a space / community) and returns it.
    async fn create_room(&self, _room: NewRoom) -> Result<ChatSummary, CoreError> {
        Err(CoreError::unsupported("not available on this network"))
    }

    /// Searches a public room directory (`server`, or the account's own).
    async fn search_directory(
        &self,
        _term: Option<String>,
        _server: Option<String>,
        _since: Option<String>,
    ) -> Result<DirectoryPage, CoreError> {
        Err(CoreError::unsupported("this network has no room directory"))
    }
}

/// The children of one space, loaded a page at a time.
#[async_trait]
pub trait NetworkSpaceView: Send + Sync {
    /// The children so far: now, and on every change.
    fn subscribe(&self) -> BoxStream<'static, SpaceChildren>;

    /// Loads more children, if there are more.
    async fn load_more(&self) -> Result<(), CoreError>;

    /// Joins child `chat_id` and returns it as a chat.
    async fn join(&self, chat_id: &str) -> Result<ChatSummary, CoreError>;
}

#[async_trait]
pub trait NetworkTimeline: Send + Sync {
    /// Starts with a `Reset` holding the current items, followed by incremental diffs.
    async fn subscribe(&self) -> BoxStream<'static, Vec<TimelineDiff>>;

    /// Loads up to `count` older events. Returns `true` once the start of the chat is reached.
    async fn paginate_backwards(&self, count: u16) -> Result<bool, CoreError>;

    async fn send_text(&self, body: String, mentions: Vec<Mention>) -> Result<(), CoreError>;

    /// Sends `body` as a reply to event `in_reply_to`.
    async fn send_reply(
        &self,
        body: String,
        in_reply_to: &str,
        mentions: Vec<Mention>,
    ) -> Result<(), CoreError>;

    /// Sends `text` as the composer wrote it (see [`FormattedText`]), as a reply to `in_reply_to`
    /// if given. Networks without HTML send `body` as it is; actions (`emote`) are Matrix's.
    async fn send_formatted(
        &self,
        text: FormattedText,
        in_reply_to: Option<&str>,
        mentions: Vec<Mention>,
    ) -> Result<(), CoreError> {
        if text.emote {
            return Err(CoreError::unsupported("actions (/me) aren't possible here"));
        }
        match in_reply_to {
            Some(event_id) => self.send_reply(text.body, event_id, mentions).await,
            None => self.send_text(text.body, mentions).await,
        }
    }

    /// Replaces the text of the user's message `event_id` with `text` (see
    /// [`Self::send_formatted`]).
    async fn edit_formatted(
        &self,
        event_id: &str,
        text: FormattedText,
        mentions: Vec<Mention>,
    ) -> Result<(), CoreError> {
        self.edit(event_id, text.body, mentions).await
    }

    /// [`Self::send_private_reply`] with `text` as the composer wrote it.
    async fn send_private_reply_formatted(
        &self,
        text: FormattedText,
        mentions: Vec<Mention>,
        from_chat: String,
        event_id: String,
    ) -> Result<(), CoreError> {
        self.send_private_reply(text.body, mentions, from_chat, event_id)
            .await
    }

    /// Sends one of FluffyChat's cute events (`/hug`, …).
    async fn send_cute_event(&self, _event: CuteEvent) -> Result<(), CoreError> {
        Err(CoreError::unsupported("hugs and the like are Matrix's"))
    }

    /// Sends a message whose sending failed again (`TimelineEvent::local_id`).
    async fn retry_send(&self, local_id: &str) -> Result<(), CoreError>;

    /// Gives up on a message whose sending failed.
    async fn discard_send(&self, local_id: &str) -> Result<(), CoreError>;

    /// Pins or unpins a message for everyone.
    async fn pin(&self, event_id: &str, pinned: bool) -> Result<(), CoreError>;

    /// Pins a message for everyone for `seconds` (WhatsApp: a day, a week or 30 days), or
    /// (`None`) until it is unpinned. Networks without timed pins pin until unpinned.
    async fn pin_for(&self, event_id: &str, _seconds: Option<u64>) -> Result<(), CoreError> {
        self.pin(event_id, true).await
    }

    /// The chat's pinned messages, oldest pin first.
    async fn pinned(&self) -> Result<Vec<PinnedMessage>, CoreError>;

    /// The pinned messages (as [`Self::pinned`]) now and on every change, pins made elsewhere
    /// included; `None` if the network doesn't report pin changes.
    fn pinned_updates(&self) -> Option<BoxStream<'static, Vec<PinnedMessage>>> {
        None
    }

    /// The message as the network sent it (JSON), for "view source".
    async fn event_source(&self, _event_id: &str) -> Result<String, CoreError> {
        Err(CoreError::unsupported("not available for this network"))
    }

    /// Earlier versions of an edited message, oldest first (the current one last).
    async fn edit_history(&self, event_id: &str) -> Result<Vec<EditVersion>, CoreError>;

    /// Members whose name or id contains `query` (for mentions), at most `limit`.
    async fn members(&self, query: &str, limit: usize) -> Result<Vec<Member>, CoreError>;

    /// Marks everything currently in the timeline as read.
    async fn mark_as_read(&self) -> Result<(), CoreError>;

    /// Votes in poll `poll_id` for `answers` (answer ids), replacing the user's earlier vote.
    async fn vote(&self, poll_id: &str, answers: Vec<String>) -> Result<(), CoreError>;

    /// Ends the user's poll `poll_id`.
    async fn end_poll(&self, _poll_id: &str) -> Result<(), CoreError> {
        Err(CoreError::unsupported("polls can't be ended here"))
    }

    /// Starts a poll. `allow_add_answers`: everyone may add answers; `ends_at_ms`: voting closes
    /// then (Unix ms); `anonymous`: voters' names hidden; `correct_answer`: a quiz with this
    /// right answer. All WhatsApp only, ignored elsewhere.
    #[allow(clippy::too_many_arguments)]
    async fn send_poll(
        &self,
        question: String,
        answers: Vec<String>,
        max_selections: u32,
        disclosed: bool,
        allow_add_answers: bool,
        ends_at_ms: Option<u64>,
        anonymous: bool,
        correct_answer: Option<String>,
    ) -> Result<(), CoreError>;

    /// Adds `answer` to poll `poll_id` (see `PollInfo::can_add_answer`).
    async fn add_poll_answer(&self, _poll_id: &str, _answer: String) -> Result<(), CoreError> {
        Err(CoreError::unsupported("answers can't be added to polls here"))
    }

    /// Sets up an event in the chat (WhatsApp).
    async fn send_event(&self, _event: crate::api::types::NewEvent) -> Result<(), CoreError> {
        Err(CoreError::unsupported("events can't be set up here"))
    }

    /// Answers event `event_id` (see `EventInfo::can_respond`).
    async fn respond_to_event(
        &self,
        _event_id: &str,
        _response: crate::api::types::EventResponse,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported("events can't be answered here"))
    }

    /// Sends a file (picture, video, voice note, document).
    async fn send_media(&self, upload: MediaUpload) -> Result<(), CoreError>;

    /// Sends a copy of a text message from another chat: `text`, with its formatting as `html`
    /// if it has any. `forwarded`: mark it as forwarded, where the network can.
    async fn send_forwarded_text(
        &self,
        text: String,
        _html: Option<String>,
        _forwarded: bool,
    ) -> Result<(), CoreError> {
        self.send_text(text, Vec::new()).await
    }

    /// Like [`Self::send_forwarded_text`], knowing the message forwarded (`source`), so the
    /// network can say where it came from (Matrix: MSC4553, for a Matrix original).
    async fn send_forward(
        &self,
        text: String,
        html: Option<String>,
        forwarded: bool,
        _source: Option<ForwardSource>,
    ) -> Result<(), CoreError> {
        self.send_forwarded_text(text, html, forwarded).await
    }

    /// When message `event_id` was sent and edited, and who received and read it.
    async fn message_info(
        &self,
        _event_id: &str,
    ) -> Result<crate::api::chat_info::MessageInfo, CoreError> {
        Err(CoreError::unsupported("message info isn't available here"))
    }

    /// Shares a place (`description`: its name or address).
    async fn send_location(
        &self,
        _latitude: f64,
        _longitude: f64,
        _description: Option<String>,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported("places can't be shared here"))
    }

    /// Shares a contact card (`vcard`) of `name`.
    async fn send_contact(&self, _name: String, _vcard: String) -> Result<(), CoreError> {
        Err(CoreError::unsupported("contacts can't be shared here"))
    }

    /// Replies here to message `event_id` of (group) chat `from_chat` ("Reply privately"), with
    /// `mentions` as in [`Self::send_text`].
    async fn send_private_reply(
        &self,
        _body: String,
        _mentions: Vec<Mention>,
        _from_chat: String,
        _event_id: String,
    ) -> Result<(), CoreError> {
        Err(CoreError::unsupported(
            "private replies aren't possible here",
        ))
    }

    /// Image packs usable here: the user's own, this room's and those enabled everywhere.
    async fn image_packs(&self) -> Result<Vec<crate::api::types::ImagePack>, CoreError> {
        Ok(Vec::new())
    }

    /// Sends a sticker from an image pack.
    async fn send_sticker(&self, _image: crate::api::types::PackImage) -> Result<(), CoreError> {
        Err(CoreError::unsupported("stickers can't be sent here"))
    }

    /// Adds the user's reaction `key` to `event_id`, or takes it back if it is there.
    async fn toggle_reaction(&self, event_id: &str, key: &str) -> Result<(), CoreError>;

    /// Replaces the text of the user's message `event_id`.
    async fn edit(
        &self,
        event_id: &str,
        body: String,
        mentions: Vec<Mention>,
    ) -> Result<(), CoreError>;

    /// Deletes the user's message `event_id` for everyone.
    async fn delete(&self, event_id: &str) -> Result<(), CoreError>;

    /// Tells the others whether the user is typing.
    async fn set_typing(&self, typing: bool) -> Result<(), CoreError>;

    /// Tells the others whether the user is recording a voice message (WhatsApp). Elsewhere
    /// nothing is said.
    async fn set_recording(&self, _recording: bool) -> Result<(), CoreError> {
        Ok(())
    }

    /// Names of the others typing, whenever that changes.
    fn typing(&self) -> BoxStream<'static, Vec<String>>;

    /// Like [`Self::typing`], telling typing from recording a voice message where the network
    /// does (WhatsApp). Use one of the two, not both.
    fn typing_activity(&self) -> BoxStream<'static, crate::api::types::TypingActivity> {
        self.typing()
            .map(|typing| crate::api::types::TypingActivity {
                typing,
                recording: Vec::new(),
            })
            .boxed()
    }

    /// Direct chats: whether the other person is online or when they last were, now (if known)
    /// and on every change. Networks without presence yield nothing.
    fn presence(&self) -> BoxStream<'static, crate::api::types::PersonPresence> {
        futures_util::stream::empty().boxed()
    }
}
