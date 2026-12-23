package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

private val IST: ZoneId = ZoneId.of("Asia/Kolkata")
private const val MIN = 60_000L

/** Local time in India on 3 October 2026 (+[day] days). */
private fun at(h: Int, m: Int = 0, day: Int = 0) = ZonedDateTime.of(2026, 10, 3 + day, h, m, 0, 0, IST).toInstant().toEpochMilli()

/** Both phones, paired, with this phone's outbox delivered to Sam through real encryption. */
internal abstract class TwoPhones {
    val phones = paired()
    val me = phones.first
    val sam = phones.second
    val outbox = FakeOutbox()
    val samSeen = FakeSeen()
    val c = CheckIn(80, 28.6, 77.2, 12, at(12) / 1000)

    /** Sends everything queued to Sam; returns the sealed types in order. */
    fun deliver(at: Long): List<Char> = runBlocking {
        val types = outbox.all().map { Messages.open(Pairing.load(sam)!!.recvKey, it.text)!!.type }
        outbox.all().forEach { Inbox.process(sam, samSeen, "+919000000100", it.text, at / 1000) { a, b -> a.takeLast(10) == b.takeLast(10) } }
        outbox.rows.clear()
        types
    }

    fun samSees() = PartnerStatus.load(sam)
}

class NightWindowTest {
    private val w = NightWindow(23, 6)

    @Test fun crossesMidnight() {
        assertEquals(at(23), w.startOf(at(23, 30), IST))
        assertEquals(at(23), w.startOf(at(2, 0, day = 1), IST)) // still last night's window
        assertNull(w.startOf(at(6), IST))
        assertNull(w.startOf(at(22, 59), IST))
        assertNull(w.startOf(at(12), IST))
    }

    @Test fun sameDayWindowAndNoWindow() {
        assertEquals(at(1), NightWindow(1, 5).startOf(at(3), IST))
        assertNull(NightWindow(1, 5).startOf(at(5), IST))
        assertNull(NightWindow(4, 4).startOf(at(4), IST)) // equal hours: no window at all
    }

    @Test fun nextStartAndHour() {
        assertEquals(at(23), w.nextStart(at(22), IST))
        assertEquals(at(23, day = 1), w.nextStart(at(23, 30), IST))
        assertEquals(at(6, day = 1), NightWindow.nextHour(6, at(6), IST)) // exactly 6:00 means the next one
    }

    @Test fun distance() {
        assertEquals(111.2, metres(28.6, 77.2, 28.601, 77.2), 0.5) // 0.001° of latitude
        assertEquals(0.0, metres(28.6, 77.2, 28.6, 77.2), 0.001)
    }
}

internal class NightWatchTest : TwoPhones() {
    private val lat = 28.6
    private val lon = 77.2

    /** A fix [north] metres north of home, taken at [time]. */
    private fun fix(north: Double, time: Long, acc: Float = 15f) = Fix(time = time, lat = lat + north / 111_195.0, lon = lon, accuracy = acc)

    private fun see(f: Fix, now: Long = f.time) = runBlocking { NightWatch.onFix(me, outbox, f, now, IST, c) }

    @Test fun twoFixesAwayInARowAskAndTellSam() {
        assertFalse(see(fix(0.0, at(23, 1)))) // the anchor
        assertFalse(see(fix(400.0, at(23, 6))))
        assertTrue(see(fix(420.0, at(23, 11))))
        assertEquals(at(23, 11), NightWatch.askedAt(me))
        assertEquals(listOf('N'), deliver(at(23, 11)))
        assertEquals(PartnerAlert('N', at(23, 11) / 1000, true), samSees().alert)
        assertFalse(see(fix(500.0, at(23, 16)))) // asked once; waits for the answer
    }

    @Test fun twoAwayFixesSecondsApartDontConfirm() {
        see(fix(0.0, at(23, 1)))
        see(fix(400.0, at(23, 6)))
        assertFalse(see(fix(400.0, at(23, 6) + 30_000))) // the other location source, 30 s later
        assertTrue(see(fix(400.0, at(23, 9))))
    }

