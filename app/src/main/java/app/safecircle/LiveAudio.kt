package app.safecircle

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.coroutines.resume

// ---- Rules (Android-free, unit-tested) ----

/*
 * Live SOS audio (M23a). While this phone's SOS runs (shown, or hidden after a duress PIN), the people who agreed on
 * BOTH phones can listen live: WebRTC, audio only, DTLS-SRTP end to end, nothing recorded anywhere.
 * Opt-in: message D "on=1"/"on=0" (an ordinary sealed message, SMS-capable) tells the other phone my switch for them.
 * Signalling: relay box c only, never SMS, one sealed message of a fixed padded size ([PLAIN]), type F:
 *   "c=<call> k=o s=<sdp>"  the listener's offer (receive only)
 *   "c=<call> k=a s=<sdp>"  this phone's answer (send only), only while [targets] has them
 *   "c=<call> k=h"          hang-up
 *   "c=<call> k=v on=1 cam=b|f" / "on=0"   video (M23b): the listener's "Show video" / "Stop video" for its live call;
 *                           the same with "on=0 r=t|b|h|c" from this phone when it stops the camera (time, battery, heat, no camera)
 * s = base64url(deflate(SDP)), non-trickle (every candidate is in it). Each SDP must carry exactly one sha-256 DTLS
 * fingerprint; WebRTC itself refuses a DTLS certificate that doesn't match it, and the SDP only travels sealed with
 * the pair key, so the relay can't put itself in between.
 * The listener offers, so opening their SOS screen late or "Try again" is just a new offer; this phone answers only
 * while [targets] has them, which is the single rule for "may the microphone be heard".
 */
object LiveAudio {
    const val PLAIN = 3072 // sealed signalling size: the relay stores 4134 characters for every one of them
    const val FRESH_S = 120L // an offer or answer older than this is a replay or a leftover
    const val CONNECT_MS = 30_000L // the listener gives up ("Couldn't connect") after this
    const val GATHER_MS = 1_500L // the SDP waits no longer for ICE candidates (non-trickle)...
    const val GATHER_TURN_MS = 3_000L // ...unless TURN is set and no relay candidate came yet: two mobile networks need one
    const val REOFFER_MS = 5_000L // unanswered, the listener offers again (a new call id): their phone may not have been ready
    const val DROP_MS = 4_000L // a live call "disconnected" this long is dialled again
    private const val MAX_SDP = 16 * 1024
    private val CALL = Regex("[A-Za-z0-9_-]{8}")
    private val FP = Regex("a=fingerprint:sha-256 ((?:[0-9A-F]{2}:){31}[0-9A-F]{2})")

    /** My switch for this person ("let them listen during my SOS"); off by default. */
    fun mine(p: SharedPreferences) = p.getBoolean("audioMine", false)

    /** Their switch for me, as their last D said; off until they say otherwise. */
    fun theirs(p: SharedPreferences) = p.getBoolean("audioTheirs", false)

    /**
     * Who may hear this phone right now: its SOS runs (shown or hidden alike, so a duress cancel keeps it going), both
     * said yes, and their circle gets my SOS. Nobody, ever, without an SOS: this is the only start rule.
     */
    fun targets(prefs: SharedPreferences, now: Long): List<PersonPrefs> {
        val m = People.main(prefs)
        if (!Sos.active(m)) return emptyList()
        return People.confirmed(m).filter { mine(it) && theirs(it) && People.gets(it, "S", now) }
    }

    /** This phone may listen to [p]: both said yes (my switch as it shows) and their SOS is on. */
    fun canListen(p: SharedPreferences) = looksOn(p) && theirs(p) && PartnerStatus.load(p).sos?.active == true

    /** My switch as the screens show it: off after the duress PIN turned it "off" during an SOS ([off]), though it still runs. */
    fun looksOn(p: SharedPreferences) = mine(p) && !p.getBoolean("audioHidden", false)

    /** The person page's line: both on, waiting for them, or off. */
    enum class State { ON, WAITING, OFF }

    fun state(p: SharedPreferences) = when {
        looksOn(p) && theirs(p) -> State.ON
        looksOn(p) -> State.WAITING
        else -> State.OFF
    }

    // ---- Video (M23b): a second switch per person that only works while audio is on; pulled by the listener ----
    const val VIDEO_MS = 10 * 60_000L // one "Show video" lasts this long; then the listener asks again ("Keep watching")
    const val VIDEO_BATTERY = 20 // below this, not charging, the camera goes off (audio carries on)
    const val THERMAL_SEVERE = 3 // PowerManager.THERMAL_STATUS_SEVERE

    /** My video switch for [p] ("let them see through my camera during SOS"): nothing without my audio switch. */
    fun videoMine(p: SharedPreferences) = mine(p) && p.getBoolean("videoMine", false)

    /** Their video switch for me, as their last D said ("v=1"); an older app never says it, so off. */
    fun videoTheirs(p: SharedPreferences) = p.getBoolean("videoTheirs", false)

    /** My video switch as the screens show it: off with audio, and after the duress PIN turned it "off" ([offVideo]). */
    fun videoLooksOn(p: SharedPreferences) = looksOn(p) && videoMine(p) && !p.getBoolean("videoHidden", false)

    /** Who may see through this phone's camera now: [targets] (so only in an SOS) and both video switches on. */
    fun videoTargets(prefs: SharedPreferences, now: Long) = targets(prefs, now).filter { videoMine(it) && videoTheirs(it) }

    /** This phone may ask [p] for video: it may listen, and both video switches are on (mine as it shows). */
    fun canWatch(p: SharedPreferences) = canListen(p) && videoLooksOn(p) && videoTheirs(p)

    fun optIn(on: Boolean, video: Boolean = false) = "on=${if (on) 1 else 0} v=${if (on && video) 1 else 0}"

    /** The D for my switches for [p] as they really are (a duress-hidden one still counts: it still runs). */
    private suspend fun tell(p: PersonPrefs, outbox: OutboxDao, now: Long, extra: String = "") =
        queueText(p, outbox, 'D', optIn(mine(p), videoMine(p)) + extra, now)

    /**
     * A genuine D from [p] (inside [Inbox.process]'s edit): their switch, unless an older one arrives after a newer one.
     * Same second: the higher message id wins, so copies by relay and SMS in any order end the same.
     */
    fun keep(p: SharedPreferences, e: SharedPreferences.Editor, m: Message) {
        if (m.type != 'D') return
        val at = p.getLong("audioTheirsAt", 0)
        if (m.time < at || (m.time == at && m.id <= p.getString("audioTheirsId", "").orEmpty())) return
        val f = fields(m.body) ?: return
        val on = f["on"]?.takeIf { it == "0" || it == "1" } ?: return
        e.putBoolean("audioTheirs", on == "1").putBoolean("videoTheirs", on == "1" && f["v"] == "1")
            .putLong("audioTheirsAt", m.time).putString("audioTheirsId", m.id)
    }

    /** My switch for [p]: saved at once (off stops any stream within a second), then told to them as D. Off takes video with it. */
    suspend fun set(p: PersonPrefs, outbox: OutboxDao, on: Boolean, now: Long): Boolean {
        p.edit(commit = true) {
            putBoolean("audioMine", on)
            remove("audioHidden")
            if (!on) {
                remove("videoMine")
                remove("videoHidden")
            }
        }
        return tell(p, outbox, now)
    }

    /** My video switch for [p], as [set]; it can only go on while my audio switch is on. */
    suspend fun setVideo(p: PersonPrefs, outbox: OutboxDao, on: Boolean, now: Long): Boolean {
        p.edit(commit = true) {
            putBoolean("videoMine", on && mine(p))
            remove("videoHidden")
        }
        return tell(p, outbox, now)
    }

    /**
     * The video switch off during my SOS (behind the PIN), the duress rule exactly as [off]: the real PIN really turns
     * it off; the duress PIN only makes it look off, video goes on for a standing request, and the same-looking D says
     * "d=1 o=v" (still on, the duress PIN was used on video). A real end of the SOS makes it really off ([settle]).
     */
    suspend fun offVideo(p: PersonPrefs, outbox: OutboxDao, duress: Boolean, now: Long): Boolean {
        if (!duress) return setVideo(p, outbox, false, now)
        p.edit(commit = true) { putBoolean("videoHidden", true) }
        return tell(p, outbox, now, " d=1 o=v")
    }

