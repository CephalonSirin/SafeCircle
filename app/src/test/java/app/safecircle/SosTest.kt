package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SosScheduleTest {
    private val start = 1_759_450_000_000L
    private val min = 60_000L

    @Test fun everyTwoMinutesForTenThenEveryTen() {
        assertEquals(start + 2 * min, Sos.nextAt(start, start))
        assertEquals(start + 4 * min, Sos.nextAt(start, start + 2 * min + 5_000)) // a late send doesn't push the slots back
        assertEquals(start + 10 * min, Sos.nextAt(start, start + 8 * min))
        assertEquals(start + 20 * min, Sos.nextAt(start, start + 10 * min))
        assertEquals(start + 70 * min, Sos.nextAt(start, start + 65 * min))
        assertEquals(start + 180 * min, Sos.nextAt(start, start + 170 * min))
        assertEquals(start + 210 * min, Sos.nextAt(start, start + 180 * min))
    }

    @Test fun elevenTextsInTheFirstHourThenSixAnHour() {
        // The service checks every 15 s.
        val sent = mutableListOf<Long>()
        var last = 0L
        var t = start
        while (t <= start + 24 * 60 * min) {
            if (Sos.due(start, last, t)) {
                sent += t
                last = t
            }
            t += 15_000
        }
        assertEquals(11, sent.count { it <= start + 60 * min }) // 0,2,4,6,8,10,20,30,40,50,60
        assertEquals(6, sent.count { it > start + 60 * min && it <= start + 120 * min })
        assertEquals(2, sent.count { it > start + 180 * min && it <= start + 240 * min }) // every 30 min after 3 h
        assertTrue(sent.size < 70) // a whole day stays well under a 100 texts/day plan
    }

    @Test fun wakingUpLateSendsOnceNotABurst() {
        val last = start + 10 * min
        assertTrue(Sos.due(start, last, start + 45 * min)) // slept through 20, 30 and 40
        assertFalse(Sos.due(start, start + 45 * min, start + 46 * min)) // next one at 50
    }

    @Test fun notSentYetOrClockMovedBackIsDue() {
        assertTrue(Sos.due(start, 0, start)) // state saved, first text not queued yet
        assertTrue(Sos.due(start, start + 30 * min, start + 5 * min)) // last send "in the future"
    }
}

class PartnerSosTest {
    private fun msg(type: Char, sos: String, time: Long, duress: Boolean = false) =
        Message(type, "MSGID000", time, SosBody.encode(sos, duress, CheckIn(50)))

    private fun PartnerSos?.then(m: Message) = PartnerSos.apply(this, m)

    @Test fun sosStartsActive() {
        val s = null.then(msg('S', "SOSAAAAA", 100))!!
        assertTrue(s.active)
        assertFalse(s.duress)
    }

    @Test fun realEndEndsIt() {
        assertFalse(null.then(msg('S', "SOSAAAAA", 100)).then(msg('E', "SOSAAAAA", 200))!!.active)
    }

    @Test fun oldReplayedEndDoesNotEndANewerSos() {
        val oldEnd = msg('E', "SOSOLD00", 50)
        val s = null.then(msg('S', "SOSAAAAA", 100)).then(oldEnd)!!
        assertEquals("SOSAAAAA", s.id)
        assertTrue(s.active)
    }

    @Test fun endNamingAnotherSosNeverEndsThisOne() {
        val s = null.then(msg('S', "SOSAAAAA", 100)).then(msg('E', "SOSOLD00", 100))!!
        assertEquals("SOSAAAAA", s.id)
        assertTrue(s.active)
    }

    @Test fun duressEndKeepsItActiveAndFlagged() {
        val s = null.then(msg('S', "SOSAAAAA", 100)).then(msg('E', "SOSAAAAA", 200, duress = true))!!
        assertTrue(s.active)
        assertTrue(s.duress)
        assertTrue(s.then(msg('S', "SOSAAAAA", 3800, duress = true))!!.duress) // hourly hidden updates keep it
    }

