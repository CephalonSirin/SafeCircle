package app.safecircle

import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Overhaul v2, delivery (agent B): the outbox says when it next needs waking, an SOS countdown cut by a restart comes
 * back with a cancel chance, the journey timer runs on real elapsed time, and an inactivity alert nobody gets is said.
 */
internal class OverhaulDeliveryTest : TwoPhones() {
    private val t0 = 1_790_000_000_000L
    private val sec = 1000L
    private val min = 60_000L
    private val up0 = 5 * 3600_000L // the phone has been on for 5 hours at t0

    private fun flush(at: Long, connected: Boolean = false, today: Int = 0, out: MutableList<Outgoing> = mutableListOf()) =
        runBlocking { Outbox.flush(outbox, at, me, connected, today) { out += it } }

    private fun proven() = me.edit(commit = true) { putLong("netOkAt", t0 - 3600_000) } // they've picked things up online before

    // ---- Outbox: when it wakes up next ----

    @Test fun aHeldCheckInWakesTheOutboxWhenItsInternetWaitEnds() {
        proven()
        runBlocking { queueText(me, outbox, 'C', c.encode(), t0) }
        val sent = mutableListOf<Outgoing>()
        assertEquals(t0 + Relay.NET_WAIT_MS, flush(t0 + 10 * sec, connected = true, out = sent))
        assertTrue(sent.isEmpty()) // held for the internet
        assertEquals(t0 + Relay.NET_WAIT_MS + 2 * min, flush(t0 + Relay.NET_WAIT_MS, connected = true, out = sent)) // not picked up: SMS now
        assertEquals(listOf("C"), sent.map { it.type })
    }

    @Test fun sosAndAlertsNeverWaitForTheInternet() {
        proven()
        runBlocking {
            queueText(me, outbox, 'S', "s=AAAAAAAA " + c.encode(), t0)
            queueText(me, outbox, 'N', "m=1 " + c.encode(), t0 + 1)
        }
        val sent = mutableListOf<Outgoing>()
        flush(t0, connected = true, out = sent)
        assertEquals(listOf("S", "N"), sent.map { it.type }) // the very first flush, connected or not
    }

    @Test fun aFailedUrgentTextIsRetriedOnTimeNotAtTheNextLocation() {
        runBlocking { queueText(me, outbox, 'S', "s=AAAAAAAA " + c.encode(), t0, via = Outbox.TEXT) }
        val sent = mutableListOf<Outgoing>()
        assertEquals(t0 + 2 * min, flush(t0, out = sent)) // handed over; no verdict (no signal): again in 2 minutes
        assertEquals(t0 + 2 * min, flush(t0 + 30 * sec, out = sent)) // nothing due in between, same wake-up
        assertEquals(1, sent.size)
        flush(t0 + 2 * min, out = sent)
        assertEquals(2, sent.size)
    }

    @Test fun urgentRowsShareTheTwoMinuteBudget() {
        runBlocking {
            queueText(me, outbox, 'S', "s=AAAAAAAA " + c.encode(), t0, via = Outbox.TEXT)
            queueText(me, outbox, 'N', "m=1 " + c.encode(), t0 + 1, via = Outbox.TEXT)
        }
        assertEquals(t0 + 4 * min, flush(t0)) // two waiting: each every 4 minutes, together one text every 2
    }

    @Test fun checkInBackOffIsTwoFourEightThenFifteen() {
        assertEquals(listOf(2, 4, 8, 15, 15, 15), (1..6).map { (Outbox.retryMs(it, urgent = false) / min).toInt() })
        assertEquals(2 * min, Outbox.retryMs(9, urgent = true))
        assertEquals(6 * min, Outbox.retryMs(1, urgent = true, urgentRows = 3))
    }

    @Test fun aHiddenTextWaitsForItsReceiptThenGoesAsANormalText() {
        runBlocking { queueText(me, outbox, 'N', "m=1 " + c.encode(), t0) }
        val first = mutableListOf<Outgoing>()
        flush(t0, out = first)
        assertEquals(Outbox.DATA, first.single().via)
        runBlocking { Outbox.onResult(outbox, first.single().id, ok = true, now = t0 + sec, data = true) }
        assertEquals(t0 + sec + 90 * sec, flush(t0 + 2 * sec)) // wakes exactly when the receipt is overdue
        val again = mutableListOf<Outgoing>()
        flush(t0 + sec + 90 * sec, out = again)
        assertEquals(Outbox.TEXT, again.single().via)
    }

