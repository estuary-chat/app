package chat.estuary.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.estuary.app.LocalApp

/**
 * The app's pop-up: a sheet that slides up from the bottom, for menus, pickers, forms and
 * details. Every such panel in the app opens as one, so they all look and behave alike; a
 * centred dialog is only for what can't be a sheet. It opens fully (no half-open stop).
 *
 * With a mouse and keyboard (the desktop) it's a centred dialog instead, as a sheet rising from
 * the bottom of a wide window reads oddly there; Escape or a click outside closes it.
 *
 * [scrollable]: the content scrolls when it's taller than the screen or window, as a list of
 * options can be. Only for content that doesn't scroll itself: a lazy list, `verticalScroll` or
 * a `weight(1f)` child inside a scrolling pop-up crashes (or gets no height).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppPopup(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier
    if (LocalApp.current.platform.mouseAndKeyboard) {
        Dialog(onDismissRequest = onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            val window = LocalWindowInfo.current.containerSize
            val maxHeight = with(LocalDensity.current) { (window.height * 0.85f).toDp() }
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 6.dp,
                modifier = modifier.padding(24.dp).widthIn(min = 320.dp, max = 560.dp).heightIn(max = maxHeight),
            ) {
                // Opened from the keyboard, it answers to it at once (Tab, arrows in menus, Enter).
                Column(scroll.padding(top = 20.dp, bottom = 12.dp).focusFirstWhenShown(), content = content)
            }
        }
        return
    }
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        modifier = modifier,
    ) {
        Column(scroll.navigationBarsPadding().padding(bottom = 8.dp), content = content)
    }
}

/**
 * A question or a small form ([title], [text], buttons) as the app's pop-up ([AppPopup]): what
 * a centred dialog would show, from the bottom like everything else (centred on the desktop).
 */
@Composable
fun SheetDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) {
    AppPopup(onDismissRequest = onDismissRequest, modifier = modifier) {
        Column(Modifier.padding(horizontal = 24.dp)) {
            if (icon != null) {
                Box(Modifier.fillMaxWidth().padding(bottom = 12.dp), contentAlignment = Alignment.Center) { icon() }
            }
            if (title != null) {
                ProvideTextStyle(MaterialTheme.typography.headlineSmall) {
                    Box(
                        Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        contentAlignment = if (icon != null) Alignment.Center else Alignment.CenterStart,
                    ) { title() }
                }
            }
            if (text != null) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                        Box(Modifier.fillMaxWidth().weight(1f, fill = false)) { text() }
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            ) {
                dismissButton?.invoke()
                confirmButton()
            }
        }
    }
}
