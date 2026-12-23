package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** M23b live SOS video: only with live audio, only both video switches, the duress rule, small signalling, nothing recorded. */
class LiveVideoTest {
    private val now = 1_800_000_000_000L
    private val nowS = now / 1000
    private val c = CheckIn(80)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    /** Me and Sam: audio on both ways; video as given. */
    private fun setup(videoMine: Boolean = true, videoTheirs: Boolean = true): Triple<FakePrefs, FakePrefs, FakeOutbox> {
        val (me, sam) = paired()
        People.get(me, "").edit().putBoolean("audioMine", true).putBoolean("audioTheirs", true)
            .putBoolean("videoMine", videoMine).putBoolean("videoTheirs", videoTheirs).commit()
        People.confirmed(sam).first().edit().putBoolean("audioMine", true).putBoolean("audioTheirs", true)
            .putBoolean("videoMine", videoTheirs).putBoolean("videoTheirs", videoMine).commit()
        return Triple(me, sam, FakeOutbox())
    }

    private fun see(me: FakePrefs) = LiveAudio.videoTargets(me, now).map { it.id }

    /** Sam's phone takes [row]; Sam's History line for it. */
    private fun deliver(sam: FakePrefs, row: Outgoing): Entry = runBlocking {
        val events = FakeEntries()
        assertEquals(Inbound.APPLIED, Inbox.process(sam, FakeSeen(), "relay", row.text, nowS, events, same))
        events.rows.values.single()
    }

    private fun shown(me: FakePrefs, o: FakeOutbox) = runBlocking {
        val e = FakeEntries()
        o.all().forEach { History.sent(e, it, People.name(People.get(me, it.person)), now) }
        History.timeline(e.rows.values.toList(), "x").map { it.type to it.text }
    }

    @Test
    fun videoOnlyDuringAnSosWithAudioAndBothVideoSwitches() = runBlocking {
        val (me, _, o) = setup()
        assertEquals("no SOS, no camera", emptyList<String>(), see(me))
        Sos.start(me, o, now, c)
        assertEquals(listOf(""), see(me))
        for ((mine, theirs) in listOf(false to true, true to false, false to false)) {
            val (m2, _, o2) = setup(mine, theirs)
            Sos.start(m2, o2, now, c)
            assertEquals("video mine=$mine theirs=$theirs", emptyList<String>(), see(m2))
            assertEquals("audio is untouched by video", listOf(""), LiveAudio.targets(m2, now).map { it.id })
        }
        // Audio off takes video with it, and video can't go on while audio is off.
        val p = People.get(me, "")
        LiveAudio.set(p, o, false, now)
        assertEquals(emptyList<String>(), see(me))
        assertFalse(LiveAudio.videoMine(p))
        LiveAudio.setVideo(p, o, true, now)
        assertFalse("no video without audio", LiveAudio.videoMine(p))
        LiveAudio.set(p, o, true, now)
        assertFalse("audio back on doesn't bring video back", LiveAudio.videoLooksOn(p))
        Sos.end(me, o, now + 1000, c, duress = false)
        assertEquals(emptyList<String>(), see(me))
    }

    @Test
    fun theListenerMayAskOnlyWithTheirSosAndBothSwitches() {
        val (_, sam) = setup()
        val p = People.confirmed(sam).first()
        assertFalse("no SOS from them: nothing to ask", LiveAudio.canWatch(p))
        p.edit().putString("partnerSos", PartnerSos("abcdEFGH", nowS, true, false).encode()).commit()
        assertTrue(LiveAudio.canWatch(p))
        p.edit().putBoolean("videoTheirs", false).commit()
        assertFalse(LiveAudio.canWatch(p))
        assertTrue("audio still fine", LiveAudio.canListen(p))
        // Nothing is shown until they ask: the request starts empty.
        assertEquals(0L, Listen.Watch().at)
    }