    @Test fun nothingWaitingOnTimeMeansNoAlarm() {
        assertNull(flush(t0)) // empty
        // A check-in for someone without text backup, while the internet has reached them: internet only, no wake loop.
        proven()
        me.edit(commit = true) { putBoolean("textBackup", false) }
        runBlocking { queueText(me, outbox, 'C', c.encode(), t0) }
        assertNull(flush(t0 + 10 * min))
        assertEquals(1, outbox.rows.size)
    }

    @Test fun anSosRepeatOverTheHalfHourLimitWaitsButIsNeverDroppedAndWakesWhenThereIsRoom() {
        me.edit(commit = true) { putString("smsRecent", List(Outbox.HALF_HOUR_REPEATS) { t0 - 10 * min }.joinToString(",")) }
        runBlocking { queueText(me, outbox, 'S', "s=AAAAAAAA " + c.encode(), t0, relayFirst = true) }
        val sent = mutableListOf<Outgoing>()
        assertEquals(t0 + 20 * min, flush(t0, out = sent)) // the oldest of the 20 is 30 min old then
        assertTrue(sent.isEmpty())
        assertEquals(1, outbox.rows.size) // still queued
        flush(t0 + 20 * min, out = sent)
        assertEquals(listOf("S"), sent.map { it.type })
    }

    @Test fun pastTheDailyLimitRepeatsStayQueuedForTheInternet() {
        runBlocking { queueText(me, outbox, 'S', "s=AAAAAAAA " + c.encode(), t0, relayFirst = true) }
        val sent = mutableListOf<Outgoing>()
        flush(t0, today = Outbox.REPEATS_STOP_AT, out = sent)
        assertTrue(sent.isEmpty())
        assertEquals(1, outbox.rows.size) // never dropped: the relay still carries it
    }

    @Test fun repeatsKeepTheirCadenceAndEachNewOneReplacesOnlyAnUnsentOlderOne() = runBlocking {
        Sos.arm(me, t0)
        assertTrue(Sos.fireIfDue(me, outbox, t0 + 5 * sec, c))
        val start = t0 + 5 * sec
        var updates = 0
        var t = start + 15 * sec
        while (t <= start + 60 * min) { // the service's 15 s loop, with nothing ever sent
            if (Sos.update(me, outbox, t, c)) updates++
            assertEquals(1, outbox.rows.size) // the newest update replaces an unsent older one: never a pile, never none
            t += 15 * sec
        }
        assertEquals(10, updates) // 2, 4, 6, 8, 10, 20, 30, 40, 50, 60 minutes
        assertFalse(outbox.rows.values.single().relayFirst) // the first text never got out, so this one goes as a first text
    }

    // ---- SOS countdown cut by a restart ----

    @Test fun aCountdownCutByARestartStartsAgainAndStillSends() = runBlocking {
        Sos.arm(me, t0)
        // Switched off at t0 + 2 s, on again 3 minutes later; the phone has been up 40 s. Sos.step does this first.
        val now = t0 + 3 * min
        assertTrue(Sos.rearmAfterRestart(me, now, 40 * sec))
        assertEquals(now, Sos.armedAt(me))
        assertFalse(Sos.fireIfDue(me, outbox, now + 4 * sec, c)) // a cancel chance
        assertTrue(outbox.rows.isEmpty())
        assertFalse(Sos.rearmAfterRestart(me, now + 4 * sec, 44 * sec)) // once
        assertTrue(Sos.fireIfDue(me, outbox, now + 5 * sec, c)) // nobody cancelled: it goes
        assertTrue(Sos.shown(me))
        assertEquals(listOf('S'), deliver(now + 6 * sec))
        assertTrue(samSees().sos!!.active)
    }