    @Test fun realPinAfterDuressEndsIt() {
        val s = null.then(msg('S', "SOSAAAAA", 100)).then(msg('E', "SOSAAAAA", 200, duress = true)).then(msg('E', "SOSAAAAA", 300))!!
        assertFalse(s.active)
    }

    @Test fun realEndIsFinal() {
        val ended = null.then(msg('S', "SOSAAAAA", 100)).then(msg('E', "SOSAAAAA", 200))
        assertFalse(ended.then(msg('S', "SOSAAAAA", 150))!!.active) // queued update arriving after the end
        assertFalse(ended.then(msg('S', "SOSAAAAA", 250))!!.active)
        assertFalse(ended.then(msg('E', "SOSAAAAA", 150, duress = true))!!.active)
    }

    @Test fun endCanOvertakeItsSos() {
        assertFalse(null.then(msg('E', "SOSAAAAA", 200)).then(msg('S', "SOSAAAAA", 100))!!.active)
        assertTrue(null.then(msg('E', "SOSAAAAA", 200, duress = true))!!.active) // duress end alone still means trouble
    }

    @Test fun newerSosReplacesOlderAndLateOldTextsAreIgnored() {
        val s = null.then(msg('S', "SOSAAAAA", 100)).then(msg('E', "SOSAAAAA", 200)).then(msg('S', "SOSBBBBB", 300))!!
        assertEquals("SOSBBBBB", s.id)
        assertTrue(s.active)
        assertEquals(s, s.then(msg('S', "SOSAAAAA", 150)))
    }

    @Test fun otherTypesAndBadBodiesLeaveItAlone() {
        val s = null.then(msg('S', "SOSAAAAA", 100))
        assertEquals(s, s.then(Message('C', "MSGID000", 300, "b=50")))
        assertEquals(s, s.then(Message('E', "MSGID000", 300, "b=50"))) // no SOS id
        assertEquals(s, s.then(Message('E', "MSGID000", 300, "s=SOSAAAAA s=SOSAAAAA b=50"))) // ambiguous
    }

    @Test fun savesAndLoads() {
        val s = PartnerSos("SOS-_AA1", 1_759_450_000, active = true, duress = true)
        assertEquals(s, PartnerSos.decode(s.encode()))
        assertNull(PartnerSos.decode("rubbish"))
    }

    @Test fun sosTextsCountAsCheckIns() {
        val st = PartnerStatus().apply(Message('S', "MSGID000", 100, SosBody.encode("SOSAAAAA", false, CheckIn(42, 51.5, -0.1, 9, 90))))
        assertEquals(42, st.checkIn!!.battery)
        assertEquals(100, st.checkInTime)
        assertTrue(st.sos!!.active)
    }

    @Test fun worstCaseSosFitsOneSealedText() {
        val worst = SosBody.encode("SOS-_AA1", true, CheckIn(100, -89.99999, -179.99999, 99999, 9_999_999_999))
        assertEquals(159, Messages.seal(ByteArray(32), 'E', worst).length)
    }
}

class PinLockTest {
    private val now = 1_759_450_000_000L
    private val up = 0L // time since the phone started; these tests move only the wall clock
    private val prefs = FakePrefs().apply { edit().putString("pins", Pins.create("1234", "9876").encode()).commit() }

    @Test fun fiveFreeTriesThenTheWaitDoubles() {
        repeat(4) { assertEquals(PinResult.WRONG, PinLock.check(prefs, "0000", now, up)) }
        assertEquals(0, PinLock.remaining(prefs, now, up))
        assertEquals(PinResult.WRONG, PinLock.check(prefs, "0000", now, up))
        assertEquals(30_000, PinLock.remaining(prefs, now, up))
        assertEquals(PinResult.LOCKED, PinLock.check(prefs, "1234", now + 29_000, up + 29_000)) // even the right PIN waits
        assertEquals(PinResult.WRONG, PinLock.check(prefs, "0000", now + 30_000, up + 30_000))
        assertEquals(60_000, PinLock.remaining(prefs, now + 30_000, up + 30_000))
        assertEquals(PinLock.MAX_WAIT_MS, PinLock.waitMs(40))
    }

