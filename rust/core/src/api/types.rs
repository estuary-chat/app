//! Listeners: traits Kotlin implements to receive streams (`#[uniffi::export(foreign)]`).
//!
//! The unified types they carry live in estuary-base ([`estuary_base::api::types`]), so the network
//! crates can use them too, and are re-exported here; estuary-core exports them to Kotlin (see
//! `api/remote.rs`).

pub use estuary_base::api::types::*;

/// Told who else is typing in a chat (names), whenever it changes.
#[uniffi::export(foreign)]
pub trait TypingListener: Send + Sync {
    fn on_typing(&self, names: Vec<String>);
}

/// Told who else is typing or recording a voice message in a chat, whenever it changes.
#[uniffi::export(foreign)]
pub trait TypingActivityListener: Send + Sync {
    fn on_typing_activity(&self, activity: TypingActivity);
}

/// Told whether the other person of a direct chat is online, or when they last were.
#[uniffi::export(foreign)]
pub trait PresenceListener: Send + Sync {
    fn on_presence(&self, presence: PersonPresence);
}

/// Told that WhatsApp status updates came, went or were seen: fetch them again
/// (`EstuaryCore::whatsapp_statuses`). Also told once on subscribing.
#[uniffi::export(foreign)]
pub trait StatusListener: Send + Sync {
    fn on_statuses_changed(&self);
}

/// Told a chat's pinned messages (oldest pin first), whenever they change.
#[uniffi::export(foreign)]
pub trait PinnedListener: Send + Sync {
    fn on_pinned(&self, pinned: Vec<PinnedMessage>);
}

// --- Listeners (implemented in Kotlin) ---------------------------------------------------------
// All are called on core runtime threads: implementations must return quickly and never block.

/// Told of an avatar (`avatar_url`) of account `account_id` whose picture changed.
#[uniffi::export(foreign)]
pub trait AvatarListener: Send + Sync {
    fn on_avatar_changed(&self, account_id: String, avatar: String);
}

#[uniffi::export(foreign)]
pub trait AccountsListener: Send + Sync {
    /// All accounts, in the order they were added.
    fn on_accounts(&self, accounts: Vec<Account>);
}

/// Receives the chats of an inbox subscription whenever they change.
#[uniffi::export(foreign)]
pub trait InboxListener: Send + Sync {
    fn on_inbox(&self, page: InboxPage);
}

/// Told who's typing in a chat (all accounts), for the chat list: `names` empty once they stop.
/// A typing state that isn't repeated lapses after about 30 seconds (the app forgets it).
#[uniffi::export(foreign)]
pub trait ChatTypingListener: Send + Sync {
    fn on_chat_typing(&self, chat: ChatRef, names: Vec<String>);
}

/// Receives all spaces of all accounts on every change.
#[uniffi::export(foreign)]
pub trait SpaceListListener: Send + Sync {
    fn on_spaces(&self, spaces: Vec<SpaceSummary>);
}

#[uniffi::export(foreign)]
pub trait SpaceChildrenListener: Send + Sync {
    fn on_children(&self, children: SpaceChildren);
}

#[uniffi::export(foreign)]
pub trait SecurityListener: Send + Sync {
    fn on_state(&self, state: SecurityState);
}

#[uniffi::export(foreign)]
pub trait VerificationListener: Send + Sync {
    fn on_phase(&self, phase: VerificationPhase);
}

/// Told about every [`IncomingMessage`] of every account.
#[uniffi::export(foreign)]
pub trait IncomingMessageListener: Send + Sync {
    fn on_message(&self, message: IncomingMessage);
}

/// Told about every [`IncomingReaction`] of every account.
#[uniffi::export(foreign)]
pub trait IncomingReactionListener: Send + Sync {
    fn on_reaction(&self, reaction: IncomingReaction);
}

/// Told which chats an account's network has locked (WhatsApp's chat lock), now and on change.
#[uniffi::export(foreign)]
pub trait LockedChatsListener: Send + Sync {
    fn on_locked(&self, account_id: String, chat_ids: Vec<String>);
}

/// Told about every message deleted for everyone, in every account.
#[uniffi::export(foreign)]
pub trait RemovedMessageListener: Send + Sync {
    fn on_removed(&self, message: RemovedMessage);
}

/// Told when another session of a Matrix account asks to verify this device.
#[uniffi::export(foreign)]
pub trait IncomingVerificationListener: Send + Sync {
    fn on_request(
        &self,
        account_id: String,
        verification: std::sync::Arc<crate::api::MatrixVerification>,
    );
}

#[uniffi::export(foreign)]
pub trait WhatsAppLinkListener: Send + Sync {
    fn on_event(&self, event: WhatsAppLinkEvent);
}

#[uniffi::export(foreign)]
pub trait TimelineListener: Send + Sync {
    fn on_diffs(&self, diffs: Vec<TimelineDiff>);
}
