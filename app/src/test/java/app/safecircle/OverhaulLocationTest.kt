package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Overhaul v2, location: which fix goes out, which fixes make a trail, and how the other phone reads a spot. */
class OverhaulLocationTest {
    private val now = 1_790_000_000_000L // unix ms
    private val min = 60_000L
    private fun fix(agoMs: Long, acc: Float, id: Long = agoMs) = Fix(id = id, time = now - agoMs, lat = 28.6, lon = 77.2, accuracy = acc)

    @Test fun pickPrefersARecentGpsFixOverANewerCellFix() {
        val cell = fix(0, 1500f)
        val gps = fix(3 * min, 12f) // 12 + 180 s * 1.5 = 282 m < 1500 m
        assertSame(gps, Locate.pick(listOf(cell, gps)))
    }

    @Test fun pickPrefersTheNewerFixWhenItIsGoodEnough() {
        val fresh = fix(0, 30f)
        val older = fix(2 * min, 5f) // 5 + 180 = 185 m > 30 m
        assertSame(fresh, Locate.pick(listOf(older, fresh)))
        val newer = fix(0, 30f)
        assertSame(newer, Locate.pick(listOf(fix(1_000, 28.5f), newer))) // 28.5 + 1.5 = 30: a tie goes to the newer
    }

    @Test fun pickNeverHidesTheOnlyFixAndIgnoresOldOnes() {
        assertNull(Locate.pick(emptyList()))
        val rough = fix(0, 3000f)
        assertSame(rough, Locate.pick(listOf(rough))) // the only fix still goes out, with its real accuracy
        assertSame(rough, Locate.pick(listOf(rough, fix(11 * min, 5f)))) // older than the 10-minute window: not a candidate
        val unknown = fix(0, -1f)
        val ok = fix(1 * min, 50f)
        assertSame(ok, Locate.pick(listOf(unknown, ok))) // unknown accuracy counts as rough
        assertSame(unknown, Locate.pick(listOf(unknown)))
    }

    @Test fun pickKeepsTheFixTimeHonest() {
        val gps = fix(3 * min, 12f)
        assertEquals(now - 3 * min, Locate.pick(listOf(fix(0, 1500f), gps))!!.time)
    }

    @Test fun freshFixIsWantedOnlyWhenSavedOnesAreOldOrRough() {
        assertTrue(Locate.wantFresh(null, now, 0))
        assertTrue(Locate.wantFresh(fix(3 * min, 10f), now, 0)) // old
        assertTrue(Locate.wantFresh(fix(0, 800f), now, 0)) // rough
        assertFalse(Locate.wantFresh(fix(30_000, 20f), now, 0)) // recent and good
        assertFalse(Locate.wantFresh(null, now, now - 30_000)) // tried 30 s ago: not again yet
        assertTrue(Locate.wantFresh(null, now, now - Locate.RETRY_MS))
        assertTrue(Locate.wantFresh(null, now, now + 10 * min)) // a clock moved back doesn't block forever
    }

    @Test fun trailsCarryOnlyGoodFixes() {
        val good = fix(2 * min, 15f)
        assertEquals(listOf(good), Locate.clean(listOf(fix(3 * min, 1200f), good, fix(min, -1f), fix(0, 101f))))
        assertTrue(Locate.clean(listOf(fix(0, 900f))).isEmpty()) // a trail point has no accuracy: a rough one would look exact
    }

    @Test fun realFixesNeverLookLikeAnArea() {
        assertEquals(Fuzzy.AREA_M + 1, Locate.said(Fuzzy.AREA_M.toFloat()))
        assertEquals(Fuzzy.AREA_M + 1, Locate.said(1999.6f))
        assertEquals(12, Locate.said(12.4f))
        assertEquals(-1, Locate.said(-1f))
        assertEquals(99_999, Locate.said(1e7f))
        listOf(0f, 30f, 999f, 1000f, 1500f, 1999f, 2000f, 2400f, 5000f).forEach { assertFalse(Fuzzy.isArea(Locate.said(it))) }
    }

