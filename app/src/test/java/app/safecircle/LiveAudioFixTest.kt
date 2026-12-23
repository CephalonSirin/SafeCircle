package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M23a review fixes: duress parity of the audio log and the off switch, D ordering, shutdown marks, real SDP size. */
class LiveAudioFixTest {
    private val now = 1_800_000_000_000L
    private val nowS = now / 1000
    private val c = CheckIn(80)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    private fun setup(): Triple<FakePrefs, FakePrefs, FakeOutbox> {
        val (me, sam) = paired()
        People.get(me, "").edit().putBoolean("audioMine", true).putBoolean("audioTheirs", true).commit()
        return Triple(me, sam, FakeOutbox())
    }

    private fun who(me: FakePrefs) = LiveAudio.targets(me, now).map { it.id }

    /** This phone's own History lines around an "I'm safe", as Talk writes them (connect, every tick, hang-up). */
    private fun ownRows(duress: Boolean): List<String> = runBlocking {
        val (me, _, o) = setup()
        Sos.start(me, o, now, c)
        val a = LiveAudio.Audit()
        val rows = mutableListOf<String>()
        if (a.started("call0001", "", Sos.shown(me))) rows += "started"
        Sos.end(me, o, now + 1000, c, duress)
        rows += a.hidden(Sos.shown(me)).map { "ended" } // the next tick
        if (a.ended("call0001")) rows += "ended" // the call hangs up (real PIN: now; duress: whenever)
        if (a.started("call0002", "", Sos.shown(me))) rows += "started" // someone connects after the PIN
        if (a.ended("call0002")) rows += "ended"
        rows
    }

    @Test
    fun ownAudioLinesLookTheSameAfterEitherPin() {
        assertEquals(listOf("started", "ended"), ownRows(duress = false))
        assertEquals(ownRows(duress = false), ownRows(duress = true))
        // A hidden SOS from the start (duress PIN elsewhere) never writes any.
        val a = LiveAudio.Audit()
        assertFalse(a.started("call0003", "", shown = false))
        assertFalse(a.ended("call0003"))
        assertEquals(emptyMap<String, String>(), a.hidden(shown = false))
    }

    // The off switch during an SOS (real vs duress PIN) and the real end after it: DuressRuleTest (m23a-duress).

    @Test
    fun sameSecondCopiesConvergeInAnyOrder() = runBlocking {
        fun final(order: List<Boolean>): Pair<Boolean, String?> = runBlocking {
            val (me, sam) = paired()
            val key = Pairing.load(People.get(me, ""))!!.sendKey
            val on = Messages.seal(key, 'D', LiveAudio.optIn(true), time = nowS, id = "AAAAAAAA")
            val off = Messages.seal(key, 'D', LiveAudio.optIn(false), time = nowS, id = "BBBBBBBB")
            for (first in order) Inbox.process(sam, FakeSeen(), "relay", if (first) on else off, nowS, FakeEntries(), same)
            val p = People.get(sam, "")
            LiveAudio.theirs(p) to p.getString("audioTheirsId", null)
        }
        assertEquals(false to "BBBBBBBB", final(listOf(true, false)))
        assertEquals(final(listOf(true, false)), final(listOf(false, true)))
    }

    @Test
    fun twoSwitchOffsAMinuteApartAreNotForced() {
        val p = FakePrefs()
        Shutdown.started(p, 5)
        assertTrue(Shutdown.mark(p, 5, now))
        assertEquals(Shutdown.Off.CLEAN, Shutdown.afterBoot(p, 6))
        assertTrue("switched off again 30 s after the restart: its own clean switch-off", Shutdown.mark(p, 6, now + 30_000))
        assertEquals(Shutdown.Off.CLEAN, Shutdown.afterBoot(p, 7))
    }

