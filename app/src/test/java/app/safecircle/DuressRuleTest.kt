package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The duress rule (user, 2026-12-10): the real PIN turns a thing off; the duress PIN makes it look off on this phone,
 * keeps it running, and tells the circle in a message that looks like the real PIN's trace.
 */
class DuressRuleTest {
    private val now = 1_800_000_000_000L
    private val nowS = now / 1000
    private val c = CheckIn(80, 28.61394, 77.20902, 12, nowS - 30)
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

    /** Me and Sam, both with live audio on for each other. */
    private fun audio(): Triple<FakePrefs, FakePrefs, FakeOutbox> {
        val (me, sam) = paired()
        People.get(me, "").edit().putBoolean("audioMine", true).putBoolean("audioTheirs", true).commit()
        People.confirmed(sam).first().edit().putBoolean("audioMine", true).putBoolean("audioTheirs", true).commit()
        return Triple(me, sam, FakeOutbox())
    }

    private fun who(me: FakePrefs) = LiveAudio.targets(me, now).map { it.id }

    /** Sam's phone receives [row]; returns Sam's History line for it. */
    private fun deliver(sam: FakePrefs, row: Outgoing): Entry = runBlocking {
        val events = FakeEntries()
        assertEquals(Inbound.APPLIED, Inbox.process(sam, FakeSeen(), "+919000000100", row.text, nowS, events, same))
        events.rows.values.single()
    }

    /** What this phone's History shows for everything in [o] once sent (a hidden update "H" shows as a check-in, [History.isCheckIn]). */
    private fun shown(me: FakePrefs, o: FakeOutbox): List<Pair<String, Txt>> = runBlocking {
        val e = FakeEntries()
        o.all().forEach { History.sent(e, it, People.name(People.get(me, it.person)), now) }
        History.timeline(e.rows.values.toList(), "x").map { (if (History.isCheckIn(it)) "C" else it.type) to it.text }
    }

    @Test
    fun audioOffRealPinStopsItDuressPinLooksTheSameKeepsItAndTellsThem() = runBlocking {
        val (real, samR, o1) = audio()
        val (fake, samF, o2) = audio()
        for ((p, o) in listOf(real to o1, fake to o2)) Sos.start(p, o, now, c)
        val n1 = o1.rows.size
        assertTrue(LiveAudio.off(People.get(real, ""), o1, duress = false, now))
        assertTrue(LiveAudio.off(People.get(fake, ""), o2, duress = true, now))

        // This phone: the same switch, the same outbox look (row, sealed length), the same History line.
        for (p in listOf(real, fake)) {
            assertFalse(LiveAudio.looksOn(People.get(p, "")))
            assertEquals(LiveAudio.State.OFF, LiveAudio.state(People.get(p, "")))
        }
        assertEquals(n1 + 1, o1.rows.size)
        assertEquals(o1.rows.values.map { it.type }, o2.rows.values.map { it.type })
        assertEquals(o1.rows.values.map { it.text.length }, o2.rows.values.map { it.text.length })
        assertEquals(shown(real, o1), shown(fake, o2))

        // Real PIN: really off. Duress PIN: the stream goes on.
        assertEquals(emptyList<String>(), who(real))
        assertEquals(listOf(""), who(fake))

        // Their phones: the real D turns it off; the duress D keeps it on and is a duress (alarm) line.
        val r = deliver(samR, o1.rows.values.last())
        assertFalse(LiveAudio.theirs(People.confirmed(samR).first()))
        assertEquals("0", r.detail)
        val d = deliver(samF, o2.rows.values.last())
        assertTrue(LiveAudio.theirs(People.confirmed(samF).first()))
        assertEquals("duress", d.detail)
        assertEquals(Tone.ALARM, History.tone(d))
        assertEquals(R.string.history_audio_duress, History.describe(d, "x").id)
    }

