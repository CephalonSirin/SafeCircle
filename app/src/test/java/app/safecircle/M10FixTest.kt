package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The fixes after the M10 security audit and test review. */
class M10FixTest {
    private val now = 1_790_000_000_000L // unix ms
    private val nowS = now / 1000
    private val c = CheckIn(70, 28.6, 77.2, 12, nowS)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    private fun pairWith(me: FakePrefs, circle: String, name: String, phone: String): FakePrefs {
        val them = FakePrefs()
        val theirs = Pairing.ownCode(them, phone, name)
        val p = People.add(me, circle)
        val mine = Pairing.ownCode(p, "9000000100", "Avery")
        Pairing.complete(p, mine, theirs.encode())
        Pairing.complete(them, theirs, mine.encode())
        Pairing.confirm(p)
        Pairing.confirm(them)
        return them
    }

    private class World(val me: FakePrefs, val mum: FakePrefs, val rita: FakePrefs) {
        fun view(name: String) = People.confirmed(me).first { People.name(it) == name }
    }

    private fun world(): World {
        val (me, _) = paired()
        return World(me, pairWith(me, "family", "Mum", "9000000001"), pairWith(me, "friends", "Rita", "9000000002"))
    }

    /** What someone holding the phone (or reading the outbox) could compare: everything but the sealed text and its id. */
    private fun trace(o: FakeOutbox) = o.rows.values.map { listOf(it.to, it.type, it.via, it.relayFirst, it.person, it.created) }.sortedBy { it.toString() }

    // ---- Duress parity ----

    @Test fun removingSomeoneWithTheDuressPinLeavesTheSameTraceAsTheRealPin() = runBlocking {
        val w = world()
        val real = FakeOutbox().also { queueText(w.view("Mum"), it, 'U', c.encode(), now, via = Outbox.TEXT) }
        val duress = FakeOutbox().also { Sos.startHidden(w.view("Mum"), it, now, c, "U", Outbox.TEXT) }
        assertEquals(trace(real), trace(duress))
    }

    @Test fun resetWithTheDuressPinLeavesTheSameTraceAsTheRealPin() = runBlocking {
        val w = world()
        val real = FakeOutbox().also { queueText(w.me, it, 'U', c.encode(), now, via = Outbox.TEXT) }
        val duress = FakeOutbox().also { Sos.startHidden(w.me, it, now, c, "U", Outbox.TEXT) }
        assertEquals(3, real.rows.size) // everyone
        assertEquals(trace(real), trace(duress))
    }

    @Test fun aDuressPinNeverMakesAVisibleSosVanish() = runBlocking {
        val w = world()
        val o = FakeOutbox()
        Sos.start(w.me, o, now, c)
        val id = w.me.getString("mySos", null)
        o.clear()
        assertTrue(Sos.startHidden(w.view("Mum"), o, now + 60_000, c, "U", Outbox.TEXT))
        assertTrue(Sos.shown(w.me)) // still on screen, exactly as with the real PIN
        assertEquals(id, w.me.getString("mySos", null)) // the same SOS goes on
        val text = o.rows.values.single().text // Mum still hears it was the duress PIN
        assertEquals(Inbound.APPLIED, Inbox.process(w.mum, FakeSeen(), "relay", text, nowS + 60, samePhone = same))
        assertTrue(PartnerStatus.load(w.mum).sos!!.duress)
    }

    @Test fun aDuressPinWhereTheRealOneSendsNothingSendsNothingNowAndHidesInTheNextCheckIn() = runBlocking {
        val w = world()
        val o = FakeOutbox()
        assertTrue(Sos.startHidden(w.me, o, now, c, row = null))
        assertTrue(o.rows.isEmpty()) // same as the real PIN at that moment
        assertFalse(Sos.shown(w.me))
        assertTrue(CheckIns.queue(w.me, o, now + 3_600_000, c))
        assertTrue(o.rows.values.all { it.type == "H" }) // in place of the check-in, to the same people
        assertEquals(setOf("", w.view("Mum").id), o.rows.values.map { it.person }.toSet())
    }

    @Test fun aDuressSharingChangeLooksTheSameButTheirPhoneKeepsWatchingAndRaisesTheAlarm() = runBlocking {
        val w = world()
        val real = FakeOutbox().also { People.announce(w.view("Rita"), it, now, c) }
        val duress = FakeOutbox().also { People.announce(w.view("Rita"), it, now, c, duress = true) }
        assertEquals(trace(real), trace(duress)) // the same on this phone
        // On Rita's phone (two separate pairings, so each message is the first she sees):
        val w2 = world()
        val duress2 = FakeOutbox().also { People.announce(w2.view("Rita"), it, now, c, duress = true) }
        assertEquals(Inbound.APPLIED, Inbox.process(w.rita, FakeSeen(), "relay", real.rows.values.single().text, nowS, samePhone = same))
        assertEquals(Inbound.APPLIED, Inbox.process(w2.rita, FakeSeen(), "relay", duress2.rows.values.single().text, nowS, samePhone = same))
        assertEquals(People.SOS, PartnerStatus.load(w.rita).shares) // real: she now expects SOS only
        val d = PartnerStatus.load(w2.rita)
        assertEquals(-1, d.shares) // duress: still expects everything, so missed check-ins still alert
        assertTrue(Missed.base(d) > 0)
        assertEquals('K', d.alert?.type)
        assertTrue(d.alert!!.on)
    }