    /** An audio-only answer as libwebrtc writes it: Opus plus the codecs it always lists, 12 candidates incl. TCP and TURN. */
    private val realSdp = listOf(
        "v=0", "o=- 4611731400430051336 2 IN IP4 127.0.0.1", "s=-", "t=0 0", "a=group:BUNDLE 0", "a=extmap-allow-mixed", "a=msid-semantic: WMS",
        "m=audio 9 UDP/TLS/RTP/SAVPF 111 63 9 0 8 13 110 126", "c=IN IP4 0.0.0.0", "a=rtcp:9 IN IP4 0.0.0.0",
        "a=candidate:3442447574 1 udp 2122260223 192.168.1.37 49152 typ host generation 0 ufrag Ab3d network-id 1 network-cost 10",
        "a=candidate:1599838130 1 udp 2122194687 10.120.44.18 41234 typ host generation 0 ufrag Ab3d network-id 3 network-cost 900",
        "a=candidate:2390473561 1 udp 2122129151 2001:db8:d8e:3a1c:9f2e:61ab:4c7d:12ef 53311 typ host generation 0 ufrag Ab3d network-id 2 network-cost 10",
        "a=candidate:842163049 1 udp 2122063615 2001:db8:2e0:9b51:b3c4:7d10:8e2a:5f61 38127 typ host generation 0 ufrag Ab3d network-id 4 network-cost 900",
        "a=candidate:2297013142 1 tcp 1518280447 192.168.1.37 9 typ host tcptype active generation 0 ufrag Ab3d network-id 1 network-cost 10",
        "a=candidate:4233069003 1 tcp 1518214911 10.120.44.18 9 typ host tcptype active generation 0 ufrag Ab3d network-id 3 network-cost 900",
        "a=candidate:3158233462 1 tcp 1518149375 2001:db8:d8e:3a1c:9f2e:61ab:4c7d:12ef 9 typ host tcptype active generation 0 ufrag Ab3d network-id 2 network-cost 10",
        "a=candidate:1876313031 1 udp 1686052607 198.51.100.30 49152 typ srflx raddr 192.168.1.37 rport 49152 generation 0 ufrag Ab3d network-id 1 network-cost 10",
        "a=candidate:2654812230 1 udp 1685987071 203.0.113.10 41234 typ srflx raddr 10.120.44.18 rport 41234 generation 0 ufrag Ab3d network-id 3 network-cost 900",
        "a=candidate:3987201644 1 udp 41885439 203.0.113.20 50021 typ relay raddr 198.51.100.30 rport 49152 generation 0 ufrag Ab3d network-id 1 network-cost 10",
        "a=candidate:1120436598 1 udp 25108223 203.0.113.20 60512 typ relay raddr 198.51.100.30 rport 49153 generation 0 ufrag Ab3d network-id 1 network-cost 10",
        "a=candidate:552671408 1 udp 8331263 203.0.113.20 61873 typ relay raddr 198.51.100.30 rport 49154 generation 0 ufrag Ab3d network-id 1 network-cost 10",
        "a=ice-ufrag:Ab3d", "a=ice-pwd:q8Zr4xLw2Vn7pK1sYc6tHd0J", "a=ice-options:trickle renomination",
        "a=fingerprint:sha-256 " + (1..32).joinToString(":") { String.format(java.util.Locale.ROOT, "%02X", it * 7 % 256) },
        "a=setup:active", "a=mid:0",
        "a=extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level", "a=extmap:2 http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time",
        "a=extmap:3 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01", "a=extmap:4 urn:ietf:params:rtp-hdrext:sdes:mid",
        "a=sendonly", "a=msid:- mic", "a=rtcp-mux", "a=rtcp-rsize",
        "a=rtpmap:111 opus/48000/2", "a=rtcp-fb:111 transport-cc", "a=fmtp:111 minptime=10;useinbandfec=1",
        "a=rtpmap:63 red/48000/2", "a=fmtp:63 111/111", "a=rtpmap:9 G722/8000", "a=rtpmap:0 PCMU/8000", "a=rtpmap:8 PCMA/8000",
        "a=rtpmap:13 CN/8000", "a=rtpmap:110 telephone-event/48000", "a=rtpmap:126 telephone-event/8000",
        "a=ssrc:1234567890 cname:Qw3rTy7uIoP9aSdF", "a=ssrc:1234567890 msid:- mic",
    ).joinToString("\r\n", postfix = "\r\n")

    @Test
    fun aRealSdpFitsTheSealedSignal() {
        val (me, sam) = paired()
        val body = LiveAudio.body("abcdEFGH", 'a', realSdp)
        val wire = Messages.seal(Pairing.load(People.get(me, ""))!!.sendKey, 'F', body, time = nowS, plain = LiveAudio.PLAIN) // throws if too long
        val s = LiveAudio.parse(Messages.open(Pairing.load(People.get(sam, ""))!!.recvKey, wire, LiveAudio.PLAIN), nowS)
        assertNotNull(s)
        assertEquals(realSdp, s!!.sdp)
        println("real SDP ${realSdp.length} bytes -> signal body ${body.length} of ${LiveAudio.PLAIN}")
        assertTrue("room to spare", body.length < LiveAudio.PLAIN * 3 / 4)
    }
}
