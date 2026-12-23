package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/*
 * M6 review tests (distance, threshold, timing, duress-trace edge cases). Tests marked @Ignore("bug: ...") describe the
 * behaviour the rules SHOULD have and fail today; un-ignore them when the bug is fixed.
 */

private val KOLKATA: ZoneId = ZoneId.of("Asia/Kolkata")
private val LONDON: ZoneId = ZoneId.of("Europe/London")
private const val MINUTE = 60_000L

/** Local time in India on 3 October 2026 (+[day] days). */
private fun ist(h: Int, m: Int = 0, day: Int = 0) = ZonedDateTime.of(2026, 10, 3 + day, h, m, 0, 0, KOLKATA).toInstant().toEpochMilli()

private fun london(y: Int, mo: Int, d: Int, h: Int, m: Int = 0) = ZonedDateTime.of(y, mo, d, h, m, 0, 0, LONDON).toInstant().toEpochMilli()

/** A fix [north] metres north of a fixed home. */
private fun fixAt(north: Double, time: Long, acc: Float = 15f) = Fix(time = time, lat = 28.6 + north / 111_195.0, lon = 77.2, accuracy = acc)

class NightWindowEdgeTest {
    private val w = NightWindow(23, 6)

    @Test fun exactBoundariesOfAnOvernightWindow() {
        assertEquals(ist(23), w.startOf(ist(23), KOLKATA)) // 23:00:00.000 is inside
        assertNull(w.startOf(ist(23) - 1, KOLKATA)) // 22:59:59.999 is not
        assertEquals(ist(23, day = -1), w.startOf(ist(6) - 1, KOLKATA)) // 05:59:59.999 still is
        assertNull(w.startOf(ist(6), KOLKATA)) // 06:00:00.000 is not
    }

    @Test fun otherWindowShapes() {
        assertEquals(ist(23), NightWindow(23, 0).startOf(ist(23, 59), KOLKATA)) // 23 to midnight
        assertNull(NightWindow(23, 0).startOf(ist(0), KOLKATA))
        assertEquals(ist(0), NightWindow(0, 6).startOf(ist(5, 59), KOLKATA)) // starts at midnight
        assertEquals(ist(6), NightWindow(6, 23).startOf(ist(22, 59), KOLKATA)) // a daytime "window"
        assertNull(NightWindow(0, 0).startOf(ist(0), KOLKATA))
        assertNull(NightWindow(12, 12).startOf(ist(12), KOLKATA))
    }

    @Test fun windowIdIsStableThroughTheRepeatedHourWhenClocksGoBack() {
        // Europe/London, 25 October 2026: 02:00 BST becomes 01:00 GMT, so 01:30 happens twice.
        val first = ZonedDateTime.of(LocalDateTime.of(2026, 10, 25, 1, 30), LONDON).withEarlierOffsetAtOverlap().toInstant().toEpochMilli()
        val second = ZonedDateTime.of(LocalDateTime.of(2026, 10, 25, 1, 30), LONDON).withLaterOffsetAtOverlap().toInstant().toEpochMilli()
        assertEquals(60 * MINUTE, second - first)
        val id = london(2026, 10, 24, 23)
        assertEquals(id, w.startOf(first, LONDON))
        assertEquals(id, w.startOf(second, LONDON)) // same anchor key: the anchor survives the extra hour
        assertEquals(id, w.startOf(london(2026, 10, 25, 5, 59), LONDON))
        assertNull(w.startOf(london(2026, 10, 25, 6), LONDON))
    }

    @Test fun windowIdIsStableThroughTheMissingHourWhenClocksGoForward() {
        // 28 March 2027: 01:00 GMT becomes 02:00 BST. Window 23-6 runs 6 real hours.
        val id = london(2027, 3, 27, 23)
        assertEquals(id, w.startOf(london(2027, 3, 28, 0, 30), LONDON))
        assertEquals(id, w.startOf(london(2027, 3, 28, 3, 0), LONDON))
        assertNull(w.startOf(london(2027, 3, 28, 6), LONDON))
    }

    @Test fun aWindowThatStartsInTheMissingHourStillStarts() {
        val gap = NightWindow(1, 5)
        val start = london(2027, 3, 28, 2) // 01:00 does not exist; the window begins when the clock first shows 02:00
        assertEquals(start, gap.startOf(london(2027, 3, 28, 2, 30), LONDON))
        assertEquals(start, gap.nextStart(london(2027, 3, 27, 12), LONDON))
    }