    /**
     * Switching it off during my SOS (behind the PIN). The real PIN: off, as [set]. The duress PIN: it only looks off
     * ([looksOn]); the stream (and its indicator) go on, and they get the same-looking D (same row, same sealed length,
     * so the same History line once sent) saying "d=1": still on, the duress PIN was used. A real end of the SOS makes
     * it really off ([settle]).
     */
    suspend fun off(p: PersonPrefs, outbox: OutboxDao, duress: Boolean, now: Long): Boolean {
        if (!duress) return set(p, outbox, false, now)
        val video = videoMine(p)
        p.edit(commit = true) {
            putBoolean("audioHidden", true)
            if (video) putBoolean("videoHidden", true) // a real off takes video too: so must the look of a duress one
        }
        return tell(p, outbox, now, " d=1")
    }

    /** A D saying the duress PIN made their switch only look off (it is still on). */
    fun duress(m: Message) = m.type == 'D' && fields(m.body)?.get("d") == "1"

    /** The SOS really ended (real PIN): every switch the duress PIN only hid is really off now, and they are told, as [set]. */
    suspend fun settle(prefs: SharedPreferences, outbox: OutboxDao, now: Long) = People.confirmed(prefs).forEach {
        if (it.getBoolean("audioHidden", false)) set(it, outbox, false, now)
        else if (it.getBoolean("videoHidden", false)) setVideo(it, outbox, false, now)
    }

    /**
     * Why the camera must go off now, or null: 't' the request is [VIDEO_MS] old, 'b' battery under [VIDEO_BATTERY] %
     * and not charging, 'h' the phone is too hot. Audio is never cut by these.
     */
    fun videoStop(now: Long, askedAt: Long, battery: Int, charging: Boolean, thermal: Int): Char? = when {
        now - askedAt >= VIDEO_MS -> 't'
        battery in 0 until VIDEO_BATTERY && !charging -> 'b'
        thermal >= THERMAL_SEVERE -> 'h'
        else -> null
    }

    /** Sent at most [w]x[h] [fps] [bps]; the camera captures [cw]x[ch] at [cfps]. */
    data class Profile(val w: Int, val h: Int, val fps: Int, val bps: Int, val cw: Int, val ch: Int, val cfps: Int)

    /**
     * Direct (no TURN in the selected pair): sharp enough to read a sign or a face. Through TURN small on purpose: every
     * byte counts against the monthly relay allowance (and the relay going dry would take audio with it).
     */
    fun videoProfile(relayed: Boolean) =
        if (relayed) Profile(320, 240, 10, 150_000, 640, 480, 15) else Profile(960, 540, 24, 800_000, 1280, 720, 30)

    /** One call's encoder caps: its own profile, scaled down from the camera's output [source] (shared by every call). */
    data class Enc(val bps: Int, val fps: Int, val scale: Double)

    fun encoding(source: Profile, relayed: Boolean) =
        videoProfile(relayed).let { Enc(it.bps, it.fps, (source.h.toDouble() / it.h).coerceAtLeast(1.0)) }

    /** After a redial: ask for the picture again only if a "Show video" stood ([at] > 0) and its 10 minutes aren't over. */
    fun rewatch(at: Long, now: Long) = at > 0 && now - at < VIDEO_MS

    /** The call's selected path goes through a TURN relay (either end), from its stats; null while no pair is selected (or no stats). */
    fun relayed(stats: List<Stat>): Boolean? {
        val byId = stats.associateBy { it.id }
        val pair = stats.firstOrNull { it.type == "transport" }?.members?.get("selectedCandidatePairId")?.let { byId[it] } ?: return null
        return listOf("localCandidateId", "remoteCandidateId").any { byId[pair.members[it]]?.members?.get("candidateType") == "relay" }
    }

    /**
     * The listener's video codecs, best first: H.264 Constrained Baseline (hardware almost everywhere), then VP8, with
     * rtx/red/ulpfec; the rest (VP9, AV1, H.265: costly in software) left out.
     */
    fun <T> videoCodecs(all: List<T>, name: (T) -> String, params: (T) -> Map<String, String>): List<T> = all.mapNotNull { c ->
        when (name(c).uppercase()) {
            "H264" -> 0.takeIf { params(c)["profile-level-id"]?.lowercase()?.startsWith("42e0") == true && params(c)["packetization-mode"] == "1" }
            "VP8" -> 1
            "RTX", "RED", "ULPFEC" -> 2
            else -> null
        }?.let { it to c }
    }.sortedBy { it.first }.map { it.second }

    /** Whole minutes (rounded up) before a request that started at [at] runs out. */
    fun minutesLeft(at: Long, now: Long) = ((VIDEO_MS - (now - at)).coerceAtLeast(0) + 59_999) / 60_000

    /**
     * Which of this phone's own calls have a "Live audio started" line in History, so they get their "ended" line. Like
     * [History.logs]: no lines while the SOS is hidden (duress PIN), and hiding it ends the open ones at once, as a real
     * cancel would. Call id -> person id.
     */
    class Audit {
        private val open = LinkedHashMap<String, String>()

        /** A call went live: true = log "started". */
        fun started(call: String, person: String, shown: Boolean) = shown && open.put(call, person) == null

        /** A call ended: true = log "ended". */
        fun ended(call: String) = open.remove(call) != null

        /** Every second: the calls to log as ended now because the SOS no longer shows. */
        fun hidden(shown: Boolean): Map<String, String> = if (shown) emptyMap() else open.toMap().also { open.clear() }
    }

    /** [on], [cam], [why]: a video signal's fields (k=v). */
    class Signal(val call: String, val kind: Char, val sdp: String?, val on: Boolean = false, val cam: Char = 'b', val why: Char? = null)

    /** Non-trickle ICE: the SDP may go once it holds a candidate that crosses NATs: a relay, or a srflx when no TURN is set. */
    fun enough(candidate: String, turn: Boolean) = " typ relay" in candidate || (!turn && " typ srflx" in candidate) // lang-ok

    fun gatherMs(turn: Boolean) = if (turn) GATHER_TURN_MS else GATHER_MS

    /** The listener offers (again) now: not answered, [REOFFER_MS] since the last one went ([sentAt] null: none yet), before [until]. */
    fun reoffer(now: Long, sentAt: Long?, answered: Boolean, until: Long) =
        !answered && now < until && (sentAt == null || now - sentAt >= REOFFER_MS)

    /** This phone answers [s] (sealed at [time]): an offer newer than the [last] one answered for that person. */
    fun answers(s: Signal?, time: Long, last: Long?) = s?.kind == 'o' && time > (last ?: 0L)

    /** The SOS phone keeps the call it has when a newer offer carries the same SDP ([offer]: that call's): a re-offer, not a new pc. */
    fun same(s: Signal, offer: String?) = s.sdp != null && s.sdp == offer

    /** The listener takes the first answer to any offer of this dial ([offered]: the same SDP under a new id every 5 s). */
    fun takes(s: Signal, offered: Set<String>, answered: Boolean) = s.kind == 'a' && !answered && s.call in offered

    fun body(call: String, kind: Char, sdp: String? = null) = "c=$call k=$kind" + (sdp?.let { " s=" + pack(it) } ?: "")

    /** Whether a video signal ([time], [id]) comes after the [last] one applied for that person (relay order isn't send order). */
    fun newer(last: Pair<Long, String>?, time: Long, id: String) = last == null || time > last.first || (time == last.first && id > last.second)

    /** A video signal: the listener's request ([on] with a camera, b = back, f = front) or a stop, with this phone's [why]. */
    fun video(call: String, on: Boolean, cam: Char = 'b', why: Char? = null) =
        "c=$call k=v on=${if (on) "1 cam=$cam" else "0"}" + (why?.let { " r=$it" } ?: "")

