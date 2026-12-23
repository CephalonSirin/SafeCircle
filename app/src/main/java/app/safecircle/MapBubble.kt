package app.safecircle

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import kotlin.math.roundToInt

/** What a tap on the map opened: [content] in a small card over a spot. [key] = which one, [lift] = the size of what it points at. */
internal class BubbleAt(val key: String, val lat: Double, val lon: Double, val lift: Dp, val content: @Composable () -> Unit)

/**
 * The card that grows out of a dot or a person on the map and stays on it while the map moves ([moves] changes with the
 * camera). Above the spot, or under it when there's no room (less than [top] left); never past the map's sides. [at]
 * null = it shrinks back into the spot. Android's "remove animations" makes it simply appear.
 */
@Composable
internal fun MapBubble(map: MapLibreMap, moves: State<Int>, at: BubbleAt?, top: Dp) {
    val last = remember { arrayOfNulls<BubbleAt>(1) } // still drawn while it shrinks
    if (at != null) last[0] = at
    var gone by remember { mutableStateOf(true) }
    if (at == null && gone) return
    val b = last[0] ?: return
    val open = at != null
    val color = if (LocalDark.current) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLowest
    key(b.key) {
        val grow = remember { Animatable(0f) }
        LaunchedEffect(open) {
            if (open) {
                gone = false
                grow.animateTo(1f, spring(dampingRatio = 0.7f, stiffness = 520f)) // a small, quick overshoot
            } else {
                grow.animateTo(0f, tween(130, easing = EaseOut))
                gone = true
            }
        }
        Layout(
            {
                Surface(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, RoundedCornerShape(18.dp), color, MaterialTheme.colorScheme.onSurface, shadowElevation = 6.dp) { b.content() }
                Canvas(Modifier.size(16.dp, 8.dp)) { // the pointer, tip down
                    drawPath(Path().apply { moveTo(0f, 0f); lineTo(size.width, 0f); lineTo(size.width / 2, size.height); close() }, color)
                }
            },
            Modifier.fillMaxSize().clipToBounds(),
        ) { m, c ->
            val edge = 12.dp.roundToPx()
            val card = m[0].measure(Constraints(maxWidth = minOf(280.dp.roundToPx(), c.maxWidth - 2 * edge).coerceAtLeast(0), maxHeight = c.maxHeight))
            val tail = m[1].measure(Constraints())
            layout(c.maxWidth, c.maxHeight) {
                moves.value // read here, so a moving map only places it again
                val spot = map.projection.toScreenLocation(LatLng(b.lat, b.lon))
                val under = spot.y - b.lift.toPx() - tail.height - card.height < top.toPx()
                val tip = (spot.y + if (under) b.lift.toPx() else -b.lift.toPx()).roundToInt()
                val free = (spot.x - card.width / 2f).roundToInt()
                // Off the map's side it leaves with its spot, instead of waiting at the edge.
                val x = if (spot.x < 0 || spot.x > c.maxWidth) free else free.coerceIn(edge, maxOf(edge, c.maxWidth - edge - card.width))
                val y = if (under) tip + tail.height - 1 else tip - tail.height - card.height + 1
                val corner = 26.dp.toPx()
                val tipX = if (card.width > 2 * corner) spot.x.coerceIn(x + corner, x + card.width - corner) else x + card.width / 2f
                val look: GraphicsLayerScope.(TransformOrigin, Float) -> Unit = { from, flip ->
                    val g = grow.value
                    transformOrigin = from
                    scaleX = 0.5f + 0.5f * g
                    scaleY = (0.5f + 0.5f * g) * flip
                    alpha = (g * 1.6f).coerceIn(0f, 1f)
                }
                // Both grow out of the pointer's tip.
                card.placeWithLayer(x, y) { look(TransformOrigin((tipX - x) / card.width.coerceAtLeast(1), (tip - y).toFloat() / card.height.coerceAtLeast(1)), 1f) }
                tail.placeWithLayer((tipX - tail.width / 2f).roundToInt(), tip - tail.height) { look(TransformOrigin(0.5f, 1f), if (under) -1f else 1f) }
            }
        }
    }
}
