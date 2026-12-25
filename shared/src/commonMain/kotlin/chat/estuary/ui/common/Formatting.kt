package chat.estuary.ui.common

import androidx.compose.runtime.Composable
import chat.estuary.core.CallOutcome
import chat.estuary.core.EventContent
import chat.estuary.core.MediaKind
import chat.estuary.core.MembershipChange
import chat.estuary.core.MessageBody
import chat.estuary.core.UndecryptableReason
import chat.estuary.core.StateChange
import chat.estuary.platform.localLongDateText
import chat.estuary.platform.localShortDateText
import chat.estuary.platform.localTimeText
import chat.estuary.platform.localWeekdayText
import chat.estuary.resources.*
import chat.estuary.platform.localWeekdayDateTimeText
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Time of day, e.g. "14:05". */
fun formatTime(epochMs: ULong): String = localTimeText(epochMs.toLong())

/** Calendar days from [epochMs]'s day to today, in the user's time zone: 0 today, 1 yesterday. */
@OptIn(ExperimentalTime::class)
fun daysAgo(epochMs: Long): Int {
    val zone = TimeZone.currentSystemDefault()
    val day = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(zone).date
    return day.daysUntil(Clock.System.now().toLocalDateTime(zone).date)
}

/** Inbox timestamp: time today, weekday within a week, short date otherwise. */
fun formatChatTimestamp(epochMs: ULong): String {
    val ms = epochMs.toLong()
    return when (daysAgo(ms)) {
        0 -> localTimeText(ms)
        in 1..6 -> localWeekdayText(ms)
        else -> localShortDateText(ms)
    }
}

/** Date divider text, e.g. "Today", "Yesterday", "28 November 2026". */
@Composable
fun formatDateDivider(epochMs: ULong): String = when (daysAgo(epochMs.toLong())) {
    0 -> stringResource(Res.string.date_today)
    1 -> stringResource(Res.string.date_yesterday)
    else -> localLongDateText(epochMs.toLong())
}

// Composable versions of the texts below.

/** One-line text for message content, used by inbox previews and bubble fallbacks. */
@Composable
fun messageBodyText(body: MessageBody): String = messageBodyUiText(body).text()

/** [isOwn]: the user's (a call they made reads differently from one they got). */
@Composable
fun eventContentText(content: EventContent, isOwn: Boolean = false): String =
    eventContentUiText(content, isOwn).text()

@Composable
fun stateChangeText(change: StateChange, isOwn: Boolean = false): String =
    stateChangeUiText(change, isOwn).text()

@Composable
fun mediaLabel(kind: MediaKind): String = mediaLabelText(kind).text()

@Composable
fun viewOnceLabel(kind: MediaKind): String = viewOnceLabelText(kind).text()

// The texts, for composables and for code outside Compose (notifications, exports: UiText.load).

fun messageBodyUiText(body: MessageBody): UiText = when (body) {
    is MessageBody.Text -> body.text.asUiText()
    is MessageBody.Emote -> body.text.asUiText()
    is MessageBody.Notice -> body.text.asUiText()
    is MessageBody.Media -> if (body.media?.viewOnce == true) viewOnceLabelText(body.kind) else mediaLabelText(body.kind).let { label ->
        val text = body.caption.ifBlank { if (body.kind == MediaKind.FILE) body.media?.filename.orEmpty() else "" }
        when {
            body.media?.isVoice == true -> Res.string.media_voice.with()
            text.isBlank() || body.kind == MediaKind.STICKER -> label
            else -> label + " · $text"
        }
    }
    is MessageBody.Poll -> Res.string.content_poll.with(body.question)
    is MessageBody.Location -> body.description?.lines()?.firstOrNull()?.takeIf { it.isNotBlank() }
        ?.let { Res.string.content_location_named.with(it) }
        ?: Res.string.content_location.with()
    is MessageBody.Contact -> Res.string.content_contact.with(body.contacts.joinToString(", ") { it.name })
    is MessageBody.StickerPack -> Res.string.content_sticker_pack.with(body.name)
    is MessageBody.GroupInvite -> Res.string.content_group_invite.with(body.name)
    is MessageBody.Scheduled -> if (body.atMs > 0) {
        Res.string.content_scheduled.with(localWeekdayDateTimeText(body.atMs))
    } else {
        Res.string.content_scheduled_later.with()
    }
    is MessageBody.Redacted -> Res.string.content_redacted.with()
    is MessageBody.UnableToDecrypt -> when (body.reason) {
        UndecryptableReason.WAITING -> Res.string.content_unable_to_decrypt
        UndecryptableReason.BEFORE_JOINING -> Res.string.content_utd_before_joining
        UndecryptableReason.NEEDS_VERIFICATION -> Res.string.content_utd_needs_verification
        UndecryptableReason.NO_BACKUP -> Res.string.content_utd_no_backup
        UndecryptableReason.ONLY_VERIFIED_DEVICES -> Res.string.content_utd_only_verified
        UndecryptableReason.NOT_SHARED -> Res.string.content_utd_not_shared
        UndecryptableReason.SENDER_CHANGED -> Res.string.content_utd_sender_changed
        UndecryptableReason.SENDER_UNVERIFIED -> Res.string.content_utd_sender_unverified
        UndecryptableReason.MALFORMED -> Res.string.content_utd_malformed
    }.with()
    is MessageBody.Unsupported -> whatsAppPlaceholder(body.eventType) ?: Res.string.content_unsupported.with()
    is MessageBody.Event -> Res.string.content_event.with(body.event.name)
}