    @Test fun oneStrayFixIsForgiven() {
        see(fix(0.0, at(23, 1)))
        see(fix(400.0, at(23, 6)))
        see(fix(10.0, at(23, 11)))
        assertFalse(see(fix(400.0, at(23, 16))))
        assertEquals(0, outbox.rows.size)
    }

    @Test fun accuracyIsAllowedFor() {
        see(fix(0.0, at(23, 1)))
        assertFalse(see(fix(250.0, at(23, 6), acc = 100f))) // 250 - 100 - 15 = 135 m: could still be home
        assertFalse(see(fix(250.0, at(23, 11), acc = 100f)))
        assertEquals(0L, NightWatch.askedAt(me))
        assertTrue(NightWatch.away(fix(0.0, 0), fix(181.0, 0))) // 181 - 15 - 15 = 151 m
        assertFalse(NightWatch.away(fix(0.0, 0), fix(179.0, 0)))
    }

    @Test fun aSharperFixRefinesACoarseAnchor() {
        see(fix(0.0, at(23, 1), acc = 100f)) // coarse first fix
        see(fix(50.0, at(23, 6), acc = 10f)) // sharper, inside the old circle: the new anchor
        see(fix(250.0, at(23, 11), acc = 10f)) // 200 - 20 = 180 m from the new anchor (only 140 from the old)
        assertTrue(see(fix(250.0, at(23, 16), acc = 10f)))
    }

    @Test fun oldFixesAndDaytimeAreIgnored() {
        assertFalse(see(fix(0.0, at(12)), now = at(12)))
        assertFalse(me.contains("nightAnchor"))
        see(fix(0.0, at(23, 1)))
        see(fix(400.0, at(23, 6)))
        assertFalse(see(fix(400.0, at(22, 50)), now = at(23, 11))) // a re-served 20-minute-old fix
        assertEquals(0L, NightWatch.askedAt(me))
    }

    @Test fun eachNightStartsAFreshAnchor() {
        see(fix(0.0, at(23, 1)))
        see(fix(2000.0, at(23, 1, day = 1))) // staying somewhere else tonight
        assertFalse(see(fix(2010.0, at(23, 6, day = 1))))
        assertFalse(see(fix(2020.0, at(23, 11, day = 1))))
    }

    @Test fun offWhenDisabledPausedOrInAnSos() {
        me.edit().putBoolean("nightWatch", false).commit()
        assertFalse(NightWatch.watching(me, at(23, 30), IST))
        me.edit().putBoolean("nightWatch", true).putLong("pauseUntil", at(23, 30) + 60 * MIN).commit()
        assertFalse(NightWatch.watching(me, at(23, 30), IST))
        me.edit().remove("pauseUntil").commit()
        assertTrue(NightWatch.watching(me, at(23, 30), IST))
        runBlocking { Sos.start(me, outbox, at(23, 30), c) }
        assertFalse(NightWatch.watching(me, at(23, 31), IST))
        assertFalse(NightWatch.watching(paired(confirm = false).first, at(23, 30), IST))
    }

    private fun ask() {
        see(fix(0.0, at(23, 1)))
        see(fix(400.0, at(23, 6)))
        see(fix(400.0, at(23, 11)))
        deliver(at(23, 11))
    }

    @Test fun noAnswerInTwoMinutesIsAFullSos() {
        ask()
        assertFalse(runBlocking { NightWatch.escalateIfDue(me, outbox, at(23, 12), c) })
        assertTrue(runBlocking { NightWatch.escalateIfDue(me, outbox, at(23, 13), c) })
        assertTrue(Sos.shown(me))
        assertEquals(0L, NightWatch.askedAt(me))
        assertEquals(listOf('S'), deliver(at(23, 13)))
        assertTrue(samSees().sos!!.active)
        assertFalse(samSees().sos!!.duress)
    }