    /** A fresh, well-formed signal; an offer or answer without exactly one DTLS fingerprint is refused. */
    fun parse(m: Message?, now: Long): Signal? {
        if (m == null || m.type != 'F' || m.time !in (now - FRESH_S)..(now + 60)) return null
        val f = fields(m.body) ?: return null
        val call = f["c"]?.takeIf { CALL.matches(it) } ?: return null
        val kind = f["k"]?.singleOrNull()?.takeIf { it in "oahv" } ?: return null
        if (kind == 'h') return Signal(call, kind, null)
        if (kind == 'v') {
            val on = f["on"]?.takeIf { it == "0" || it == "1" } ?: return null
            val cam = f["cam"]?.let { c -> c.singleOrNull()?.takeIf { it in "bf" } ?: return null }
            val why = f["r"]?.let { r -> r.singleOrNull()?.takeIf { it in "tbhc" } ?: return null }
            if (on == "1" && cam == null) return null
            return Signal(call, kind, null, on == "1", cam ?: 'b', why)
        }
        val sdp = f["s"]?.let(::unpack) ?: return null
        if (fingerprint(sdp) == null) return null
        return Signal(call, kind, sdp)
    }

    fun pack(sdp: String): String {
        val d = Deflater(Deflater.BEST_COMPRESSION)
        d.setInput(sdp.toByteArray(Charsets.UTF_8))
        d.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return b64(out.toByteArray())
    }

    /** Null for anything that isn't a small deflated text (bad data, or one that would unpack past 16 KB). */
    fun unpack(s: String): String? = runCatching {
        val i = Inflater()
        i.setInput(b64d(s))
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!i.finished()) {
            val n = i.inflate(buf)
            if (n == 0 && (i.needsInput() || i.needsDictionary())) break
            out.write(buf, 0, n)
            if (out.size() > MAX_SDP) return null
        }
        val done = i.finished()
        i.end()
        if (done) out.toString(Charsets.UTF_8.name()) else null
    }.getOrNull()

    /** The one sha-256 DTLS fingerprint the SDP names ("AB:CD:..."); null if none, another kind, or two different ones. */
    fun fingerprint(sdp: String): String? {
        val lines = sdp.lines().map { it.trim() }.filter { it.startsWith("a=fingerprint:") }
        val fps = lines.map { FP.matchEntire(it)?.groupValues?.get(1) ?: return null }.distinct()
        return fps.singleOrNull()
    }

    /** One WebRTC stats entry, Android-free so [level] is tested. */
    class Stat(val id: String, val type: String, val members: Map<String, Any?>)

    /** 0..1, the loudest audio level of that stats [type] ("media-source" when sending, "inbound-rtp" when listening). */
    fun level(stats: List<Stat>, type: String) =
        stats.filter { it.type == type }.maxOfOrNull { (it.members["audioLevel"] as? Number)?.toFloat() ?: 0f }?.coerceIn(0f, 1f) ?: 0f

    /** TURN or STUN urls from the build ("a,b,c"); only the given schemes, blanks dropped. */
    fun urls(list: String, vararg schemes: String) = list.split(',').map { it.trim() }.filter { u -> schemes.any { u.startsWith("$it:") } }

    /** An audit line in History ([started] or ended): [mine] = this phone's SOS (the sender's copy is the authority). */
    fun entry(call: String, started: Boolean, mine: Boolean, who: String, now: Long) =
        Entry("la" + (if (started) "1" else "0") + call, now, mine, "LA", if (started) "1" else "0", who)

    /** The same for video (M23b); a call can show video more than once, so the time is in the id. */
    fun videoEntry(call: String, started: Boolean, mine: Boolean, who: String, now: Long) =
        Entry("lv" + (if (started) "1" else "0") + call + now / 1000, now, mine, "LV", if (started) "1" else "0", who)
}

// ---- Android glue ----

private const val AUDIO_NOTE = 50
private const val LISTEN_NOTE = 51
private const val TAP_NOTE = 52
private const val OPT_NOTE = 28 // per person ([People.note])
private const val CHANNEL = "live_audio"

private fun channel(context: Context) = NotificationManagerCompat.from(context).createNotificationChannel(
    NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName(context.getString(R.string.audio_title))
        .setSound(null, null).setVibrationEnabled(false).build(),
)

private fun micGranted(context: Context) = SyncService.has(context, Manifest.permission.RECORD_AUDIO)

private fun ownSos(context: Context) = PendingIntent.getActivity(
    context, 7, SosActivity.intent(context, arm = false), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
)

/** A WebRTC factory with its own audio module: the sender's records the room, the listener's only plays. */
private var rtcReady = false

/** [egl]: video too (M23b), hardware first: the sender encodes (H.264, VP8 fallback), the listener decodes. */
private fun factory(app: Context, mic: Boolean, egl: EglBase? = null): Pair<PeerConnectionFactory, JavaAudioDeviceModule> {
    synchronized(LiveAudio) { // once per process
        if (!rtcReady) PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
        rtcReady = true
    }
    val adm = JavaAudioDeviceModule.builder(app)
        .apply { if (mic) setAudioSource(MediaRecorder.AudioSource.MIC) } // room sound, not call-tuned: the voices around matter
        .setUseHardwareNoiseSuppressor(false).setUseHardwareAcousticEchoCanceler(false)
        .createAudioDeviceModule()
    return PeerConnectionFactory.builder().setAudioDeviceModule(adm).apply {
        if (egl != null) {
            if (mic) setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, false))
            else setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
        }
    }.createPeerConnectionFactory() to adm
}

private suspend fun config() = PeerConnection.RTCConfiguration(Turn.servers()).apply {
    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
    rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
}

/** TURN is among [cfg]'s servers: then the SDP waits (a little) for a relay candidate. */
private fun turn(cfg: PeerConnection.RTCConfiguration) = cfg.iceServers.any { s -> s.urls.any { it.startsWith("turn") } }

/** [gathered] completes when gathering ends or, sooner, once a candidate is [LiveAudio.enough]. */
private class Observer(val gathered: CompletableDeferred<Unit>, val turn: Boolean, val onState: (PeerConnection.PeerConnectionState) -> Unit) : PeerConnection.Observer {
    override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) { if (s == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit) }
    override fun onConnectionChange(s: PeerConnection.PeerConnectionState) = onState(s)
    override fun onSignalingChange(s: PeerConnection.SignalingState) {}
    override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
    override fun onIceConnectionReceivingChange(b: Boolean) {}
    override fun onIceCandidate(c: org.webrtc.IceCandidate) { if (LiveAudio.enough(c.sdp, turn)) gathered.complete(Unit) }
    override fun onIceCandidatesRemoved(c: Array<out org.webrtc.IceCandidate>) {}
    override fun onAddStream(s: org.webrtc.MediaStream) {}
    override fun onRemoveStream(s: org.webrtc.MediaStream) {}
    override fun onDataChannel(d: org.webrtc.DataChannel) {}
    override fun onRenegotiationNeeded() {}
}

/** Creates an offer or answer and sets it as ours. False if WebRTC refused, or the call ended meanwhile (![alive]: pc disposed). */
private suspend fun PeerConnection.local(offer: Boolean, alive: () -> Boolean): Boolean {
    val d = suspendCancellableCoroutine<SessionDescription?> { c ->
        val o = object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription) { if (c.isActive) c.resume(d) }
            override fun onCreateFailure(e: String?) { if (c.isActive) c.resume(null) }
            override fun onSetSuccess() {}
            override fun onSetFailure(e: String?) {}
        }
        if (offer) createOffer(o, MediaConstraints()) else createAnswer(o, MediaConstraints())
    } ?: return false
    return alive() && set(true, d) && alive()
}

private suspend fun PeerConnection.set(local: Boolean, d: SessionDescription) = suspendCancellableCoroutine { c ->
    val o = object : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetSuccess() { if (c.isActive) c.resume(true) }
        override fun onSetFailure(e: String?) { if (c.isActive) c.resume(false) }
    }
    if (local) setLocalDescription(o, d) else setRemoteDescription(o, d)
}