fun mediaLabelText(kind: MediaKind): UiText = when (kind) {
    MediaKind.IMAGE -> Res.string.media_image
    MediaKind.VIDEO -> Res.string.media_video
    MediaKind.AUDIO -> Res.string.media_audio
    MediaKind.FILE -> Res.string.media_file
    MediaKind.STICKER -> Res.string.media_sticker
    MediaKind.LOCATION -> Res.string.media_location
}.with()

fun eventContentUiText(content: EventContent, isOwn: Boolean = false): UiText = when (content) {
    is EventContent.Message -> messageBodyUiText(content.body)
    is EventContent.State -> stateChangeUiText(content.change, isOwn)
}

fun stateChangeUiText(change: StateChange, isOwn: Boolean = false): UiText = when (change) {
    is StateChange.Membership -> when (change.change) {
        MembershipChange.JOINED -> Res.string.state_joined
        MembershipChange.ADDED -> Res.string.state_added
        MembershipChange.LEFT -> Res.string.state_left
        MembershipChange.INVITED -> Res.string.state_invited
        MembershipChange.INVITATION_ACCEPTED -> Res.string.state_invitation_accepted
        MembershipChange.INVITATION_REJECTED -> Res.string.state_invitation_rejected
        MembershipChange.INVITATION_REVOKED -> Res.string.state_invitation_revoked
        MembershipChange.KICKED -> Res.string.state_kicked
        MembershipChange.BANNED -> Res.string.state_banned
        MembershipChange.UNBANNED -> Res.string.state_unbanned
        MembershipChange.KNOCKED -> Res.string.state_knocked
        MembershipChange.OTHER -> Res.string.state_membership_other
    }.with(change.user)
    is StateChange.DisplayNameChanged -> change.newName
        ?.let { Res.string.state_display_name_changed.with(change.user, it) }
        ?: Res.string.state_display_name_removed.with(change.user)
    is StateChange.AvatarChanged -> Res.string.state_avatar_changed.with(change.user)
    is StateChange.AdminChanged ->
        (if (change.admin) Res.string.state_admin_added else Res.string.state_admin_removed).with(change.user)
    is StateChange.RoomCreated -> Res.string.state_room_created.with()
    is StateChange.RoomNameChanged -> change.name
        ?.let { Res.string.state_room_name_changed.with(it) }
        ?: Res.string.state_room_name_removed.with()
    is StateChange.RoomTopicChanged -> change.topic
        ?.let { Res.string.state_room_topic_changed.with(it) }
        ?: Res.string.state_room_topic_removed.with()
    is StateChange.RoomAvatarChanged -> Res.string.state_room_avatar_changed.with()
    is StateChange.ChatThemeChanged -> when {
        isOwn -> (if (change.cleared) Res.string.state_theme_removed_own else Res.string.state_theme_changed_own).with()
        change.cleared -> Res.string.state_theme_removed.with(change.user)
        else -> Res.string.state_theme_changed.with(change.user)
    }
    is StateChange.EncryptionEnabled -> Res.string.state_encryption_enabled.with()
    is StateChange.Call -> Res.string.state_call.with()
    is StateChange.CallLog -> callText(change, isOwn)
    is StateChange.Other -> Res.string.state_other.with(change.eventType)
}

/**
 * A call in a chat: "Missed voice call", "Voice call · 2:31", "Video call · No answer", …
 * [isOwn]: the user made it.
 */
fun callText(call: StateChange.CallLog, isOwn: Boolean): UiText {
    val kind = (if (call.video) Res.string.call_log_video else Res.string.call_log_voice).with()
    fun with(detail: UiText) = Res.string.call_log_detail.with(kind, detail)
    return when (call.outcome) {
        CallOutcome.STARTED -> (if (call.video) Res.string.call_log_started_video else Res.string.call_log_started_voice).with()
        CallOutcome.ANSWERED -> call.durationSecs?.let { with(callDuration(it.toLong()).asUiText()) } ?: kind
        CallOutcome.ANSWERED_ELSEWHERE -> with(Res.string.call_log_elsewhere.with())
        CallOutcome.MISSED -> if (isOwn) {
            with(Res.string.call_log_no_answer.with())
        } else {
            (if (call.video) Res.string.call_log_missed_video else Res.string.call_log_missed_voice).with()
        }
        CallOutcome.DECLINED -> with(Res.string.call_log_declined.with())
        CallOutcome.FAILED -> with(Res.string.call_log_failed.with())
    }
}

/** "0:45", "2:31", "1:02:03". */
fun callDuration(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    fun Long.twoDigits() = toString().padStart(2, '0')
    return if (h > 0) "$h:${m.twoDigits()}:${s.twoDigits()}" else "$m:${s.twoDigits()}"
}
