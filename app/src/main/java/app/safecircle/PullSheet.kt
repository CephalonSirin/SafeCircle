package app.safecircle

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * How a sheet over a map moves (Home's people, a route's day): it rests open or lowered, [range] px apart, and always
 * starts lowered. A drag anywhere on it moves it: up first lifts the sheet, its list scrolls once it is open; down
 * scrolls the list back to its top, then lowers the sheet.
 */
internal class PullSheet(private val scope: CoroutineScope) {
    var range by mutableFloatStateOf(0f)
    var peeking by mutableStateOf(true) // lowered, or on its way there
        private set
    private var moving by mutableStateOf(false) // under a finger or settling; at rest it stays on its end, whatever [range] becomes
    private var y by mutableFloatStateOf(0f)
    private var anim: Job? = null

    /** How far below fully open it is now, px. */
    val offset get() = if (moving) y.coerceIn(0f, range) else if (peeking) range else 0f
    val openness get() = if (range > 0f) 1f - offset / range else 0f

    private fun goTo(target: Float, velocity: Float) {
        y = offset
        moving = true
        if (range > 0f) peeking = target > 0f
        anim?.cancel()
        // Calm and physical: follows the flick's speed and settles without a bounce.
        anim = scope.launch {
            animate(y, target, velocity, spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow)) { v, _ -> y = v }
            moving = false
        }
    }

    fun settle(velocity: Float) = goTo(Sheet.settle(offset, velocity, range), velocity)
    fun toggle() = goTo(if (peeking) 0f else range, 0f)
    fun lower() = goTo(range, 0f)

    fun dragBy(d: Float) {
        anim?.cancel()
        y = (offset + d).coerceIn(0f, range)
        moving = true
    }

    val nested = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            val from = offset
            if (source != NestedScrollSource.UserInput || available.y >= 0f || from <= 0f) return Offset.Zero
            dragBy(available.y)
            return Offset(0f, offset - from)
        }
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            val from = offset
            if (source != NestedScrollSource.UserInput || available.y <= 0f || from >= range) return Offset.Zero
            dragBy(available.y)
            return Offset(0f, offset - from)
        }
        override suspend fun onPreFling(available: Velocity) = fling(available)
        override suspend fun onPostFling(consumed: Velocity, available: Velocity) = fling(available)
    }

    /** Between its ends it takes the flick; dragged all the way to one, the list may have it. */
    private fun fling(v: Velocity): Velocity {
        if (!moving || anim?.isActive == true) return Velocity.Zero
        val between = offset > 0f && offset < range
        settle(v.y)
        return if (between) v else Velocity.Zero
    }
}

@Composable
internal fun rememberPullSheet(range: Float): PullSheet {
    val scope = rememberCoroutineScope()
    val sheet = remember { PullSheet(scope) }
    SideEffect { sheet.range = range }
    return sheet
}

/** A drag anywhere on the sheet's content moves [sheet]. */
@Composable
internal fun Modifier.pulls(sheet: PullSheet) =
    nestedScroll(sheet.nested).draggable(rememberDraggableState { sheet.dragBy(it) }, Orientation.Vertical, onDragStopped = { sheet.settle(it) })

/** The grab handle: dragging it moves the sheet; tapping it (or its screen-reader action, [more] or [less]) opens or lowers it. */
@Composable
internal fun Handle(sheet: PullSheet, more: String, less: String) {
    val what = if (sheet.peeking) more else less
    val hint = MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        Modifier.fillMaxWidth().height(48.dp)
            .draggable(rememberDraggableState { sheet.dragBy(it) }, Orientation.Vertical, onDragStopped = { sheet.settle(it) })
            .clickable(onClickLabel = what) { sheet.toggle() }.semantics { contentDescription = what },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // A tiny arrow: up says "pull me", and it turns to down as the sheet reaches as high as it can go.
            Canvas(Modifier.size(width = 16.dp, height = 8.dp).graphicsLayer { rotationZ = 180f * sheet.openness }) {
                val w = 2.dp.toPx()
                drawLine(hint, Offset(w / 2, size.height - w / 2), Offset(size.width / 2, w / 2), w, StrokeCap.Round)
                drawLine(hint, Offset(size.width / 2, w / 2), Offset(size.width - w / 2, size.height - w / 2), w, StrokeCap.Round)
            }
            Box(Modifier.padding(top = 5.dp).size(width = 36.dp, height = 4.dp).background(MaterialTheme.colorScheme.outlineVariant, CircleShape))
        }
    }
}