    @Test fun aRestoredCountdownCanBeCancelledOrSentNow() = runBlocking {
        me.edit(commit = true) { putLong("sosArmed", t0) }
        assertTrue(Sos.rearmAfterRestart(me, t0 + 10 * min, 30 * sec))
        Sos.disarm(me)
        assertFalse(Sos.fireIfDue(me, outbox, t0 + 11 * min, c))
        assertTrue(outbox.rows.isEmpty())
        me.edit(commit = true) { putLong("sosArmed", t0) }
        assertTrue(Sos.rearmAfterRestart(me, t0 + 20 * min, 30 * sec))
        assertTrue(Sos.fireIfDue(me, outbox, t0 + 20 * min, c, force = true)) // "Send now"
    }

    @Test fun aCountdownInThisRunOfThePhoneIsLeftAlone() {
        assertFalse(Sos.rearmAfterRestart(me, t0, up0)) // nothing armed: nothing happens
        Sos.arm(me, t0)
        assertFalse(Sos.rearmAfterRestart(me, t0 + 3 * sec, up0))
        assertEquals(t0, Sos.armedAt(me))
    }

    @Test fun aClockResetIntoThePastNeverFiresInstantly() = runBlocking {
        Sos.arm(me, t0)
        val reset = t0 - 400 * 24 * 3600_000L // the clock came up a year early after a flat battery
        assertTrue(Sos.rearmAfterRestart(me, reset, 20 * sec))
        assertFalse(Sos.fireIfDue(me, outbox, reset + sec, c))
        assertTrue(Sos.fireIfDue(me, outbox, reset + 5 * sec, c))
    }

    @Test fun aClockMovedBackMidCountdownNoLongerStallsItForMinutes() = runBlocking {
        Sos.arm(me, t0)
        val now = t0 - 10 * min + 2 * sec // moved back 10 minutes, 2 s into the countdown
        assertFalse(Sos.fireIfDue(me, outbox, now + 5 * sec, c)) // without the restart rule: 10 minutes' wait
        assertTrue(Sos.rearmAfterRestart(me, now, up0))
        assertTrue(Sos.fireIfDue(me, outbox, now + 5 * sec, c))
    }

    @Test fun restoringTouchesOnlyTheCountdownSoDuressStaysHidden() = runBlocking {
        Sos.start(me, outbox, t0 - 30 * min, c)
        Sos.end(me, outbox, t0 - 20 * min, c, duress = true) // hidden duress SOS keeps going
        Sos.arm(me, t0)
        val before = me.map.filterKeys { it != "sosArmed" }.toMap()
        assertTrue(Sos.rearmAfterRestart(me, t0 + min, 10 * sec))
        assertEquals(before, me.map.filterKeys { it != "sosArmed" })
        assertFalse(Sos.shown(me)) // looks ended, as before the restart
        assertTrue(Sos.active(me))
    }

    // ---- Journey timer on elapsed time ----

    private fun resync(now: Long, up: Long, boot: Int = 7) = Trip.resync(me, now, up, boot)
    private fun step(now: Long) = runBlocking { Trip.step(me, outbox, now, c) }

    @Test fun movingTheClockBackDoesNotHoldTheJourneyAlertBack() {
        Journey.start(me, t0, 30 * min, null)
        resync(t0, up0)
        val back = 3600_000L
        resync(t0 + 10 * min - back, up0 + 10 * min) // an hour back, 10 minutes in
        assertEquals(t0 + 30 * min - back, Trip.due(me))
        assertNull(step(t0 + 29 * min - back))
        assertEquals(Trip.REMINDED, step(t0 + 30 * min - back)) // 30 real minutes, not 90
        assertEquals(Trip.TOLD, step(t0 + 35 * min - back))
        assertEquals(listOf('R'), deliver(t0 + 36 * min - back))
    }

    @Test fun movingTheClockForwardDoesNotFireTheJourneyAlertEarly() {
        Journey.start(me, t0, 30 * min, null)
        resync(t0, up0)
        val fwd = 3600_000L
        val now = t0 + 10 * min + fwd
        resync(now, up0 + 10 * min) // what the alarm does first
        assertNull(step(now))
        assertNull(step(t0 + 29 * min + fwd))
        assertEquals(Trip.REMINDED, step(t0 + 30 * min + fwd))
    }