    @Test fun theNightAfterTheMissingHourStartsAtItsNormalHour() {
        val gap = NightWindow(1, 5)
        val start = london(2027, 3, 28, 2)
        assertEquals(london(2027, 3, 29, 1), gap.nextStart(start, LONDON))
        assertEquals(london(2027, 3, 29, 1), gap.nextStart(london(2027, 3, 28, 12), LONDON))
    }

    @Test fun nextStartIsNeverNow() {
        assertEquals(ist(23, day = 1), w.nextStart(ist(23), KOLKATA))
        assertEquals(ist(23), w.nextStart(ist(23) - 1, KOLKATA))
    }
}

class DistanceEdgeTest {
    @Test fun knownLongDistance() {
        assertEquals(1_150_000.0, metres(28.6139, 77.2090, 19.0760, 72.8777), 10_000.0) // Delhi to Mumbai
    }

    @Test fun acrossTheDateLine() {
        assertEquals(22_239.0, metres(0.0, 179.9, 0.0, -179.9), 50.0)
    }

    @Test fun symmetricAndZero() {
        assertEquals(metres(28.6, 77.2, 28.61, 77.21), metres(28.61, 77.21, 28.6, 77.2), 1e-6)
        assertEquals(0.0, metres(90.0, 0.0, 90.0, 123.0), 1e-3) // longitude means nothing at the pole
    }

    @Test fun longitudeShrinksWithLatitude() {
        val equator = metres(0.0, 0.0, 0.0, 0.001)
        val delhi = metres(28.6, 77.2, 28.6, 77.201)
        assertEquals(111.2, equator, 0.5)
        assertEquals(111.2 * Math.cos(Math.toRadians(28.6)), delhi, 0.5)
    }

    @Test fun noNaNEvenForOppositeSidesOfTheEarth() {
        assertFalse(metres(10.0, 0.0, -10.0, 180.0).isNaN())
        assertFalse(metres(0.0, 0.0, 0.0, 180.0).isNaN())
    }
}

internal class NightWatchEdgeTest : TwoPhones() {
    private fun see(f: Fix, now: Long = f.time) = runBlocking { NightWatch.onFix(me, outbox, f, now, KOLKATA, c) }

    private fun ask() {
        see(fixAt(0.0, ist(23, 1)))
        see(fixAt(400.0, ist(23, 6)))
        see(fixAt(400.0, ist(23, 11)))
        deliver(ist(23, 11))
    }

    // ---- distance and accuracy ----

    @Test fun movementThresholdIsStrictlyMoreThan150m() {
        assertTrue(NightWatch.away(fixAt(0.0, 0, acc = 0f), fixAt(150.5, 0, acc = 0f)))
        assertFalse(NightWatch.away(fixAt(0.0, 0, acc = 0f), fixAt(149.5, 0, acc = 0f)))
    }

    @Test fun unknownAccuracyCountsAsHundredMetresOnBothFixes() {
        val a = fixAt(0.0, 0, acc = -1f)
        assertFalse(NightWatch.away(a, fixAt(340.0, 0, acc = -1f))) // 340 - 100 - 100 = 140
        assertTrue(NightWatch.away(a, fixAt(360.0, 0, acc = -1f))) // 160
        assertFalse(NightWatch.away(a, fixAt(240.0, 0, acc = 0f))) // 240 - 100 - 0 = 140
        assertTrue(NightWatch.away(a, fixAt(260.0, 0, acc = 0f))) // 160
    }

    @Test fun unknownAccuracySurvivesBeingStoredAsTheAnchor() {
        see(fixAt(0.0, ist(23, 1), acc = -1f)) // stored as "-1.0", must still mean "unknown"
        assertFalse(see(fixAt(340.0, ist(23, 6), acc = -1f)))
        assertFalse(see(fixAt(340.0, ist(23, 11), acc = -1f)))
        assertEquals(0L, NightWatch.askedAt(me))
        assertFalse(see(fixAt(360.0, ist(23, 16), acc = -1f)))
        assertTrue(see(fixAt(360.0, ist(23, 21), acc = -1f)))
    }