    @Test fun duressLeavesExactlyTheSameTraceAsTheRealPin() {
        val other = FakePrefs().apply { map.putAll(prefs.map) }
        repeat(3) {
            PinLock.check(prefs, "0000", now, up)
            PinLock.check(other, "0000", now, up)
        }
        assertEquals(PinResult.NORMAL, PinLock.check(prefs, "1234", now, up))
        assertEquals(PinResult.DURESS, PinLock.check(other, "9876", now, up))
        assertEquals(prefs.map, other.map)
        assertFalse(prefs.map.containsKey("pinFails"))
    }

    @Test fun movingTheClockForwardDoesNotSkipTheWait() {
        repeat(6) { PinLock.check(prefs, "0000", now, 1_000) }
        assertEquals(PinResult.LOCKED, PinLock.check(prefs, "1234", now + 3_600_000, 2_000)) // an hour later on the clock, 1 s really
        assertEquals(PinResult.NORMAL, PinLock.check(prefs, "1234", now, 1_000 + PinLock.waitMs(6)))
    }

    @Test fun afterARestartTheWallClockDecides() {
        repeat(6) { PinLock.check(prefs, "0000", now, 500_000) }
        assertEquals(30_000, PinLock.remaining(prefs, now, 10)) // restarted (time since start went back): wall clock
        assertEquals(0, PinLock.remaining(prefs, now + 30_000, 10))
    }

    @Test fun clockMovedBackDoesNotLockForever() {
        prefs.edit().putLong("pinLockUntil", now + 365L * 24 * 3600 * 1000).commit() // from an older version: no "time since start" saved
        assertEquals(0, PinLock.remaining(prefs, now, up))
        assertEquals(PinResult.NORMAL, PinLock.check(prefs, "1234", now, up))
    }
}

class RingOrderTest {
    private val r = RingOrder()

    @Test fun aShortAlertNeverSilencesAnSos() {
        assertTrue(r.start(10, loop = true))
        assertFalse(r.start(22, loop = false)) // duress pause, practice, volume preview: wait
        assertEquals(null, r.stop(22)) // its 10 s end changes nothing
        assertEquals(10, r.ringing)
    }

    @Test fun whenOneSosIsSeenTheOtherStillGoingRingsAgain() {
        r.start(10, loop = true)
        r.start(110, loop = true) // a second person's SOS takes over
        assertEquals(110, r.ringing)
        assertEquals(10, r.stop(110)) // second one opened or safe: the first rings again
        assertEquals(0, r.stop(10))
    }

    @Test fun endingAnSosThatIsWaitingChangesNothing() {
        r.start(10, loop = true)
        r.start(110, loop = true)
        assertEquals(null, r.stop(10))
        assertEquals(0, r.stop(110)) // and it doesn't come back
    }

    @Test fun shortAlertsRingWhenNoSos() {
        assertTrue(r.start(22, loop = false))
        assertTrue(r.start(23, loop = false)) // newest one-off wins
        assertEquals(null, r.stop(22))
        assertEquals(0, r.stop(23))
        assertFalse(r.looping())
    }
}

class AlarmModeTest {
    @Test fun workModeAlwaysGoesThroughTheSiren() {
        val p = FakePrefs()
        assertEquals(Alerts.ALARM, Alerts.sosChannel(p)) // default: rings through Mute
        p.edit().putBoolean("alarmLoud", false).apply()
        assertEquals(Alerts.NORMAL, Alerts.sosChannel(p))
        p.edit().putBoolean("workMode", true).apply()
        assertEquals(Alerts.ALARM, Alerts.sosChannel(p)) // buzz only, never the notification sound
    }

    @Test fun alarmVolumeIsQuieterBelowFull() {
        assertEquals(1f, Siren.gain(100), 0f)
        assertEquals(0.36f, Siren.gain(Siren.VOLUME), 0.001f) // the default is clearly quieter than full
        assertEquals(0.01f, Siren.gain(0), 0.001f) // never fully silent: 10% is the floor
        assertEquals(1f, Siren.gain(150), 0f)
    }