private suspend fun PeerConnection.stats(): List<LiveAudio.Stat> = withTimeoutOrNull(3_000) {
    suspendCancellableCoroutine { c -> getStats { r -> if (c.isActive) c.resume(r.statsMap.values.map { LiveAudio.Stat(it.id, it.type, it.members) }) } }
} ?: emptyList()

/** Waits for ICE candidates (all gathered so far go in the one SDP), at most [LiveAudio.gatherMs], then the SDP with its fingerprint. */
private suspend fun PeerConnection.gatheredSdp(gathered: CompletableDeferred<Unit>, turn: Boolean, alive: () -> Boolean): String? {
    withTimeoutOrNull(LiveAudio.gatherMs(turn)) { gathered.await() }
    if (!alive()) return null
    return localDescription?.description?.takeIf { LiveAudio.fingerprint(it) != null }
}

/** An audit line ([LiveAudio.entry], or [LiveAudio.videoEntry] for [video]), never about someone removed with the duress PIN (duress-R: this phone never shows them). */
private suspend fun log(app: Context, id: String, call: String, started: Boolean, mine: Boolean, video: Boolean = false) {
    val p = People.get(app.prefs(), id)
    if (Covert.gone(p)) return
    val now = System.currentTimeMillis()
    val e = if (video) LiveAudio.videoEntry(call, started, mine, People.name(p), now) else LiveAudio.entry(call, started, mine, People.name(p), now)
    History.log(Db.get(app).events(), e, now)
}

/** One step at a time (no locks needed); a WebRTC step that throws (a call torn down under it) never takes the app down. */
private fun oneAtATime() = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1) + CoroutineExceptionHandler { _, _ -> })

/**
 * The sending side, run by [AudioService] while an SOS runs. Watches each allowed person's box c for an offer and
 * answers it with the microphone (send only); hangs up on anyone who stops being allowed, within a second.
 */
object Talk {
    val on = MutableStateFlow(false) // the microphone service runs: the indicator shows
    val listening = MutableStateFlow(0)
    val level = MutableStateFlow(0f)
    val seeing = MutableStateFlow(emptyList<String>()) // M23b: names of the people the camera goes to now
    private val scope = oneAtATime()

    /**
     * [video]: its video sender, only if they could see when it was answered (else that section is inactive);
     * [videoAt]: their standing "Show video" (wall ms, 0 = none); [sending]: the camera is on it; [relayed]: via TURN;
     * [offer]: the SDP it answers; [answer]: ours, once sent.
     */
    private class Call(
        val id: String, val pc: PeerConnection, val offer: String?, var answer: String? = null, var live: Boolean = false, var video: RtpTransceiver? = null,
        var videoAt: Long = 0, var sending: Boolean = false, var relayed: Boolean = false, var enc: LiveAudio.Enc? = null,
    )

    private val calls = HashMap<String, Call>() // by person
    private val watching = HashMap<String, () -> Unit>()
    private val lastOffer = HashMap<String, Long>()
    private val lastV = HashMap<String, Pair<Long, String>>() // the last video signal applied, per person
    private val audit = LiveAudio.Audit()
    private val videoAudit = LiveAudio.Audit()
    private var rtc: Pair<PeerConnectionFactory, JavaAudioDeviceModule>? = null
    private var source: org.webrtc.AudioSource? = null
    private var track: org.webrtc.AudioTrack? = null
    private var loop: Job? = null
    // The camera (M23b): no preview, frames go straight to the encoder; open only while a request stands. Nothing recorded.
    private var egl: EglBase? = null
    private var cam: CameraVideoCapturer? = null
    private var helper: SurfaceTextureHelper? = null
    private var vsource: VideoSource? = null
    private var vtrack: VideoTrack? = null
    private var profile: LiveAudio.Profile? = null
    private var facing = 'b' // wanted: back (the surroundings) unless a listener asks for the front
    private var camFacing = 'b' // open now
    private var camFailedAt = -60_000L
    private var pathAt = 0L // the last look at each watched call's path (direct or TURN): it can change mid-call

    fun begin(app: Context) = scope.launch {
        if (rtc != null) return@launch
        val e = if (AudioService.camera) runCatching { EglBase.create() }.getOrNull() else null
        egl = e
        val r = runCatching { factory(app, mic = true, e) }.getOrElse {
            egl = null
            runCatching { e?.release() }
            app.stopService(Intent(app, AudioService::class.java)) // no sound to give: the microphone notice must not stay up. The next SOS step tries again.
            return@launch
        }
        rtc = r
        source = r.first.createAudioSource(MediaConstraints())
        track = r.first.createAudioTrack("mic", source)
        on.value = true
        loop = launch {
            while (isActive) {
                runCatching { tick(app) }
                delay(1_000)
            }
        }
    }

    fun end(app: Context) = scope.launch {
        // All taken and cleared before the first suspension: a begin() while this hangs up starts afresh, with its own loop.
        loop?.cancel()
        loop = null
        val old = calls.toList()
        calls.clear()
        watching.values.forEach { it() }
        watching.clear()
        lastOffer.clear()
        lastV.clear()
        val r = rtc
        val t = track
        val s = source
        val e = egl
        val camGone = takeCamera()
        rtc = null
        track = null
        source = null
        egl = null
        on.value = false
        listening.value = 0
        level.value = 0f
        seeing.value = emptyList()
        old.forEach { (id, c) -> close(app, id, c, tell = true) }
        camGone()
        runCatching { t?.dispose(); s?.dispose() }
        r?.let { (f, adm) -> runCatching { f.dispose(); adm.release() } }
        runCatching { e?.release() }
    }

    private suspend fun tick(app: Context) {
        val prefs = app.prefs()
        for ((call, id) in audit.hidden(Sos.shown(prefs))) log(app, id, call, false, mine = true)
        for ((call, id) in videoAudit.hidden(Sos.shown(prefs))) log(app, id, call, false, mine = true, video = true)
        currentCoroutineContext().ensureActive() // end() ran meanwhile: nothing more to watch
        val allowed = LiveAudio.targets(prefs, System.currentTimeMillis()).map { it.id }.toSet()
        if (allowed.isEmpty()) {
            app.stopService(Intent(app, AudioService::class.java)) // SOS over (real PIN) or nobody may listen: its onDestroy calls end()
            return
        }
        (calls.keys - allowed).forEach { hangUp(app, it, tell = true) }
        currentCoroutineContext().ensureActive()
        (watching.keys - allowed).forEach { watching.remove(it)?.invoke() }
        for (id in allowed - watching.keys) RelayLink.watchCall(id) { m -> scope.launch { signal(app, id, m) } }?.let { watching[id] = it }
        // Video: off for whoever may no longer see (real PIN), after 10 min, at low battery or when hot; audio goes on.
        val see = LiveAudio.videoTargets(prefs, System.currentTimeMillis()).map { it.id }.toSet()
        for ((id, c) in calls.toList()) if (c.videoAt > 0) {
            val why = if (id in see) stopWhy(app, c.videoAt) else null
            if (id !in see || why != null) stopVideo(app, id, c, why)
        }
        // Every 5 s: the path may have moved (to or off TURN); syncCamera retunes the encoder, no renegotiation.
        if (SystemClock.elapsedRealtime() - pathAt >= 5_000) {
            pathAt = SystemClock.elapsedRealtime()
            for ((id, c) in calls.toList()) if (c.videoAt > 0 && calls[id] === c) { // still open: stats() on a closed pc must not run
                LiveAudio.relayed(c.pc.stats())?.let { c.relayed = it } // unknown: keep what we knew
            }
        }
        currentCoroutineContext().ensureActive()
        syncCamera(app)
        val n = calls.count { it.value.live && !Covert.gone(People.get(prefs, it.key)) } // duress-R: a hidden person never counts
        if (n != listening.value) {
            listening.value = n
            AudioService.note(app, n)
        }
        level.value = calls.values.firstOrNull { it.live }?.let { LiveAudio.level(it.pc.stats(), "media-source") } ?: 0f
    }