    @Test fun hugeAccuracyHidesMovementButANormalFixHealsIt() {
        assertFalse(NightWatch.away(fixAt(0.0, 0, acc = 5000f), fixAt(4000.0, 0, acc = 15f))) // 4000 - 5000 < 150
        see(fixAt(0.0, ist(23, 1), acc = 5000f)) // coarse first fix is the anchor
        see(fixAt(30.0, ist(23, 6), acc = 15f)) // a normal fix inside its circle replaces it
        see(fixAt(300.0, ist(23, 11), acc = 15f)) // 270 - 30 = 240 m: away, first of two
        assertTrue(see(fixAt(300.0, ist(23, 16), acc = 15f)))
    }

    @Test fun aSharperFixOutsideTheAnchorCircleDoesNotReplaceIt() {
        see(fixAt(0.0, ist(23, 1), acc = 100f))
        see(fixAt(120.0, ist(23, 6), acc = 10f)) // sharper but 120 m away, outside the 100 m circle: not "the same place"
        see(fixAt(300.0, ist(23, 11), acc = 10f)) // 300 - 100 - 10 = 190 from the ORIGINAL anchor
        assertTrue(see(fixAt(300.0, ist(23, 16), acc = 10f)))
    }

    @Test fun aSlowWalkerCannotDragTheAnchorAlongWithThem() {
        // Each fix is a little sharper than the one before and inside the previous anchor's circle, so each one
        // "refines" the anchor. Eleven such steps of 90 m move the anchor 990 m from where the night began.
        val t0 = ist(23, 1)
        see(fixAt(0.0, t0, acc = 100f))
        for (i in 1..11) see(fixAt(90.0 * i, t0 + i * 5 * MINUTE, acc = 100f - i))
        see(fixAt(990.0, t0 + 12 * 5 * MINUTE, acc = 10f))
        see(fixAt(990.0, t0 + 13 * 5 * MINUTE, acc = 10f))
        assertTrue("990 m from the start of the night and nobody was asked", NightWatch.askedAt(me) > 0)
    }

    // ---- two in a row, stale fixes ----

    @Test fun aStaleFixIsNeitherAnAnchorNorACount() {
        assertFalse(see(fixAt(0.0, ist(23, 1)))) // anchor
        see(fixAt(400.0, ist(23, 6))) // away 1
        assertFalse(see(fixAt(400.0, ist(22, 50)), now = ist(23, 11))) // 21 minutes old: ignored
        assertEquals(0L, NightWatch.askedAt(me))
        assertTrue(see(fixAt(400.0, ist(23, 11)))) // the next real one is away 2
    }

    @Test fun staleLimitIsTenMinutes() {
        see(fixAt(0.0, ist(23, 1)))
        see(fixAt(400.0, ist(23, 6)))
        assertTrue(see(fixAt(400.0, ist(23, 1)), now = ist(23, 11))) // exactly 10 minutes old is still used
        outbox.rows.clear()
        me.edit().remove("nightAsk").putInt("nightAway", 1).commit()
        assertFalse(see(fixAt(400.0, ist(23, 1)), now = ist(23, 11) + 1)) // 10 min + 1 ms is not
    }

    @Test fun aHomeFixBetweenTwoAwayFixesResetsTheCount() {
        see(fixAt(0.0, ist(23, 1)))
        see(fixAt(400.0, ist(23, 6)))
        see(fixAt(5.0, ist(23, 11)))
        assertFalse(see(fixAt(400.0, ist(23, 16))))
        assertTrue(see(fixAt(400.0, ist(23, 21))))
    }

    // ---- two minutes, clock jumps ----

    @Test fun escalationBoundaryIsExactlyTwoMinutes() {
        ask()
        val ask = NightWatch.askedAt(me)
        assertFalse(runBlocking { NightWatch.escalateIfDue(me, outbox, ask, c) })
        assertFalse(runBlocking { NightWatch.escalateIfDue(me, outbox, ask + NightWatch.ASK_MS - 1, c) })
        assertTrue(runBlocking { NightWatch.escalateIfDue(me, outbox, ask + NightWatch.ASK_MS, c) })
    }

    @Test fun smallClockJumpBackWaitsBigOnesDoNot() {
        ask()
        val ask = NightWatch.askedAt(me)
        assertFalse(runBlocking { NightWatch.escalateIfDue(me, outbox, ask - 5 * MINUTE, c) })
        assertFalse(runBlocking { NightWatch.escalateIfDue(me, outbox, ask - 15 * MINUTE, c) })
        assertTrue(runBlocking { NightWatch.escalateIfDue(me, outbox, ask - 15 * MINUTE - 1, c) }) // a real clock reset: don't stall
    }

