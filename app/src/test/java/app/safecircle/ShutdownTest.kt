package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shutdown protection (M23a): the X message, who gets it, clean vs forced switch-off, duress parity, the switches. */
class ShutdownTest {
    private val now = 1_790_000_000_000L // unix ms
    private val nowS = now / 1000
    private val c = CheckIn(41, 28.61394, 77.20902, 12, nowS - 30)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    private fun pairWith(me: FakePrefs, circle: String, name: String, phone: String): FakePrefs {
        val them = FakePrefs()
        val theirs = Pairing.ownCode(them, phone, name)
        val p = People.add(me, circle)
        val mine = Pairing.ownCode(p, "9000000009", "Robin")
        Pairing.complete(p, mine, theirs.encode())
        Pairing.complete(them, theirs, mine.encode())
        Pairing.confirm(p)
        Pairing.confirm(them)
        return them
    }

    /** Me, Sam (Partner), Mum (Family: alerts) and Kai (Friends: SOS only). */
    private inner class World {
        val me: FakePrefs
        val sam: FakePrefs
        val mum: FakePrefs
        val kai: FakePrefs
        val outbox = FakeOutbox()

        init {
            val (a, b) = paired()
            me = a
            sam = b
            mum = pairWith(me, "family", "Mum", "9000000001")
            kai = pairWith(me, "friends", "Kai", "9000000002")
        }

        fun view(name: String) = People.confirmed(me).first { People.name(it) == name }

        /** The X rows queued, by who they're for. */
        fun xTo() = runBlocking { outbox.all().filter { it.type == "X" }.map { o -> People.name(People.get(me, o.person)) }.sorted() }
    }

    @Test fun theBodyRoundTripsAndTheLongestStillFitsOneText() {
        val worst = CheckIn(100, -89.99999, -179.99999, 99999, 9_999_999_999)
        for ((on, forced) in listOf(false to false, true to false, true to true)) {
            val body = Shutdown.body(on, forced, worst)
            assertTrue(Messages.BODY.matches(body))
            assertTrue("X AAAAAAAA 999999999999 $body".length <= Messages.PLAIN) // type, id, the longest time, body
            assertEquals(Shutdown.Power(on, forced, worst), Shutdown.parse(body))
        }
        assertEquals(Shutdown.Power(false, false, CheckIn(5)), Shutdown.parse("x=0 b=5")) // no spot saved yet
        assertNull(Shutdown.parse("x=2 " + c.encode()))
        assertNull(Shutdown.parse(c.encode()))
    }

    @Test fun switchingOffReachesEveryoneWhoGetsAlertsWithTheExactSpot() = runBlocking {
        val w = World()
        assertTrue(Shutdown.queue(w.me, w.outbox, now, c, on = false))
        assertEquals(listOf("Mum", "Sam"), w.xTo()) // Kai's circle gets SOS only
        assertTrue(w.outbox.all().all { Outbox.urgent(it.type) }) // never backed off, never held for the internet
        // Sam's phone: sealed like every text, opens to the exact spot and battery, logged once, replays dropped.
        val row = w.outbox.all().first { it.person == w.view("Sam").id }
        assertTrue(row.text.startsWith(Messages.PREFIX))
        val events = FakeEntries()
        val seen = FakeSeen()
        assertEquals(Inbound.APPLIED, Inbox.process(w.sam, seen, "+919000000100", row.text, nowS, events, same))
        assertEquals(Inbound.DUPLICATE, Inbox.process(w.sam, seen, "+919000000100", row.text, nowS, events, same))
        val got = PartnerStatus.load(People.confirmed(w.sam).first())
        assertEquals(c, got.checkIn)
        assertEquals(nowS, got.heard)
        assertEquals(listOf("X"), events.rows.values.map { it.type })
    }

    @Test fun precisionChoicesNeverBlurIt() = runBlocking {
        val w = World()
        People.setPrec(w.me, "family", Fuzzy.WRONG) // calm texts to Mum carry no spot at all
        Shutdown.queue(w.me, w.outbox, now, c, on = false)
        val mum = w.outbox.all().first { it.person == w.view("Mum").id }
        val m = Messages.open(Pairing.load(w.mum)!!.recvKey, mum.text)!!
        assertEquals(c, Shutdown.parse(m.body)!!.checkIn)
    }

