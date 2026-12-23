package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Live SOS audio connect speed: the gather cutoff, the listener's re-offers, and which offers the SOS phone answers. */
class LiveConnectTest {
    private val nowS = 1_800_000_000L
    private val fp = (1..32).joinToString(":") { String.format(java.util.Locale.ROOT, "%02X", it) }
    private val sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=fingerprint:sha-256 $fp\r\n"

    @Test
    fun gatherStopsAtTheFirstCandidateThatCrossesNats() {
        val host = "candidate:1 1 udp 2122260223 192.168.1.5 50000 typ host generation 0"
        val srflx = "candidate:2 1 udp 1686052607 203.0.113.7 40000 typ srflx raddr 192.168.1.5 rport 50000 generation 0"
        val relay = "candidate:3 1 udp 41885439 198.51.100.9 60000 typ relay raddr 203.0.113.7 rport 40000 generation 0"
        assertFalse("a host candidate never ends the wait", LiveAudio.enough(host, turn = true))
        assertFalse(LiveAudio.enough(host, turn = false))
        assertTrue("a relay ends it at once", LiveAudio.enough(relay, turn = true))
        assertFalse("with TURN set, a srflx alone isn't enough (two mobile networks need the relay)", LiveAudio.enough(srflx, turn = true))
        assertTrue("without TURN, a srflx is the best there will be", LiveAudio.enough(srflx, turn = false))
        assertEquals(1_500L, LiveAudio.gatherMs(turn = false))
        assertEquals("the cap waits a little longer only for a relay", 3_000L, LiveAudio.gatherMs(turn = true))
    }

    @Test
    fun listenerOffersEveryFiveSecondsUntilAnsweredOrThirty() {
        val until = LiveAudio.CONNECT_MS
        var sentAt: Long? = null
        val sends = mutableListOf<Long>()
        for (t in 0..40_000L step 1_000) {
            if (LiveAudio.reoffer(t, sentAt, answered = false, until = until)) {
                sends += t
                sentAt = t
            }
        }
        assertEquals(listOf(0L, 5_000L, 10_000L, 15_000L, 20_000L, 25_000L), sends)
        assertFalse("answered: no more offers", LiveAudio.reoffer(10_000, 0, answered = true, until = until))
        assertTrue("a send that failed (sentAt still null) goes again at the next tick", LiveAudio.reoffer(1_000, null, answered = false, until = until))
        assertFalse("never after the 30 s", LiveAudio.reoffer(until, null, answered = false, until = until))
    }

    private fun offer(call: String, sealedAt: Long): Message? {
        val (me, sam) = paired()
        val wire = Messages.seal(Pairing.load(People.get(me, ""))!!.sendKey, 'F', LiveAudio.body(call, 'o', sdp), time = sealedAt, plain = LiveAudio.PLAIN)
        return Messages.open(Pairing.load(People.get(sam, ""))!!.recvKey, wire, LiveAudio.PLAIN)
    }

    @Test
    fun sosPhoneAnswersAnOfferThatWasThereBeforeItStarted() {
        // The listener offered 100 s before the SOS phone's microphone service came up: box c's current value is
        // delivered when it starts watching, and it is still fresh, so it is answered.
        val m = offer("abcdEFGH", nowS - 100)!!
        val s = LiveAudio.parse(m, nowS)
        assertEquals('o', s!!.kind)
        assertTrue(LiveAudio.answers(s, m.time, last = null))
        assertFalse("the same offer delivered again isn't answered twice", LiveAudio.answers(s, m.time, last = m.time))
        val again = offer("ijklMNOP", nowS - 95)!!
        assertTrue("the listener's next re-offer replaces it", LiveAudio.answers(LiveAudio.parse(again, nowS), again.time, last = m.time))
        assertFalse("an older offer arriving late never wins", LiveAudio.answers(s, m.time, last = again.time))
    }

    @Test
    fun aRoundTripOverFiveSecondsStillConnects() {
        // The listener re-offers the same SDP as B and C while the SOS phone still builds its answer to A.
        val a = LiveAudio.parse(offer("abcdEFGH", nowS - 10), nowS)!!
        val c = LiveAudio.parse(offer("ijklMNOP", nowS), nowS)!!
        assertTrue("same SDP under a newer id: the call being built stays", LiveAudio.same(c, a.sdp))
        assertFalse("no call yet: a new one is built", LiveAudio.same(c, null))
        val redial = LiveAudio.Signal("qrstUVWX", 'o', sdp.replace("127.0.0.1", "10.0.0.2"))
        assertFalse("a different SDP (a redial's new pc) replaces it", LiveAudio.same(redial, a.sdp))

        val offered = setOf("abcdEFGH", "efghIJKL", "ijklMNOP")
        val answerA = LiveAudio.Signal("abcdEFGH", 'a', sdp)
        assertTrue("the answer to an older offer of this dial is taken", LiveAudio.takes(answerA, offered, answered = false))
        assertFalse("only the first answer", LiveAudio.takes(LiveAudio.Signal("ijklMNOP", 'a', sdp), offered, answered = true))
        assertFalse("never one to an offer this dial didn't send", LiveAudio.takes(LiveAudio.Signal("zzzzZZZZ", 'a', sdp), offered, answered = false))
        assertFalse("an offer is not an answer", LiveAudio.takes(LiveAudio.Signal("abcdEFGH", 'o', sdp), offered, answered = false))
    }

    @Test
    fun staleOrNonOfferSignalsAreIgnored() {
        val old = offer("abcdEFGH", nowS - LiveAudio.FRESH_S - 1)
        assertNull("older than FRESH_S: a leftover or a replay", LiveAudio.parse(old, nowS))
        assertFalse(LiveAudio.answers(LiveAudio.parse(old, nowS), old!!.time, last = null))
        val hang = LiveAudio.parse(Message('F', "x", nowS, LiveAudio.body("abcdEFGH", 'h')), nowS)
        assertFalse("a hang-up is not an offer", LiveAudio.answers(hang, nowS, last = null))
    }
}
