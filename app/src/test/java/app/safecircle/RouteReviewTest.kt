package app.safecircle

import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** The hidden settings, the switches that got a PIN, and the bug hunt of 2026-12-23. */
class RouteReviewTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun at(h: Int, m: Int = 0) = LocalDateTime.of(2026, 9, 21, h, m).atZone(zone).toInstant().toEpochMilli()
    private val hour = 3600_000L
    private val now = at(14)
    private val me = FakePrefs()
    private val outbox = FakeOutbox()
    private val c = CheckIn(70, 28.6, 77.2, 12, now / 1000)

    private fun pair(): PersonPrefs {
        val them = FakePrefs()
        val theirs = Pairing.ownCode(them, "9000000001", "Alex")
        val p = People.add(me, "family")
        val mine = Pairing.ownCode(p, "9000000002", "Avery")
        Pairing.complete(p, mine, theirs.encode())
        Pairing.confirm(p)
        return p
    }

    // ---- Hidden settings ----

    @Test fun bothPinsOpenTheHiddenSettingsAndOnlyTheDuressOneTells() {
        me.edit(commit = true) { putString("pins", Pins.create("1234", "9876").encode()) }
        assertFalse(Covert.unlocks(me, "12", now, 1)) // not a PIN: doesn't count as a try
        assertEquals(0, me.getInt("pinFails", 0))
        assertFalse(Covert.unlocks(me, "1111", now, 1))
        assertEquals(1, me.getInt("pinFails", 0))
        assertTrue(Covert.unlocks(me, "1234", now, 1))
        assertFalse(me.getBoolean(Covert.NOTE_KEY, false))
        assertTrue(Covert.unlocks(me, "9876", now, 1))
        assertTrue(me.getBoolean(Covert.NOTE_KEY, false))
        repeat(5) { assertFalse(Covert.unlocks(me, "1111", now, 1)) }
        assertFalse("locked, even with the right PIN", Covert.unlocks(me, "1234", now, 2))
    }

    @Test fun digitsAreMaskedWordsAreNot() {
        assertTrue(SettingsSearch.digits("1"))
        assertFalse(SettingsSearch.digits(""))
        assertFalse(SettingsSearch.digits("sos 1"))
        assertFalse(SettingsSearch.digits("१२३४")) // the PIN pad's own digits only
    }

    // ---- Switches that got a PIN ----

    @Test fun liveViewTurnedOffWithTheDuressPinLooksOffAndKeepsGoing() {
        val p = pair()
        People.setShare(me, "family", People.CHECKINS or People.LIVE or People.ROUTE)
        assertEquals(Live.Share.YES, Live.share(p, now))
        Covert.set(me, "liveShare", false, duress = true)
        assertEquals(Live.Share.YES, Live.share(p, now))
        assertTrue(Route.shares(p, now))
        assertEquals(Live.Share.OFF, Live.share(p, now, cover = true))
        assertFalse(Route.shown(p, now))
        Covert.set(me, "liveShare", false)
        assertEquals(Live.Share.OFF, Live.share(p, now))
    }

    @Test fun aHiddenBatteryAlertGoesSecretly() = runBlocking {
        pair()
        People.setShare(me, "family", People.CHECKINS or People.ALERTS)
        assertTrue(Covert.alert(me, outbox, "lowBattery", 'B', c.encode(), now))
        assertEquals(listOf("B"), outbox.rows.values.map { it.type })
        outbox.rows.clear()
        Covert.set(me, "lowBattery", false, duress = true)
        assertTrue(LowBattery.check(me, 5, now)) // still on
        assertTrue(Covert.alert(me, outbox, "lowBattery", 'B', c.encode(), now))
        assertEquals(listOf("J"), outbox.rows.values.map { it.type })
    }

    // ---- Your own route after a duress pause ----

    @Test fun aDuressPauseLeavesTheSameHoleInYourRouteAsARealOne() = runBlocking {
        pair()
        Pause.start(me, outbox, now, now + hour, duress = true, c)
        assertTrue(Pause.hidden(me, now + 1).any { now + 5 in it })
        assertFalse(Pause.hidden(me, now + 1).any { now - 1 in it })
        assertTrue(Pause.expireIfDue(me, now + hour + 5))
        val after = Pause.hidden(me, now + 2 * hour)
        assertEquals(listOf(now..now + hour), after)
        Pause.start(me, outbox, now + 3 * hour, now + 4 * hour, duress = true, c)
        Pause.resume(me, outbox, now + 3 * hour + 60_000, c)
        assertEquals(listOf(now..now + hour, now + 3 * hour..now + 3 * hour + 60_000), Pause.hidden(me, now + 5 * hour))
        Covert.reveal(me) // the real PIN brings it back
        assertTrue(Pause.hidden(me, now + 5 * hour).isEmpty())
    }

    @Test fun aRealPauseLeavesTheVerySameNotes() = runBlocking {
        val notes = listOf(true, false).map { duress ->
            val p = FakePrefs()
            Pause.start(p, FakeOutbox(), now, now + hour, duress, c)
            Pause.expireIfDue(p, now + hour + 5)
            p.map.toMap()
        }
        assertEquals(notes[0], notes[1])
        assertTrue(notes[0].isNotEmpty())
    }

    // ---- The bug hunt ----

    @Test fun theHoursOfAPauseDontCountAsLyingStill() = runBlocking {
        pair()
        me.edit(commit = true) { putBoolean("inactive", true).putInt("inactiveHours", 3).putLong("inactiveSince", now) }
        Pause.start(me, outbox, now, now + 4 * hour, duress = false, c)
        val end = now + 4 * hour // nothing ran in between: no fix, no alarm
        Watch.due(me, outbox, end, c, zone)
        assertEquals(0L, Inactive.askedAt(me))
        assertEquals(end, me.getLong("inactiveSince", 0))
    }

    @Test fun afterADuressPauseTheOldCountStillReachesTheCircleUnseen() = runBlocking {
        pair()
        People.setShare(me, "family", People.CHECKINS or People.ALERTS)
        me.edit(commit = true) { putBoolean("inactive", true).putInt("inactiveHours", 3).putLong("inactiveSince", now) }
        Pause.start(me, outbox, now, now + hour, duress = true, c)
        Watch.due(me, outbox, now + hour, c, zone)
        assertEquals(now + 3 * hour, Inactive.nextAt(me, now + hour, zone))
        outbox.rows.clear()
        assertFalse(Watch.Event.INACTIVE_ASKED in Watch.due(me, outbox, now + 3 * hour, c, zone))
        assertEquals(listOf("J"), outbox.rows.values.map { it.type }) // told, with no question on this phone
        assertTrue(Watch.Event.INACTIVE_ASKED in Watch.due(me, outbox, now + 4 * hour, c, zone)) // and the question when a real pause would bring it
    }

    @Test fun theSosChecklistLosesTheMedicalCardWithEitherPin() {
        pair()
        me.edit(commit = true) { putString("med.blood", "O-") }
        val line = txt(R.string.sos_preview_medical)
        assertTrue(line in SosPreview.of(me).lines)
        Covert.set(me, "medShare", false, duress = true)
        assertFalse(line in SosPreview.of(me).lines)
        assertTrue(Medical.body(me) != null) // it still goes
    }

    @Test fun onlyABatteryLevelThatMattersDoesAnything() {
        assertFalse(LowBattery.matters(me, 50))
        assertTrue(LowBattery.matters(me, 9))
        me.edit(commit = true) { putBoolean("lowBatterySent", true) }
        assertFalse(LowBattery.matters(me, 9))
        assertFalse(LowBattery.matters(me, 12))
        assertTrue(LowBattery.matters(me, 15))
    }

    @Test fun anOldArrivalNeverReplacesANewerOne() {
        val m = { t: Long -> Message('A', "id$t", t, "e=1 b=50") }
        assertTrue(Whereabouts.newest(me, m(100)))
        me.edit(commit = true) { putString("partnerPlace", "1,200,,,SG9tZQ") }
        assertFalse(Whereabouts.newest(me, m(100)))
        assertTrue(Whereabouts.newest(me, m(200)))
    }

    @Test fun aLocationFromAClockThatWasAheadDoesntBlockNewOnes() {
        assertTrue(now + 5 * hour > Retention.ahead(now, now))
        assertFalse(now + 60_000 > Retention.ahead(now, now)) // satellite time and the phone's clock may differ a little
        assertFalse(now + 5 * hour > Retention.ahead(now, now + 5 * hour)) // this phone's clock is behind: its fixes agree with each other
    }

    @Test fun aClockSetBackDoesntPushTheCheckInAway() {
        me.edit(commit = true) { putLong("lastCheckIn", now + 5 * hour) }
        CheckIns.settle(me, now)
        val due = CheckIns.nextAt(me.getLong("lastCheckIn", 0), now)
        CheckIns.settle(me, now + 30 * 60_000)
        assertEquals(due, CheckIns.nextAt(me.getLong("lastCheckIn", 0), now + 30 * 60_000))
    }
}