    @Test
    fun autoStopRules() {
        val asked = now - 60_000
        assertNull(LiveAudio.videoStop(now, asked, 80, false, 0))
        assertNull(LiveAudio.videoStop(asked + LiveAudio.VIDEO_MS - 1, asked, 80, false, 0))
        assertEquals('t', LiveAudio.videoStop(asked + LiveAudio.VIDEO_MS, asked, 80, false, 0))
        assertEquals('b', LiveAudio.videoStop(now, asked, 19, false, 0))
        assertNull("charging: fine", LiveAudio.videoStop(now, asked, 19, true, 0))
        assertNull(LiveAudio.videoStop(now, asked, 20, false, 0))
        assertNull("unknown battery isn't low", LiveAudio.videoStop(now, asked, Int.MIN_VALUE, false, 0))
        assertNull("moderate heat", LiveAudio.videoStop(now, asked, 80, false, 2))
        assertEquals('h', LiveAudio.videoStop(now, asked, 80, false, LiveAudio.THERMAL_SEVERE))
        assertEquals(10L, LiveAudio.minutesLeft(0, 0))
        assertEquals(1L, LiveAudio.minutesLeft(0, LiveAudio.VIDEO_MS - 1))
        assertEquals(0L, LiveAudio.minutesLeft(0, LiveAudio.VIDEO_MS + 5))
    }

    @Test
    fun profileFollowsThePath() {
        val direct = LiveAudio.videoProfile(relayed = false)
        val relay = LiveAudio.videoProfile(relayed = true)
        assertEquals(LiveAudio.Profile(960, 540, 24, 800_000, 1280, 720, 30), direct)
        assertEquals("TURN keeps the small profile", LiveAudio.Profile(320, 240, 10, 150_000, 640, 480, 15), relay)
        assertEquals(LiveAudio.Enc(800_000, 24, 1.0), LiveAudio.encoding(direct, relayed = false))
        assertEquals(LiveAudio.Enc(150_000, 10, 1.0), LiveAudio.encoding(relay, relayed = true))
        assertEquals("a TURN call beside a direct one is scaled down, never sent sharp", LiveAudio.Enc(150_000, 10, 2.25), LiveAudio.encoding(direct, relayed = true))
        assertEquals("never scaled up", 1.0, LiveAudio.encoding(relay, relayed = false).scale, 0.0)
    }

    @Test
    fun videoAskedAgainAfterARedialOnlyIfItWasOnAndWithinItsTenMinutes() {
        val at = 1_000_000L
        assertFalse("never on: not asked", LiveAudio.rewatch(0, at))
        assertTrue(LiveAudio.rewatch(at, at + 5_000))
        assertTrue(LiveAudio.rewatch(at, at + LiveAudio.VIDEO_MS - 1))
        assertFalse("its 10 minutes ran out", LiveAudio.rewatch(at, at + LiveAudio.VIDEO_MS))
    }

    @Test
    fun relayedPathAndCodecOrder() {
        fun stats(type: String) = listOf(
            LiveAudio.Stat("T", "transport", mapOf("selectedCandidatePairId" to "P")),
            LiveAudio.Stat("P", "candidate-pair", mapOf("localCandidateId" to "L", "remoteCandidateId" to "R")),
            LiveAudio.Stat("L", "local-candidate", mapOf("candidateType" to "host")),
            LiveAudio.Stat("R", "remote-candidate", mapOf("candidateType" to type)),
        )
        assertEquals(true, LiveAudio.relayed(stats("relay")))
        assertEquals(false, LiveAudio.relayed(stats("srflx")))
        assertNull("no stats: unknown, never 'direct'", LiveAudio.relayed(emptyList()))
        assertNull("no pair selected yet: unknown", LiveAudio.relayed(listOf(LiveAudio.Stat("T", "transport", mapOf()))))
        assertNull("a pair id the stats don't hold: unknown", LiveAudio.relayed(stats("relay").filter { it.id != "P" }))

        val all = listOf(
            "VP9" to mapOf(), "H264" to mapOf("profile-level-id" to "640c1f", "packetization-mode" to "1"), "rtx" to mapOf(),
            "VP8" to mapOf(), "H264" to mapOf("profile-level-id" to "42e01f", "packetization-mode" to "1"), "AV1" to mapOf(),
            "H264" to mapOf("profile-level-id" to "42e01f", "packetization-mode" to "0"), "red" to mapOf(), "ulpfec" to mapOf(), "H265" to mapOf(),
        )
        val order = LiveAudio.videoCodecs(all, { it.first }, { it.second })
        assertEquals(listOf("H264", "VP8", "rtx", "red", "ulpfec"), order.map { it.first })
        assertEquals("42e01f", order.first().second["profile-level-id"])
    }