    @Test fun reminderNamesWhatIsSwitchedAway() {
        val p = FakePrefs()
        val line = { SyncService.reminder(p).joinToString(" · ") { it.en } }
        assertEquals("", line())
        p.edit().putBoolean("shake", false).apply()
        assertEquals("Shake SOS off", line())
        p.edit().putBoolean("workMode", true).apply()
        assertEquals("Shake SOS off · Work mode on", line())
        val until = System.currentTimeMillis() + 3600_000L
        WorkMode.start(p, until)
        assertEquals("Shake SOS off · Work mode until ${clock(until)}", line())
    }

    @Test fun silentPreviewsNeverMuteARealPersonOrThisPhone() {
        val (me, sam) = paired()
        val real = People.confirmed(me).single()
        val mum = People.add(me, "family") // a real second person
        val test = People.add(me, "family")
        for (p in listOf(mum, test)) {
            Pairing.complete(p, Pairing.ownCode(p, "0000000", "Me"), Pairing.ownCode(sam, "0000001", "X").encode())
            Pairing.confirm(p)
        }
        test.edit().putBoolean("pretend", true).apply()
        assertEquals(3, People.confirmed(me).size)
        assertFalse(Alerts.muted(me, People.note(test, 10))) // switch off
        me.edit().putBoolean("devSilent", true).apply()
        assertTrue(Alerts.muted(me, People.note(test, 10)))
        for (base in 0..63) {
            assertFalse(Alerts.muted(me, People.note(real, base))) // also this phone's own: countdown, "Are you OK?"
            assertFalse(Alerts.muted(me, People.note(mum, base)))
        }
    }

    @Test fun workModeEndsAtItsTime() {
        val p = FakePrefs()
        val utc = java.time.ZoneId.of("UTC")
        val now = 1_790_000_000_000L
        val until = now + 3600_000L
        p.edit().putBoolean("workMode", true).apply()
        assertTrue(WorkMode.on(p, now)) // no time: stays on, also when it was on before timers existed
        assertNull(WorkMode.nextAt(p))
        WorkMode.start(p, until)
        assertEquals(until, WorkMode.nextAt(p))
        assertTrue(Watch.nextAt(p, now, utc)!! <= until) // the one alarm wakes for it
        assertTrue(WorkMode.on(p, until - 1))
        assertFalse(WorkMode.on(p, until)) // rings again even before the alarm has cleared it
        assertFalse(WorkMode.on(p, until - 48 * 3600_000L)) // the clock jumped back days: rings
        WorkMode.expire(p, until - 1)
        assertTrue(p.getBoolean("workMode", false))
        runBlocking { Watch.due(p, FakeOutbox(), until, CheckIn(80), utc) }
        assertFalse(p.getBoolean("workMode", true))
        assertNull(WorkMode.nextAt(p))
        WorkMode.start(p, until)
        WorkMode.start(p, 0) // "until I turn it off" replaces a timer
        assertTrue(WorkMode.on(p, until + 1))
        WorkMode.start(p, until)
        WorkMode.stop(p)
        assertFalse(WorkMode.on(p, now))
        assertEquals(0L, WorkMode.until(p)) // no old time left for the next switch-on
    }

    @Test fun aPickedTimeIsTheNextOne() {
        val utc = java.time.ZoneId.of("UTC")
        val at = { d: Int, h: Int, m: Int -> java.time.ZonedDateTime.of(2026, 12, d, h, m, 0, 0, utc).toInstant().toEpochMilli() }
        assertEquals(at(23, 18, 30), WorkMode.nextTime(18, 30, at(23, 9, 45), utc))
        assertEquals(at(24, 6, 15), WorkMode.nextTime(6, 15, at(23, 22, 0), utc))
        assertEquals(at(23, 22, 1), WorkMode.nextTime(22, 1, at(23, 22, 0), utc))
        assertEquals(at(24, 22, 0), WorkMode.nextTime(22, 0, at(23, 22, 0), utc))
    }
}