    private suspend fun signal(app: Context, id: String, m: Message?) {
        val s = LiveAudio.parse(m, Messages.now()) ?: return
        if (s.kind == 'h') return run { if (calls[id]?.id == s.call) hangUp(app, id, tell = false) }
        if (s.kind == 'v') {
            if (!LiveAudio.newer(lastV[id], m!!.time, m.id)) return // an older "Show video" / "Stop video" arriving late
            lastV[id] = m.time to m.id
            return video(app, id, s)
        }
        if (!LiveAudio.answers(s, m!!.time, lastOffer[id])) return // an offer already there when this started counts too (box c's current value)
        if (rtc == null || LiveAudio.targets(app.prefs(), System.currentTimeMillis()).none { it.id == id }) return // checked again at answer time
        lastOffer[id] = m.time
        // A slow round trip (over the listener's 5 s): its re-offer of the same SDP keeps the call being built; once our
        // answer went, it goes again (under that call's id, which the listener also takes) in case the first was missed.
        calls[id]?.takeIf { LiveAudio.same(s, it.offer) }?.let { c ->
            c.answer?.let { a -> runCatching { RelayLink.sendCall(id, LiveAudio.body(c.id, 'a', a)) } }
            return
        }
        answer(app, id, s, m.time)
    }

    /** [at]: the offer's time; a newer offer (or end()) while the ICE servers are fetched wins. */
    private suspend fun answer(app: Context, id: String, s: LiveAudio.Signal, at: Long) {
        val cfg = config() // may fetch: before reading rtc, which end() can close meanwhile
        if (lastOffer[id] != at) return
        hangUp(app, id, tell = false) // a new offer replaces their old call
        if (lastOffer[id] != at) return // a newer offer (or end()) came while it hung up: never overwrite (and leak) its call
        val f = rtc?.first ?: return
        val mic = track ?: return
        val gathered = CompletableDeferred<Unit>()
        val pc = f.createPeerConnection(cfg, Observer(gathered, turn(cfg)) { st -> scope.launch { state(app, id, s.call, st) } }) ?: return
        val call = Call(s.call, pc, s.sdp)
        calls[id] = call
        // After every suspension: still this call? (A newer offer, a revocation or end() may have closed it and its pc.)
        val alive = { calls[id] === call }
        val ok = withTimeoutOrNull(15_000) {
            if (!pc.set(false, SessionDescription(SessionDescription.Type.OFFER, s.sdp)) || !alive()) return@withTimeoutOrNull false
            val t = pc.transceivers.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO } ?: return@withTimeoutOrNull false
            t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
            t.sender.setTrack(mic, false)
            pc.transceivers.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }?.let { v ->
                // The sender decides, never the offer: send only (no picture until they ask) for someone who may see now
                // and with the camera service; else the video section stays inactive for the whole call.
                val may = egl != null && LiveAudio.videoTargets(app.prefs(), System.currentTimeMillis()).any { it.id == id }
                v.setDirection(if (may) RtpTransceiver.RtpTransceiverDirection.SEND_ONLY else RtpTransceiver.RtpTransceiverDirection.INACTIVE)
                if (may) call.video = v
            }
            if (!pc.local(offer = false, alive)) return@withTimeoutOrNull false
            val sdp = pc.gatheredSdp(gathered, turn(cfg), alive) ?: return@withTimeoutOrNull false
            // About 32 kbps of Opus: clear speech, and light on the TURN relay's monthly allowance. Audio first (M23b):
            // high network priority (3 = Priority.HIGH) and 4x video's share when the link is short.
            runCatching {
                t.sender.parameters.let { p ->
                    p.encodings.forEach {
                        it.maxBitrateBps = 32_000
                        it.networkPriority = 3
                        it.bitratePriority = 4.0
                    }
                    t.sender.setParameters(p)
                }
            }
            runCatching { RelayLink.sendCall(id, LiveAudio.body(s.call, 'a', sdp)) }.getOrDefault(false).also { if (it) call.answer = sdp }
        } == true
        if (!ok && alive()) hangUp(app, id, tell = false)
    }

    private suspend fun state(app: Context, id: String, callId: String, st: PeerConnection.PeerConnectionState) {
        val c = calls[id]?.takeIf { it.id == callId } ?: return
        when (st) {
            PeerConnection.PeerConnectionState.CONNECTED -> if (!c.live) {
                c.live = true
                if (audit.started(callId, id, Sos.shown(app.prefs()))) {
                    log(app, id, callId, true, mine = true)
                }
            }
            PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> hangUp(app, id, tell = false)
            else -> {}
        }
    }

    private suspend fun hangUp(app: Context, id: String, tell: Boolean) {
        val c = calls.remove(id) ?: return
        close(app, id, c, tell)
    }

    /** [c] is already out of [calls]: its pc goes first, before anything suspends. */
    private suspend fun close(app: Context, id: String, c: Call, tell: Boolean) {
        c.videoAt = 0 // the camera closes at the next tick if nobody else watches
        runCatching { c.pc.close(); c.pc.dispose() }
        if (tell) runCatching { RelayLink.sendCall(id, LiveAudio.body(c.id, 'h')) }
        if (videoAudit.ended(c.id)) log(app, id, c.id, false, mine = true, video = true)
        if (audit.ended(c.id)) log(app, id, c.id, false, mine = true)
    }

    /** A listener's "Show video" / "Switch camera" / "Stop video", only for their live call and only while they may see. */
    private suspend fun video(app: Context, id: String, s: LiveAudio.Signal) {
        val c = calls[id]?.takeIf { it.id == s.call } ?: return
        if (!s.on) return stopVideo(app, id, c, why = null, tell = false)
        val now = System.currentTimeMillis()
        if (LiveAudio.videoTargets(app.prefs(), now).none { it.id == id }) return stopVideo(app, id, c, why = null)
        val why = if (c.video == null) 'c' else stopWhy(app, now)
        if (why != null) return stopVideo(app, id, c, why)
        if (c.videoAt == 0L) c.relayed = LiveAudio.relayed(c.pc.stats()) ?: true // unknown path: the small profile until the poll knows
        if (calls[id] !== c) return
        c.videoAt = now // each request (or "Keep watching") renews the 10 minutes
        facing = s.cam
        syncCamera(app)
    }

    private fun stopWhy(app: Context, askedAt: Long): Char? {
        val b = app.getSystemService(BatteryManager::class.java)
        val heat = if (Build.VERSION.SDK_INT >= 29) app.getSystemService(PowerManager::class.java).currentThermalStatus else 0
        return LiveAudio.videoStop(System.currentTimeMillis(), askedAt, b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY), b.isCharging, heat)
    }

    /** Their video stops (audio goes on); [tell] says so to their phone, with [why] unless they asked themselves. */
    private suspend fun stopVideo(app: Context, id: String, c: Call, why: Char?, tell: Boolean = true) {
        if (calls[id] !== c) return // closed meanwhile: its hang-up stays the last word in their box
        c.videoAt = 0
        syncCamera(app)
        if (videoAudit.ended(c.id)) log(app, id, c.id, false, mine = true, video = true)
        if (tell) runCatching { RelayLink.sendCall(id, LiveAudio.video(c.id, false, why = why)) }
    }

    /** The camera is open exactly while a request stands; each call's video sender carries it, or nothing. */
    private suspend fun syncCamera(app: Context) {
        val want = calls.values.filter { it.videoAt > 0 }
        if (want.isEmpty() || (cam != null && camFacing != facing)) takeCamera()()
        // Retried every 5 s while a request stands (another app, a call or the Camera app may have taken the camera).
        // A phone with no camera at all: "no camera" to each of them, never an endless wait.
        // The camera's output: the sharp profile if anyone watching is direct, else the small one (less capture, less heat).
        val src = LiveAudio.videoProfile(want.isNotEmpty() && want.all { it.relayed })
        if (want.isNotEmpty() && cam == null && SystemClock.elapsedRealtime() - camFailedAt > 5_000 && !openCamera(app, src)) {
            for ((id, c) in calls.toList()) if (c.videoAt > 0) stopVideo(app, id, c, 'c')
            return
        }
        if (vsource != null && src != profile) {
            if (profile != null) runCatching { cam?.changeCaptureFormat(src.cw, src.ch, src.cfps) } // the path moved: a short camera restart
            vsource?.adaptOutputFormat(src.w, src.h, src.fps)
            profile = src
        }
        for ((id, c) in calls.toList()) {
            val on = c.videoAt > 0 && vtrack != null
            val enc = if (on) LiveAudio.encoding(src, c.relayed) else null
            if (on == c.sending && enc == c.enc) continue
            val started = on && !c.sending
            c.sending = on
            c.enc = enc
            runCatching {
                val s = c.video?.sender ?: return@runCatching
                if (started || !on) s.setTrack(if (on) vtrack else null, false)
                // BALANCED (not MAINTAIN_RESOLUTION): on a weak mobile link it trades some size for motion instead of a
                // blocky 2 fps still; on a good direct link the bitrate holds 960x540 anyway.
                if (enc != null) s.parameters.let { r ->
                    r.degradationPreference = RtpParameters.DegradationPreference.BALANCED
                    r.encodings.forEach {
                        it.maxBitrateBps = enc.bps
                        it.maxFramerate = enc.fps
                        it.scaleResolutionDownBy = enc.scale // a TURN call beside a direct one still gets 320x240-ish
                        it.networkPriority = 1 // Priority.LOW: audio goes first
                    }
                    s.setParameters(r)
                }
            }
            if (started && videoAudit.started(c.id, id, Sos.shown(app.prefs()))) log(app, id, c.id, true, mine = true, video = true)
        }
        val names = calls.filter { it.value.sending }.keys.map { People.get(app.prefs(), it) }.filterNot(Covert::gone).map { People.name(it) }
        if (names != seeing.value) {
            seeing.value = names
            AudioService.note(app, listening.value)
        }
    }

    /** False only when this phone has no camera at all. */
    private fun openCamera(app: Context, p: LiveAudio.Profile): Boolean {
        val f = rtc?.first ?: return true
        val e = egl ?: return true
        try {
            val en = Camera2Enumerator(app)
            val all = en.deviceNames
            if (all.isEmpty()) return false
            val name = all.firstOrNull { if (facing == 'f') en.isFrontFacing(it) else en.isBackFacing(it) } ?: all.first()
            var mine: CameraVideoCapturer? = null
            val lost = { scope.launch { if (cam != null && cam === mine) camFailed() } }
            val c = en.createCapturer(name, object : CameraVideoCapturer.CameraEventsHandler {
                override fun onCameraError(error: String?) { lost() }
                override fun onCameraDisconnected() { lost() }
                override fun onCameraFreezed(error: String?) {}
                override fun onCameraOpening(n: String?) {}
                override fun onFirstFrameAvailable() {}
                override fun onCameraClosed() {}
            })
            mine = c
            val h = SurfaceTextureHelper.create("cam", e.eglBaseContext)
            val s = f.createVideoSource(false)
            cam = c
            helper = h
            vsource = s
            camFacing = facing
            c.initialize(h, app, s.capturerObserver)
            vtrack = f.createVideoTrack("cam", s)
            c.startCapture(p.cw, p.ch, p.cfps) // the nearest size the camera offers
        } catch (_: Exception) {
            camFailed()
        }
        return true
    }

    private fun camFailed() {
        takeCamera()()
        camFailedAt = SystemClock.elapsedRealtime()
    }

    /** Takes the camera off every call and forgets it at once; the returned step stops and frees it. */
    private fun takeCamera(): () -> Unit {
        val c = cam
        val h = helper
        val s = vsource
        val t = vtrack
        cam = null
        helper = null
        vsource = null
        vtrack = null
        profile = null
        calls.values.forEach {
            if (it.sending) runCatching { it.video?.sender?.setTrack(null, false) }
            it.sending = false
        }
        return {
            runCatching { c?.stopCapture() }
            runCatching { c?.dispose() }
            runCatching { t?.dispose() }
            runCatching { s?.dispose() }
            runCatching { h?.dispose() }
        }
    }
}