    @Test fun onlyASpotSentAsAnAreaIsAnArea() {
        val body = CheckIn(70, 28.61394, 77.20902, 1500, now / 1000).encode() // a rough real fix
        assertFalse(Fuzzy.isArea(CheckIn.parse(Fuzzy.apply(Fuzzy.EXACT, 'C', body))!!.accuracy))
        assertTrue(Fuzzy.isArea(CheckIn.parse(Fuzzy.apply(Fuzzy.AREA, 'C', body))!!.accuracy))
        assertFalse(Fuzzy.isArea(1000) || Fuzzy.isArea(1999) || Fuzzy.isArea(2001) || Fuzzy.isArea(-1))
    }

    @Test fun areaAndWrongStillApplyToCalmTextsWhileSosAndAlertsStayExact() {
        val body = CheckIn(70, 28.61394, 77.20902, 8, now / 1000).encode()
        listOf('C', 'P', 'A', 'T').forEach { t ->
            assertEquals(Fuzzy.AREA_M, CheckIn.parse(Fuzzy.apply(Fuzzy.AREA, t, body))!!.accuracy)
            assertNull(CheckIn.parse(Fuzzy.apply(Fuzzy.WRONG, t, body))!!.lat)
        }
        listOf('S', 'E', 'L', 'B', 'Z').forEach { t ->
            assertEquals(body, Fuzzy.apply(Fuzzy.AREA, t, body))
            assertEquals(body, Fuzzy.apply(Fuzzy.WRONG, t, body))
        }
    }

    @Test fun receiverShowsTheBestSpot() {
        val s = now / 1000
        val trail = Whereabouts.Spot(28.6, 77.2, -1, s - 120) // route point 2 min old (sender sends only good ones)
        val roughCheckIn = Whereabouts.Spot(28.61, 77.2, 1500, s)
        assertSame(trail, Whereabouts.best(trail, roughCheckIn))
        val goodCheckIn = Whereabouts.Spot(28.61, 77.2, 20, s)
        assertSame(goodCheckIn, Whereabouts.best(trail, goodCheckIn))
        val newerTrail = Whereabouts.Spot(28.6, 77.2, -1, s + 60)
        assertSame(newerTrail, Whereabouts.best(newerTrail, goodCheckIn))
        assertSame(roughCheckIn, Whereabouts.best(null, roughCheckIn))
        assertNull(Whereabouts.best(null, null))
    }

    @Test fun roughSpotsSayHowRoughNeverArea() {
        val s = now / 1000
        assertNull(Whereabouts.within(40))
        assertNull(Whereabouts.within(Fuzzy.AREA_M))
        assertEquals("within 1.2 km", Whereabouts.within(1234)!!.en)
        assertEquals("within 350 m", Whereabouts.within(340)!!.en)
        val rough = Whereabouts.Spot(28.6, 77.2, 1234, s)
        assertEquals("within 1.2 km", Whereabouts.far(rough, null)!!.en)
        val far = Whereabouts.far(rough, 28.6 to 77.2)!!.en
        assertTrue(far, far.endsWith("from you · within 1.2 km"))
        assertEquals("50 m from you", Whereabouts.far(Whereabouts.Spot(28.6, 77.2, 8, s), 28.6 to 77.2)!!.en)
        assertNull(Whereabouts.far(Whereabouts.Spot(28.6, 77.2, 8, s), null))
    }

    @Test fun anSosOnlyLooksAtTheLastMinute() {
        val gps = Fix(time = 0, lat = 0.0, lon = 0.0, accuracy = 12f)
        val cell = Fix(time = 180_000, lat = 0.0, lon = 0.0, accuracy = 1500f)
        assertEquals(gps, Locate.pick(listOf(gps, cell))) // calm: the sharp 3-min-old fix wins
        assertEquals(cell, Locate.pick(listOf(gps, cell), Locate.SOS_WINDOW_MS)) // SOS: never a minutes-old spot
    }
}
