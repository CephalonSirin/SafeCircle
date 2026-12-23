package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M11: trails (format, size, acceptance, drawing) and "always share route" (circle bit, pauses, duress parity). */
class M11Test {
    private val now = 1_759_450_000_000L
    private val nowS = now / 1000

    private fun walk(n: Int, stepS: Long = 60, dLat: Double = 0.0003, from: Long = nowS - n * stepS) =
        (0 until n).map { i -> TrailPoint("", from + i * stepS, 28.6129 + i * dLat, 77.2295 - i * dLat) }

    // ---- Trail format ----

    @Test fun aTrailRoundTripsThroughTheBigSealedFormatToTheMetre() {
        val (me, sam) = paired()
        val points = walk(30)
        val text = Messages.seal(Pairing.load(sam)!!.sendKey, 'Y', Trail.body(points), nowS, plain = Messages.TRAIL_PLAIN)
        val m = Messages.open(Pairing.load(me)!!.recvKey, text, Messages.TRAIL_PLAIN)!!
        val got = Trail.accept(m, "mum", nowS)!!
        assertEquals(30, got.size)
        got.zip(points).forEach { (a, b) ->
            assertEquals("mum", a.person)
            assertEquals(b.time, a.time)
            assertEquals(b.lat, a.lat, 0.000006)
            assertEquals(b.lon, a.lon, 0.000006)
        }
        assertEquals(1403, Relay.payload(text).length) // the database rules allow exactly this in box h
    }

    @Test fun theWorstCaseHalfHourStillFitsAndTooManyPointsKeepTheNewest() {
        // A car on a motorway: big jumps between fixes, both signs.
        val fast = (0 until 50).map { i -> TrailPoint("", nowS - 1800 + i * 36, -33.0 + (if (i % 2 == 0) 0.09 else -0.09) * i / 10, -151.0 - i * 0.09) }
        val body = Trail.body(fast, "j=1759451234,-3300000,-15100000,500,2")
        val sealed = Messages.seal(ByteArray(32), 'Y', body, nowS, plain = Messages.TRAIL_PLAIN) // throws if too long
        assertNotNull(sealed)
        val got = Trail.decode(body, "")!!
        assertEquals(50, got.size)
        val many = walk(400, stepS = 4)
        val kept = Trail.decode(Trail.body(many), "")!!
        assertTrue(kept.size in 40 until 400)
        assertEquals(many.last().time, kept.last().time) // the newest survive
        Messages.seal(ByteArray(32), 'Y', Trail.body(many), nowS, plain = Messages.TRAIL_PLAIN)
    }

    @Test fun aTrailAndATextCanNeverBePassedOffAsEachOther() {
        val key = ByteArray(32) { 7 }
        val text = Messages.seal(key, 'C', "b=50", nowS)
        val trail = Messages.seal(key, 'Y', "q=", nowS, plain = Messages.TRAIL_PLAIN)
        assertNull(Messages.open(key, text, Messages.TRAIL_PLAIN))
        assertNull(Messages.open(key, trail))
        assertNotNull(Messages.open(key, trail, Messages.TRAIL_PLAIN))
    }

    @Test fun onlyGenuineRecentPointsAreKept() {
        val m = { type: Char, time: Long, body: String -> Message(type, "abcdefgh", time, body) }
        val old = walk(3, from = nowS - Trail.KEEP_S - 600) + walk(2, from = nowS - 120)
        assertEquals(2, Trail.accept(m('Y', nowS, Trail.body(old)), "", nowS)!!.size) // older than a day: dropped
        assertNull(Trail.accept(m('V', nowS, Trail.body(old)), "", nowS)) // not a trail
        assertNull(Trail.accept(m('Y', nowS + 3600, Trail.body(old)), "", nowS)) // from the future
        assertNull(Trail.accept(null, "", nowS))
        val ahead = walk(2, from = nowS + 300)
        assertEquals(0, Trail.accept(m('Y', nowS, Trail.body(ahead)), "", nowS)!!.size) // points later than the message itself
        assertEquals(0, Trail.accept(m('Y', nowS, "q="), "", nowS)!!.size)
    }

