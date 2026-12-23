package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

private val IST: ZoneId = ZoneId.of("Asia/Kolkata")
private fun at(h: Int) = ZonedDateTime.of(2026, 10, 3, h, 0, 0, 0, IST).toInstant().toEpochMilli()

/** People depth (M15): quick messages, the by text / online mark, "At Home since", distance, pin groups, journey reason. */
internal class M15Test : TwoPhones() {
    private val t = at(12)
    private val nowS = t / 1000
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }
    private val mine get() = People.get(me, "")
    private fun fromSam(type: Char, body: String, time: Long = nowS) = Messages.seal(Pairing.load(sam)!!.sendKey, type, body, time)
    private fun receive(text: String, from: String = "+919000000200", events: FakeEntries? = null, seen: FakeSeen = FakeSeen()) =
        runBlocking { Inbox.process(me, seen, from, text, nowS, events, same) }
    private val samView get() = People.confirmed(me).single()

    // ---- Quick messages ----

    @Test fun everyQuickMessageFitsOneTextAndParsesBack() {
        (1..QuickReply.TEXTS.size).forEach { code ->
            val m = Messages.open(Pairing.load(sam)!!.recvKey, Messages.seal(Pairing.load(me)!!.sendKey, 'G', QuickReply.body(code)))!!
            assertEquals(code, QuickReply.code(m.body))
        }
        assertNull(QuickReply.code("q=0"))
        assertNull(QuickReply.code("q=6")) // a newer app's message: ignored, not guessed
        assertNull(QuickReply.code("b=50"))
    }

    @Test fun aQuickMessageNeverTouchesSosPauseJourneyOrMissedState() {
        // Sam has a running SOS, a pause, a journey alert and an hour-old check-in.
        receive(fromSam('C', CheckIn(50, 28.6, 77.2, 10, nowS - 3600).encode(), nowS - 3600))
        receive(fromSam('S', SosBody.encode("sosid123", false, CheckIn(50)), nowS - 600))
        receive(fromSam('P', "u=${nowS + 3600} b=50", nowS - 500))
        receive(fromSam('R', "o=1 w=1 b=50", nowS - 400))
        val before = PartnerStatus.load(samView)
        val events = FakeEntries()
        QuickReply.TEXTS.indices.forEach { i -> assertEquals(Inbound.APPLIED, receive(fromSam('G', QuickReply.body(i + 1), nowS - 60 + i), events = events)) }
        assertEquals(before, PartnerStatus.load(samView)) // heard, check-in, SOS, pause, alert, shares: all the same
        assertEquals(QuickReply.TEXTS.size to nowS - 60 + 4, QuickReply.last(samView))
        assertEquals("Sam: “I'm home safe”", History.describe(events.rows.values.last(), "Sam").en)
    }

    @Test fun quickMessagesAreRateLimitedPerPerson() = runBlocking {
        assertTrue(QuickReply.send(mine, outbox, 1, t))
        assertFalse(QuickReply.send(mine, outbox, 2, t + 9_999))
        assertTrue(QuickReply.send(mine, outbox, 2, t + 10_000))
        assertTrue(QuickReply.send(mine, outbox, 3, t - 60_000)) // the clock moved back: never stuck
        assertFalse(QuickReply.send(mine, outbox, 9, t + 60_000)) // no such message
        assertEquals(listOf("G", "G", "G"), outbox.rows.values.map { it.type })
    }

    @Test fun quickMessagesGoByTextOnlyWithTextBackupAndNeverJumpTheQueue() = runBlocking {
        assertFalse(Outbox.urgent("G"))
        QuickReply.send(mine, outbox, 4, t)
        me.edit().putBoolean("textBackup", false).commit()
        val sent = mutableListOf<String>()
        Outbox.flush(outbox, t, me) { sent += it.type }
        assertTrue(sent.isEmpty()) // internet only: it waits in the relay
        me.edit().putBoolean("textBackup", true).commit()
        Outbox.flush(outbox, t, me) { sent += it.type }
        assertEquals(listOf("G"), sent)
        // Today's texts used up: like a check-in, it stops going by text.
        outbox.rows.clear()
        QuickReply.send(mine, outbox, 4, t + 20_000)
        sent.clear()
        Outbox.flush(outbox, t + 20_000, me, textsToday = Outbox.QUIET_AT) { sent += it.type }
        assertTrue(sent.isEmpty())
    }

    @Test fun unreachableWithoutInternetOrTextBackup() = runBlocking {
        me.edit().putBoolean("relay", false).putBoolean("textBackup", false).commit()
        assertFalse(QuickReply.reachable(mine))
        assertFalse(QuickReply.send(mine, outbox, 1, t))
        assertTrue(outbox.rows.isEmpty())
    }

    @Test fun theRowShowsTheNewestForAnHour() {
        receive(fromSam('G', "q=4", nowS - 120))
        receive(fromSam('G', "q=1", nowS - 300)) // older, arriving later
        assertEquals("“On my way” 2 min ago", QuickReply.shown(samView, nowS)?.en)
        assertNull(QuickReply.shown(samView, nowS - 120 + QuickReply.SHOW_S + 1))
    }

    @Test fun aRateLimitedOrUnqueuedSendDoesntCountAsSent() = runBlocking {
        val stand = People.get(me, "")
        me.edit().putString("partnerPhone", "").commit() // a test person: nothing can be queued
        assertFalse(QuickReply.send(stand, outbox, 1, t))
        assertFalse(QuickReply.limited(stand, t + 1)) // so the next real try isn't blocked
    }

    @Test fun onlyTheNewestFreshOnePostsAndABurstStaysSilent() {
        val m = Message('G', "abcdefgh", nowS - 60, "q=1")
        assertEquals(QuickReply.Post.ALERT, QuickReply.post(m, m.time, t, lastNoted = 0))
        assertEquals(QuickReply.Post.SILENT, QuickReply.post(m, m.time, t, lastNoted = t - 5_000)) // the words update, no second ring
        assertEquals(QuickReply.Post.NONE, QuickReply.post(m, m.time + 20, t, 0)) // an older one that took the long way
        assertEquals(QuickReply.Post.NONE, QuickReply.post(Message('G', "abcdefgh", nowS - QuickReply.FRESH_S - 1, "q=1"), nowS - QuickReply.FRESH_S - 1, t, 0))
        assertEquals(listOf(QuickReply.OK, QuickReply.CALL_ME), QuickReply.answers(QuickReply.ASK))
        assertTrue(QuickReply.answers(5).isEmpty()) // "I'm home safe" needs no "I'm OK" back
    }

    @Test fun aSenderWithAFastClockStillShowsAsJustNow() {
        receive(fromSam('G', "q=4", nowS + 300))
        assertEquals("“On my way” just now", QuickReply.shown(samView, nowS)?.en)
    }

    @Test fun quickMessagesKeepToTheirOwnShareOfTheTextLimitsAndGoStale() = runBlocking {
        val sent = mutableListOf<String>()
        QuickReply.send(mine, outbox, 4, t)
        Outbox.flush(outbox, t, me, textsToday = QuickReply.TEXTS_TODAY) { sent += it.type }
        assertTrue(sent.isEmpty()) // 30 texts today already: SOS repeats and hidden updates keep the rest
        me.edit().putString("smsRecent", (1..QuickReply.TEXTS_HALF_HOUR).joinToString(",") { "${t - it * 1000}" }).commit()
        Outbox.flush(outbox, t, me) { sent += it.type }
        assertTrue(sent.isEmpty()) // 10 in the last half hour
        Outbox.flush(outbox, t + QuickReply.FRESH_S * 1000 + 1, me) { sent += it.type }
        assertTrue(sent.isEmpty())
        assertTrue(outbox.rows.isEmpty()) // half an hour late means nothing: dropped
    }

    @Test fun theCheckInButtonLooksTheSameWithAHiddenDuressSos() {
        val s = { sos: Boolean, paused: Boolean, last: Long -> CheckInButton.state(true, sos, paused, last, t) }
        assertEquals(CheckInButton.State.READY, s(false, false, t - 3_600_000))
        assertEquals(CheckInButton.State.HIDDEN, s(true, false, 0)) // your SOS is showing
        assertEquals(CheckInButton.State.PAUSED, s(false, true, 0))
        assertEquals(CheckInButton.State.JUST_SENT, s(false, false, t - 30_000))
        assertEquals(CheckInButton.State.READY, s(false, false, t + 3_600_000)) // a clock moved back
        assertEquals(CheckInButton.State.HIDDEN, CheckInButton.state(false, false, false, 0, t)) // nobody gets check-ins
        // A hidden duress SOS isn't "shown", so the rule gets exactly what it gets without one.
        val (me2, _) = paired()
        runBlocking { Sos.startHidden(me2, FakeOutbox(), t, c, row = null) }
        assertFalse(Sos.shown(me2))
    }

    // ---- By text / online ----

    @Test fun theMarkFollowsTheNewestMessage() {
        receive(fromSam('C', "b=50", nowS - 100), from = "relay")
        assertEquals(Via.NET, Via.of(samView))
        receive(fromSam('C', "b=50", nowS - 200)) // an older text that took the long way
        assertEquals(Via.NET, Via.of(samView))
        receive(fromSam('C', "b=50", nowS - 50))
        assertEquals(Via.TEXT, Via.of(samView))
        receive(fromSam('W', "n=1", nowS)) // a wake-up nudge is not them
        assertEquals(Via.TEXT, Via.of(samView))
        assertEquals("by text", txt(Via.word(Via.of(samView))!!).en)
    }

    // ---- Where ----

    private fun arrive(inside: Int, time: Long, lat: Double = 28.6, lon: Double = 77.2) =
        receive(fromSam('A', "e=$inside n=${Places.nameField("Home")} " + CheckIn(60, lat, lon, 10, time).encode(), time))

    private fun place(s: PartnerStatus = PartnerStatus.load(samView), newest: Whereabouts.Spot? = null) = Whereabouts.place(samView, s, newest)

    @Test fun atHomeSinceTheirArrivalUntilSomethingNewerSaysOtherwise() {
        arrive(1, nowS - 3600)
        assertEquals("At Home · 1 h", Whereabouts.line(place()!!, t).en) // M21: how long, not since when
        assertEquals("Home", place(newest = Whereabouts.Spot(28.6040, 77.2, 20, nowS))!!.name) // ~450 m: still inside the biggest place
        assertNull(place(newest = Whereabouts.Spot(28.6100, 77.2, 20, nowS))) // ~1.1 km away since
        assertNotNull(place(newest = Whereabouts.Spot(28.6100, 77.2, 20, nowS - 7200))) // that spot is older than the arrival
        arrive(0, nowS - 60)
        assertNull(place())
        arrive(1, nowS - 120) // older than "left": ignored
        assertNull(place())
    }

    @Test fun onlyPlaceTextsMoveIt() {
        arrive(1, nowS - 3600)
        val before = samView.getString("partnerPlace", null)
        receive(fromSam('C', CheckIn(60, 28.7, 77.2, 10, nowS).encode(), nowS - 10))
        receive(fromSam('G', "q=5", nowS - 9))
        receive(fromSam('A', "e=2 n=${Places.nameField("Work")} b=50", nowS - 8)) // not a side
        assertEquals(before, samView.getString("partnerPlace", null))
    }

    @Test fun aRoutePointWithoutAccuracyAndAnArrivalWithoutASpot() {
        arrive(1, nowS - 3600)
        val north = { m: Double -> Whereabouts.Spot(28.6 + m / 111_320.0, 77.2, -1, nowS) }
        assertNotNull(place(newest = north(990.0)))
        assertNull(place(newest = north(1010.0)))
        receive(fromSam('A', "e=1 n=${Places.nameField("Home")} b=50", nowS - 60)) // no location in it
        assertEquals("Home", place(newest = north(5000.0))!!.name) // nothing to compare with: still at Home
    }

    @Test fun aPauseOrNoPlaceSharingHidesIt() {
        arrive(1, nowS - 3600)
        receive(fromSam('P', "u=${nowS + 3600} b=50", nowS - 60))
        assertNull(place()) // their phone sends no place texts while paused
        assertNotNull(place(PartnerStatus.load(samView).copy(pause = null)))
        assertNull(place(PartnerStatus.load(samView).copy(pause = null, shares = People.CHECKINS)))
    }

    @Test fun longStaysReadInHoursThenDays() {
        arrive(1, nowS - 26 * 3600)
        assertEquals("At Home · 26 h", Whereabouts.line(place()!!, t).en)
        arrive(1, nowS - 10 * 60) // a newer arrival
        assertEquals("At Home · 10 min", Whereabouts.line(place()!!, t).en)
        assertEquals("At Home · 2 days", Whereabouts.line(Whereabouts.At("Home", nowS - 50 * 3600), t).en)
        assertEquals("At a saved place · 1 min", Whereabouts.line(Whereabouts.At("", nowS), t).en)
    }

    @Test fun distanceIsRoundedForReading() {
        assertEquals("50 m from you", Whereabouts.distance(3.0).en)
        assertEquals("350 m from you", Whereabouts.distance(362.0).en)
        assertEquals("2.1 km from you", Whereabouts.distance(2_140.0).en)
        assertEquals("14 km from you", Whereabouts.distance(13_600.0).en)
    }

    // ---- Pin groups ----

    @Test fun nearPinsGroupAroundTheFirst() {
        val g = PinGroups.of(listOf(0f to 0f, 30f to 0f, 200f to 200f, 0f to 39f, 60f to 0f), near = 40f)
        assertEquals(listOf(listOf(0, 1, 3), listOf(2), listOf(4)), g) // 60 px from the first: its own pin
        assertEquals(listOf(listOf(0), listOf(1)), PinGroups.of(listOf(0f to 0f, 40f to 0f), 40f))
        assertTrue(PinGroups.of(emptyList(), 40f).isEmpty())
    }

    // ---- Journey reason ----

    @Test fun theReasonTravelsWithAJourneyAlertAndFitsTheWorstCase() = runBlocking {
        Journey.start(me, t, 10 * 60_000L, null, reason = 2)
        Trip.step(me, outbox, t + 10 * 60_000L, c)
        Trip.step(me, outbox, t + 15 * 60_000L, c)
        assertEquals("o=1 y=2", Messages.open(Pairing.load(sam)!!.recvKey, outbox.rows.values.single().text)!!.body.substringBefore(" b="))
        deliver(t + 15 * 60_000L)
        assertEquals(2, samSees().alert!!.reason)
        assertEquals("in a cab", txt(JourneyReason.words(samSees().alert!!.reason)!!).en)
        // The longest an R can be: stopped, a reason, a full check-in.
        val worst = "o=1 w=2 y=4 " + CheckIn(100, -89.99999, -179.99999, 99_999, 9_999_999_999).encode()
        Messages.seal(Pairing.load(me)!!.sendKey, 'R', worst) // throws if it doesn't fit
        Trip.end(me)
        assertEquals(0, JourneyReason.of(me))
    }

    @Test fun oldAndOddReasonsAreSafe() {
        assertEquals(PartnerAlert('R', 5, true, 1, 0), PartnerAlert.decode("R,5,true,1")) // saved by an M14 app
        assertEquals(3, PartnerAlert.decode(PartnerAlert('R', 5, true, 0, 3).encode())!!.reason)
        assertEquals(0, PartnerAlert.apply(null, Message('R', "abcdefgh", 5, "o=1 y=9 b=50"))!!.reason) // unknown: no words
        assertEquals(0, PartnerAlert.apply(null, Message('R', "abcdefgh", 5, "o=0 y=2 b=50"))!!.reason) // only while it's an alert
    }
}