    @Test fun clockJumpForwardEscalatesAtOnce() {
        ask()
        assertTrue(runBlocking { NightWatch.escalateIfDue(me, outbox, NightWatch.askedAt(me) + 3600_000, c) })
    }

    @Test fun anUnansweredAskKeepsItsAlarmEvenWhenTheWindowIsOver() {
        ask()
        assertEquals(ist(23, 13), Watch.nextAt(me, ist(23, 12), KOLKATA))
        assertTrue(NightWatch.needsLoop(me, ist(7), KOLKATA)) // outside the window, but the service stays awake for the deadline
    }

    @Test fun pausingWithThePinCancelsTheEscalation() {
        ask()
        runBlocking { Pause.start(me, outbox, ist(23, 12), ist(23, 12) + 60 * MINUTE, false, c) }
        assertEquals(0L, NightWatch.askedAt(me))
        assertFalse(runBlocking { NightWatch.escalateIfDue(me, outbox, ist(23, 20), c) })
        assertFalse(Sos.active(me))
    }

    @Test fun escalationDoesNotRestartAnSosTheUserAlreadyEnded() {
        ask()
        runBlocking {
            Sos.arm(me, ist(23, 11))
            Sos.fireIfDue(me, outbox, ist(23, 11), c, force = true) // shake / tile / button
            Sos.end(me, outbox, ist(23, 12), c, duress = false) // real PIN: safe
        }
        assertFalse(Sos.active(me))
        assertFalse("a false SOS 2 minutes after the user said they were safe", runBlocking { NightWatch.escalateIfDue(me, outbox, ist(23, 13), c) })
        assertFalse(Sos.active(me))
    }

    @Test fun escalationLeavesAHiddenDuressSosHidden() {
        ask()
        runBlocking {
            Sos.arm(me, ist(23, 11))
            Sos.fireIfDue(me, outbox, ist(23, 11), c, force = true)
            Sos.end(me, outbox, ist(23, 12), c, duress = true) // duress cancel: looks ended, keeps sending quietly
        }
        assertFalse(Sos.shown(me))
        runBlocking { NightWatch.escalateIfDue(me, outbox, ist(23, 13), c) }
        assertFalse("the duress SOS became visible to whoever holds the phone", Sos.shown(me))
    }
}

internal class PauseEdgeTest : TwoPhones() {
    private val now = ist(14)

    @Test fun activeWindowBoundaries() {
        me.edit().putLong("pauseUntil", now + 26 * 3600_000L).commit()
        assertTrue(Pause.active(me, now)) // exactly 26 h (the longest "until morning" plus a clock change)
        me.edit().putLong("pauseUntil", now + 26 * 3600_000L + 1).commit()
        assertFalse(Pause.active(me, now)) // more means the clock moved back
        me.edit().putLong("pauseUntil", now).commit()
        assertFalse(Pause.active(me, now))
        me.edit().putLong("pauseUntil", now + 1).commit()
        assertTrue(Pause.active(me, now))
    }

    @Test fun untilMorningAtExactlyMorningIsOneFullDayAndStillActive() {
        val sixAm = ist(6)
        val morning = NightWindow.nextHour(6, sixAm, KOLKATA)
        assertEquals(sixAm + 24 * 3600_000L, morning)
        runBlocking { Pause.start(me, outbox, sixAm, morning, false, c) }
        assertTrue(Pause.active(me, sixAm))
    }

    @Test fun untilMorningWorksOnTheDayBeforeTheClocksGoBack() {
        val t = london(2026, 10, 24, 6, 30) // Saturday 06:30 BST; the night of 24-25 October has 25 hours
        val morning = NightWindow.nextHour(6, t, LONDON) // Sunday 06:00 GMT
        runBlocking { Pause.start(me, outbox, t, morning, false, c) }
        assertEquals("Sam was told they are paused until $morning", 1, outbox.rows.size)
        assertTrue("but this phone is not paused", Pause.active(me, t))
    }

