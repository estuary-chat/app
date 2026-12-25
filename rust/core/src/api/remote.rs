//! UniFFI conversions for the API types defined in estuary-base.
//!
//! The network crates build these types, so they live in estuary-base; this crate exports them to
//! Kotlin. Each line expands to the type's `#[uniffi::remote(...)]` declaration, written by its
//! `estuary_ffi` derive, which gives it the same Kotlin class as a `#[derive(uniffi::Record)]` here
//! would. A type missing here fails to compile wherever an exported item uses it; add new types
//! of estuary-base's API here.

use estuary_base::api::{
    OAuthClientConfig, chat_info::*, matrix_account::*, references_extra::*, types::*,
};

// api::types
estuary_base::__uniffi_remote_NetworkKind!();
estuary_base::__uniffi_remote_ChatRef!();
estuary_base::__uniffi_remote_ChatSummary!();
estuary_base::__uniffi_remote_ChatList!();
estuary_base::__uniffi_remote_ImportedStickerPack!();
estuary_base::__uniffi_remote_SpaceSummary!();
estuary_base::__uniffi_remote_ChatInvite!();
estuary_base::__uniffi_remote_ChatPreview!();
estuary_base::__uniffi_remote_Account!();
estuary_base::__uniffi_remote_AccountDetails!();
estuary_base::__uniffi_remote_ConnectionState!();
estuary_base::__uniffi_remote_QrMatrix!();
estuary_base::__uniffi_remote_WhatsAppLinkEvent!();
estuary_base::__uniffi_remote_MatrixHomeserver!();
estuary_base::__uniffi_remote_TimelineItem!();
estuary_base::__uniffi_remote_TimelineItemContent!();
estuary_base::__uniffi_remote_TimelineEvent!();
estuary_base::__uniffi_remote_ForwardOrigin!();
estuary_base::__uniffi_remote_ForwardSource!();
estuary_base::__uniffi_remote_ThreadInfo!();
estuary_base::__uniffi_remote_Mention!();
estuary_base::__uniffi_remote_FormattedText!();
estuary_base::__uniffi_remote_CuteEvent!();
estuary_base::__uniffi_remote_Member!();
estuary_base::__uniffi_remote_PinnedMessage!();
estuary_base::__uniffi_remote_ChatRole!();
estuary_base::__uniffi_remote_MemberState!();
estuary_base::__uniffi_remote_ChatMember!();
estuary_base::__uniffi_remote_NotificationLevel!();
estuary_base::__uniffi_remote_JoinRule!();
estuary_base::__uniffi_remote_HistoryVisibility!();
estuary_base::__uniffi_remote_PowerLevels!();
estuary_base::__uniffi_remote_PowerRequirement!();
estuary_base::__uniffi_remote_ServerAcl!();
estuary_base::__uniffi_remote_ChatAbilities!();
estuary_base::__uniffi_remote_ChatDetails!();
estuary_base::__uniffi_remote_ChatChange!();
estuary_base::__uniffi_remote_MemberAction!();
estuary_base::__uniffi_remote_OwnProfile!();
estuary_base::__uniffi_remote_EditVersion!();
estuary_base::__uniffi_remote_ReactionGroup!();
estuary_base::__uniffi_remote_Reactor!();
estuary_base::__uniffi_remote_ReadReceipt!();
estuary_base::__uniffi_remote_ReplyPreview!();
estuary_base::__uniffi_remote_ReplyChat!();
estuary_base::__uniffi_remote_EventContent!();
estuary_base::__uniffi_remote_MessageBody!();
estuary_base::__uniffi_remote_LinkPreview!();
estuary_base::__uniffi_remote_PhonebookEntry!();
estuary_base::__uniffi_remote_AccountPrefs!();
estuary_base::__uniffi_remote_PersonPresence!();
estuary_base::__uniffi_remote_BusinessInfo!();
estuary_base::__uniffi_remote_TypingActivity!();
estuary_base::__uniffi_remote_PrivacyKey!();
estuary_base::__uniffi_remote_PrivacyChoice!();
estuary_base::__uniffi_remote_PrivacySetting!();
estuary_base::__uniffi_remote_UserInfo!();
estuary_base::__uniffi_remote_WhatsAppInvite!();
estuary_base::__uniffi_remote_StatusUpdate!();
estuary_base::__uniffi_remote_StatusViewer!();
estuary_base::__uniffi_remote_StatusAuthor!();
estuary_base::__uniffi_remote_StatusAudience!();
estuary_base::__uniffi_remote_ChannelDetails!();
// Room widgets.
estuary_base::__uniffi_remote_WidgetKind!();
estuary_base::__uniffi_remote_RoomWidget!();
estuary_base::__uniffi_remote_IntegrationPolicy!();
estuary_base::__uniffi_remote_WidgetClient!();
estuary_base::__uniffi_remote_OpenedWhatsAppLink!();
estuary_base::__uniffi_remote_IncomingCall!();
estuary_base::__uniffi_remote_CallConnection!();
estuary_base::__uniffi_remote_IceServer!();
estuary_base::__uniffi_remote_CallParticipant!();
estuary_base::__uniffi_remote_RoomReference!();
estuary_base::__uniffi_remote_PersonReference!();
estuary_base::__uniffi_remote_BlockedPerson!();
estuary_base::__uniffi_remote_StarredMessage!();
estuary_base::__uniffi_remote_GalleryKind!();
estuary_base::__uniffi_remote_GalleryItem!();
estuary_base::__uniffi_remote_GalleryPage!();
estuary_base::__uniffi_remote_ThreadSummary!();
estuary_base::__uniffi_remote_ThreadPage!();
estuary_base::__uniffi_remote_PackImage!();
estuary_base::__uniffi_remote_StickerSource!();
estuary_base::__uniffi_remote_ImagePack!();
estuary_base::__uniffi_remote_ContactCard!();
estuary_base::__uniffi_remote_MediaUpload!();
estuary_base::__uniffi_remote_PollInfo!();
estuary_base::__uniffi_remote_PollAnswer!();
estuary_base::__uniffi_remote_EventInfo!();
estuary_base::__uniffi_remote_EventResponse!();
estuary_base::__uniffi_remote_NewEvent!();
estuary_base::__uniffi_remote_ChatEvent!();
estuary_base::__uniffi_remote_EditablePack!();
estuary_base::__uniffi_remote_MediaInfo!();
estuary_base::__uniffi_remote_MediaKind!();
estuary_base::__uniffi_remote_StateChange!();
estuary_base::__uniffi_remote_MembershipChange!();
estuary_base::__uniffi_remote_CallOutcome!();
estuary_base::__uniffi_remote_SendState!();
estuary_base::__uniffi_remote_TimelineDiff!();
estuary_base::__uniffi_remote_ChatKind!();
estuary_base::__uniffi_remote_InboxQuery!();
estuary_base::__uniffi_remote_InboxPage!();
estuary_base::__uniffi_remote_Membership!();
estuary_base::__uniffi_remote_SpaceChild!();
estuary_base::__uniffi_remote_SpaceChildren!();
estuary_base::__uniffi_remote_PersonResult!();
estuary_base::__uniffi_remote_NewRoom!();
estuary_base::__uniffi_remote_DirectoryRoom!();
estuary_base::__uniffi_remote_DirectoryPage!();
estuary_base::__uniffi_remote_TextSpan!();
estuary_base::__uniffi_remote_MessageSearchHit!();
estuary_base::__uniffi_remote_MessageSearchPage!();
estuary_base::__uniffi_remote_GalleryGroup!();
estuary_base::__uniffi_remote_GalleryWidget!();
estuary_base::__uniffi_remote_DeviceVerification!();
estuary_base::__uniffi_remote_OtherDevice!();
estuary_base::__uniffi_remote_UndecryptableReason!();
estuary_base::__uniffi_remote_RecoveryStatus!();
estuary_base::__uniffi_remote_SecurityState!();
estuary_base::__uniffi_remote_VerificationEmoji!();
estuary_base::__uniffi_remote_VerificationPhase!();
estuary_base::__uniffi_remote_IdentityResetAuth!();
estuary_base::__uniffi_remote_IncomingMessage!();
estuary_base::__uniffi_remote_IncomingReaction!();
estuary_base::__uniffi_remote_RemovedMessage!();
estuary_base::__uniffi_remote_PushTarget!();
estuary_base::__uniffi_remote_HistoryShare!();

// api::matrix_account
estuary_base::__uniffi_remote_UserTrust!();
estuary_base::__uniffi_remote_MatrixSessionInfo!();
estuary_base::__uniffi_remote_MatrixSessionList!();
estuary_base::__uniffi_remote_MatrixQrLoginProgress!();
estuary_base::__uniffi_remote_DefaultNotificationMode!();
estuary_base::__uniffi_remote_MatrixNotificationSettings!();
estuary_base::__uniffi_remote_RoomKeyImport!();
estuary_base::__uniffi_remote_SpaceLeaveRoom!();

// api::chat_info
estuary_base::__uniffi_remote_MessageInfo!();

// api::references_extra
estuary_base::__uniffi_remote_MatrixRoomSuggestion!();

// api
estuary_base::__uniffi_remote_OAuthClientConfig!();