/** The listening side, run by [ListenService] from the partner's SOS screen: one offer (receive only), their answer, play. */
object Listen {
    enum class Phase { OFF, CONNECTING, LIVE, FAILED }

    val phase = MutableStateFlow(Phase.OFF)
    val level = MutableStateFlow(0f)
    @Volatile var person: String? = null
        private set
    private val scope = oneAtATime()
    private val starting = AtomicInteger() // start()s not run yet: a close() now must not stop the service they need
    private var rtc: Pair<PeerConnectionFactory, JavaAudioDeviceModule>? = null
    private var pc: PeerConnection? = null
    private var call: String? = null
    private val offered = HashSet<String>() // every call id this dial's offer went under; [answered]: one of them was taken
    private var answered = false
    private var watch: (() -> Unit)? = null
    private var job: Job? = null
    private var until = 0L // elapsedRealtime: "Couldn't connect" if not live by then
    private var rewatch: Watch? = null // a "Show video" that stood when the call dropped: asked again once the redial is live

    // ---- Video (M23b) ----
    /** Their camera's picture in this call; null when the call has no video (a video switch was off when it began). */
    val video = MutableStateFlow<VideoTrack?>(null)

    /** The current "Show video": since when ([SystemClock.elapsedRealtime], 0 = none), frames came, why it stopped, which camera. */
    data class Watch(val at: Long = 0, val seen: Boolean = false, val why: Char? = null, val cam: Char = 'b')

    val watching = MutableStateFlow(Watch())

    /** For the picture on screen ([video]'s renderer); released with the call. */
    @Volatile var egl: EglBase? = null
        private set

    /** "Show video" / "Keep watching" / "Switch camera" ([on], camera b|f) or "Stop video", told to their phone. */
    fun askVideo(app: Context, on: Boolean, cam: Char = watching.value.cam) = scope.launch {
        val id = person ?: return@launch
        val c = call ?: return@launch
        if (video.value == null) return@launch
        if (!on) return@launch endWatch(app, why = null, tell = true)
        val w = watching.value
        watching.value = Watch(SystemClock.elapsedRealtime(), seen = w.at > 0 && w.seen, cam = cam) // renews the 10 minutes
        runCatching { RelayLink.sendCall(id, LiveAudio.video(c, true, cam)) }
    }

    /** The video request is over (asked, their phone stopped it with [why], or its time ran out); audio goes on. */
    private suspend fun endWatch(app: Context, why: Char?, tell: Boolean) {
        val w = watching.value
        if (w.at == 0L) return
        watching.value = Watch(why = why, cam = w.cam)
        val id = person ?: return
        val c = call ?: return
        if (tell) runCatching { RelayLink.sendCall(id, LiveAudio.video(c, false)) }
        if (w.seen) log(app, id, c, false, mine = false, video = true)
    }

    fun start(app: Context, id: String): Job {
        starting.incrementAndGet()
        return scope.launch {
            try {
                if (person == id && phase.value in setOf(Phase.CONNECTING, Phase.LIVE)) return@launch
                close(app, Phase.CONNECTING) // from the old call straight to this one, never OFF in between
                dial(app, id, SystemClock.elapsedRealtime() + LiveAudio.CONNECT_MS)
            } finally {
                starting.decrementAndGet()
            }
        }
    }

    private fun dial(app: Context, id: String, by: Long) {
        person = id
        until = by
        job = scope.launch { runCatching { run(app, id) }.onFailure { if (it !is CancellationException) close(app, Phase.FAILED) } }
    }

    /**
     * The call failed or dropped while their SOS goes on: a new call at once (a dropped live one gets a fresh
     * [LiveAudio.CONNECT_MS], one still connecting keeps what is left of its own); else "Couldn't connect".
     */
    private suspend fun redial(app: Context, id: String) {
        val by = if (phase.value == Phase.LIVE) SystemClock.elapsedRealtime() + LiveAudio.CONNECT_MS else until
        if (!LiveAudio.canListen(People.get(app.prefs(), id))) return close(app, Phase.OFF) // their SOS ended, or one of us said no
        if (SystemClock.elapsedRealtime() >= by) return close(app, Phase.FAILED)
        val w = watching.value.takeIf { it.at > 0 } ?: rewatch // a redial that dropped again before going live keeps it
        close(app, Phase.CONNECTING)
        rewatch = w
        dial(app, id, by)
    }

