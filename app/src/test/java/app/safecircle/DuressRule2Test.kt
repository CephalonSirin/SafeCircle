package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The general duress rule applied to the older features (duress-R, user 2026-12-10): the real PIN turns a thing off;
 * the duress PIN makes it look the same on this phone, keeps it running, and the circle is told.
 */
class DuressRule2Test {
    private val zone: ZoneId = ZoneId.of("Asia/Kolkata")
    private fun at(h: Int, m: Int = 0) = ZonedDateTime.of(2026, 12, 10, h, m, 0, 0, zone).toInstant().toEpochMilli()
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }
    private fun c(t: Long) = CheckIn(80, 28.61394, 77.20902, 12, t / 1000 - 30)

    /** This phone and Sam's, paired; [outbox] is this phone's. */
    private class Phones(val me: FakePrefs, val sam: FakePrefs, val outbox: FakeOutbox = FakeOutbox())

    private fun phones() = paired().let { Phones(it.first, it.second) }

    /** Sam's phone receives everything queued; returns the sealed messages and Sam's History lines. */
    private fun deliver(ph: Phones, t: Long): Pair<List<Message>, List<History.Line>> = runBlocking {
        val events = FakeEntries()
        val key = Pairing.load(ph.sam)!!.recvKey
        val msgs = ph.outbox.all().map { Messages.open(key, it.text)!! }
        ph.outbox.all().forEach { assertEquals(Inbound.APPLIED, Inbox.process(ph.sam, FakeSeen(), "+919000000100", it.text, t / 1000, events, same)) }
        ph.outbox.rows.clear()
        msgs to History.timeline(events.rows.values.toList(), "x")
    }

    /** What this phone's History shows for its outbox once sent ([Covert.logs] decides, as on the phone). */
    private fun myHistory(ph: Phones, t: Long): List<String> = runBlocking {
        val e = FakeEntries()
        ph.outbox.all().filter { Covert.logs(ph.me, People.get(ph.me, it.person), it.type, t) }.forEach { History.sent(e, it, "Sam", t) }
        History.timeline(e.rows.values.toList(), "x").map { if (History.isCheckIn(it)) "C" else it.type }
    }

    /** The outbox as it looks (row label, text length), never what is sealed inside. */
    private fun look(o: FakeOutbox) = runBlocking { o.all().map { it.type to it.text.length } }

    private fun samPerson(ph: Phones) = People.confirmed(ph.me).single()

    // ---- 1. Pause everything ----

    @Test fun duressPauseLooksPausedButCheckInsGoOnUnseenAndSamIsTold() {
        val t = at(14)
        val real = phones()
        val fake = phones()
        for ((ph, d) in listOf(real to false, fake to true)) runBlocking { Pause.start(ph.me, ph.outbox, t, t + 3 * 3600_000L, d, c(t)) }
        assertEquals(look(real.outbox), look(fake.outbox)) // the P text looks the same
        assertTrue(deliver(fake, t).first.single().let { it.type == 'P' && fields(it.body)!!["d"] == "1" }) // Sam is told
        deliver(real, t)
        assertTrue(Pause.active(real.me, t + 3600_000L) && Pause.active(fake.me, t + 3600_000L)) // both look paused
        assertTrue(Pause.silent(real.me, t + 3600_000L)) // the real PIN really pauses
        assertFalse(Pause.silent(fake.me, t + 3600_000L)) // the duress PIN doesn't
        val h = t + 3600_000L
        assertFalse(runBlocking { CheckIns.queue(real.me, real.outbox, h, c(h)) })
        assertTrue(runBlocking { CheckIns.queue(fake.me, fake.outbox, h, c(h)) }) // the check-in still goes
        assertEquals(myHistory(real, h), myHistory(fake, h)) // and never shows in History (nothing, as when really paused)
        assertTrue(myHistory(fake, h).isEmpty())
        assertEquals('C', deliver(fake, h).first.single().type)
    }

    @Test fun duressPauseKeepsNightWatchRunningWithoutAskingOnScreen() {
        val t = at(23, 10)
        val real = phones()
        val fake = phones()
        for ((ph, d) in listOf(real to false, fake to true)) {
            runBlocking { Pause.start(ph.me, ph.outbox, t, t + 6 * 3600_000L, d, c(t)) }
            ph.outbox.rows.clear()
        }
        assertEquals(NightWatch.shown(real.me, t, zone), NightWatch.shown(fake.me, t, zone)) // Home: no night watch either way
        assertFalse(NightWatch.watching(real.me, t, zone))
        assertTrue(NightWatch.watching(fake.me, t, zone))
        for (ph in listOf(real, fake)) moveAway(ph, t)
        assertTrue(real.outbox.rows.isEmpty())
        assertEquals(0L, NightWatch.askedAt(fake.me)) // nothing asks "Are you OK?" on this phone
        assertEquals(listOf("J"), look(fake.outbox).map { it.first }) // its own row: never a History line or a visible text
        val (m, lines) = deliver(fake, t + 10 * 60_000L)
        assertEquals("N" to "1", m.single().type.toString() to fields(m.single().body)!!["m"])
        assertEquals(Tone.WARN, lines.single().tone) // "moved away from home" on Sam's phone
    }

    /** An anchor at home, then two fixes 1 km away, 3 minutes apart. */
    private fun moveAway(ph: Phones, t: Long) = runBlocking {
        NightWatch.onFix(ph.me, ph.outbox, Fix(time = t, lat = 28.6, lon = 77.2, accuracy = 10f), t, zone, c(t))
        NightWatch.onFix(ph.me, ph.outbox, Fix(time = t + 5 * 60_000L, lat = 28.61, lon = 77.2, accuracy = 10f), t + 5 * 60_000L, zone, c(t))
        NightWatch.onFix(ph.me, ph.outbox, Fix(time = t + 8 * 60_000L, lat = 28.61, lon = 77.2, accuracy = 10f), t + 8 * 60_000L, zone, c(t))
    }

    // ---- 2. What a circle gets, its precision, moving a person ----

    @Test fun circleChangeWithTheDuressPinLooksTheSameButTheRealSharingStays() {
        val real = phones()
        val fake = phones()
        val id = People.circle(samPerson(real)).id
        val before = People.circle(samPerson(real)).share
        val less = before and People.LIVE.inv() and People.CHECKINS.inv()
        People.setShare(real.me, id, less)
        People.setShare(fake.me, id, less, keep = true)
        People.setPrec(real.me, id, Fuzzy.AREA)
        People.setPrec(fake.me, id, Fuzzy.AREA, keep = true)
        // On screen: identical.
        for (ph in listOf(real, fake)) {
            assertEquals(less, People.circle(samPerson(ph), cover = true).share)
            assertEquals(Fuzzy.AREA, People.circle(samPerson(ph), cover = true).prec)
        }
        // For real: the real PIN took it away, the duress PIN didn't.
        assertEquals(less, People.circle(samPerson(real)).share)
        assertEquals(before, People.circle(samPerson(fake)).share)
        assertEquals(Fuzzy.EXACT, People.circle(samPerson(fake)).prec)
        assertTrue(People.gets(samPerson(fake), "C") && !People.gets(samPerson(real), "C"))
        // Sam is told it was under duress (K d=1) and keeps expecting everything.
        runBlocking {
            People.announce(samPerson(real), real.outbox, at(12), c(at(12)))
            People.announce(samPerson(fake), fake.outbox, at(12), c(at(12)), duress = true)
        }
        assertEquals(look(real.outbox), look(fake.outbox))
        val shares = PartnerStatus.load(People.confirmed(fake.sam).single()).shares
        val (_, lines) = deliver(fake, at(12))
        assertEquals(Tone.ALARM, lines.single().tone)
        assertEquals(shares, PartnerStatus.load(People.confirmed(fake.sam).single()).shares) // nothing it expects changed
        assertTrue(runBlocking { CheckIns.queue(fake.me, fake.outbox, at(13), c(at(13))) }) // check-ins still go
        // Giving more under the duress PIN is real (they may be the ones asking for it); the pretend goes.
        People.setShare(fake.me, id, before or People.ROUTE, keep = true)
        assertEquals(before or People.ROUTE, People.circle(samPerson(fake)).share)
        assertEquals(before or People.ROUTE, People.circle(samPerson(fake), cover = true).share)
        // The real PIN applies what is shown.
        People.setShare(fake.me, id, less)
        assertEquals(less, People.circle(samPerson(fake)).share)
    }

    @Test fun movingSomeoneWithTheDuressPinOnlyMovesThemOnScreen() {
        val real = phones()
        val fake = phones()
        People.move(samPerson(real), "friends")
        People.move(samPerson(fake), "friends", keep = true)
        assertEquals("friends", People.circle(samPerson(real), cover = true).id)
        assertEquals("friends", People.circle(samPerson(fake), cover = true).id)
        assertEquals("friends", People.circle(samPerson(real)).id)
        assertEquals("partner", People.circle(samPerson(fake)).id) // still gets check-ins, alerts, live
        assertTrue(People.gets(samPerson(fake), "C") && !People.gets(samPerson(real), "C"))
        People.move(samPerson(fake), "partner") // moving back for real drops the pretend
        assertFalse(samPerson(fake).contains("circleShown"))
    }

    // ---- 3. Removing a person ----

    @Test fun removedWithTheDuressPinTheyVanishButStayPairedAndKeepGettingEverything() {
        val ph = phones()
        val sam = samPerson(ph)
        sam.edit().putBoolean(Covert.GONE_KEY, true).commit() // what removePerson(duress = true) leaves
        assertTrue(Covert.shown(ph.me).isEmpty()) // gone from every list
        assertEquals(txt(R.string.nobody), People.who(ph.me, "C"))
        assertEquals(1, People.confirmed(ph.me).size) // still paired
        val t = at(15)
        assertTrue(runBlocking { CheckIns.queue(ph.me, ph.outbox, t, c(t)) }) // still gets check-ins
        assertTrue(myHistory(ph, t).isEmpty()) // which never show in History
        assertEquals('C', deliver(ph, t).first.single().type)
        // What they send never shows either; their silence never alarms.
        val samKey = Pairing.load(People.confirmed(ph.sam).single())!!
        val events = FakeEntries()
        val text = Messages.seal(samKey.sendKey, 'C', CheckIn(50).encode(), t / 1000)
        assertEquals(Inbound.APPLIED, runBlocking { Inbox.process(ph.me, FakeSeen(), "+919000000200", text, t / 1000, events, same) })
        assertTrue(events.rows.isEmpty())
        val missed = mutableListOf<PersonPrefs>()
        runBlocking { Watch.due(ph.me, ph.outbox, t + 5 * 3600_000L, c(t), zone, missed) }
        assertTrue(missed.isEmpty())
        // And the silence is dealt with: the next look isn't "now" again, over and over (an alarm every second).
        assertTrue(Watch.nextAt(ph.me, t + 5 * 3600_000L, zone)?.let { it > t + 5 * 3600_000L } ?: true)
        // The real PIN really removes.
        People.forget(sam)
        assertTrue(People.confirmed(ph.me).isEmpty())
    }

    // ---- 5. Switches that had no PIN ----

    @Test fun switchOffRealVsDuressLooksTheSameRunsAndTellsTheCircleInTheNextCheckIn() {
        for (key in listOf("nightWatch", "inactive", "missedAlerts", "relay", "duressFast")) {
            val real = phones()
            val fake = phones()
            for (ph in listOf(real, fake)) Covert.set(ph.me, key, true)
            Covert.set(real.me, key, false)
            Covert.set(fake.me, key, false, duress = true)
            assertEquals(key, Covert.looksOn(real.me, key, true), Covert.looksOn(fake.me, key, true))
            assertFalse(key, Covert.looksOn(fake.me, key, true))
            assertFalse(key, real.me.getBoolean(key, true)) // really off
            assertTrue(key, fake.me.getBoolean(key, false)) // still on
            val t = at(16)
            for (ph in listOf(real, fake)) assertTrue(runBlocking { CheckIns.queue(ph.me, ph.outbox, t, c(t)) })
            assertEquals(look(real.outbox).map { it.second }, look(fake.outbox).map { it.second }) // same length
            assertEquals(myHistory(real, t), myHistory(fake, t)) // "check-in sent" either way
            assertEquals(listOf("H"), look(fake.outbox).map { it.first })
            val (m, lines) = deliver(fake, t)
            assertEquals('K', m.single().type)
            assertEquals(Tone.ALARM, lines.single().tone) // "used their duress PIN"
            val alert = PartnerStatus.load(People.confirmed(fake.sam).single()).alert!!
            assertEquals('K' to 1, alert.type to alert.why) // the "turned something off" text
            assertEquals('C', deliver(real, t).first.single().type)
            // Told once: the next check-in is an ordinary one.
            assertTrue(runBlocking { CheckIns.queue(fake.me, fake.outbox, t + 3600_000L, c(t)) })
            assertEquals("C", look(fake.outbox).single().first)
            // On again needs no PIN and drops the pretend.
            Covert.set(fake.me, key, true)
            assertTrue(Covert.looksOn(fake.me, key, false))
        }
        // What still runs reads the real switch.
        val ph = phones()
        for (key in listOf("missedAlerts", "relay")) Covert.set(ph.me, key, false, duress = true)
        assertTrue(Missed.enabled(People.main(ph.me)) && Relay.enabled(ph.me))
    }

    @Test fun nightWatchOffWithTheDuressPinStillWatchesAndTellsWithoutAsking() {
        val t = at(23, 10)
        val real = phones()
        val fake = phones()
        Covert.set(real.me, "nightWatch", false)
        Covert.set(fake.me, "nightWatch", false, duress = true)
        assertEquals(NightWatch.shown(real.me, t, zone), NightWatch.shown(fake.me, t, zone))
        for (ph in listOf(real, fake)) moveAway(ph, t)
        assertTrue(real.outbox.rows.isEmpty())
        assertEquals(0L, NightWatch.askedAt(fake.me))
        assertEquals("N", deliver(fake, t + 10 * 60_000L).first.single().type.toString())
    }

    @Test fun inactivityOffWithTheDuressPinStillCountsAndTellsWithoutAsking() {
        val real = phones()
        val fake = phones()
        for (ph in listOf(real, fake)) ph.me.edit().putBoolean("inactive", true).putLong("inactiveSince", at(8)).commit()
        Covert.set(real.me, "inactive", false)
        Covert.set(fake.me, "inactive", false, duress = true)
        val t = at(14, 30)
        assertNull(runBlocking { Inactive.step(real.me, real.outbox, t, c(t), zone) })
        assertEquals(Inactive.TOLD, runBlocking { Inactive.step(fake.me, fake.outbox, t, c(t), zone) })
        assertEquals(0L, Inactive.askedAt(fake.me)) // nothing on screen
        assertEquals(listOf("J"), look(fake.outbox).map { it.first })
        assertEquals('Z', deliver(fake, t).first.single().type)
    }

    @Test fun journeyEndedEarlyWithTheDuressPinLooksEndedAndStillTellsOnTime() {
        val t = at(17)
        val real = phones()
        val fake = phones()
        for (ph in listOf(real, fake)) Trip.start(ph.me, t, 30 * 60_000L)
        runBlocking { Trip.back(real.me, real.outbox, t + 60_000L, c(t)) }
        runBlocking { Trip.back(fake.me, fake.outbox, t + 60_000L, c(t), duress = true) }
        assertEquals(Trip.due(real.me), Trip.due(fake.me)) // both look ended (0)
        assertEquals(0L, Trip.due(fake.me))
        assertEquals(t + 30 * 60_000L, Watch.nextAt(fake.me, t + 60_000L, zone)) // the hidden one keeps its time
        val due = t + 31 * 60_000L
        for (ph in listOf(real, fake)) runBlocking { Watch.due(ph.me, ph.outbox, due, c(due), zone) }
        assertTrue(real.outbox.rows.isEmpty()) // really ended
        // The circle: told at the next check-in, then "not back" on time.
        assertEquals(listOf("J"), look(fake.outbox).map { it.first })
        val m = deliver(fake, due).first.single()
        assertEquals('R' to "1", m.type to fields(m.body)!!["o"])
        assertTrue(runBlocking { CheckIns.queue(fake.me, fake.outbox, due, c(due)) })
        assertEquals('K', deliver(fake, due).first.single().type)
    }
}
