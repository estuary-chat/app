package chat.estuary.ui.timeline

import androidx.compose.runtime.Composable
import chat.estuary.core.PersonPresence
import chat.estuary.core.TypingActivity
import chat.estuary.platform.epochMillis
import chat.estuary.platform.localDayTimeText
import chat.estuary.platform.localTimeText
import chat.estuary.resources.*
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant
import org.jetbrains.compose.resources.stringResource

/** "Alice is typing…", "Alice and Bob are typing…", "Several people are typing…". */
@Composable
fun typingText(names: List<String>, isDirect: Boolean): String = when {
    isDirect || names.isEmpty() -> stringResource(Res.string.typing_direct)
    names.size == 1 -> stringResource(Res.string.typing_one, names[0])
    names.size == 2 -> stringResource(Res.string.typing_two, names[0], names[1])
    else -> stringResource(Res.string.typing_many)
}

/** Whether anyone is typing or recording. */
val TypingActivity.isActive: Boolean get() = typing.isNotEmpty() || recording.isNotEmpty()

/**
 * [typingText], or "recording audio…" when the only ones active are recording a voice message
 * ("Alice is recording audio…", "Several people are recording audio…").
 */
@Composable
fun typingText(activity: TypingActivity, isDirect: Boolean): String = when {
    activity.typing.isNotEmpty() || activity.recording.isEmpty() -> typingText(activity.typing, isDirect)
    isDirect -> stringResource(Res.string.recording_direct)
    activity.recording.size == 1 -> stringResource(Res.string.recording_one, activity.recording[0])
    else -> stringResource(Res.string.recording_many)
}

/** "online", "last seen today at 14:05", "last seen yesterday at …", "last seen Dec 13, 2:05 PM"; `null` if unknown. */
@Composable
fun presenceText(presence: PersonPresence?): String? {
    presence ?: return null
    if (presence.online) return stringResource(Res.string.presence_online)
    val seen = presence.lastSeenMs ?: return null
    val zone = TimeZone.currentSystemDefault()
    val day = Instant.fromEpochMilliseconds(seen).toLocalDateTime(zone).date
    val today = Instant.fromEpochMilliseconds(epochMillis()).toLocalDateTime(zone).date
    return when (day) {
        today -> stringResource(Res.string.presence_last_seen_today, localTimeText(seen))
        today.minus(1, DateTimeUnit.DAY) -> stringResource(Res.string.presence_last_seen_yesterday, localTimeText(seen))
        else -> stringResource(Res.string.presence_last_seen, localDayTimeText(seen))
    }
}
