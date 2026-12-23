package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Overhaul v2, screens (agent C): freshness labels, when the map camera moves by itself, and no slow work on the main thread. */
class OverhaulUiTest {
    private val min = 60_000L

    @Test fun agoLabelsAtTheirEdges() {
        val now = 1_000_000_000_000L
        assertEquals(txt(R.string.ago_now), ago(now - 59_000, now))
        assertEquals(txt(R.string.ago_now), ago(now + 5 * min, now)) // their clock a little ahead: "just now", never "-5 min"
        assertEquals(txt(R.string.ago_min, 1), ago(now - min, now))
        assertEquals(txt(R.string.ago_min, 59), ago(now - 59 * min - 59_000, now))
        assertEquals(txt(R.string.ago_hours, 1), ago(now - 60 * min, now))
        assertEquals(txt(R.string.ago_hours, 47), ago(now - (48 * 60 - 1) * min, now))
        assertEquals(plural(R.plurals.ago_days, 2, 2), ago(now - 48 * 60 * min, now))
    }

    @Test fun newestSpotIsTheNewerOfRouteAndCheckIn() {
        val p = PersonPrefs(paired().first, "")
        p.edit().putString("partnerCheckIn", CheckIn(50, 1.0, 2.0, 10, 1000).encode()).putLong("partnerCheckInTime", 1000).commit()
        val l = PersonLook.of(p, 1_001_000, java.time.ZoneOffset.UTC)
        assertEquals(1.0, newestSpot(l, TrailPoint("", 999, 5.0, 6.0))!!.lat, 0.0) // an older route point loses
        assertEquals(5.0, newestSpot(l, TrailPoint("", 1100, 5.0, 6.0))!!.lat, 0.0) // a newer one wins once the sharper check-in has aged (Whereabouts.best)
    }

    @Test fun liveViewFollowsOnlyWhenThePersonMoved() {
        assertTrue(MapMoves.follow(null, 1.0 to 2.0))
        assertFalse("your own dot moving must not pull the camera back", MapMoves.follow(1.0 to 2.0, 1.0 to 2.0))
        assertTrue(MapMoves.follow(1.0 to 2.0, 1.0 to 2.001))
    }

    @Test fun aTrailIsFittedWhenNewButNeverYanksAMovedMap() {
        fun pt(t: Long) = TrailPoint("x", t, 1.0 + t / 1000.0, 2.0)
        val a = listOf(listOf(pt(1), pt(2)))
        val grown = listOf(listOf(pt(1), pt(2), pt(3)))
        val otherDay = listOf(listOf(pt(50), pt(51)))
        assertTrue(MapMoves.refitTrail(null, a, touched = false))
        assertFalse("nothing changed", MapMoves.refitTrail(a, a, touched = false))
        assertTrue(MapMoves.refitTrail(a, grown, touched = false))
        assertFalse("the user moved the map and a point was only added", MapMoves.refitTrail(a, grown, touched = true))
        assertTrue("another day's route is a new trail", MapMoves.refitTrail(a, otherDay, touched = true))
        assertFalse(MapMoves.refitTrail(a, emptyList(), touched = false))
    }

    /** Health asks Android a dozen things (binder calls): every screen must do that off the main thread. */
    @Test fun healthIsNeverCheckedOnTheMainThread() {
        val bad = File("src/main/java/app/safecircle").listFiles()!!.filter { it.name.endsWith(".kt") }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line -> "${f.name}:${i + 1}".takeIf { "Health.problems(context)" in line && "Dispatchers.IO" !in line } }
        }
        assertTrue("Health.problems on the main thread:\n" + bad.joinToString("\n"), bad.isEmpty())
    }
}