    @Test fun anAskJustBeforeMorningStillEscalates() {
        see(fix(0.0, at(5, 50, day = 1)))
        see(fix(400.0, at(5, 54, day = 1)))
        assertTrue(see(fix(400.0, at(5, 59, day = 1))))
        assertFalse(see(fix(400.0, at(6, 0, day = 1)))) // window over
        assertTrue(runBlocking { NightWatch.escalateIfDue(me, outbox, at(6, 1, day = 1), c) })
    }

    @Test fun imFineSendsAllClearAndReAnchors() {
        ask()
        assertTrue(runBlocking { NightWatch.fine(me, outbox, at(23, 12), c, duress = false) })
        assertFalse(runBlocking { NightWatch.escalateIfDue(me, outbox, at(23, 20), c) })
        assertEquals(listOf('N'), deliver(at(23, 12)))
        assertFalse(samSees().alert!!.on)
        assertFalse(see(fix(400.0, at(23, 16)))) // the new anchor
        assertFalse(see(fix(410.0, at(23, 21))))
        assertFalse(see(fix(420.0, at(23, 26))))
        assertFalse(Sos.active(me))
    }

    @Test fun duressImFineLooksTheSameButSamSeesTrouble() {
        ask()
        runBlocking { NightWatch.fine(me, outbox, at(23, 12), c, duress = false) }
        val real = runBlocking { outbox.all().single() }
        outbox.rows.clear()
        ask()
        runBlocking { NightWatch.fine(me, outbox, at(23, 13), c, duress = true) }
        val fake = runBlocking { outbox.all().single() }
        assertEquals(real.type, fake.type) // same outbox slot: same retry rhythm
        assertEquals(real.text.length, fake.text.length)
        assertFalse(Sos.shown(me))
        assertTrue(Sos.active(me))
        assertEquals(listOf('S'), deliver(at(23, 13)))
        assertTrue(samSees().sos!!.active)
        assertTrue(samSees().sos!!.duress)
        assertFalse(runBlocking { NightWatch.escalateIfDue(me, outbox, at(23, 30), c) })
    }
}

internal class PauseTest : TwoPhones() {
    private val now = at(14)

    private fun pause(duress: Boolean, until: Long = now + 60 * MIN) = runBlocking { Pause.start(me, outbox, now, until, duress, c) }
    private fun checkIn(t: Long) = runBlocking { CheckIns.queue(me, outbox, t, c) }

    @Test fun realAndDuressPauseLookTheSame() {
        pause(duress = false)
        val real = runBlocking { outbox.all().single() }
        deliver(now)
        assertEquals(PartnerPause((now + 60 * MIN) / 1000, false, now / 1000), samSees().pause)
        val other = paired()
        val fakeOutbox = FakeOutbox()
        runBlocking { Pause.start(other.first, fakeOutbox, now, now + 60 * MIN, true, c) }
        val fake = runBlocking { fakeOutbox.all().single() }
        assertEquals(real.type, fake.type)
        assertEquals(real.text.length, fake.text.length)
        assertEquals(other.first.map.filterKeys { it.startsWith("pause") }.keys, me.map.filterKeys { it.startsWith("pause") }.keys)
    }

    @Test fun samSeesTheDuressPause() {
        pause(duress = true)
        deliver(now)
        assertTrue(samSees().pause!!.duress)
        assertTrue(samSees().pause!!.paused(now / 1000 + 30 * 60))
    }

    @Test fun noCheckInsWhilePausedThenBackToNormal() {
        pause(duress = false)
        outbox.rows.clear()
        assertFalse(checkIn(now + 30 * MIN))
        assertFalse(Pause.expireIfDue(me, now + 30 * MIN))
        assertTrue(Pause.expireIfDue(me, now + 60 * MIN))
        assertTrue(checkIn(now + 60 * MIN))
        assertEquals(0, outbox.rows.values.count { it.type == "P" }) // running out sends nothing; Sam knows the end time
    }

