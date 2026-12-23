package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos

/** M11 review: thresholds, out-of-order and vague fixes, journey state machine, places learning, hostile trails. */
internal class M11ReviewTest : TwoPhones() {
    private val t0 = 1_759_480_000_000L
    private val min = 60_000L
    private val home = Spot(28.6000, 77.2000, 150, "Home")

    private fun fix(m: Int, north: Double = 0.0, east: Double = 0.0, acc: Float = 10f, plusMs: Long = 0) = Fix(
        time = t0 + m * min + plusMs, lat = home.lat + north / 111_320.0,
        lon = home.lon + east / (111_320.0 * cos(Math.toRadians(home.lat))), accuracy = acc,
    )

    private fun on(f: Fix, now: Long = f.time) = runBlocking { Journey.onFix(me, outbox, f, now, c) }
    private fun step(now: Long) = runBlocking { Trip.step(me, outbox, now, c) }
    private fun sealed() = outbox.rows.values.map { Messages.open(Pairing.load(sam)!!.recvKey, it.text)!! }
    private fun startTo(dest: Spot? = home, ms: Long = 60 * min) = Journey.start(me, t0, ms, dest)

    // ---- Journeys: thresholds and ordering ----

    @Test fun arrivalNeedsTheFullMinuteBetweenTheTwoFixes() {
        startTo()
        on(fix(20, north = 3000.0))
        assertNull(on(fix(30, north = 50.0)))
        assertNull(on(fix(30, north = 50.0, plusMs = Journey.CONFIRM_MS - 1)))
        assertEquals(Journey.Event.ARRIVED, on(fix(30, north = 50.0, plusMs = Journey.CONFIRM_MS)))
    }

    @Test fun aFixExactlyTwoMinutesOldStillCountsButOneMoreMillisecondDoesNot() {
        startTo()
        on(fix(20, north = 3000.0))
        assertNull(on(fix(30, north = 50.0), now = t0 + 30 * min + 2 * min + 1))
        assertTrue(!me.contains("tripIn"))
        assertNull(on(fix(30, north = 50.0), now = t0 + 32 * min))
        assertEquals(1, me.getInt("tripIn", 0))
    }

    @Test fun aFutureDatedFixDoesNotBlockALaterArrival() {
        startTo()
        on(fix(20, north = 3000.0))
        assertNull(on(fix(90, north = 50.0), now = t0 + 30 * min)) // clock skew: an hour ahead
        assertNull(on(fix(30, north = 50.0)))
        assertEquals(Journey.Event.ARRIVED, on(fix(31, north = 50.0)))
    }

    @Test fun stoppedNeedsTheFullTenMinutes() {
        startTo()
        for (m in 0..9) assertNull(on(fix(m, north = 2000.0)))
        assertNull(on(fix(9, north = 2000.0, plusMs = min - 1)))
        assertEquals(Journey.Event.ASKED, on(fix(10, north = 2000.0)))
    }

    @Test fun anOlderFixArrivingLateRestartsTheStillClockInsteadOfAsking() {
        startTo()
        on(fix(5, north = 2000.0))
        on(fix(1, north = 2000.0)) // late delivery of an older fix
        for (m in 6..10) assertNull(on(fix(m, north = 2000.0)))
        assertEquals(Journey.Event.ASKED, on(fix(11, north = 2000.0))) // ten minutes from the older fix: still a real ten
    }

    // ---- Journeys: state machine ----

    @Test fun askedForStoppingThenArrivingEndsQuietlyAndDisarmsTheAlarm() {
        startTo()
        for (m in 0..10) on(fix(m, north = 400.0))
        assertEquals(Trip.REMINDED, Trip.stage(me))
        on(fix(12, north = 50.0))
        assertEquals(Journey.Event.ARRIVED, on(fix(13, north = 50.0)))
        assertNull(Trip.nextAt(me))
        assertNull(step(t0 + 20 * min))
        assertTrue(outbox.rows.isEmpty())
    }

    @Test fun arrivingJustAfterTheLateReminderTellsNobody() {
        startTo(ms = 30 * min)
        on(fix(1, north = 900.0)) // on the way (a journey started at its destination never "arrives")
        on(fix(29, north = 50.0))
        assertEquals(Trip.REMINDED, step(t0 + 30 * min))
        assertEquals(Journey.Event.ARRIVED, on(fix(30, north = 50.0, plusMs = 1)))
        assertNull(step(t0 + 35 * min))
        assertTrue(outbox.rows.isEmpty())
    }

    @Test fun imOkCannotUndoTellingAndArrivalAfterwardsStillSaysSo() {
        startTo(ms = 10 * min)
        step(t0 + 10 * min); step(t0 + 15 * min)
        outbox.rows.clear()
        Journey.ok(me, t0 + 16 * min)
        assertEquals(Trip.TOLD, Trip.stage(me))
        assertNull(Trip.nextAt(me))
        on(fix(19, north = 900.0)) // on the way
        on(fix(20, north = 50.0))
        assertEquals(Journey.Event.ARRIVED, on(fix(21, north = 50.0)))
        assertEquals("o=0 a=1", sealed().single().body.substringBefore(" b="))
    }

    @Test fun startingAtTheDestinationDoesNotEndTheJourney() {
        startTo() // e.g. "out for a run, back home by 8" while still at home
        assertNull(on(fix(0, north = 20.0)))
        assertNull(on(fix(1, north = 40.0)))
        assertTrue(Trip.due(me) > 0)
    }

