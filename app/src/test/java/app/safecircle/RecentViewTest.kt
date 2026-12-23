package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentViewTest {
    // One step of 0.001 degrees of latitude is about 111 m.
    private fun walk(steps: Int) = (0 until steps).map { TrailPoint("p", it.toLong(), 18.5 + it * 0.001, 73.8) }

    @Test fun noRouteIsJustTheirSpot() = assertEquals(listOf(18.6 to 73.8), recentView(18.6, 73.8, emptyList()))

    @Test fun aShortRouteIsAllShownAndTheViewIsCenteredOnThem() {
        val v = recentView(18.504, 73.8, walk(5)) // 5 points within about 450 m
        assertEquals(1 + 5 * 2, v.size) // their spot, each point and its mirror
        assertEquals(18.504, v.sumOf { it.first } / v.size, 1e-9) // the middle of what is fitted is their spot
    }

    @Test fun aLongRouteKeepsTheirSpotAndOnlyTheNewestPart() {
        val trail = walk(100) // about 11 km
        val now = trail.last().lat to trail.last().lon
        val v = recentView(now.first, now.second, trail)
        assertEquals(now, v.first()) // their current spot is always there
        assertTrue(v.size in 15..25) // about 1 km of route (and mirrors), not all 100 points
        assertTrue(v.all { kotlin.math.abs(it.first - now.first) <= 1000.0 / 111_320.0 + 1e-9 }) // nothing farther than the threshold
    }
}