    @Test fun duressPauseKeepsCheckInsGoing() { // duress-R: always, there is no setting any more
        pause(duress = true)
        assertTrue(checkIn(now + 30 * MIN))
        assertTrue(Pause.active(me, now + 31 * MIN)) // still looks paused
        assertFalse(Pause.silent(me, now + 31 * MIN))
        val other = paired().first
        runBlocking { Pause.start(other, FakeOutbox(), now, now + 60 * MIN, false, c) }
        assertTrue(Pause.silent(other, now + 30 * MIN)) // the real PIN really pauses
    }

    @Test fun resumeTellsSam() {
        assertFalse(runBlocking { Pause.resume(me, outbox, now, c) }) // not paused
        pause(duress = false)
        deliver(now)
        assertTrue(runBlocking { Pause.resume(me, outbox, now + 10 * MIN, c) })
        assertFalse(Pause.active(me, now + 10 * MIN))
        assertEquals(listOf('P'), deliver(now + 10 * MIN))
        assertFalse(samSees().pause!!.paused(now / 1000 + 11 * 60))
    }

    private fun hiddenSos() = runBlocking {
        Sos.arm(me, now - 10 * MIN)
        Sos.fireIfDue(me, outbox, now - 10 * MIN, c, force = true)
        Sos.end(me, outbox, now - 5 * MIN, c, duress = true)
        deliver(now - 5 * MIN)
    }

    @Test fun realPinAtPauseEndsAHiddenDuressSos() {
        hiddenSos()
        pause(duress = false)
        assertFalse(Sos.active(me))
        assertEquals(listOf('E', 'P'), deliver(now))
        assertFalse(samSees().sos!!.active)
    }

    @Test fun duressPinAtPauseKeepsTheHiddenSos() {
        hiddenSos()
        pause(duress = true)
        assertTrue(Sos.active(me))
        assertEquals(listOf('P'), deliver(now))
        assertTrue(samSees().sos!!.active)
    }

    @Test fun clockMovedFarBackEndsThePause() {
        pause(duress = false, until = now + 8 * 3600_000L)
        assertTrue(Pause.active(me, now))
        assertFalse(Pause.active(me, now - 20 * 3600_000L))
    }
}

internal class MissedTest : TwoPhones() {
    private val night = { t: Long -> NightWindow(23, 6).startOf(t, IST) != null }

    @Test fun seventyFiveMinutesByDay() {
        assertEquals(at(13, 15), Missed.dueAt(at(12), night))
        assertFalse(Missed.overdue(at(12), at(13, 14), night))
        assertTrue(Missed.overdue(at(12), at(13, 15), night))
    }

    @Test fun threeHoursAtNight() {
        assertEquals(at(4, day = 1), Missed.dueAt(at(1, day = 1), night))
        assertEquals(at(1, day = 1), Missed.dueAt(at(22), night)) // 23:15 is already night: waits for 3 h
        assertEquals(at(6, day = 1), Missed.dueAt(at(4, 30, day = 1), night)) // morning comes before 3 h
        assertFalse(Missed.overdue(0, at(12), night)) // never heard: nothing to miss
    }

    private fun samHears(t: Long, type: Char = 'C', body: String = "b=50") {
        Pairing.load(me)!!.let { outbox.rows["x$t"] = Outgoing("x$t", "9000000200", Messages.seal(it.sendKey, type, body, t / 1000), t) }
        deliver(t)
    }

    @Test fun oneAlertPerSilence() {
        samHears(at(12))
        assertFalse(Missed.check(sam, at(13), IST))
        assertTrue(Missed.check(sam, at(13, 15), IST))
        assertFalse(Missed.check(sam, at(13, 30), IST))
        assertNull(Missed.nextAt(sam, IST))
        samHears(at(13, 40))
        assertEquals(at(14, 55), Missed.nextAt(sam, IST))
        assertTrue(Missed.check(sam, at(14, 55), IST))
    }