    @Test fun oneWildFixCloserDoesNotMakeWalkingHomeLookLikeHeadingAway() {
        startTo()
        for (m in 0..4) assertNull(on(fix(m, north = 3000.0 - m * 80)))
        assertNull(on(fix(5, north = 1500.0, acc = 300f))) // a GPS jump, honestly reported as vague
        for (m in 6..16) assertNull("minute $m", on(fix(m, north = 3000.0 - m * 80)))
    }

    @Test fun vagueFixesAreNeverClearlyHeadingAway() {
        startTo()
        on(fix(0, north = 2000.0))
        for (m in 1..12) assertNull("minute $m", on(fix(m, north = 2350.0, east = (m % 2) * 300.0, acc = 1500f)))
    }

    @Test fun addingTimeWhileAskedAboutStoppingAnswersTheQuestion() {
        startTo()
        for (m in 0..10) on(fix(m, north = 2000.0))
        assertEquals(Journey.STOPPED, Journey.why(me))
        Journey.addTime(me, t0 + 11 * min) // the user is clearly there and fine
        step(t0 + 15 * min)
        assertTrue(!Trip.told(me))
        assertTrue(outbox.rows.isEmpty())
    }

    // ---- Places ----

    private fun placesFor() {
        People.setShare(me, "partner", People.CHECKINS or People.SOS or People.PLACES)
        assertTrue(Places.put(me, null, home))
    }

    private fun place(f: Fix) = runBlocking { Places.onFix(me, outbox, f, f.time, c) }

    @Test fun anEdgeFixBetweenTheTwoVotesStartsTheCountAgain() {
        placesFor()
        place(fix(0)); place(fix(1))
        assertTrue(place(fix(10, north = 500.0)).isEmpty())
        assertTrue(place(fix(11, north = 180.0)).isEmpty()) // the edge band
        assertTrue(place(fix(12, north = 500.0)).isEmpty()) // first vote again
        assertEquals(listOf(false), place(fix(13, north = 500.0)).map { it.second })
    }

    @Test fun aVagueFixAtHomeIsNotLeaving() {
        placesFor()
        place(fix(0)); place(fix(1))
        place(fix(10, north = 320.0, acc = 1500f))
        assertTrue(place(fix(11, north = 320.0, acc = 1500f)).isEmpty())
        assertTrue(outbox.rows.isEmpty())
    }

    @Test fun theFirstStateIsOnlyLearntFromTwoAgreeingFixes() {
        placesFor()
        place(fix(0)) // at home
        place(fix(1, north = 500.0)) // one wild jump
        place(fix(2)); place(fix(3)) // still at home
        assertTrue(outbox.rows.isEmpty())
    }

    @Test fun aPlaceNameNeverEndsInHalfAnEmoji() {
        assertEquals("Flat 12 ", Places.nameOf(Places.nameField("Flat 12 🏠")))
    }

    // ---- Trails ----

    private val nowS = t0 / 1000

    @Test fun aHugeDeltaCanNeverWrapALatitudeBackIntoRange() {
        assertNull(Trail.decode("q=0:9000000:0;1:${Long.MAX_VALUE}:0", ""))
        assertNull(Trail.decode("q=0:0:-18000000;1:0:${Long.MIN_VALUE}", ""))
        assertNull(Trail.decode("q=0:99999999999999999999:0", "")) // not a Long at all
    }

    @Test fun timeDeltasCannotOverflowIntoAnEarlierPoint() {
        val body = "q=$nowS:0:0;${Long.MAX_VALUE}:0:0;${Long.MAX_VALUE}:0:0;3:0:0"
        val got = Trail.decode(body, "")
        assertTrue(got == null || got.zipWithNext().all { (a, b) -> b.time > a.time })
    }

    @Test fun acceptKeepsPointsExactlyAtBothEdgesOfItsWindow() {
        val m = Message('Y', "abcdefgh", nowS, "q=${nowS - Trail.KEEP_S}:0:0;${Trail.KEEP_S + 60}:0:0;1:0:0")
        assertEquals(listOf(nowS - Trail.KEEP_S, nowS + 60), Trail.accept(m, "", nowS)!!.map { it.time })
        assertNotNull(Trail.accept(Message('Y', "abcdefgh", nowS + 60, "q="), "", nowS))
        assertNull(Trail.accept(Message('Y', "abcdefgh", nowS + 61, "q="), "", nowS))
    }

    @Test fun aGapOfExactlyFifteenMinutesKeepsTheLine() {
        val a = TrailPoint("", nowS, 0.0, 0.0)
        assertEquals(1, Trail.segments(listOf(a, a.copy(time = nowS + Trail.GAP_S))).size)
        assertEquals(2, Trail.segments(listOf(a, a.copy(time = nowS + Trail.GAP_S + 1))).size)
    }

    @Test fun aTrailFillsExactlyTheBigSizeAndNotOneByteMore() {
        val key = ByteArray(32) { 3 }
        val head = "Y abcdefgh $nowS ".length
        val fits = "q=" + "1".repeat(Messages.TRAIL_PLAIN - head - 2)
        assertEquals(fits, Messages.open(key, Messages.seal(key, 'Y', fits, nowS, "abcdefgh", Messages.TRAIL_PLAIN), Messages.TRAIL_PLAIN)!!.body)
        assertTrue(runCatching { Messages.seal(key, 'Y', fits + "1", nowS, "abcdefgh", Messages.TRAIL_PLAIN) }.isFailure)
    }
}