    @Test fun malformedTrailsAreRefused() {
        listOf("q=1:2", "q=1:2:3;0:1:1", "q=1:9000001:0", "q=a:b:c", "b=50", "q=1:1:1;-5:1:1").forEach {
            assertNull(it, Trail.decode(it, ""))
        }
    }

    @Test fun theLineBreaksAtLongGaps() {
        val a = walk(5)
        val b = walk(3, from = a.last().time + Trail.GAP_S + 1)
        val c = walk(2, from = b.last().time + 60)
        val segs = Trail.segments(a + b + c)
        assertEquals(listOf(5, 5), segs.map { it.size })
        assertEquals(emptyList<List<TrailPoint>>(), Trail.segments(emptyList()))
    }

    // ---- Always share route ----

    private fun withRoute(p: FakePrefs, on: Boolean = true) =
        People.setShare(p, "partner", People.CHECKINS or People.SOS or People.ALERTS or People.LIVE or (if (on) People.ROUTE else 0))

    @Test fun routeGoesOnlyToCirclesWithTheSwitch() {
        val p = FakePrefs()
        assertFalse(Route.shares(p, now)) // the defaults share live view, never the route
        withRoute(p)
        assertTrue(Route.shares(p, now))
        assertTrue(Route.shown(p, now))
        withRoute(p, on = false)
        assertFalse(Route.shares(p, now))
    }

    @Test fun routeFollowsPausesTheMasterSwitchButNotStop() {
        val p = FakePrefs()
        withRoute(p)
        p.edit().putBoolean("liveDeclined", true).commit()
        assertTrue(Route.shares(p, now)) // Stop is for whoever has the map open, not the route
        assertEquals(Live.Share.STOPPED, Live.share(p, now))
        p.edit().putLong("pauseUntil", now + 3600_000).commit()
        assertFalse(Route.shares(p, now)) // a pause means no locations
        p.edit().remove("pauseUntil").putBoolean("liveShare", false).commit()
        assertFalse(Route.shares(p, now)) // the switch always wins
    }

    @Test fun aHiddenSosKeepsSharingTheRouteButHomeLooksLikeAfterARealCancel() {
        val real = FakePrefs()
        val duress = FakePrefs()
        listOf(real, duress).forEach {
            withRoute(it)
            it.edit().putLong("pauseUntil", now + 3600_000).commit() // paused, so a real one shares nothing
        }
        duress.edit().putString("mySos", "x").putBoolean("mySosDuress", true).commit()
        assertFalse(Route.shares(real, now))
        assertTrue(Route.shares(duress, now)) // still sent, silently
        assertEquals(Route.shown(real, now), Route.shown(duress, now)) // Home says the same
    }

    @Test fun routeChangesNeedThePinLikeLiveView() {
        val base = People.CHECKINS or People.SOS
        assertFalse(People.needsPin(base, base or People.ROUTE)) // giving more needs no PIN
        assertTrue(People.needsPin(base or People.ROUTE, base)) // takes something away
        assertFalse(People.needsPin(base, base or People.ALERTS)) // giving more needs no PIN
        assertFalse(People.needsPin(base, base or People.SOS))
    }

    @Test fun theirPhoneUnderstandsTheNewShareBits() {
        val (me, sam) = paired()
        val k = Messages.seal(Pairing.load(sam)!!.sendKey, 'K', "k=${People.SOS or People.ROUTE} b=50", nowS)
        var s = PartnerStatus().apply(Messages.open(Pairing.load(me)!!.recvKey, k)!!)
        assertEquals(People.SOS or People.ROUTE, s.shares)
        s = s.apply(Message('K', "abcdefgh", nowS + 1, "k=64 b=50")) // nothing past what M11 knows
        assertEquals(People.SOS or People.ROUTE, s.shares)
    }
}
