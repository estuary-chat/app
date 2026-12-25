package chat.estuary.widgets

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/**
 * The desktop's widget pages are the system's own web views, laid over the window: they draw
 * above anything Compose draws there. While something of the app's is meant to cover them (a
 * widget's questions) they step aside: [CoversWidgets] in that thing's content counts it.
 * A widget's dialog ([CoversWidgetsBelow]) hides the pages under it, not its own.
 * Android's web views are ordinary views in the layout, so this changes nothing there.
 */
object NativeOverlays {
    var count by mutableIntStateOf(0)
        private set

    /** Widget dialogs open: pages not in one hide. */
    var dialogs by mutableIntStateOf(0)
        private set

    /** Whether a page (in a widget's dialog: [inDialog]) is covered now. */
    fun covers(inDialog: Boolean): Boolean = count > 0 || (!inDialog && dialogs > 0)

    internal fun add(dialog: Boolean) {
        if (dialog) dialogs++ else count++
    }

    internal fun remove(dialog: Boolean) {
        if (dialog) dialogs-- else count--
    }
}

/** While in composition, widget pages laid over the window hide (see [NativeOverlays]). */
@Composable
fun CoversWidgets() {
    DisposableEffect(Unit) {
        NativeOverlays.add(dialog = false)
        onDispose { NativeOverlays.remove(dialog = false) }
    }
}

/** A widget's dialog: while in composition, the pages under it hide (not the dialog's own). */
@Composable
fun CoversWidgetsBelow() {
    DisposableEffect(Unit) {
        NativeOverlays.add(dialog = true)
        onDispose { NativeOverlays.remove(dialog = true) }
    }
}