    /** Stops on this phone only (their SOS goes on); tells their phone to hang up. */
    fun stop(app: Context) = scope.launch { close(app, Phase.OFF) }

    private suspend fun run(app: Context, id: String) {
        RelayLink.check(app) // box c needs the relay: one gone quiet while the phone slept is tested (and renewed) now
        val cfg = config() // may fetch (seldom: warmed when their SOS came): before the factory, so a stop meanwhile leaves nothing open
        currentCoroutineContext().ensureActive() // stopped while it fetched: open nothing
        val e = if (LiveAudio.canWatch(People.get(app.prefs(), id))) runCatching { EglBase.create() }.getOrNull() else null
        egl = e
        val r = factory(app, mic = false, e)
        rtc = r
        val gathered = CompletableDeferred<Unit>()
        lateinit var p: PeerConnection
        p = r.first.createPeerConnection(cfg, Observer(gathered, turn(cfg)) { st -> scope.launch { state(app, id, p, st) } }) ?: return close(app, Phase.FAILED)
        pc = p
        val alive = { pc === p } // else close() took it (and cancelled this job)
        p.setAudioRecording(false) // this phone's microphone never opens: listening only
        p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
        if (e != null) { // both video switches on: a receive-only video section, agreed now so no renegotiation later
            val v = p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
            runCatching {
                LiveAudio.videoCodecs(r.first.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs, { it.name }, { it.parameters })
                    .takeIf { it.isNotEmpty() }?.let { v.setCodecPreferences(it) }
            }
            (v.receiver.track() as? VideoTrack)?.let { t ->
                t.addSink(VideoSink { // only notes that a picture arrived; frames go nowhere else (nothing recorded)
                    val w = watching.value
                    if (w.at > 0 && !w.seen && watching.compareAndSet(w, w.copy(seen = true))) scope.launch {
                        val c = call ?: return@launch
                        log(app, id, c, true, mine = false, video = true)
                    }
                })
                video.value = t
            }
        }
        val sdp = (if (p.local(offer = true, alive)) p.gatheredSdp(gathered, turn(cfg), alive) else null)
        if (!alive()) return
        if (sdp == null) return close(app, Phase.FAILED)
        var sentAt: Long? = null
        var downAt = 0L
        while (alive()) {
            val who = People.get(app.prefs(), id)
            if (!LiveAudio.canListen(who)) return close(app, Phase.OFF) // their SOS ended, or one of us said no
            if (watch == null) watch = RelayLink.watchCall(id) { m -> scope.launch { signal(app, m) } } // the relay may still be connecting
            val now = SystemClock.elapsedRealtime()
            // Unanswered: the same SDP again under a new call id every 5 s (their phone may have started after the last
            // one, or lost it); an answer to any of them counts ([LiveAudio.takes]), and their phone keeps the call it builds.
            if (watch != null && LiveAudio.reoffer(now, sentAt, answered, until)) {
                val c = Messages.newId()
                call = c
                offered += c
                if (runCatching { RelayLink.sendCall(id, LiveAudio.body(c, 'o', sdp)) }.getOrDefault(false)) sentAt = now
            }
            if (phase.value == Phase.CONNECTING && now > until) return close(app, Phase.FAILED)
            // A live call "disconnected" for a few seconds (a network change, a tunnel): dialled again.
            if (phase.value == Phase.LIVE && p.connectionState() == PeerConnection.PeerConnectionState.DISCONNECTED) {
                if (downAt == 0L) downAt = now else if (now - downAt >= LiveAudio.DROP_MS) return redial(app, id)
            } else downAt = 0L
            if (phase.value == Phase.LIVE) level.value = LiveAudio.level(p.stats(), "inbound-rtp")
            val w = watching.value
            if (w.at > 0 && !LiveAudio.canWatch(who)) endWatch(app, why = null, tell = true)
            else if (w.at > 0 && SystemClock.elapsedRealtime() - w.at >= LiveAudio.VIDEO_MS) endWatch(app, why = 't', tell = true) // "Keep watching?"
            delay(1_000)
        }
    }

    private suspend fun signal(app: Context, m: Message?) {
        val s = LiveAudio.parse(m, Messages.now()) ?: return
        val p = pc ?: return
        if (s.kind == 'a') {
            if (!LiveAudio.takes(s, offered, answered)) return
            answered = true // before the suspension: no re-offer, no second answer meanwhile
            call = s.call // their call from now on (hang-up, video)
            if (!p.set(false, SessionDescription(SessionDescription.Type.ANSWER, s.sdp)) && pc === p) close(app, Phase.FAILED)
            return
        }
        if (s.call != call) return
        if (s.kind == 'h') return close(app, Phase.FAILED, tell = false)
        if (s.kind == 'v') return run { if (!s.on) endWatch(app, s.why, tell = false) } // their phone stopped the camera
    }

    private suspend fun state(app: Context, id: String, p: PeerConnection, st: PeerConnection.PeerConnectionState) {
        if (pc !== p) return // an old call's last word
        when (st) {
            PeerConnection.PeerConnectionState.CONNECTED -> if (phase.value == Phase.CONNECTING) {
                val c = call ?: return
                phase.value = Phase.LIVE
                // Video was on before the drop: asked again in this call (same k=v), keeping the original 10 minutes.
                val w = rewatch
                rewatch = null
                if (w != null && video.value != null && LiveAudio.canWatch(People.get(app.prefs(), id)) &&
                    LiveAudio.rewatch(w.at, SystemClock.elapsedRealtime())) {
                    watching.value = Watch(w.at, cam = w.cam)
                    runCatching { RelayLink.sendCall(id, LiveAudio.video(c, true, w.cam)) }
                }
                log(app, id, c, true, mine = false) // last: a redial during this write must not lose its rewatch
            }
            PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> redial(app, id)
            else -> {}
        }
    }

    /** All taken and cleared before the first suspension, so a start() meanwhile keeps its new call. */
    private suspend fun close(app: Context, end: Phase, tell: Boolean = true) {
        val id = person
        val c = call
        val p = pc
        val r = rtc
        val e = egl
        val w = watching.value
        val wasLive = phase.value == Phase.LIVE
        rewatch = null // only redial() sets it again, after this
        video.value = null // the screen lets go of the picture first
        watching.value = Watch()
        egl = null
        job?.takeIf { it != currentCoroutineContext()[Job] }?.cancel()
        job = null
        watch?.invoke()
        watch = null
        pc = null
        rtc = null
        call = null
        offered.clear()
        answered = false
        level.value = 0f
        if (end == Phase.OFF) person = null
        phase.value = if (id == null && end == Phase.FAILED) Phase.OFF else end
        p?.let { runCatching { it.close(); it.dispose() } }
        r?.let { (f, adm) -> runCatching { f.dispose(); adm.release() } }
        runCatching { e?.release() }
        if (end != Phase.CONNECTING && starting.get() == 0) app.stopService(Intent(app, ListenService::class.java)) // nothing to play
        if (tell && id != null && c != null) runCatching { RelayLink.sendCall(id, LiveAudio.body(c, 'h')) }
        if (w.seen && id != null && c != null) {
            log(app, id, c, false, mine = false, video = true)
        }
        if (wasLive && id != null && c != null) {
            log(app, id, c, false, mine = false)
        }
    }
}

/**
 * Starts the microphone service if this phone's SOS runs and someone may listen. Called after every SOS step, when
 * the app or the SOS screen comes up, and from the "Tap to start" notification. Android only lets a visible app open
 * the microphone (from the background, 11-13 record silence and 14+ refuse): so only while a screen of ours is in
 * front; else it opens the SOS screen ("Display over other apps" allowed, SOS on show) or posts "Tap to start live
 * sound". No other start path exists.
 */
fun LiveAudio.sync(context: Context) {
    val app = context.applicationContext
    if (targets(app.prefs(), System.currentTimeMillis()).isEmpty()) return
    Turn.warm() // the first offer is answered without waiting for the relay list
    if (AudioService.running || !micGranted(app)) return
    val front = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance ==
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    if (!front || runCatching { app.startService(Intent(app, AudioService::class.java)) }.isFailure) AudioService.askTap(app)
}