    @Test fun hiddenSosUpdatesContinueThroughADuressPause() {
        runBlocking {
            Sos.arm(me, now - 10 * MINUTE)
            Sos.fireIfDue(me, outbox, now - 10 * MINUTE, c, force = true)
            Sos.end(me, outbox, now - 5 * MINUTE, c, duress = true)
            Pause.start(me, outbox, now, now + 4 * 3600_000L, true, c)
            outbox.rows.clear()
        }
        assertTrue(runBlocking { CheckIns.queue(me, outbox, now + 60 * MINUTE, c) })
        assertEquals("H", outbox.rows.values.single().type)
    }

    @Test fun resumeOfADuressPauseKeepsSamsDuressFlag() {
        runBlocking { Pause.start(me, outbox, now, now + 4 * 3600_000L, true, c) }
        deliver(now)
        assertTrue(samSees().pause!!.duress)
        runBlocking { Pause.resume(me, outbox, now + 10 * MINUTE, c) } // no PIN needed, so it must not clear the mark
        deliver(now + 10 * MINUTE)
        assertFalse(samSees().pause!!.paused(now / 1000 + 11 * 60))
        assertTrue(samSees().pause!!.duress)
    }
}

internal class DuressTraceTest {
    /** Everything the Home screen derives from this phone's own state. */
    private fun homeView(p: FakePrefs, now: Long) = mapOf(
        "paused" to Pause.active(p, now), "pausedUntil" to Pause.until(p), "ownSos" to Sos.shown(p),
        "nightOn" to NightWatch.watching(p, now, KOLKATA), "asking" to (NightWatch.askedAt(p) > 0),
        "tripDue" to Trip.due(p), "tripTold" to Trip.told(p),
    )

    private fun rows(o: FakeOutbox) = runBlocking { o.all().map { it.type to it.text.length } }

    private fun afterImFine(duress: Boolean): Pair<FakePrefs, FakeOutbox> {
        val (me, _) = paired()
        val o = FakeOutbox()
        val c = CheckIn(80, 28.6, 77.2, 12, ist(12) / 1000)
        runBlocking {
            NightWatch.onFix(me, o, fixAt(0.0, ist(23, 1)), ist(23, 1), KOLKATA, c)
            NightWatch.onFix(me, o, fixAt(400.0, ist(23, 6)), ist(23, 6), KOLKATA, c)
            NightWatch.onFix(me, o, fixAt(400.0, ist(23, 11)), ist(23, 11), KOLKATA, c)
            o.rows.clear()
            NightWatch.fine(me, o, ist(23, 12), c, duress)
        }
        return me to o
    }

    private fun afterImBack(duress: Boolean): Pair<FakePrefs, FakeOutbox> {
        val (me, _) = paired()
        val o = FakeOutbox()
        val c = CheckIn(80, 28.6, 77.2, 12, ist(12) / 1000)
        runBlocking {
            Trip.start(me, ist(22), 30 * MINUTE)
            Trip.step(me, o, ist(22, 30), c)
            Trip.step(me, o, ist(22, 35), c)
            o.rows.clear()
            Trip.back(me, o, ist(23, 10), c, duress)
        }
        return me to o
    }

    @Test fun homeLooksTheSameAfterARealAndADuressImFine() {
        val (real, realRows) = afterImFine(false)
        val (fake, fakeRows) = afterImFine(true)
        assertEquals(rows(realRows).map { it.first }, rows(fakeRows).map { it.first }.map { it }) // same outbox slot: "N"
        assertEquals(rows(realRows).map { it.second }, rows(fakeRows).map { it.second })
        assertEquals(homeView(real, ist(23, 30)), homeView(fake, ist(23, 30)))
    }

    @Test fun homeLooksTheSameAfterARealAndADuressImBack() {
        val (real, realRows) = afterImBack(false)
        val (fake, fakeRows) = afterImBack(true)
        assertEquals(rows(realRows), rows(fakeRows))
        assertEquals(homeView(real, ist(23, 30)), homeView(fake, ist(23, 30)))
    }

    @Test fun outboxSlotAndLengthMatchAfterImFineAndImBack() {
        assertEquals(rows(afterImFine(false).second), rows(afterImFine(true).second))
        assertEquals(rows(afterImBack(false).second), rows(afterImBack(true).second))
        assertEquals(listOf("N" to 159), rows(afterImFine(true).second))
        assertEquals(listOf("R" to 159), rows(afterImBack(true).second))
    }