    @Test
    fun theVideoSwitchTravelsInDAndOldAppsMeanOff() = runBlocking {
        val (me, sam) = paired()
        val key = Pairing.load(People.get(me, ""))!!.sendKey
        val p = People.confirmed(sam).first()
        fun d(body: String, t: Long) = Messages.seal(key, 'D', body, time = t)
        val events = FakeEntries()
        Inbox.process(sam, FakeSeen(), "relay", d("on=1", nowS), nowS, events, same) // an M23a phone
        assertTrue(LiveAudio.theirs(p))
        assertFalse("an older app never says v: video off", LiveAudio.videoTheirs(p))
        Inbox.process(sam, FakeSeen(), "relay", d(LiveAudio.optIn(true, video = true), nowS + 1), nowS + 1, events, same)
        assertTrue(LiveAudio.videoTheirs(p))
        Inbox.process(sam, FakeSeen(), "relay", d("on=0 v=1", nowS + 2), nowS + 2, events, same)
        assertFalse("no video without audio", LiveAudio.videoTheirs(p))
        assertEquals("on=0 v=0", LiveAudio.optIn(false, video = true))
        val lines = events.rows.values.sortedBy { it.time }.map { it.detail }
        assertEquals(listOf("1", "1v", "0"), lines)
        assertEquals(R.string.video_they_on, History.describe(events.rows.values.first { it.detail == "1v" }, "x").id)
    }

    @Test
    fun videoSignalsParse() {
        fun parse(body: String, t: Long = nowS) = LiveAudio.parse(Message('F', "abcdEFGH", t, body), nowS)
        val on = parse(LiveAudio.video("abcdEFGH", true, 'f'))!!
        assertEquals('v', on.kind)
        assertTrue(on.on)
        assertEquals('f', on.cam)
        assertEquals('b', parse("c=abcdEFGH k=v on=1 cam=b")!!.cam)
        val stop = parse(LiveAudio.video("abcdEFGH", false, why = 'b'))!!
        assertFalse(stop.on)
        assertEquals('b', stop.why)
        assertNull(parse("c=abcdEFGH k=v on=0")!!.why)
        assertNull("on=1 needs a camera", parse("c=abcdEFGH k=v on=1"))
        assertNull("unknown camera", parse("c=abcdEFGH k=v on=1 cam=x"))
        assertNull("unknown reason", parse("c=abcdEFGH k=v on=0 r=z"))
        assertNull(parse("c=abcdEFGH k=v on=2 cam=b"))
        assertNull(parse("c=abcdEFGH k=v cam=b"))
        assertNull("bad call id", parse("c=abc k=v on=1 cam=b"))
        assertNull("stale", parse(LiveAudio.video("abcdEFGH", true), nowS - LiveAudio.FRESH_S - 1))
        assertNull("unknown kind", parse("c=abcdEFGH k=x"))
    }