    @Test fun aPauseCountsAsHeardUntilItEnds() {
        samHears(at(12), 'P', "u=${at(16) / 1000} b=50")
        assertFalse(Missed.check(sam, at(15), IST))
        assertEquals(at(17, 15), Missed.nextAt(sam, IST))
        assertTrue(Missed.check(sam, at(17, 15), IST))
    }

    @Test fun noAlertDuringAnSosOrWhenSwitchedOff() {
        samHears(at(12), 'S', "s=SOSAAAAA b=50")
        assertFalse(Missed.check(sam, at(14), IST))
        val (_, other) = paired()
        other.edit().putBoolean("missedAlerts", false).putLong("partnerHeard", at(12) / 1000).commit()
        assertFalse(Missed.check(other, at(14), IST))
        assertNull(Missed.nextAt(other, IST))
    }
}

internal class TripTest : TwoPhones() {
    private val now = at(20)
    private fun step(t: Long) = runBlocking { Trip.step(me, outbox, t, c) }

    @Test fun remindsThenTellsSamFiveMinutesLater() {
        Trip.start(me, now, 30 * MIN)
        assertEquals(now + 30 * MIN, Trip.nextAt(me))
        assertNull(step(now + 29 * MIN))
        assertEquals(Trip.REMINDED, step(now + 30 * MIN))
        assertEquals(0, outbox.rows.size) // the reminder is only on this phone
        assertNull(step(now + 34 * MIN))
        assertEquals(Trip.TOLD, step(now + 35 * MIN))
        assertNull(Trip.nextAt(me))
        assertEquals(listOf('R'), deliver(now + 35 * MIN))
        assertTrue(samSees().alert!!.on)
    }

    @Test fun backInTimeSendsNothing() {
        Trip.start(me, now, 30 * MIN)
        step(now + 30 * MIN)
        assertFalse(runBlocking { Trip.back(me, outbox, now + 31 * MIN, c) })
        assertEquals(0L, Trip.due(me))
        assertNull(step(now + 40 * MIN))
        assertEquals(0, outbox.rows.size)
    }

    @Test fun backAfterSamWasToldClearsIt() {
        Trip.start(me, now, 30 * MIN)
        step(now + 30 * MIN)
        step(now + 35 * MIN)
        deliver(now + 35 * MIN)
        assertTrue(runBlocking { Trip.back(me, outbox, now + 50 * MIN, c) })
        assertEquals(listOf('R'), deliver(now + 50 * MIN))
        assertFalse(samSees().alert!!.on)
    }

    @Test fun duressBackStartsAHiddenSosInTheSameSlot() {
        Trip.start(me, now, 30 * MIN)
        step(now + 30 * MIN)
        step(now + 35 * MIN)
        deliver(now + 35 * MIN)
        runBlocking { Trip.back(me, outbox, now + 50 * MIN, c, duress = true) }
        assertEquals("R", runBlocking { outbox.all().single() }.type)
        assertFalse(Sos.shown(me))
        assertEquals(listOf('S'), deliver(now + 50 * MIN))
        assertTrue(samSees().sos!!.duress)
    }
}

class OneOffAlertTest {
    private val prefs = FakePrefs()
    private val now = at(12)

    @Test fun lowBatteryOnceUntilRecharged() {
        assertFalse(LowBattery.check(prefs, 11, now))
        assertTrue(LowBattery.check(prefs, 10, now))
        assertFalse(LowBattery.check(prefs, 9, now))
        assertFalse(LowBattery.check(prefs, 14, now)) // not enough to re-arm
        assertFalse(LowBattery.check(prefs, 10, now))
        assertFalse(LowBattery.check(prefs, 15, now)) // re-armed
        assertTrue(LowBattery.check(prefs, 8, now))
    }

    @Test fun lowBatteryRespectsSwitchAndPause() {
        prefs.edit().putBoolean("lowBattery", false).commit()
        assertFalse(LowBattery.check(prefs, 5, now))
        prefs.edit().remove("lowBattery").putLong("pauseUntil", now + 10 * MIN).commit()
        assertFalse(LowBattery.check(prefs, 5, now))
        assertTrue(LowBattery.check(prefs, 5, now + 10 * MIN))
    }