    @Test fun realAndDuressPauseGiveTheSameHomeAndOutbox() {
        fun pause(duress: Boolean): Pair<FakePrefs, FakeOutbox> {
            val (me, _) = paired()
            val o = FakeOutbox()
            runBlocking { Pause.start(me, o, ist(14), ist(15), duress, CheckIn(80, 28.6, 77.2, 12, ist(12) / 1000)) }
            return me to o
        }
        val (real, ro) = pause(false)
        val (fake, fo) = pause(true)
        assertEquals(homeView(real, ist(14, 30)), homeView(fake, ist(14, 30)))
        assertEquals(rows(ro), rows(fo))
        assertEquals(real.map.keys, fake.map.keys)
        assertTrue(Pause.silent(real, ist(14, 30)))
        assertFalse(Pause.silent(fake, ist(14, 30))) // duress-R: a duress pause only looks paused; updates go on unseen
    }
}

internal class MissedEdgeTest : TwoPhones() {
    private fun samHears(t: Long, type: Char = 'C', body: String = "b=50") {
        Pairing.load(me)!!.let { outbox.rows["x$t$type"] = Outgoing("x$t$type", "9000000200", Messages.seal(it.sendKey, type, body, t / 1000), t) }
        deliver(t)
    }

    @Test fun dayRuleHandsOverToNightRuleAtWindowStart() {
        samHears(ist(21, 50)) // 75 minutes would be 23:05, which is already night: wait for 3 h
        assertEquals(ist(0, 50, day = 1), Missed.nextAt(sam, KOLKATA))
        assertFalse(Missed.check(sam, ist(23, 5), KOLKATA))
        assertFalse(Missed.check(sam, ist(0, 49, day = 1), KOLKATA))
        assertTrue(Missed.check(sam, ist(0, 50, day = 1), KOLKATA))
    }

    @Test fun seventyFiveMinutesLandingExactlyOnWindowStartIsNight() {
        samHears(ist(21, 45)) // 21:45 + 75 min = 23:00:00 sharp
        assertFalse(Missed.check(sam, ist(23), KOLKATA))
        assertEquals(ist(0, 45, day = 1), Missed.nextAt(sam, KOLKATA))
    }

    @Test fun nightRuleHandsOverToDayRuleAtWindowEnd() {
        samHears(ist(4, 30, day = 1))
        assertFalse(Missed.check(sam, ist(5, 59, day = 1), KOLKATA)) // night: 3 h not up
        assertTrue(Missed.check(sam, ist(6, 0, day = 1), KOLKATA)) // now day, 90 min of silence >= 75
    }

    @Test fun noWindowMeansTheDayRuleAllNight() {
        sam.edit().putInt("nightStart", 5).putInt("nightEnd", 5).commit()
        samHears(ist(1, day = 1))
        assertEquals(ist(2, 15, day = 1), Missed.nextAt(sam, KOLKATA))
    }

    @Test fun earlyResumeRestartsTheClockFromTheResume() {
        samHears(ist(12), 'P', "u=${ist(16) / 1000} b=50")
        assertEquals(ist(17, 15), Missed.nextAt(sam, KOLKATA))
        samHears(ist(13), 'P', "u=0 b=50")
        assertEquals(ist(14, 15), Missed.nextAt(sam, KOLKATA))
        assertTrue(Missed.check(sam, ist(14, 15), KOLKATA))
    }

    @Test fun aResumeThatOvertakesItsPauseOnTheWayStillWins() {
        samHears(ist(13), 'P', "u=0 b=50") // arrives first
        samHears(ist(12), 'P', "u=${ist(16) / 1000} b=50") // the older pause arrives late
        assertEquals(0L, samSees().pause!!.until)
        assertEquals(ist(14, 15), Missed.nextAt(sam, KOLKATA))
    }

    @Test fun aLateOlderCheckInNeverMovesTheClockBack() {
        samHears(ist(13))
        samHears(ist(12))
        assertEquals(ist(14, 15), Missed.nextAt(sam, KOLKATA))
    }

    @Test fun aPauseWithNoEndIsIgnoredSoItCannotSilenceTheAlert() {
        samHears(ist(12), 'P', "b=50") // no u=
        assertNull(samSees().pause)
        assertEquals(ist(13, 15), Missed.nextAt(sam, KOLKATA))
    }