    @Test
    fun videoOffRealPinStopsItDuressPinLooksTheSameKeepsItAndTellsThem() = runBlocking {
        val (real, samR, o1) = setup()
        val (fake, samF, o2) = setup()
        for ((p, o) in listOf(real to o1, fake to o2)) Sos.start(p, o, now, c)
        assertTrue(LiveAudio.offVideo(People.get(real, ""), o1, duress = false, now))
        assertTrue(LiveAudio.offVideo(People.get(fake, ""), o2, duress = true, now))

        // This phone: the same switches, the same outbox look, the same History.
        for (p in listOf(real, fake)) {
            assertFalse(LiveAudio.videoLooksOn(People.get(p, "")))
            assertTrue("audio untouched", LiveAudio.looksOn(People.get(p, "")))
        }
        assertEquals(o1.rows.values.map { it.type }, o2.rows.values.map { it.type })
        assertEquals(o1.rows.values.map { it.text.length }, o2.rows.values.map { it.text.length })
        assertEquals(shown(real, o1), shown(fake, o2))

        // Real PIN: really off. Duress PIN: the camera may go on.
        assertEquals(emptyList<String>(), see(real))
        assertEquals(listOf(""), see(fake))

        // Their phones: the real D: audio only; the duress D: still on, a duress (alarm) line about video.
        val r = deliver(samR, o1.rows.values.last())
        assertFalse(LiveAudio.videoTheirs(People.confirmed(samR).first()))
        assertEquals("1a", r.detail)
        val d = deliver(samF, o2.rows.values.last())
        assertTrue(LiveAudio.videoTheirs(People.confirmed(samF).first()))
        assertEquals("duressv", d.detail)
        assertEquals(Tone.ALARM, History.tone(d))
        assertEquals(R.string.history_video_duress, History.describe(d, "x").id)

        // A real end of the SOS: really off, and said so.
        Sos.end(fake, o2, now + 1000, c, duress = false)
        assertFalse(LiveAudio.videoMine(People.get(fake, "")))
        assertTrue("audio switch stays", LiveAudio.mine(People.get(fake, "")))
        deliver(samF, o2.rows.values.last { it.type == "D" })
        assertFalse(LiveAudio.videoTheirs(People.confirmed(samF).first()))
    }

    @Test
    fun audioOffUnderDuressHidesVideoTooAndLooksLikeTheRealOne() = runBlocking {
        val (real, _, o1) = setup()
        val (fake, _, o2) = setup()
        for ((p, o) in listOf(real to o1, fake to o2)) Sos.start(p, o, now, c)
        LiveAudio.off(People.get(real, ""), o1, duress = false, now)
        LiveAudio.off(People.get(fake, ""), o2, duress = true, now)
        assertEquals(emptyList<String>(), see(real))
        assertEquals("the duress PIN keeps the camera available", listOf(""), see(fake))
        // Switching audio back on: video looks off on both phones alike.
        LiveAudio.set(People.get(real, ""), o1, true, now)
        LiveAudio.set(People.get(fake, ""), o2, true, now)
        for (p in listOf(real, fake)) {
            assertTrue(LiveAudio.looksOn(People.get(p, "")))
            assertFalse(LiveAudio.videoLooksOn(People.get(p, "")))
        }
        assertEquals(o1.rows.values.map { it.type }, o2.rows.values.map { it.type })
        assertEquals(o1.rows.values.map { it.text.length }, o2.rows.values.map { it.text.length })
        assertEquals(shown(real, o1), shown(fake, o2))
    }

    @Test
    fun videoHistoryLinesFollowTheAudioDuressRule() {
        val e = LiveAudio.videoEntry("abcdEFGH", true, mine = true, "Sam", now)
        assertEquals(History.Tab.SOS, History.tab(e.type))
        assertEquals(R.string.history_video_mine_started, History.describe(e, "x").id)
        assertEquals(R.string.history_video_ended, History.describe(LiveAudio.videoEntry("abcdEFGH", false, mine = false, "Sam", now), "x").id)
        assertTrue("a second showing in the same call is its own line", e.id != LiveAudio.videoEntry("abcdEFGH", true, mine = true, "Sam", now + 5_000).id)
        // Like audio: no lines while the SOS is hidden (duress), and hiding it ends the open ones.
        val a = LiveAudio.Audit()
        assertTrue(a.started("abcdEFGH", "", shown = true))
        assertEquals(mapOf("abcdEFGH" to ""), a.hidden(shown = false))
        assertFalse(a.started("abcdEFGH", "", shown = false))
    }

