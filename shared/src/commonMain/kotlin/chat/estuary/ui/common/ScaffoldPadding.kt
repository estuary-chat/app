package chat.estuary.ui.common

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * [start], [end], and [top] and [bottom] more than [base]'s top and bottom (its sides are left
 * out; [withTop] false leaves out its top too). [base] is the scaffold's padding, read here when
 * laid out rather than in composition: it follows the composer as the keyboard comes and goes,
 * and read in composition it would recompose the whole list on every frame of that.
 */
internal class ScaffoldPadding(
    private val base: PaddingValues,
    private val start: Dp = 0.dp,
    private val end: Dp = 0.dp,
    private val top: Dp = 0.dp,
    private val bottom: Dp = 0.dp,
    private val withTop: Boolean = true,
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp =
        if (layoutDirection == LayoutDirection.Ltr) start else end

    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp =
        if (layoutDirection == LayoutDirection.Ltr) end else start

    override fun calculateTopPadding(): Dp = (if (withTop) base.calculateTopPadding() else 0.dp) + top

    override fun calculateBottomPadding(): Dp = base.calculateBottomPadding() + bottom
}
