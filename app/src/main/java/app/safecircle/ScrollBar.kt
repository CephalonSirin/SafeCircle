package app.safecircle

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** A scroll bar that is invisible until the content moves: fades in while you scroll, out a moment after you stop. */
@Composable
private fun scrollBarAlpha(scrolling: Boolean): Float {
    val a by animateFloatAsState(if (scrolling) 1f else 0f, if (scrolling) tween(100) else tween(400, delayMillis = 700), label = "scrollbar")
    return a
}

/** The bar is a short fixed pill, not the whole length of the page. */
private val BAR = 40.dp

private fun DrawScope.thumb(color: Color, alpha: Float, top: Float, height: Float) {
    val w = 3.dp.toPx()
    val x = if (layoutDirection == LayoutDirection.Ltr) size.width - w - 2.dp.toPx() else 2.dp.toPx()
    drawRoundRect(color, Offset(x, top), Size(w, height), CornerRadius(w / 2), alpha = alpha)
}

/** [verticalScroll] with its own state, plus the fading scroll bar (only while [show] says so). Use instead of `verticalScroll(rememberScrollState())`. */
@Composable
fun Modifier.scrollWithBar(show: () -> Boolean = { true }): Modifier {
    val state: ScrollState = rememberScrollState()
    val alpha = scrollBarAlpha(state.isScrollInProgress)
    val color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
    return drawWithContent { // before the scroll, so it is drawn over the window, not scrolled with the content
        drawContent()
        val max = state.maxValue
        if (max > 0 && alpha > 0f && show()) {
            val view = size.height
            val h = BAR.toPx().coerceAtMost(view)
            thumb(color, alpha, state.value.toFloat() / max * (view - h), h)
        }
    }.verticalScroll(state)
}

/** The same bar for a lazy list (its length is estimated from the rows now showing). */
@Composable
fun Modifier.lazyScrollBar(state: LazyListState): Modifier {
    val alpha = scrollBarAlpha(state.isScrollInProgress)
    val color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
    return drawWithContent {
        drawContent()
        val info = state.layoutInfo
        val shown = info.visibleItemsInfo
        if (alpha > 0f && shown.isNotEmpty() && info.totalItemsCount > shown.size) {
            val view = size.height
            val h = BAR.toPx().coerceAtMost(view)
            val first = shown.first()
            val at = (first.index + (-first.offset).toFloat() / first.size.coerceAtLeast(1)) / (info.totalItemsCount - shown.size)
            thumb(color, alpha, at.coerceIn(0f, 1f) * (view - h), h)
        }
    }
}