    /** A libwebrtc-style audio+video answer: every codec (9 video ones, each with rtx), 12 unique candidates in each section. */
    private val avSdp: String = run {
        val cands = (1..12).map { i ->
            val type = listOf("host", "srflx", "relay")[i % 3]
            "a=candidate:${1000000007L * i % 4294967291L} 1 ${if (i % 4 == 0) "tcp" else "udp"} ${2122260223 - i * 65536} 2001:db8:${i}a:3a1c:9f2e:61ab:4c7d:${i}ef ${40000 + i * 911} typ $type" +
                (if (type == "host") "" else " raddr 192.0.2.$i rport ${50000 + i}") + " generation 0 ufrag Ab3d network-id ${i % 4} network-cost ${if (i % 2 == 0) 10 else 900}"
        }
        val fp = "a=fingerprint:sha-256 " + (1..32).joinToString(":") { String.format(java.util.Locale.ROOT, "%02X", it * 7 % 256) }
        val common = listOf("c=IN IP4 0.0.0.0", "a=rtcp:9 IN IP4 0.0.0.0") + cands +
            listOf("a=ice-ufrag:Ab3d", "a=ice-pwd:q8Zr4xLw2Vn7pK1sYc6tHd0J", "a=ice-options:trickle renomination", fp, "a=setup:active")
        val codecs = listOf("VP8" to "", "VP9" to "profile-id=0", "VP9" to "profile-id=2", "AV1" to "level-idx=5;profile=0;tier=0",
            "H264" to "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42001f", "H264" to "level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=42001f",
            "H264" to "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f", "H264" to "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640c1f",
            "H265" to "level-id=93;profile-id=1;tier-flag=0;tx-mode=SRST")
        val video = codecs.withIndex().flatMap { (i, c) ->
            val pt = 96 + i * 2
            listOf("a=rtpmap:$pt ${c.first}/90000", "a=rtcp-fb:$pt goog-remb", "a=rtcp-fb:$pt transport-cc", "a=rtcp-fb:$pt ccm fir",
                "a=rtcp-fb:$pt nack", "a=rtcp-fb:$pt nack pli") + (if (c.second.isEmpty()) emptyList() else listOf("a=fmtp:$pt ${c.second}")) +
                listOf("a=rtpmap:${pt + 1} rtx/90000", "a=fmtp:${pt + 1} apt=$pt")
        } + listOf("a=rtpmap:114 red/90000", "a=rtpmap:115 rtx/90000", "a=fmtp:115 apt=114", "a=rtpmap:116 ulpfec/90000")
        val vext = listOf("urn:ietf:params:rtp-hdrext:toffset", "http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time", "urn:3gpp:video-orientation",
            "http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01", "http://www.webrtc.org/experiments/rtp-hdrext/playout-delay",
            "http://www.webrtc.org/experiments/rtp-hdrext/video-content-type", "http://www.webrtc.org/experiments/rtp-hdrext/video-timing",
            "http://www.webrtc.org/experiments/rtp-hdrext/color-space", "urn:ietf:params:rtp-hdrext:sdes:mid",
            "urn:ietf:params:rtp-hdrext:sdes:rtp-stream-id", "urn:ietf:params:rtp-hdrext:sdes:repaired-rtp-stream-id")
            .mapIndexed { i, u -> "a=extmap:${i + 1} $u" }
        (listOf("v=0", "o=- 4611731400430051336 2 IN IP4 127.0.0.1", "s=-", "t=0 0", "a=group:BUNDLE 0 1", "a=extmap-allow-mixed", "a=msid-semantic: WMS",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111 63 9 0 8 13 110 126") + common +
            listOf("a=mid:0", "a=extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level", "a=extmap:4 urn:ietf:params:rtp-hdrext:sdes:mid", "a=sendonly",
                "a=msid:- mic", "a=rtcp-mux", "a=rtcp-rsize", "a=rtpmap:111 opus/48000/2", "a=rtcp-fb:111 transport-cc", "a=fmtp:111 minptime=10;useinbandfec=1",
                "a=rtpmap:63 red/48000/2", "a=fmtp:63 111/111", "a=rtpmap:9 G722/8000", "a=rtpmap:0 PCMU/8000", "a=rtpmap:8 PCMA/8000", "a=rtpmap:13 CN/8000",
                "a=rtpmap:110 telephone-event/48000", "a=rtpmap:126 telephone-event/8000", "a=ssrc:1234567890 cname:Qw3rTy7uIoP9aSdF", "a=ssrc:1234567890 msid:- mic") +
            listOf("m=video 9 UDP/TLS/RTP/SAVPF " + (96..116).joinToString(" ")) + common + listOf("a=mid:1") + vext +
            listOf("a=sendonly", "a=msid:- cam", "a=rtcp-mux", "a=rtcp-rsize") + video +
            listOf("a=ssrc-group:FID 2222222222 3333333333", "a=ssrc:2222222222 cname:Qw3rTy7uIoP9aSdF", "a=ssrc:2222222222 msid:- cam",
                "a=ssrc:3333333333 cname:Qw3rTy7uIoP9aSdF", "a=ssrc:3333333333 msid:- cam")).joinToString("\r\n", postfix = "\r\n")
    }

    @Test
    fun anAudioAndVideoSdpFitsThePlainSignal() {
        val (me, sam) = paired()
        val body = LiveAudio.body("abcdEFGH", 'a', avSdp)
        val wire = Messages.seal(Pairing.load(People.get(me, ""))!!.sendKey, 'F', body, time = nowS, plain = LiveAudio.PLAIN) // throws if too long
        assertEquals("the same fixed relay length as audio", 4134, Relay.payload(wire).length)
        val s = LiveAudio.parse(Messages.open(Pairing.load(People.get(sam, ""))!!.recvKey, wire, LiveAudio.PLAIN), nowS)
        assertNotNull(s)
        assertEquals(avSdp, s!!.sdp)
        assertNotNull("one fingerprint, repeated per section", LiveAudio.fingerprint(s.sdp!!))
        println("A+V SDP ${avSdp.length} bytes -> signal body ${body.length} of ${LiveAudio.PLAIN}")
        assertTrue("room to spare: ${body.length}", body.length < LiveAudio.PLAIN * 85 / 100)
    }

    @Test
    fun nothingIsRecorded() {
        val files = File("src/main/java/app/safecircle").listFiles()!!.filter { it.name.startsWith("LiveAudio") || it.name in setOf("DevAudio.kt", "DevVideo.kt") }
        assertTrue(files.size >= 3)
        val banned = listOf(
            "VideoFileRenderer", "addMediaRecorderToCamera", "MediaRecorder()", "MediaRecorder(", "MediaMuxer", "FileOutputStream", "openFileOutput",
            "writeBytes(", "writeText(", "File(", "YuvImage", "Bitmap", "ImageReader", "createAudioRecord",
        )
        val found = files.flatMap { f ->
            f.readLines().mapIndexedNotNull { n, line ->
                val code = line.substringBefore("//")
                banned.firstOrNull { it in code }?.let { "${f.name}:${n + 1} $it" }
            }
        }
        assertTrue("recording APIs in live audio/video code:\n" + found.joinToString("\n"), found.isEmpty())
        // The one MediaRecorder use allowed: naming the microphone source for the live stream.
        assertTrue(files.first { it.name == "LiveAudio.kt" }.readText().contains("MediaRecorder.AudioSource.MIC"))
    }
}
