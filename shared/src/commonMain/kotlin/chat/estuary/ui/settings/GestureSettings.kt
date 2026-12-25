package chat.estuary.ui.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import chat.estuary.prefs.AppPrefs
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.DoubleTap
import chat.estuary.prefs.ReplySwipe
import chat.estuary.prefs.SwipeAction
import chat.estuary.resources.*
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.SwipeToReplyArrow
import chat.estuary.ui.common.ValueSlider
import chat.estuary.ui.common.swipeToReply
import chat.estuary.ui.inbox.SwipeActionsRow
import chat.estuary.ui.inbox.swipeActionLabel
import chat.estuary.ui.theme.LocalAppearance
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** Settings › Gestures: what swiping and double-tapping do, and how far a swipe goes. */
@Composable
internal fun GestureSettings(prefs: AppPrefs, store: AppPrefsStore) {
    SectionTitle(stringResource(Res.string.prefs_gestures_messages))
    SettingsCard {
        ChoiceRow(
            title = stringResource(Res.string.prefs_swipe_reply),
            summary = stringResource(Res.string.prefs_swipe_reply_summary),
            options = ReplySwipe.entries,
            selected = prefs.replySwipe,
            label = {
                stringResource(
                    when (it) {
                        ReplySwipe.Left -> Res.string.prefs_swipe_reply_left
                        ReplySwipe.Right -> Res.string.prefs_swipe_reply_right
                        ReplySwipe.Off -> Res.string.prefs_swipe_reply_off
                    },
                )
            },
            onSelect = { way -> store.update { it.copy(replySwipe = way) } },
        )
        if (prefs.replySwipe != ReplySwipe.Off) {
            DistanceRow(
                value = prefs.replySwipeDistance,
                range = AppPrefs.REPLY_SWIPE_RANGE,
                onChange = { dp -> store.update { it.copy(replySwipeDistance = dp) } },
            )
            TryReplySwipe(prefs)
        }
        ChoiceRow(
            title = stringResource(Res.string.prefs_double_tap),
            summary = stringResource(Res.string.prefs_double_tap_summary),
            options = DoubleTap.entries,
            selected = prefs.doubleTap,
            label = {
                stringResource(
                    when (it) {
                        DoubleTap.Nothing -> Res.string.prefs_double_tap_nothing
                        DoubleTap.Reply -> Res.string.prefs_double_tap_reply
                        DoubleTap.React -> Res.string.prefs_double_tap_react
                    },
                )
            },
            onSelect = { choice -> store.update { it.copy(doubleTap = choice) } },
        )
    }

    // Swiping chats in the list, like mail.
    SectionTitle(stringResource(Res.string.prefs_section_chat_list))
    SettingsCard {
        ChoiceRow(
            title = stringResource(Res.string.swipe_right_title),
            summary = stringResource(Res.string.prefs_swipe_chat_summary),
            options = SwipeAction.entries,
            selected = prefs.swipeRight,
            label = { stringResource(swipeActionLabel(it)) },
            onSelect = { action -> store.update { it.copy(swipeRight = action) } },
        )
        ChoiceRow(
            title = stringResource(Res.string.swipe_left_title),
            summary = stringResource(Res.string.prefs_swipe_chat_summary),
            options = SwipeAction.entries,
            selected = prefs.swipeLeft,
            label = { stringResource(swipeActionLabel(it)) },
            onSelect = { action -> store.update { it.copy(swipeLeft = action) } },
        )
        if (prefs.swipeLeft != SwipeAction.None || prefs.swipeRight != SwipeAction.None) {
            DistanceRow(
                value = prefs.chatSwipeDistance,
                range = AppPrefs.CHAT_SWIPE_RANGE,
                onChange = { dp -> store.update { it.copy(chatSwipeDistance = dp) } },
            )
            TryChatSwipe(prefs)
        }
    }

    SettingsCard {
        SwitchRow(
            title = stringResource(Res.string.prefs_swipe_vibration),
            summary = stringResource(Res.string.prefs_swipe_vibration_summary),
            checked = prefs.swipeVibration,
            onChange = { on -> store.update { it.copy(swipeVibration = on) } },
        )
    }
}

/** How far a swipe goes before it acts: a slider from short to long, saved as it is let go. */
@Composable
private fun DistanceRow(value: Int, range: IntRange, onChange: (Int) -> Unit) {
    var moved by remember(value) { mutableFloatStateOf(value.toFloat()) }
    val title = stringResource(Res.string.prefs_swipe_distance)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        ValueSlider(
            value = moved,
            onValueChange = { moved = it },
            onValueChangeFinished = { onChange((moved / 4).roundToInt() * 4) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            modifier = Modifier.semantics { contentDescription = title },
        )
        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            val style = MaterialTheme.typography.labelMedium
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            Text(stringResource(Res.string.prefs_swipe_distance_short), style = style, color = color)
            Text(stringResource(Res.string.prefs_swipe_distance_long), style = style, color = color)
        }
    }
}

/** A message to try the reply swipe on, exactly as in a chat. */
@Composable
private fun TryReplySwipe(prefs: AppPrefs) {
    val offset = remember { Animatable(0f) }
    val distance = with(LocalDensity.current) { prefs.replySwipeDistance.dp.toPx() }
    var replies by remember { mutableIntStateOf(0) }
    var replied by remember { mutableStateOf(false) }
    LaunchedEffect(replies) {
        if (replies == 0) return@LaunchedEffect
        replied = true
        delay(1_500)
        replied = false
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        SwipeToReplyArrow(offset, prefs.replySwipe, distance)
        Box(
            Modifier
                .fillMaxWidth()
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .swipeToReply(Unit, offset, prefs.replySwipe, distance, prefs.swipeVibration) { replies++ },
        ) {
            Text(
                stringResource(if (replied) Res.string.prefs_try_replied else Res.string.prefs_try_message),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier
                    .widthIn(max = 280.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(LocalAppearance.current.bubbleRadius.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

/** A chat to try the list's swipes on; nothing happens to any real chat. */
@Composable
private fun TryChatSwipe(prefs: AppPrefs) {
    var done by remember { mutableStateOf<SwipeAction?>(null) }
    LaunchedEffect(done) {
        if (done == null) return@LaunchedEffect
        delay(1_500)
        done = null
    }
    val name = stringResource(Res.string.prefs_try_chat)
    SwipeActionsRow(prefs.swipeLeft, prefs.swipeRight, onSwipe = { done = it }) {
        ListItem(
            supportingContent = {
                Text(done?.let { stringResource(swipeActionLabel(it)) } ?: stringResource(Res.string.prefs_try_chat_summary))
            },
            leadingContent = { InitialsAvatar(name, name, size = 40.dp) },
            // Its own background, over the action behind it.
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) { Text(name) }
    }
}