    @Test fun aCircleWithoutAlertsGetsNothing() = runBlocking {
        val w = World()
        People.setShare(w.me, "family", People.SOS or People.CHECKINS)
        Shutdown.queue(w.me, w.outbox, now, c, on = true)
        assertEquals(listOf("Sam"), w.xTo())
    }

    @Test fun eachSwitchOffMeansNothingIsSent() = runBlocking {
        val w = World()
        w.me.edit().putBoolean(Shutdown.OFF_KEY, false).commit()
        assertFalse(Shutdown.queue(w.me, w.outbox, now, c, on = false))
        assertTrue(w.outbox.all().isEmpty())
        assertTrue(Shutdown.queue(w.me, w.outbox, now, c, on = true)) // the other switch still on
        w.outbox.clear()
        w.me.edit().putBoolean(Shutdown.ON_KEY, false).commit()
        assertFalse(Shutdown.queue(w.me, w.outbox, now, c, on = true, forced = true))
        assertTrue(w.outbox.all().isEmpty())
    }

    @Test fun cleanForcedOrUnknownFromTheBootCount() {
        assertEquals(Shutdown.Off.CLEAN, Shutdown.lastOff(boot = 6, alive = 5, off = 5))
        assertEquals(Shutdown.Off.FORCED, Shutdown.lastOff(boot = 6, alive = 5, off = null)) // running, but no goodbye
        assertEquals(Shutdown.Off.FORCED, Shutdown.lastOff(boot = 6, alive = 5, off = 4)) // an old mark doesn't count
        assertEquals(Shutdown.Off.UNKNOWN, Shutdown.lastOff(boot = 8, alive = 5, off = null)) // not running in between: no claim
        assertEquals(Shutdown.Off.CLEAN, Shutdown.lastOff(boot = 0, alive = 0, off = 0)) // no boot count: the mark alone
        assertEquals(Shutdown.Off.UNKNOWN, Shutdown.lastOff(boot = 0, alive = 0, off = null))

        val p = FakePrefs()
        Shutdown.started(p, 5) // installed during boot 5
        Shutdown.started(p, 9) // later service starts change nothing
        assertTrue(Shutdown.mark(p, 5, now))
        assertFalse(Shutdown.mark(p, 5, now + 2_000)) // the same switch-off heard twice
        assertEquals(Shutdown.Off.CLEAN, Shutdown.afterBoot(p, 6))
        assertNull(Shutdown.afterBoot(p, 6)) // once per boot
        assertEquals(Shutdown.Off.FORCED, Shutdown.afterBoot(p, 7)) // held the power key / battery pulled
        assertEquals(Shutdown.Off.UNKNOWN, Shutdown.afterBoot(p, 9)) // boot 8 never reached the app
        assertTrue(Shutdown.mark(p, 9, now + 120_000))
        assertEquals(Shutdown.Off.CLEAN, Shutdown.afterBoot(p, 10))
    }

    @Test fun aDuressPinChangesNothingAndAHiddenSosKeepsSending() = runBlocking {
        val calm = World()
        val duress = World()
        Sos.start(duress.me, duress.outbox, now - 60_000, c)
        Sos.end(duress.me, duress.outbox, now - 30_000, c, duress = true)
        assertTrue(Sos.active(duress.me) && !Sos.shown(duress.me)) // hidden SOS running
        for (w in listOf(calm, duress)) assertTrue(Shutdown.queue(w.me, w.outbox, now, c, on = false))
        assertEquals(calm.xTo(), duress.xTo())
        val a = calm.outbox.all().filter { it.type == "X" }
        val b = duress.outbox.all().filter { it.type == "X" }
        assertEquals(a.map { it.text.length to it.via }, b.map { it.text.length to it.via })
        val bodies = { w: World, rows: List<Outgoing> -> rows.map { Messages.open(Pairing.load(if (it.person == w.view("Sam").id) w.sam else w.mum)!!.recvKey, it.text)!!.body } }
        assertEquals(bodies(calm, a), bodies(duress, b))
        assertTrue(History.logs("X", hiddenSos = true)) // the sent line shows in History exactly as without the duress PIN
    }
}