    @Test
    fun aRealEndAfterADuressAudioOffReallyTurnsItOffAndSaysSo() = runBlocking {
        val (me, sam, o) = audio()
        Sos.start(me, o, now, c)
        LiveAudio.off(People.get(me, ""), o, duress = true, now)
        Sos.end(me, o, now + 1000, c, duress = true) // a duress end keeps it going, and says nothing more
        assertEquals(listOf(""), who(me))
        assertEquals(1, o.rows.values.count { it.type == "D" })
        Sos.end(me, o, now + 2000, c, duress = false)
        assertFalse(LiveAudio.mine(People.get(me, "")))
        assertEquals(emptyList<String>(), who(me))
        val off = o.rows.values.filter { it.type == "D" }
        assertEquals(2, off.size) // the normal D off, like a real switch-off
        deliver(sam, off.first())
        deliver(sam, off.last())
        assertFalse(LiveAudio.theirs(People.confirmed(sam).first()))
        // Switching it on again clears the pretence.
        assertTrue(LiveAudio.set(People.get(me, ""), o, true, now))
        assertTrue(LiveAudio.looksOn(People.get(me, "")))
    }

    /** Me, Sam (Partner), Mum (Family: alerts) and Kai (Friends: SOS only). */
    private fun world(): Triple<FakePrefs, Map<String, FakePrefs>, FakeOutbox> {
        val (me, sam) = paired()
        val mum = pairWith(me, "family", "Mum", "9000000001")
        val kai = pairWith(me, "friends", "Kai", "9000000002")
        return Triple(me, mapOf("Sam" to sam, "Mum" to mum, "Kai" to kai), FakeOutbox())
    }

    @Test
    fun shutdownAlertsOffRealPinStopsThemDuressPinLooksTheSameKeepsThemAndTellsTheCircle() = runBlocking {
        val (real, _, o1) = world()
        val (fake, phones, o2) = world()
        for (key in listOf(Shutdown.OFF_KEY, Shutdown.ON_KEY)) {
            Shutdown.set(real, key, false, duress = false)
            Shutdown.set(fake, key, false, duress = true)
            assertFalse(Shutdown.looksOn(real, key))
            assertFalse(Shutdown.looksOn(fake, key))
        }
        assertTrue(o1.rows.isEmpty() && o2.rows.isEmpty()) // nothing goes at once, either way

        // Real PIN: no X any more. Duress PIN: X still goes to everyone who gets alerts.
        assertFalse(Shutdown.queue(real, o1, now, c, on = false))
        assertFalse(Shutdown.queue(real, o1, now, c, on = true))
        assertTrue(Shutdown.queue(fake, FakeOutbox(), now, c, on = false))
        assertTrue(Shutdown.queue(fake, FakeOutbox(), now, c, on = true))

        // The next hourly check-in: the same people, the same lengths, the same History line. For the alert circle the
        // duress one is "X d=1", a hidden update's row.
        assertTrue(CheckIns.queue(real, o1, now, c))
        assertTrue(CheckIns.queue(fake, o2, now, c))
        assertEquals(o1.rows.values.map { People.name(People.get(real, it.person)) }, o2.rows.values.map { People.name(People.get(fake, it.person)) })
        assertEquals(o1.rows.values.map { it.text.length }, o2.rows.values.map { it.text.length })
        assertEquals(shown(real, o1), shown(fake, o2))
        val alerts = Shutdown.to(fake, now).map { it.id }.toSet()
        assertTrue(alerts.isNotEmpty())
        assertEquals(alerts, o2.rows.values.filter { it.type == "H" }.map { it.person }.toSet())

        // Mum's phone: a duress notice (alarm line), and it counts as hearing from me.
        val mumRow = o2.rows.values.first { People.name(People.get(fake, it.person)) == "Mum" }
        val mum = phones.getValue("Mum")
        val events = FakeEntries()
        assertEquals(Inbound.APPLIED, Inbox.process(mum, FakeSeen(), "+919000000100", mumRow.text, nowS, events, same))
        val e = events.rows.values.single()
        assertEquals("X", e.type)
        assertEquals("duress", e.detail)
        assertEquals(Tone.ALARM, History.tone(e))
        assertEquals(nowS, PartnerStatus.load(People.confirmed(mum).first()).heard)
        assertTrue(Shutdown.duress(Messages.open(Pairing.load(People.confirmed(mum).first())!!.recvKey, mumRow.text)!!))

        // Told once: the check-in after is a plain one again.
        val o3 = FakeOutbox()
        assertTrue(CheckIns.queue(fake, o3, now + 3_600_000, c))
        assertTrue(o3.rows.values.all { it.type == "C" })

        // Turning a switch on needs no PIN and clears the pretence.
        Shutdown.set(fake, Shutdown.OFF_KEY, true)
        assertTrue(Shutdown.looksOn(fake, Shutdown.OFF_KEY))
    }
}