    @Test fun aNewerCheckInEndsARealPauseEvenIfTheResumeTextNeverArrives() {
        samHears(ist(12), 'P', "u=${ist(16) / 1000} b=50")
        samHears(ist(13, 30)) // normal check-in: they are clearly not paused
        assertEquals(ist(14, 45), Missed.nextAt(sam, KOLKATA))
    }

    @Test fun theNextAlarmIsNeverInThePastWhileNothingIsDue() {
        samHears(ist(21)) // day rule would have fired at 22:15
        val now = ist(23, 30) // e.g. the alarm was late, or the phone was off and has just booted
        assertTrue(runBlocking { Watch.due(sam, FakeOutbox(), now, c, KOLKATA) }.isEmpty())
        val next = Watch.nextAt(sam, now, KOLKATA)!!
        assertTrue("next alarm is ${(now - next) / MINUTE} min in the past while nothing is due: 1 s alarm loop", next > now)
    }

    @Test fun theLateAlarmFiresIfItIsStillBeforeTheWindow() {
        samHears(ist(21))
        assertEquals(ist(22, 15), Missed.nextAt(sam, KOLKATA))
        assertEquals(setOf(Watch.Event.MISSED), runBlocking { Watch.due(sam, FakeOutbox(), ist(22, 59), c, KOLKATA) })
        assertNull(Watch.nextAt(sam, ist(22, 59), KOLKATA)?.takeIf { it < ist(23) }) // and then nothing is pending before the window
    }
}

internal class TripEdgeTest : TwoPhones() {
    private val now = ist(20)
    private fun step(t: Long) = runBlocking { Trip.step(me, outbox, t, c) }

    @Test fun exactBoundaries() {
        Trip.start(me, now, 30 * MINUTE)
        assertNull(step(now + 30 * MINUTE - 1))
        assertEquals(Trip.REMINDED, step(now + 30 * MINUTE))
        assertNull(step(now + 35 * MINUTE - 1))
        assertEquals(Trip.TOLD, step(now + 35 * MINUTE))
        assertNull(step(now + 100 * MINUTE))
    }

    @Test fun oneStepPerCallSoALateWakeNeverSkipsTheReminder() {
        Trip.start(me, now, 30 * MINUTE)
        assertEquals(Trip.REMINDED, step(now + 3 * 3600_000L))
        assertEquals(0, outbox.rows.size)
    }

    @Test fun graceCountsFromTheReminderNotFromTheDueTime() {
        Trip.start(me, now, 30 * MINUTE)
        assertEquals(Trip.REMINDED, step(now + 3 * 3600_000L))
        assertNull(step(now + 3 * 3600_000L + 1000))
    }
}

class OneOffAlertEdgeTest {
    private val prefs = FakePrefs()
    private val now = ist(12)

    @Test fun flickerAroundTheThresholdSendsOnce() {
        assertTrue(LowBattery.check(prefs, 10, now))
        listOf(11, 10, 9, 12, 10, 14, 10).forEach { assertFalse("$it", LowBattery.check(prefs, it, now)) }
        assertFalse(LowBattery.check(prefs, 15, now)) // re-arms
        assertTrue(LowBattery.check(prefs, 10, now))
    }

    @Test fun aDropThroughAPauseIsReportedOnceAfterwards() {
        prefs.edit().putLong("pauseUntil", now + 10 * MINUTE).commit()
        assertFalse(LowBattery.check(prefs, 8, now))
        assertFalse(LowBattery.check(prefs, 7, now))
        assertTrue(LowBattery.check(prefs, 7, now + 10 * MINUTE))
        assertFalse(LowBattery.check(prefs, 6, now + 11 * MINUTE))
    }

    @Test fun rearmingHappensEvenWithTheSwitchOff() {
        assertTrue(LowBattery.check(prefs, 10, now))
        prefs.edit().putBoolean("lowBattery", false).commit()
        assertFalse(LowBattery.check(prefs, 20, now))
        prefs.edit().putBoolean("lowBattery", true).commit()
        assertTrue(LowBattery.check(prefs, 9, now))
    }

    @Test fun locationOffDuringAPauseIsReportedWhenThePauseEndsIfStillOff() {
        prefs.edit().putLong("pauseUntil", now + 10 * MINUTE).commit()
        assertFalse(LocationOff.check(prefs, false, now))
        assertTrue(LocationOff.check(prefs, false, now + 10 * MINUTE))
        assertFalse(LocationOff.check(prefs, false, now + 11 * MINUTE))
    }