/** A D from [p] changed their switch: tell this phone's user; an "off" also stops listening to them here. */
fun LiveAudio.told(context: Context, p: PersonPrefs, m: Message) {
    if (p.getString("audioTheirsId", null) != m.id) return // an older D that [LiveAudio.keep] passed over
    val on = theirs(p)
    if (!on && Listen.person == p.id) ListenService.stop(context)
    val name = People.name(p)
    val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    if (duress(m)) { // m23a-duress: it looks off on their phone, but still runs: a duress notice, ringing like the others
        Alerts.post(
            context, People.note(p, OPT_NOTE),
            NotificationCompat.Builder(context, Alerts.sosChannel(context.prefs())).setSmallIcon(R.drawable.ic_sos)
                .setContentTitle(context.getString(if (fields(m.body)?.get("o") == "v") R.string.video_duress else R.string.audio_duress, name))
                .setContentText(context.getString(R.string.audio_duress_text))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE).setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
                .setContentIntent(open)
                .build(),
        )
        return
    }
    Alerts.post(
        context, People.note(p, OPT_NOTE),
        NotificationCompat.Builder(context, Alerts.PARTNER).setSmallIcon(R.drawable.ic_sos)
            .setContentTitle(
                context.getString(
                    when (History.detail('D', m.body)) { // M23b: says where both their switches stand
                        "1v" -> R.string.video_they_on
                        "1a" -> R.string.video_they_audio_only
                        else -> if (on) R.string.audio_they_on else R.string.audio_they_off
                    },
                    name,
                ),
            )
            .setContentText(context.getString(if (on) R.string.audio_they_on_text else R.string.audio_they_off_text))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build(),
    )
}

/** The microphone, only during an SOS ([LiveAudio.targets]); its notification is the indicator, even after a duress PIN. */
class AudioService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        if (LiveAudio.targets(prefs(), System.currentTimeMillis()).isEmpty() || !micGranted(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val mic = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        // M23b: the camera type too, only if someone may see and the camera is allowed (Android can't add it later from
        // the background, and refuses it without the grant): audio never depends on it. Before Android 11 no type is needed.
        val wantCam = SyncService.has(this, Manifest.permission.CAMERA) && LiveAudio.videoTargets(prefs(), System.currentTimeMillis()).isNotEmpty()
        val camType = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
        camera = wantCam && runCatching { ServiceCompat.startForeground(this, AUDIO_NOTE, notification(this, 0), mic or camType) }.isSuccess
        if (!camera) try {
            ServiceCompat.startForeground(this, AUDIO_NOTE, notification(this, 0), mic)
        } catch (_: Exception) {
            askTap(this) // Android refused the microphone from the background
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        untap(this)
        Talk.begin(applicationContext)
        return START_NOT_STICKY // a restart from the background could not open the microphone anyway
    }

    override fun onDestroy() {
        running = false
        camera = false
        Talk.end(applicationContext)
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
            private set
        /** Started with the camera type: video is possible during this SOS (M23b). */
        @Volatile var camera = false
            private set
        @Volatile private var askedAt = -60_000L

        @SuppressLint("MissingPermission")
        fun note(context: Context, listening: Int) {
            if (running) runCatching { NotificationManagerCompat.from(context).notify(AUDIO_NOTE, notification(context, listening)) }
        }

        private fun notification(context: Context, listening: Int) = NotificationCompat.Builder(context.also(::channel), CHANNEL)
            .setSmallIcon(R.drawable.ic_sos)
            .setContentTitle(context.getString(if (Talk.seeing.value.isNotEmpty()) R.string.video_see_you else R.string.audio_hear_you))
            .setContentText(if (listening > 0) context.resources.getQuantityString(R.plurals.audio_listening, listening, listening) else context.getString(R.string.audio_note_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(ownSos(context))
            .build()

        /**
         * Opens the SOS screen (which starts it) when allowed to, else asks for one tap. At most once a minute. Never
         * during a hidden (duress) SOS: nothing may show it.
         */
        fun askTap(context: Context) {
            if (!Sos.shown(context.prefs())) return
            val now = SystemClock.elapsedRealtime()
            if (now - askedAt < 60_000) return
            askedAt = now
            if (Settings.canDrawOverlays(context) && runCatching { context.startActivity(SosActivity.intent(context, arm = false)) }.isSuccess) return
            Alerts.post(
                context, TAP_NOTE,
                NotificationCompat.Builder(context, Alerts.CHECKS).setSmallIcon(R.drawable.ic_sos)
                    .setContentTitle(context.getString(R.string.audio_tap_title)).setContentText(context.getString(R.string.audio_tap_text))
                    .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true).setContentIntent(ownSos(context)).build(),
            )
        }

        /** The SOS ended or no longer shows (either PIN alike): "Tap to start live sound" goes. */
        fun untap(context: Context) = NotificationManagerCompat.from(context).cancel(TAP_NOTE)
    }
}

/** Playing someone's live audio: started from their SOS screen (a visible activity, as Android 17 requires). */
class ListenService : Service() {
    private var focus: AudioFocusRequest? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra(PERSON) ?: return START_NOT_STICKY.also { stopSelf() }
        val p = People.get(prefs(), id)
        try {
            ServiceCompat.startForeground(this, LISTEN_NOTE, notification(People.name(p)), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        audio(true)
        Listen.start(applicationContext, id) // its close() stops this service when the call is over
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (Listen.phase.value == Listen.Phase.CONNECTING || Listen.phase.value == Listen.Phase.LIVE) Listen.stop(applicationContext)
        audio(false)
        super.onDestroy()
    }

    /** Call-style audio: focus, then the loudspeaker or the earpiece (a headset always wins); all undone when it ends. */
    private fun audio(on: Boolean) = runCatching {
        val am = getSystemService(AudioManager::class.java)
        if (on) {
            // Already held when switching to someone else's sound: a second request would never be given back.
            if (focus == null) focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .build().also { am.requestAudioFocus(it) }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            playing = true
            route(this, prefs().getBoolean("audioSpeaker", true))
        } else {
            focus?.let { am.abandonAudioFocusRequest(it) }
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice() else @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = false }
            am.mode = AudioManager.MODE_NORMAL
            playing = false
        }
    }

    private fun notification(name: String) = NotificationCompat.Builder(this.also(::channel), CHANNEL)
        .setSmallIcon(R.drawable.ic_sos)
        .setContentTitle(getString(R.string.audio_listen_note, name))
        .setContentText(getString(R.string.audio_listen_note_text))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(0, getString(R.string.stop), PendingIntent.getService(this, 0, Intent(this, ListenService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE))
        .build()

    companion object {
        private const val PERSON = "person"
        private const val ACTION_STOP = "app.safecircle.STOP_LISTEN"

        /** The call-style audio mode is ours ([Alerts] must still ring other people's alarms meanwhile). */
        @Volatile var playing = false
            private set

        /** Only from a visible screen (their SOS screen, or its Try again). */
        fun start(context: Context, person: String) {
            if (!LiveAudio.canListen(People.get(context.prefs(), person))) return
            runCatching { androidx.core.content.ContextCompat.startForegroundService(context, Intent(context, ListenService::class.java).putExtra(PERSON, person)) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ListenService::class.java))
            Listen.stop(context.applicationContext)
        }

        fun speaker(context: Context, on: Boolean) {
            context.prefs().edit { putBoolean("audioSpeaker", on) }
            runCatching { route(context, on) }
        }

        private fun route(context: Context, speaker: Boolean) {
            val am = context.getSystemService(AudioManager::class.java)
            if (Build.VERSION.SDK_INT >= 31) {
                val all = am.availableCommunicationDevices
                val headset = setOf(
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
                )
                val want = if (speaker) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                (all.firstOrNull { it.type in headset } ?: all.firstOrNull { it.type == want })?.let(am::setCommunicationDevice)
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = speaker
            }
        }
    }
}