    @Test fun locationOffOncePerSwitchOff() {
        assertFalse(LocationOff.check(prefs, true, now))
        assertTrue(LocationOff.check(prefs, false, now))
        assertFalse(LocationOff.check(prefs, false, now))
        assertFalse(LocationOff.check(prefs, true, now))
        assertTrue(LocationOff.check(prefs, false, now))
        prefs.edit().putBoolean("locationOff", false).commit()
        LocationOff.check(prefs, true, now)
        assertFalse(LocationOff.check(prefs, false, now))
    }
}

internal class WatchTimingTest : TwoPhones() {
    @Test fun oneAlarmForTheEarliestThing() {
        val now = at(12)
        assertEquals(at(23), Watch.nextAt(me, now, IST)) // night watch start
        Trip.start(me, now, 30 * MIN)
        assertEquals(now + 30 * MIN, Watch.nextAt(me, now, IST))
        me.edit().putLong("pauseUntil", now + 10 * MIN).commit()
        assertEquals(now + 10 * MIN, Watch.nextAt(me, now, IST))
        me.edit().putLong("nightAsk", now).commit()
        assertEquals(now + 2 * MIN, Watch.nextAt(me, now, IST))
        assertNull(Watch.nextAt(FakePrefs(), now, IST)) // not paired, nothing planned
    }

    @Test fun dueDoesEverythingThatsDue() = runBlocking {
        val now = at(12)
        Trip.start(me, now - 40 * MIN, 30 * MIN)
        me.edit().putInt("tripStage", Trip.REMINDED).putLong("pauseUntil", now - MIN).commit()
        val events = Watch.due(me, outbox, now, c, IST)
        assertEquals(setOf(Watch.Event.RESUMED, Watch.Event.TRIP_TOLD), events)
        assertEquals(listOf('R'), deliver(now))
    }
}

class M6MessageTest {
    @Test fun everyAlertIsUrgentExceptRoutineOnes() {
        "SEPNRLB".forEach { assertTrue("$it", Outbox.urgent(it.toString())) }
        listOf("C", "H", "T").forEach { assertFalse(it, Outbox.urgent(it)) }
    }

    @Test fun worstCasePauseFitsOneText() {
        val worst = "u=9999999999 d=1 " + CheckIn(100, -89.99999, -179.99999, 99999, 9_999_999_999).encode()
        assertEquals(159, Messages.seal(ByteArray(32), 'P', worst).length)
    }

    @Test fun newestPauseAndAlertWin() {
        val p = PartnerPause.apply(null, Message('P', "MSGID000", 200, "u=900 d=1 b=50"))
        assertEquals(PartnerPause(900, true, 200), p)
        assertEquals(p, PartnerPause.apply(p, Message('P', "MSGID001", 100, "u=0 b=50"))) // late older text
        assertEquals(p, PartnerPause.apply(p, Message('P', "MSGID001", 300, "b=50"))) // no u: ignored
        assertEquals(p, PartnerPause.decode(p!!.encode()))
        val a = PartnerAlert.apply(null, Message('N', "MSGID000", 200, "m=1 b=50"))
        assertEquals(PartnerAlert('N', 200, true), a)
        assertEquals(a, PartnerAlert.apply(a, Message('N', "MSGID001", 300, "m=2 b=50"))) // nonsense flag
        assertEquals(PartnerAlert('B', 300, true), PartnerAlert.apply(a, Message('B', "MSGID001", 300, "b=10")))
        assertEquals(a, PartnerAlert.decode(a!!.encode()))
    }

    @Test fun everyTypeCountsAsACheckIn() {
        val s = PartnerStatus().apply(Message('P', "MSGID000", 100, "u=900 b=42 p=28.6,77.2,10,90"))
        assertEquals(42, s.checkIn!!.battery)
        assertEquals(100, s.checkInTime)
    }
}