class ShakeTest {
    private val g = 9.81f
    private var shakes = 0
    private val d = ShakeDetector { shakes++ }

    /** Hard peaks ([peakG]) every [gapMs], with a quiet sample between each. */
    private fun peaks(n: Int, gapMs: Long, from: Long = 0, peakG: Float = 3.5f) = repeat(n) {
        d.sample(0f, 0f, peakG * g, from + it * gapMs)
        d.sample(0f, 0f, g, from + it * gapMs + gapMs / 2)
    }

    @Test fun twoSecondsOfHardShakingTriggers() {
        peaks(10, 200)
        assertEquals(1, shakes)
    }

    @Test fun slowOrFewPeaksDoNot() {
        peaks(10, 300, from = 0) // spread over 2.7 s
        peaks(9, 150, from = 10_000)
        assertEquals(0, shakes)
    }

    @Test fun runningDoesNot() {
        peaks(30, 330) // 3 steps a second for 10 s, every step a hard jolt
        assertEquals(0, shakes)
    }

    @Test fun bumpyRoadDoesNot() {
        peaks(12, 200, peakG = 2.8f) // rattling below 3 g
        assertEquals(0, shakes)
    }

    @Test fun oneLongJoltCountsOnce() {
        for (t in 0L..1000L step 20) d.sample(0f, 0f, 3 * g, t)
        assertEquals(0, shakes)
    }

    @Test fun gentleMovementNeverCounts() {
        for (t in 0L..2000L step 20) d.sample(0f, 0f, if (t % 100 == 0L) 2.5f * g else g, t)
        assertEquals(0, shakes)
    }
}

/** The whole path: this phone's SOS state and outbox, through real encryption, into Sam's phone's Inbox. */
class SosFlowTest {
    private val t0 = 1_759_450_000_000L
    private val sec = 1000L
    private val min = 60_000L
    private val phones = paired()
    private val me = phones.first
    private val sam = phones.second
    private val outbox = FakeOutbox()
    private val samSeen = FakeSeen()
    private val c = CheckIn(80, 51.5, -0.1, 12, t0 / 1000)

    /** Delivers everything queued to Sam's phone, as if the texts went out. */
    private fun deliver(at: Long): List<Char> = runBlocking {
        val types = outbox.all().map { Messages.open(Pairing.load(sam)!!.recvKey, it.text)!!.type }
        outbox.all().forEach { Inbox.process(sam, samSeen, "+919000000100", it.text, at / 1000) { a, b -> a.takeLast(10) == b.takeLast(10) } }
        outbox.rows.clear()
        types
    }

    private fun samSees() = PartnerStatus.load(sam).sos
    private fun fire(at: Long, force: Boolean = false) = runBlocking { Sos.fireIfDue(me, outbox, at, c, force) }
    private fun update(at: Long, checkIn: Boolean = false) = runBlocking { Sos.update(me, outbox, at, c, checkIn) }
    private fun end(at: Long, duress: Boolean) = runBlocking { Sos.end(me, outbox, at, c, duress) }

    @Test fun countdownThenSosReachesSam() {
        Sos.arm(me, t0)
        assertFalse(fire(t0 + 4 * sec))
        assertEquals(0, outbox.rows.size)
        assertTrue(fire(t0 + 5 * sec))
        assertEquals(0L, Sos.armedAt(me))
        assertTrue(Sos.shown(me))
        assertEquals(listOf('S'), deliver(t0 + 6 * sec))
        assertTrue(samSees()!!.active)
        assertEquals(80, PartnerStatus.load(sam).checkIn!!.battery)
    }

    @Test fun cancelledCountdownSendsNothing() {
        Sos.arm(me, t0)
        Sos.disarm(me)
        assertFalse(fire(t0 + 60 * sec))
        assertFalse(Sos.active(me))
        assertEquals(0, outbox.rows.size)
    }

