package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M23a live SOS audio: the microphone may only be heard during an SOS, by people who agreed on both phones. */
class LiveAudioTest {
    private val now = 1_800_000_000_000L
    private val nowS = now / 1000
    private val c = CheckIn(80)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    private fun setup(mine: Boolean = true, theirs: Boolean = true): Triple<FakePrefs, FakePrefs, FakeOutbox> {
        val (me, sam) = paired()
        People.get(me, "").edit().putBoolean("audioMine", mine).putBoolean("audioTheirs", theirs).commit()
        return Triple(me, sam, FakeOutbox())
    }

    private fun who(me: FakePrefs) = LiveAudio.targets(me, now).map { it.id }

    @Test
    fun startsOnlyWithAnSosAndStopsWithIt() = runBlocking {
        val (me, _, o) = setup()
        assertEquals("no SOS, no audio", emptyList<String>(), who(me))
        Sos.arm(me, now)
        assertEquals("a countdown isn't an SOS", emptyList<String>(), who(me))
        Sos.disarm(me) // cancelled countdown
        assertEquals(emptyList<String>(), who(me))
        Sos.practice(me, o, now, c)
        assertEquals("a practice alert never opens the microphone", emptyList<String>(), who(me))
        Sos.start(me, o, now, c)
        assertEquals(listOf(""), who(me))
        Sos.end(me, o, now + 1000, c, duress = false)
        assertEquals("the real PIN ends it", emptyList<String>(), who(me))
    }

    @Test
    fun duressEndKeepsItAndHiddenSosStartsIt() = runBlocking {
        val (me, _, o) = setup()
        Sos.start(me, o, now, c)
        Sos.end(me, o, now + 1000, c, duress = true)
        assertFalse("the screen shows it ended", Sos.shown(me))
        assertEquals("but the hidden SOS keeps the audio (the one allowed difference)", listOf(""), who(me))

        val (me2, _, o2) = setup()
        Sos.startHidden(me2, o2, now, c, row = null)
        assertEquals("a duress PIN's hidden SOS starts it like a real one", listOf(""), who(me2))
    }

    @Test
    fun duressParityExceptTheIndicator() = runBlocking {
        // Real and duress PIN after the same SOS: the same texts queued, the same screen; only the audio (and its indicator) differ.
        val (real, _, o1) = setup()
        val (fake, _, o2) = setup()
        for ((p, o) in listOf(real to o1, fake to o2)) Sos.start(p, o, now, c)
        Sos.end(real, o1, now + 1000, c, duress = false)
        Sos.end(fake, o2, now + 1000, c, duress = true)
        assertEquals(o1.rows.values.map { it.type }, o2.rows.values.map { it.type })
        assertEquals(o1.rows.values.map { it.text.length }, o2.rows.values.map { it.text.length })
        assertEquals(Sos.shown(real), Sos.shown(fake))
        assertTrue(who(real).isEmpty())
        assertFalse(who(fake).isEmpty())
    }

    @Test
    fun needsBothSwitches() = runBlocking {
        for ((mine, theirs) in listOf(false to false, true to false, false to true)) {
            val (me, _, o) = setup(mine, theirs)
            Sos.start(me, o, now, c)
            assertEquals("mine=$mine theirs=$theirs", emptyList<String>(), who(me))
        }
        val (me, _, o) = setup()
        // Default is off on both sides.
        val (a, _) = paired()
        Sos.start(a, o, now, c)
        assertEquals(emptyList<String>(), LiveAudio.targets(a, now).map { it.id })
        assertEquals(LiveAudio.State.OFF, LiveAudio.state(People.get(a, "")))
        assertEquals(LiveAudio.State.ON, LiveAudio.state(People.get(me, "")))
    }

    @Test
    fun revocationStopsAndTellsBothSides() = runBlocking {
        val (me, sam, o) = setup()
        val samSide = People.get(sam, "")
        samSide.edit().putBoolean("audioMine", true).putBoolean("audioTheirs", true).commit()
        Sos.start(me, o, now, c)
        assertEquals(listOf(""), who(me))

        // I switch it off: at once off here (stream stops within a second), and a D "on=0" is queued for Sam.
        assertTrue(LiveAudio.set(People.get(me, ""), o, false, now))
        assertEquals(emptyList<String>(), who(me))
        val row = o.rows.values.single { it.type == "D" }
        assertFalse("not urgent: no SMS rush, but it is retried", Outbox.urgent(row.type))

        // Sam's phone takes it: their side learns it, logs it in History, and can no longer listen.
        samSide.edit().putString("partnerSos", PartnerSos("abcdEFGH", nowS, true, false).encode()).commit()
        assertTrue(LiveAudio.canListen(samSide))
        val events = FakeEntries()
        assertEquals(Inbound.APPLIED, Inbox.process(sam, FakeSeen(), "relay", row.text, nowS + 5, events, same))
        assertFalse(LiveAudio.theirs(samSide))
        assertFalse(LiveAudio.canListen(samSide))
        val e = events.rows.values.single()
        assertEquals("D" to "0", e.type to e.detail)
        assertEquals(History.Tab.SOS, History.tab(e.type))

        // An older "on" arriving late changes nothing.
        val key = Pairing.load(People.get(me, ""))!!.sendKey
        val old = Messages.seal(key, 'D', LiveAudio.optIn(true), time = nowS - 60)
        Inbox.process(sam, FakeSeen(), "relay", old, nowS + 6, events, same)
        assertFalse(LiveAudio.theirs(samSide))
    }

