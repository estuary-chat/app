package chat.estuary.ui.common

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Only the top of [base], a scaffold's padding, for what sits above a list (the list's own padding
 * has the bottom: [ScaffoldPadding]). Read when laid out rather than in composition: the top
 * follows a title bar that slides away as the list scrolls, and read in composition it would
 * recompose the whole screen on every frame of that.
 */
internal class ScaffoldTopPadding(private val base: PaddingValues) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = 0.dp

    override fun calculateTopPadding(): Dp = base.calculateTopPadding()

    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = 0.dp

    override fun calculateBottomPadding(): Dp = 0.dp
}