    @Test fun sendNowSkipsTheCountdownAndLongerCountdownsWait() {
        me.edit().putInt("sosCountdown", 10).commit()
        Sos.arm(me, t0)
        assertFalse(fire(t0 + 9 * sec))
        assertTrue(fire(t0 + 1 * sec, force = true))
        assertTrue(Sos.active(me))
    }

    @Test fun anotherTriggerDuringAnSosDoesNotRestartIt() {
        Sos.arm(me, t0)
        fire(t0, force = true)
        Sos.arm(me, t0 + min) // tile tapped again
        assertEquals(0L, Sos.armedAt(me))
    }

    @Test fun repeatsKeepOnlyTheNewestUnsentUpdate() {
        Sos.arm(me, t0)
        fire(t0, force = true)
        assertFalse(update(t0 + 1 * min))
        assertTrue(update(t0 + 2 * min))
        assertEquals(1, outbox.rows.size) // no signal: the first one was replaced, not piled up
        deliver(t0 + 3 * min)
        assertTrue(samSees()!!.active)
    }

    @Test fun realPinEndsItForBothPhones() {
        Sos.arm(me, t0)
        fire(t0, force = true)
        deliver(t0)
        end(t0 + 3 * min, duress = false)
        assertFalse(Sos.active(me))
        assertFalse(Sos.busy(me))
        assertEquals(listOf('E'), deliver(t0 + 3 * min))
        assertFalse(samSees()!!.active)
        assertFalse(update(t0 + 20 * min)) // nothing more goes out
    }

    /** Through the real hourly check-in decision, not just Sos.update. */
    @Test fun afterDuressTheHourlyCheckInCarriesTheHiddenUpdate() {
        val check = { at: Long -> runBlocking { CheckIns.queue(me, outbox, at, c) } }
        assertTrue(check(t0)) // normal times: a check-in
        assertEquals(listOf('C'), deliver(t0))
        Sos.arm(me, t0 + min)
        fire(t0 + min, force = true)
        assertFalse(check(t0 + 30 * min)) // a visible SOS: its repeats replace check-ins
        deliver(t0 + 30 * min)
        end(t0 + 31 * min, duress = true)
        deliver(t0 + 31 * min)
        assertTrue(check(t0 + 60 * min)) // exactly one text an hour, as before the SOS
        val row = runBlocking { outbox.all().single() }
        assertEquals("H", row.type) // backs off like a check-in, not urgent
        assertEquals(listOf('S'), deliver(t0 + 60 * min))
        assertTrue(samSees()!!.active)
        assertTrue(samSees()!!.duress)
        end(t0 + 90 * min, duress = false) // real PIN later
        assertTrue(check(t0 + 120 * min))
        assertEquals(listOf('E', 'C'), deliver(t0 + 120 * min)) // back to plain check-ins
        assertFalse(samSees()!!.active)
    }

    @Test fun slowPhaseLetsTheServiceSleep() {
        Sos.arm(me, t0)
        assertTrue(Sos.needsLoop(me, t0)) // countdown
        fire(t0, force = true)
        assertTrue(Sos.needsLoop(me, t0 + 9 * min))
        assertFalse(Sos.needsLoop(me, t0 + 11 * min)) // alarms drive the 10-minute slots
        assertTrue(Sos.busy(me))
    }

    @Test fun smallClockJumpBackDuringCountdownDoesNotFireEarly() {
        Sos.arm(me, t0)
        assertFalse(fire(t0 - 2 * min))
        assertTrue(fire(t0 - 60 * min)) // a real clock reset: don't stall
    }

    @Test fun duressLooksEndedHereButSamStillSeesTrouble() {
        Sos.arm(me, t0)
        fire(t0, force = true)
        deliver(t0)
        end(t0 + 3 * min, duress = true)
        assertFalse(Sos.shown(me)) // what someone holding the phone sees
        assertFalse(Sos.busy(me)) // no fast repeats, no wake lock
        assertEquals(listOf('E'), deliver(t0 + 3 * min))
        assertTrue(samSees()!!.active)
        assertTrue(samSees()!!.duress)
        // Hidden updates only go out when the hourly check-in asks, in its place.
        assertFalse(update(t0 + 10 * min))
        assertTrue(update(t0 + 60 * min, checkIn = true))
        assertEquals(listOf('S'), deliver(t0 + 60 * min))
        assertTrue(samSees()!!.active)
    }