    @Test fun theFiveMinuteGraceAlsoRunsOnRealTime() {
        Journey.start(me, t0, 30 * min, null)
        resync(t0, up0)
        assertEquals(Trip.REMINDED, step(t0 + 30 * min))
        resync(t0 + 31 * min + 3600_000, up0 + 31 * min) // an hour forward during the reminder
        assertNull(step(t0 + 33 * min + 3600_000))
        assertEquals(Trip.TOLD, step(t0 + 35 * min + 3600_000))
    }

    @Test fun afterARestartTheWallClockBecomesTheReference() {
        Journey.start(me, t0, 30 * min, null)
        resync(t0, up0)
        resync(t0 + 10 * min, 30 * sec, boot = 8) // off for a while, on again: nothing to compare with
        assertEquals(t0 + 30 * min, Trip.due(me))
        resync(t0 + 12 * min - 3600_000, 30 * sec + 2 * min, boot = 8) // then the clock goes back an hour
        assertEquals(t0 + 30 * min - 3600_000, Trip.due(me))
    }

    @Test fun smallJitterAndANewJourneyDontShiftAnything() {
        Journey.start(me, t0, 30 * min, null)
        resync(t0, up0)
        resync(t0 + 10 * min + 500, up0 + 10 * min) // half a second of reading jitter
        assertEquals(t0 + 30 * min, Trip.due(me))
        Trip.end(me)
        Journey.start(me, t0 + 20 * min + 3600_000, 30 * min, null) // the clock moved while no journey ran
        resync(t0 + 20 * min + 3600_000, up0 + 20 * min)
        assertEquals(t0 + 50 * min + 3600_000, Trip.due(me))
        resync(t0 + 3600_000 + 21 * min, up0 + 21 * min)
        assertEquals(t0 + 50 * min + 3600_000, Trip.due(me))
    }

    @Test fun noJourneyNoState() {
        resync(t0, up0)
        assertFalse(me.contains("tripClock"))
    }

    // ---- Inactivity with nobody to tell ----

    @Test fun anUnansweredInactivityCheckWithNobodyToTellSaysSo() {
        val zone = java.time.ZoneId.of("Asia/Kolkata")
        val noon = java.time.ZonedDateTime.of(2026, 10, 3, 14, 0, 0, 0, zone).toInstant().toEpochMilli() // 7 h after 07:00
        me.edit(commit = true) {
            putBoolean("inactive", true)
            putLong("inactiveSince", noon - 7 * 3600_000L)
        }
        People.circles(me).forEach { People.setShare(me, it.id, it.share and People.ALERTS.inv()) }
        assertEquals(Inactive.ASKED, runBlocking { Inactive.step(me, outbox, noon, c, zone) })
        assertEquals(Inactive.NOBODY, runBlocking { Inactive.step(me, outbox, noon + 5 * min, c, zone) })
        assertTrue(outbox.rows.isEmpty())
        assertEquals(0L, Inactive.askedAt(me))
        val events = runBlocking { Watch.due(me, outbox, noon + 5 * min, c, zone) }
        assertFalse(Watch.Event.INACTIVE_NOBODY in events) // once
    }

    @Test fun anUnansweredInactivityCheckStillTellsWhoGetsIt() {
        val zone = java.time.ZoneId.of("Asia/Kolkata")
        val noon = java.time.ZonedDateTime.of(2026, 10, 3, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        me.edit(commit = true) {
            putBoolean("inactive", true)
            putLong("inactiveSince", noon - 7 * 3600_000L)
            putLong("inactiveAsk", noon)
        }
        val events = runBlocking { Watch.due(me, outbox, noon + 5 * min, c, zone) }
        assertFalse(Watch.Event.INACTIVE_NOBODY in events)
        assertEquals(listOf('Z'), deliver(noon + 6 * min))
    }

    @Test fun anAskWaitingUsesTheAlarmClock() {
        assertFalse(Watch.asking(me))
        me.edit(commit = true) { putLong("nightAsk", t0) }
        assertTrue(Watch.asking(me))
    }
}
