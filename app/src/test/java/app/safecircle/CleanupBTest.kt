package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bugs found in the December 2026 clean-up: routes, trails. */
class CleanupBTest {
    @Test fun twoFixesInTheSameSecondDontLoseTheWholeTrail() {
        val p = listOf(TrailPoint("", 1000, 10.0, 20.0), TrailPoint("", 1000, 10.0001, 20.0), TrailPoint("", 1030, 10.001, 20.0))
        assertEquals(listOf(1000L, 1030L), Trail.decode(Trail.body(p), "")!!.map { it.time })
    }

    @Test(timeout = 20_000) fun aJumpAcrossTheWorldDoesntFillTheMemory() {
        // A street along the middle of one tile, a walk on it, then one wild point far away.
        val world = (1 shl 14) * 4096.0
        val (tx, ty) = 11_500 to 7_300
        val at = { x: Double, y: Double, t: Long ->
            TrailPoint("", t, Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * (ty * 4096 + y) / world)))), (tx * 4096 + x) / world * 360 - 180)
        }
        val walk = (0..10).map { at(500.0 + it * 100, 2010.0, it * 30L) }
        val far = TrailPoint("", 600, -30.0, -70.0)
        val street = Roads.Tile(tx, ty, listOf(intArrayOf(0, 2000, 4000, 2000)))
        val line = Roads(listOf(street), walk + far).snap(walk + far)!!
        val lat = at(0.0, 2000.0, 0).lat
        assertTrue(line.count { Math.abs(it.lat - lat) < 1e-6 } >= 2) // the walk is still on the street
        assertEquals(far, line.last())
    }
}