    @Test fun locationOffThenOnDuringAPauseSendsNothing() {
        prefs.edit().putLong("pauseUntil", now + 10 * MINUTE).commit()
        assertFalse(LocationOff.check(prefs, false, now))
        assertFalse(LocationOff.check(prefs, true, now + MINUTE))
        assertFalse(LocationOff.check(prefs, true, now + 10 * MINUTE))
    }
}

internal class WatchNextAtTest : TwoPhones() {
    private val now = ist(12)

    @Test fun picksTheEarliestOfEverything() {
        Trip.start(me, now, 90 * MINUTE)
        me.edit().putLong("pauseUntil", now + 120 * MINUTE).commit()
        assertEquals(now + 90 * MINUTE, Watch.nextAt(me, now, KOLKATA))
        me.edit().putLong("nightAsk", now - 100_000).commit() // deadline in 20 s
        assertEquals(now - 100_000 + NightWatch.ASK_MS, Watch.nextAt(me, now, KOLKATA))
    }

    @Test fun nightStartCountsOnlyWhenNightWatchIsOnAndPaired() {
        assertEquals(ist(23), Watch.nextAt(me, now, KOLKATA))
        me.edit().putBoolean("nightWatch", false).commit()
        assertNull(Watch.nextAt(me, now, KOLKATA))
        assertNull(Watch.nextAt(paired(confirm = false).first, now, KOLKATA))
    }

    @Test fun partnersMissedAlertBeatsTheNightStartWhenEarlier() {
        val msg = Messages.seal(Pairing.load(me)!!.sendKey, 'C', "b=50", now / 1000)
        val r = runBlocking { Inbox.process(sam, FakeSeen(), "+919000000100", msg, now / 1000) { a, b -> a.takeLast(10) == b.takeLast(10) } }
        assertEquals(Inbound.APPLIED, r)
        assertEquals(now + 75 * MINUTE, Watch.nextAt(sam, now, KOLKATA))
        Trip.start(sam, now, 10 * MINUTE)
        assertEquals(now + 10 * MINUTE, Watch.nextAt(sam, now, KOLKATA))
    }

    @Test fun anExpiredPauseWakesTheAlarmAtOnceAndIsCleared() {
        me.edit().putLong("pauseUntil", now - MINUTE).commit()
        assertEquals(now - MINUTE, Watch.nextAt(me, now, KOLKATA)) // in the past: Watch.schedule turns it into now + 1 s
        assertEquals(setOf(Watch.Event.RESUMED), runBlocking { Watch.due(me, outbox, now, c, KOLKATA) })
        assertEquals(ist(23), Watch.nextAt(me, now, KOLKATA)) // cleared: no loop
    }
}

class UrgentRateTest {
    /** Failed sends only: every flush pass (every minute, the worst case) re-sends whatever is due. Returns attempts in 30 minutes. */
    private fun attemptsInHalfAnHour(types: List<Char>): Int = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        val t0 = ist(3)
        types.forEach { queueText(me, o, it, "b=9", t0) }
        var n = 0
        var t = t0
        while (t < t0 + 30 * MINUTE) {
            Outbox.flush(o, t) { n++ }
            t += MINUTE
        }
        n
    }

    @Test fun oneUrgentTextStaysUnderAndroidsThirtyInThirtyMinutes() {
        assertEquals(15, attemptsInHalfAnHour(listOf('S')))
        assertTrue(attemptsInHalfAnHour(listOf('S', 'N')) <= 30)
    }

    @Test fun checkInsBackOffSoTheyBarelyCount() {
        assertTrue(attemptsInHalfAnHour(listOf('C')) <= 6)
    }

    @Test fun severalWaitingAlertsStayUnderAndroidsThirtyInThirtyMinutes() {
        assertTrue(attemptsInHalfAnHour(listOf('S', 'B', 'L')) <= 30)
    }
}

class PartnerAlertSlotTest {
    @Test fun aLaterAlertOfAnotherTypeReplacesTheSlot() {
        // Documents current behaviour (one slot, newest wins): "moved away from home" is overwritten by a battery text.
        val moved = PartnerAlert.apply(null, Message('N', "MSGID000", 100, "m=1 b=50"))
        val low = PartnerAlert.apply(moved, Message('B', "MSGID001", 200, "b=10"))
        assertNotEquals(moved, low)
        assertEquals('B', low!!.type)
    }
}