    @Test fun duressAndRealCancelQueueTheSameLookingText() {
        Sos.arm(me, t0)
        fire(t0, force = true)
        outbox.rows.clear()
        end(t0 + min, duress = true)
        val duressText = runBlocking { outbox.all().single() }
        assertEquals(159, duressText.text.length)
        assertEquals("E", duressText.type)
        outbox.rows.clear()
        end(t0 + 2 * min, duress = false)
        val realText = runBlocking { outbox.all().single() }
        assertEquals(duressText.text.length, realText.text.length)
        assertEquals(duressText.type, realText.type)
    }

    @Test fun fastDuressSettingKeepsTheSchedule() {
        me.edit().putBoolean("duressFast", true).commit()
        Sos.arm(me, t0)
        fire(t0, force = true)
        end(t0 + 1 * min, duress = true)
        assertTrue(Sos.busy(me))
        assertTrue(update(t0 + 2 * min))
    }

    @Test fun realPinLaterEndsAHiddenDuressSos() {
        Sos.arm(me, t0)
        fire(t0, force = true)
        end(t0 + min, duress = true)
        end(t0 + 90 * min, duress = false)
        deliver(t0 + 90 * min)
        assertFalse(Sos.active(me))
        assertFalse(samSees()!!.active)
    }

    @Test fun newSosAfterADuressOneIsAFreshVisibleSos() {
        Sos.arm(me, t0)
        fire(t0, force = true)
        end(t0 + min, duress = true)
        deliver(t0 + min)
        Sos.arm(me, t0 + 30 * min)
        assertTrue(fire(t0 + 31 * min))
        assertTrue(Sos.shown(me))
        deliver(t0 + 31 * min)
        assertFalse(samSees()!!.duress)
        assertTrue(samSees()!!.active)
    }

    @Test fun practiceIsMarkedAndStartsNoSos() {
        runBlocking { Sos.practice(me, outbox, t0, c) }
        assertEquals(listOf('T'), deliver(t0))
        assertEquals(t0 / 1000, PartnerStatus.load(sam).practice)
        assertNull(samSees())
    }

    @Test fun unpairedPhoneSendsNothing() {
        val (unconfirmed, _) = paired(confirm = false)
        Sos.arm(unconfirmed, t0)
        runBlocking { Sos.fireIfDue(unconfirmed, outbox, t0, c, force = true) }
        assertEquals(0, outbox.rows.size)
    }
}

class UrgentOutboxTest {
    private val now = 1_759_450_000_000L
    private val min = 60_000L

    @Test fun sosTextsGoFirstAndRetryEveryMinute() = runBlocking {
        val dao = FakeOutbox()
        dao.add(Outgoing("c", "x", "SC2 c", now - 5 * min, type = "C"))
        dao.add(Outgoing("s", "x", "SC2 s", now, type = "S"))
        dao.add(Outgoing("e", "x", "SC2 e", now + 1, type = "E"))
        val order = mutableListOf<String>()
        Outbox.flush(dao, now) { order += it.id }
        assertEquals(listOf("s", "e", "c"), order)
        order.clear()
        dao.tried("c", now + min) // the check-in failed again: now it waits 4 min
        Outbox.flush(dao, now + 2 * min) { order += it.id }
        assertEquals(listOf<String>(), order) // two urgent rows share the budget: each every 4 min
        Outbox.flush(dao, now + 4 * min) { order += it.id } // never backed off beyond that
        assertEquals(listOf("s", "e"), order)
        dao.sent("e")
        order.clear()
        Outbox.flush(dao, now + 6 * min) { order += it.id } // alone again: every 2 min (the check-in's 4 min are up too)
        assertEquals(listOf("s", "c"), order)
    }
}