    @Test fun takingSomethingAwayOrTurningLiveViewOnNeedsThePin() {
        val all = People.CHECKINS or People.SOS or People.ALERTS
        assertTrue(People.needsPin(all, People.SOS)) // check-ins and alerts off
        assertFalse(People.needsPin(all, all or People.LIVE)) // giving more (live view on) needs no PIN
        assertFalse(People.needsPin(People.SOS, all)) // giving more needs no PIN (was M17: check-ins and alerts carry your spot, so adding them needs the PIN too
        assertFalse(People.needsPin(People.SOS, People.SOS or People.SOS))
        assertFalse(People.needsPin(all, all))
    }

    // ---- What the receiving phone believes ----

    @Test fun aCheckInAfterAnSosOnlyMessageTurnsMissedAlertsBackOn() {
        val key = ByteArray(32) { 3 }
        fun m(type: Char, body: String, t: Long) = Messages.open(key, Messages.seal(key, type, body, t))!!
        val off = PartnerStatus().apply(m('K', "k=2 b=50", nowS))
        assertEquals(0L, Missed.base(off))
        assertEquals(0L, Missed.base(off.apply(m('C', "b=50", nowS - 60)))) // an older check-in proves nothing
        val back = off.apply(m('C', "b=50", nowS + 60)) // the K that switched them back on was lost
        assertTrue(back.shares and People.CHECKINS != 0)
        assertTrue(Missed.base(back) > 0)
    }

    // ---- Texting limits ----

    private fun flush(o: FakeOutbox, prefs: FakePrefs, at: Long, connected: Boolean = false, today: Int = 0) =
        mutableListOf<Outgoing>().also { out -> runBlocking { Outbox.flush(o, at, prefs, connected, today) { out += it } } }

    @Test fun afterEightyTextsSosRepeatsStopButTheFirstSosAndImSafeStillGo() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        queueText(me, o, 'S', "s=AAAAAAAA " + c.encode(), now, relayFirst = true)
        queueText(me, o, 'S', "s=BBBBBBBB " + c.encode(), now + 1)
        queueText(me, o, 'E', "s=AAAAAAAA " + c.encode(), now + 2)
        assertEquals(3, flush(o, me, now, today = Outbox.QUIET_AT).size) // past 60: repeats still go
        o.rows.values.forEach { o.rows[it.id] = it.copy(tries = 0, lastTry = 0) }
        me.edit().remove("smsRecent").commit()
        val sent = flush(o, me, now + 10_000, today = Outbox.REPEATS_STOP_AT)
        assertEquals(2, sent.size)
        assertTrue(sent.none { it.relayFirst })
    }

    @Test fun neverMoreThan28TextsIn30MinutesAndRepeatsGiveWayFirst() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        me.edit().putString("smsRecent", List(Outbox.HALF_HOUR_REPEATS) { now - 60_000 }.joinToString(",")).commit()
        queueText(me, o, 'S', "s=AAAAAAAA " + c.encode(), now, relayFirst = true)
        queueText(me, o, 'N', "m=1 " + c.encode(), now)
        assertEquals(listOf("N"), flush(o, me, now).map { it.type }) // the alert still goes, the repeat waits
        o.rows.values.filter { it.type == "N" }.forEach { o.sent(it.id) }
        me.edit().putString("smsRecent", List(Outbox.HALF_HOUR_MAX) { now - 60_000 }.joinToString(",")).commit()
        queueText(me, o, 'E', "s=AAAAAAAA " + c.encode(), now)
        assertEquals(listOf<String>(), flush(o, me, now + 1000).map { it.type }) // Android would ask: wait
        assertEquals(listOf("E", "S"), flush(o, me, now + 30 * 60_000).map { it.type }) // the window moved on: "I'm safe" first
    }

    @Test fun aRepeatToAPhoneThatIsOffIsNotSentAgainAsAText() = runBlocking {
        val (me, _) = paired()
        me.edit().putLong("dataOkAt", now - 3600_000).commit() // hidden texts reached them before
        val o = FakeOutbox()
        queueText(me, o, 'S', "s=AAAAAAAA " + c.encode(), now, relayFirst = true)
        val r = flush(o, me, now).single()
        Outbox.onResult(o, r.id, ok = true, now = now, data = true) // handed over, no receipt ever comes
        assertEquals(listOf<Outgoing>(), flush(o, me, now + 5 * 60_000))
    }

    // ---- People ----

    @Test fun aPickUpInOnePersonsRoomNeverFinishesAnothersText() = runBlocking {
        val w = world()
        val o = FakeOutbox()
        queueText(w.view("Sam"), o, 'C', c.encode(), now)
        val sams = o.rows.values.single()
        assertNull(Relay.onAck(o, w.view("Mum"), sams.id, now, ours = true))
        assertTrue(o.rows.containsKey(sams.id))
    }

    @Test fun everyPersonHasTheirOwnNotifications() {
        val w = world()
        val ids = People.confirmed(w.me).map { People.note(it, 10) }
        assertEquals(3, ids.toSet().size)
        assertEquals(10, People.note(w.view("Sam"), 10)) // the first person keeps the old ids
    }

    @Test fun nobodyGettingSosMeansNothingCanStartOne() {
        val w = world()
        assertTrue(People.anySos(w.me))
        People.circles(w.me).forEach { People.setShare(w.me, it.id, it.share and People.SOS.inv()) }
        assertFalse(People.anySos(w.me))
        assertEquals("nobody", People.who(w.me, "S").en)
    }

    @Test fun aRemovedFirstPersonsSlotIsNeverReused() {
        val w = world()
        People.forget(w.view("Sam"))
        val next = People.add(w.me, "family")
        assertNotEquals("", next.id)
        assertFalse(People.ids(w.me).contains(""))
    }
}