    @Test
    fun theirRevocationStopsMine() = runBlocking {
        val (me, sam, o) = setup()
        Sos.start(me, o, now, c)
        val key = Pairing.load(People.get(sam, ""))!!.sendKey
        Inbox.process(me, FakeSeen(), "relay", Messages.seal(key, 'D', LiveAudio.optIn(false), time = nowS), nowS, FakeEntries(), same)
        assertEquals(emptyList<String>(), who(me))
    }

    private val fp = (1..32).joinToString(":") { String.format(java.util.Locale.ROOT, "%02X", it) }
    private fun sdp(vararg fps: String, pad: Int = 0) =
        "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" + fps.joinToString("") { "a=fingerprint:sha-256 $it\r\n" } +
            (1..pad).joinToString("") { "a=candidate:$it 1 udp 2122260223 192.168.1.$it 5${it}000 typ host generation 0\r\n" }

    @Test
    fun signallingIsSealedFixedSizeAndFingerprinted() {
        val (me, sam) = paired()
        val mine = Pairing.load(People.get(me, ""))!!
        val theirs = Pairing.load(People.get(sam, ""))!!
        val small = Messages.seal(mine.sendKey, 'F', LiveAudio.body("abcdEFGH", 'o', sdp(fp)), time = nowS, plain = LiveAudio.PLAIN)
        val big = Messages.seal(mine.sendKey, 'F', LiveAudio.body("abcdEFGH", 'o', sdp(fp, pad = 12)), time = nowS, plain = LiveAudio.PLAIN)
        val hang = Messages.seal(mine.sendKey, 'F', LiveAudio.body("abcdEFGH", 'h'), time = nowS, plain = LiveAudio.PLAIN)
        assertEquals("the Firebase rule's fixed length", 4134, Relay.payload(small).length)
        assertEquals(Relay.payload(small).length, Relay.payload(big).length)
        assertEquals(Relay.payload(small).length, Relay.payload(hang).length)

        val s = LiveAudio.parse(Messages.open(theirs.recvKey, big, LiveAudio.PLAIN), nowS)
        assertNotNull(s)
        assertEquals('o', s!!.kind)
        assertEquals(sdp(fp, pad = 12), s.sdp)
        assertEquals(fp, LiveAudio.fingerprint(s.sdp!!))
        assertNull("not the pair key", Messages.open(randomBytes(32), big, LiveAudio.PLAIN))
        assertNull("an ordinary-size message can't pass as signalling", Messages.open(theirs.recvKey, big))
        assertNull("stale offer (replay)", LiveAudio.parse(Messages.open(theirs.recvKey, big, LiveAudio.PLAIN), nowS + LiveAudio.FRESH_S + 1))
        assertEquals('h', LiveAudio.parse(Messages.open(theirs.recvKey, hang, LiveAudio.PLAIN), nowS)!!.kind)
    }

    @Test
    fun fingerprintRules() {
        val other = fp.replaceFirst("01", "FF")
        assertEquals(fp, LiveAudio.fingerprint(sdp(fp)))
        assertEquals("the same one twice (per section) is fine", fp, LiveAudio.fingerprint(sdp(fp, fp)))
        assertNull("none", LiveAudio.fingerprint(sdp()))
        assertNull("two different", LiveAudio.fingerprint(sdp(fp, other)))
        assertNull("not sha-256", LiveAudio.fingerprint("a=fingerprint:sha-1 AB:CD\r\n"))
        // An offer without a fingerprint never parses.
        val noFp = Message('F', "abcdEFGH", nowS, LiveAudio.body("abcdEFGH", 'o', sdp()))
        assertNull(LiveAudio.parse(noFp, nowS))
        assertNull("bad data", LiveAudio.unpack("!!!"))
    }

    @Test
    fun turnAndHistory() {
        assertEquals(emptyList<String>(), LiveAudio.urls("", "turn", "turns"))
        assertEquals(listOf("turn:a:80", "turns:a:443?transport=tcp"), LiveAudio.urls(" turn:a:80, turns:a:443?transport=tcp ,stun:x", "turn", "turns"))
        val e = LiveAudio.entry("abcdEFGH", true, mine = true, "Sam", now)
        assertEquals(History.Tab.SOS, History.tab(e.type))
        assertTrue(e.outgoing)
        assertTrue(LiveAudio.entry("abcdEFGH", false, mine = true, "Sam", now).id != e.id)
    }
}
