package app.safecircle

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.os.BatteryManager
import android.os.SystemClock
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.Logger
import com.google.firebase.database.Query
import com.google.firebase.database.ServerValue
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// ---- Rules (Android-free, unit-tested) ----

/*
 * Internet relay (Firebase Realtime Database), used only as a dumb mailbox. It carries the same sealed 116-byte
 * messages as hidden texts (base64url, 155 chars), so the server holds ciphertext only and ids dedupe across channels.
 *   r/<room>/m/<dir>/<id>  messages from the phone with that dir; the receiver deletes each one it has read (= delivered)
 *   r/<room>/w/<dir>/x     "I have the live map open" (type W), refreshed every 30 s by the viewer, removed on close
 *   r/<room>/v/<dir>/x     the sharer's newest live fix (type V), overwritten about every 2 s, removed when it stops
 *   r/<room>/t/<dir>/<id>  the dev round-trip test
 *   r/<room>/h/<dir>/x     the sharer's trail (type Y, bigger, see Trail), while someone watches or gets the route
 *   r/<room>/c/<dir>/x     live SOS audio signalling (type F, fixed size, see LiveAudio): one offer, answer or hang-up
 * room = 16 bytes from the pairing secret, so only the two phones can find it; dir = 8 bytes of SHA-256(public key).
 * Every node is {t: server time, d: payload}; the database rules allow nothing else (see SPEC.md).
 */
object Relay {
    /**
     * Whether the receiver deletes a relay message, which the sender reads as "it arrived". Only for one it took (or
     * already had, or doesn't need). One it turned down (a clock more than 10 minutes off, a failed seal) stays, so the
     * sender's text backup still goes and its SOS screen never says "Reached" for it.
     */
    fun shouldDelete(r: Inbound, paired: Boolean) = when (r) {
        Inbound.APPLIED, Inbound.DUPLICATE -> true
        Inbound.IGNORED -> paired // mid-removal: not ours to confirm
        Inbound.OUT_OF_WINDOW, Inbound.UNVERIFIED -> false
    }

    const val NET_WAIT_MS = 2 * 60_000L // a check-in waits this long for the internet before also going by SMS
    const val SOS_WAIT_MS = 90_000L // an SOS repeat: shorter, or the next one (2 min later) replaces it before its text ever goes
    const val KEEP_MS = 24 * 3600_000L // the sender deletes its own unread messages after this

    fun room(p: Paired) = b64(hmac(p.prk, "SC3 relay room".toByteArray(), byteArrayOf(1)).copyOf(16)) // lang-ok: key label
    fun dir(publicKey: ByteArray) = b64(sha256(publicKey).copyOf(8))
    fun payload(text: String) = text.removePrefix(Messages.PREFIX)
    fun text(payload: String) = Messages.PREFIX + payload

    fun enabled(prefs: SharedPreferences) = prefs.getBoolean("relay", true)

    /** The partner has picked something up over the internet before, so their app has the relay. */
    fun proven(prefs: SharedPreferences) = prefs.getLong("netOkAt", 0) > 0

    /**
     * Check-ins hold back their SMS for [NET_WAIT_MS] only when the internet can really deliver them right now.
     * Until the partner has ever read one from the relay (an older app, say), both channels go at once.
     */
    fun holdSms(prefs: SharedPreferences, connected: Boolean) = connected && enabled(prefs) && proven(prefs)

    /**
     * The partner deleted one of our messages from the relay: it arrived. [ours] = the server confirmed our write of
     * it and this phone didn't delete it itself (its 24 h cleanup is not a delivery; a rejected write is undone
     * locally, which looks like a delete). A check-in (or an SOS repeat) is then done on every channel; the first SOS
     * text, "I'm safe" and alerts keep going by SMS anyway (both channels, always), so a fake delete can never
     * silence them. [prefs] is the person it was for. Returns the row, for History.
     */
    suspend fun onAck(dao: OutboxDao, prefs: SharedPreferences, id: String, now: Long, ours: Boolean): Outgoing? {
        if (!ours) return null
        prefs.edit(commit = true) { putLong("netOkAt", now) }
        // Only a row for the person whose room it was picked up from.
        val row = dao.all().firstOrNull { it.id == id && (prefs !is PersonPrefs || it.person == prefs.id) } ?: return null
        if (!Outbox.urgent(row.type) || row.relayFirst) dao.sent(id)
        return row
    }
}

/*
 * Live view. The viewer keeps a sealed "W" in the relay while the map is open; the other phone then sends a sealed
 * "V" (battery and a fresh high-accuracy fix, as a check-in body, plus "x=<reason>" when it isn't sharing) about
 * every 2 s, and stops 90 s after the last "W". Live fixes never go by SMS and aren't saved on the sharing phone.
 */
object Live {
    const val WANT_EVERY_MS = 30_000L
    const val WANT_FOR_S = 90L
    const val FIX_EVERY_MS = 2_000L // overhaul v2: was 5 s; messages stay a whole second apart, as accept() needs
    const val NUDGE_AFTER_MS = 15_000L
    const val FRESH_S = 120L
    private const val SKEW_S = 60L

    enum class Share(val reason: Int) { YES(0), SILENT(0), STOPPED(1), OFF(2), PAUSED(3) }

    /** A viewer's request (its time, unix s) still counts. One dated in the future beyond clock skew does not. */
    fun current(wantTime: Long, now: Long) = wantTime > 0 && wantTime in (now - WANT_FOR_S)..(now + SKEW_S)

    /** The time of a genuine, current request, else 0. [m] is already opened with the partner's key. */
    fun want(m: Message?, now: Long) = if (m != null && m.type == 'W' && current(m.time, now)) m.time else 0L

    /**
     * Whether to share with [prefs] (one person) right now. The switch and their circle always win. A hidden duress
     * SOS shares even when paused or stopped, SILENTly; otherwise a pause (privacy) or Stop says no. [cover] = what
     * this phone shows (the "is viewing" notification when YES), worked out as if there were no hidden SOS, so a
     * duress cancel looks like a real one. A share for a while counts like the circle ([People.share]); a pause for this one
 * person ([Quiet]) reads as a pause. [bit]: [People.LIVE] (their map is open) or [People.ROUTE] (always; Stop
     * is only for viewers).
     */
    fun share(prefs: SharedPreferences, now: Long, cover: Boolean = false, bit: Int = People.LIVE): Share = when {
        !(if (cover) Covert.looksOn(prefs, "liveShare", true) else prefs.getBoolean("liveShare", true)) || People.share(prefs, now, cover) and bit == 0 -> Share.OFF
        // Sharing paused for this one person (M17) holds back a hidden SOS too, unless their SOS is allowed.
        !cover && Sos.active(prefs) && !Sos.shown(prefs) -> if (Quiet.blocks(prefs, now) && !Quiet.sos(prefs)) Share.PAUSED else Share.SILENT
        (if (cover) Pause.active(prefs, now) else Pause.silent(prefs, now)) || (if (cover) Quiet.on(prefs, now) else Quiet.blocks(prefs, now)) -> Share.PAUSED
        bit == People.LIVE && prefs.getBoolean("liveDeclined", false) -> Share.STOPPED
        else -> Share.YES
    }

    /**
     * The "is viewing" notification: only if the user switched it on (off by default, so whoever holds the phone
     * doesn't learn someone is watching), and only for the [cover] state, so a duress PIN changes nothing.
     */
    fun notice(prefs: SharedPreferences, cover: Share) = cover == Share.YES && prefs.getBoolean("liveNotice", false)

    fun body(c: CheckIn, s: Share) = c.encode() + if (s.reason > 0) " x=${s.reason}" else ""

    /** What the viewer shows: battery, position (null when not sharing), [stopped] = a [Share] reason. */
    class Fix(val time: Long, val checkIn: CheckIn, val stopped: Int)

    /** A genuine live message newer than the one on screen ([last], unix s), else null. */
    fun accept(m: Message?, last: Long, now: Long): Fix? {
        if (m == null || m.type != 'V' || m.time <= last || m.time > now + SKEW_S) return null
        val c = CheckIn.parse(m.body) ?: return null
        val x = fields(m.body)?.get("x")?.toIntOrNull() ?: 0
        return Fix(m.time, if (x > 0) CheckIn(c.battery) else c, x)
    }

    fun fresh(f: Fix?, now: Long) = f != null && f.stopped == 0 && now - f.time <= FRESH_S
}

// ---- Android glue ----

suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
    addOnCompleteListener { t -> if (t.isSuccessful) c.resume(t.result) else c.resumeWithException(t.exception ?: RuntimeException("failed")) }
}

/**
 * The live connection, owned by the always-on service. Anonymous sign-in (nothing personal), then listens for the
 * partner's messages and live-view requests and for its own messages being picked up. No push service: the open
 * connection is the push (Firebase's needs a server, which needs a paid plan).
 */
object RelayLink {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var connected = false
        private set
    @Volatile var error: String? = null
        private set
    /** Each person's current live-view request (person id to unix s). Only current ones are in it. */
    val want = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** One person's room. Every person has their own room and directions, from their own pairing. */
    private class Link(val id: String, val room: String, val mine: String, val theirs: String, val p: Paired) {
        val listeners = mutableListOf<Pair<Query, Any>>()
    }

    private val links = ConcurrentHashMap<String, Link>() // by person id
    @Volatile private var ready = false // signed in
    private var signingIn = false
    private var info: Pair<Query, Any>? = null // ".info/connected", one for the whole database
    private val pushed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val selfRemoved: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val medicalSent = ConcurrentHashMap<String, String>() // person -> the emergency card body now in their room
    private val confirmed: MutableSet<String> = ConcurrentHashMap.newKeySet() // the server accepted our write
    // SOS updates in the relay, for the SOS screen: a text that went first deletes its outbox row, and the pick-up still counts.
    private val sosRows = ConcurrentHashMap<String, Outgoing>()

    private fun db() = FirebaseDatabase.getInstance()
    internal fun ref(person: String, box: Char, partner: Boolean = false): DatabaseReference? {
        val l = links[person]?.takeIf { ready } ?: return null
        return db().reference.child("r").child(l.room).child(box.toString()).child(if (partner) l.theirs else l.mine)
    }
    internal fun node(text: String) = mapOf("t" to ServerValue.TIMESTAMP, "d" to Relay.payload(text))

    /** Attaches every paired person's room (again after a re-pair); detaches removed people, and everyone when switched off. */
    @Synchronized fun start(context: Context) {
        val app = context.applicationContext
        appContext = app
        val prefs = app.prefs()
        val wanted = if (!Relay.enabled(prefs)) emptyList() else People.confirmed(prefs).mapNotNull { v ->
            Pairing.load(v)?.let { Link(v.id, Relay.room(it), Relay.dir(it.myPub), Relay.dir(it.partnerPub), it) }
        }
        // With the relay on, a link nobody wants any more is a removed or re-paired person: our picture leaves their room too.
        links.values.filter { l -> wanted.none { it.id == l.id && it.room == l.room } }.forEach { detach(it, gone = Relay.enabled(prefs)) }
        if (wanted.isEmpty()) return stop()
        if (!ready) return signIn(app)
        wanted.filter { !links.containsKey(it.id) }.forEach { attach(app, it) }
    }

    private fun signIn(app: Context) {
        if (signingIn) return
        runCatching { db().setLogLevel(Logger.Level.NONE) } // its warnings name paths, and the room id is the only secret
        runCatching {
            val auth = FirebaseAuth.getInstance()
            if (auth.currentUser != null) {
                signedIn(app)
                return
            }
            signingIn = true
            auth.signInAnonymously().addOnCompleteListener { t ->
                synchronized(this) {
                    signingIn = false
                    if (t.isSuccessful) signedIn(app) else error = app.getString(R.string.relay_sign_in_failed, t.exception?.message ?: "?")
                }
            }
        }.onFailure { error = app.getString(R.string.relay_not_set_up) }
    }

    private fun signedIn(app: Context) {
        error = null
        ready = true
        val q = db().getReference(".info/connected")
        val l = value { s ->
            connected = s.getValue(Boolean::class.java) == true
            app.prefs().edit { putLong("relayChangedAt", System.currentTimeMillis()) } // Health: "relay down" counts from here
            if (connected) restartBackoff = 60_000L
            if (connected) scope.launch { Sms.flush(app) } // anything waiting can go now
        }
        q.addValueEventListener(l)
        info = q to l
        start(app)
    }

    @Synchronized fun stop() {
        links.values.toList().forEach(::detach)
        info?.let { (q, l) -> q.removeEventListener(l as ValueEventListener) }
        info = null
        ready = false
        connected = false
        want.value = emptyMap()
    }

    /** One person removed or re-paired (or everything stopping): nothing of ours stays live in their room. [gone]: the picture goes too. */
    private fun detach(l: Link, gone: Boolean = false) {
        if (gone) ref(l.id, 'p')?.child("x")?.removeValue()
        ref(l.id, 'v')?.child("x")?.removeValue()
        ref(l.id, 'w')?.child("x")?.removeValue()
        ref(l.id, 'h')?.child("x")?.removeValue()
        ref(l.id, 'e')?.child("x")?.removeValue()
        ref(l.id, 'c')?.child("x")?.removeValue() // live audio signalling (M23a)
        medicalSent.remove(l.id)
        trailTo -= l.id
        l.listeners.forEach { (q, x) -> if (x is ChildEventListener) q.removeEventListener(x) else q.removeEventListener(x as ValueEventListener) }
        links.remove(l.id)
        want.update { it - l.id }
    }

    private fun attach(app: Context, l: Link) {
        links[l.id] = l
        val r = db().reference.child("r").child(l.room)
        on(l, r.child("m").child(l.theirs), child(added = { s -> receive(app, l, s) }))
        on(l, r.child("m").child(l.mine), child(removed = { s -> s.key?.let { acked(app, l, it) } }))
        on(l, r.child("w").child(l.theirs).child("x"), value { s ->
            val m = s.child("d").getValue(String::class.java)?.let { Messages.open(l.p.recvKey, Relay.text(it)) }
            val t = Live.want(m, Messages.now())
            want.update { if (t > 0) it + (l.id to t) else it - l.id }
        })
        on(l, r.child("h").child(l.theirs).child("x"), value { s ->
            val m = s.child("d").getValue(String::class.java)?.let { Messages.open(l.p.recvKey, Relay.text(it), Messages.TRAIL_PLAIN) }
            val points = Trail.accept(m, l.id, Messages.now()) ?: return@value
            val j = fields(m!!.body)?.get("j") // their journey, if one is running
            People.get(app.prefs(), l.id).edit { if (j != null) putString("partnerJourney", "${m.time};$j") else remove("partnerJourney") }
            scope.launch { keepTrail(app, l.id, points) }
        })
        // The emergency card of a running SOS: what they put in their room comes to the SOS screen, and goes when it goes.
        on(l, r.child("e").child(l.theirs).child("x"), quiet { s ->
            val m = s.child("d").getValue(String::class.java)?.let { Messages.open(l.p.recvKey, Relay.text(it), Medical.PLAIN) }
            val who = People.get(app.prefs(), l.id)
            val card = Medical.accept(m, Messages.now(), who.getLong("partnerMedicalAt", 0))
            who.edit {
                if (card != null) putString("partnerMedical", card.encode()).putLong("partnerMedicalAt", m!!.time)
                else if (m == null) remove("partnerMedical") // taken away; an old card put back is ignored, the shown one stays
            }
        })
        // Their profile picture: kept on this phone while it's in their box, deleted when they take it away.
        on(l, r.child("p").child(l.theirs).child("x"), quiet { s ->
            val m = s.child("d").getValue(String::class.java)?.let { Messages.open(l.p.recvKey, Relay.text(it), Photo.PLAIN) }
            scope.launch(Photos.queue) { runCatching { Photos.received(app, l.id, m, gone = !s.exists()) } }
        })
        putPhoto(app, l) // ours, for someone new (and again after a restart: same picture, same time, so not "new" to them)
        // Nothing of ours is live right now (this runs when the service starts), and old unread messages go.
        r.child("e").child(l.mine).child("x").removeValue()
        medicalSent.remove(l.id)
        scope.launch { runCatching { Medical.publish(app) } } // an SOS is running: the card goes straight back
        r.child("v").child(l.mine).child("x").removeValue()
        r.child("w").child(l.mine).child("x").removeValue()
        r.child("h").child(l.mine).child("x").removeValue()
        r.child("c").child(l.mine).child("x").removeValue() // an offer, answer or hang-up from before
        cleanup(l)
        scope.launch { Sms.flush(app) } // push whatever queued before sign-in
    }

    private fun on(link: Link, q: Query, l: Any) {
        if (l is ChildEventListener) q.addChildEventListener(l) else q.addValueEventListener(l as ValueEventListener)
        link.listeners += q to l
    }

    private fun cancelled(e: DatabaseError) {
        error = e.message
        stop() // Firebase has dropped the listener; Sms.flush calls start again, and so does this a minute later
        val app = appContext ?: return
        if (restartJob?.isActive == true) return
        restartJob = scope.launch {
            delay(restartBackoff)
            restartBackoff = (restartBackoff * 2).coerceAtMost(15 * 60_000L) // refused for good (rules, auth): don't loop every minute
            start(app)
        }
    }
    private var restartJob: kotlinx.coroutines.Job? = null
    private var restartBackoff = 60_000L

    private fun value(f: (DataSnapshot) -> Unit) = object : ValueEventListener {
        override fun onDataChange(s: DataSnapshot) = heard().let { f(s) }
        override fun onCancelled(e: DatabaseError) = cancelled(e)
    }

    // Like value(), but a refusal (the database rules don't know this box yet) only costs this feature, never the relay.
    private fun quiet(f: (DataSnapshot) -> Unit) = object : ValueEventListener {
        override fun onDataChange(s: DataSnapshot) = heard().let { f(s) }
        override fun onCancelled(e: DatabaseError) {}
    }

    private fun child(added: (DataSnapshot) -> Unit = {}, removed: (DataSnapshot) -> Unit = {}) = object : ChildEventListener {
        override fun onChildAdded(s: DataSnapshot, previous: String?) = heard().let { added(s) }
        override fun onChildChanged(s: DataSnapshot, previous: String?) = heard()
        override fun onChildRemoved(s: DataSnapshot) = heard().let { removed(s) }
        override fun onChildMoved(s: DataSnapshot, previous: String?) {}
        override fun onCancelled(e: DatabaseError) = cancelled(e)
    }

    /** A message from this person: handled exactly like a text, then deleted if taken ([Relay.shouldDelete]), which tells their phone it arrived. */
    private fun receive(app: Context, l: Link, s: DataSnapshot) {
        val d = s.child("d").getValue(String::class.java)
        scope.launch {
            val r = runCatching { Inbox.handle(app, "relay", Relay.text(d ?: ""), l.id) }.getOrNull() ?: return@launch // stays for the next try
            if (Relay.shouldDelete(r, Pairing.isConfirmed(People.get(app.prefs(), l.id)))) s.ref.removeValue()
        }
    }

    private fun acked(app: Context, l: Link, id: String) {
        pings.remove(id)?.let { return it(System.currentTimeMillis()) }
        val self = selfRemoved.remove(id)
        val ours = confirmed.remove(id) && pushed.remove(id) && !self
        scope.launch {
            val p = People.get(app.prefs(), l.id)
            if (!Pairing.isConfirmed(p)) return@launch // a late pick-up after a removal belongs to nobody
            val db = Db.get(app)
            val now = System.currentTimeMillis()
            val sos = sosRows.remove(id)
            Relay.onAck(db.outbox(), p, id, now, ours)?.let {
                val main = app.prefs()
                if (History.logs(it.type, Sos.active(main) && !Sos.shown(main)) && Covert.logs(main, p, it.type, now)) History.sent(db.events(), it, People.name(p), now)
                app.prefs().edit { putLong("lastSentOk", now) }
            }
            if (ours && sos != null) SosTrail.note(app.prefs(), sos, SosTrail.Event.ONLINE, now)
        }
    }

    /** Puts every waiting row in its person's room once (Sms.flush calls this). One held for the internet gets a later flush. */
    fun push(context: Context, rows: List<Outgoing>) {
        var held = false
        rows.forEach { o ->
            val box = ref(o.person, 'm') ?: return@forEach
            if (!pushed.add(o.id)) return@forEach
            if (o.type == "S") sosRows[o.id] = o
            if (!Outbox.urgent(o.type) || o.relayFirst) held = true
            box.child(o.id).setValue(node(o.text)) { e, _ ->
                if (e == null) {
                    heard()
                    confirmed.add(o.id)
                    SosTrail.note(context.prefs(), o, SosTrail.Event.NET, System.currentTimeMillis())
                } else {
                    pushed.remove(o.id) // tried again on the next flush
                    error = e.message
                }
            }
        }
        // Not picked up over the internet within the hold: Sms.flush's own alarm sends it by SMS too (a coroutine
        // delay here stalled while the phone slept).
        if (held) links.values.forEach(::cleanup)
    }

    /** Our own messages nobody picked up within 24 h. Not a delivery, so not counted as one. */
    private fun cleanup(l: Link) {
        val box = ref(l.id, 'm') ?: return
        box.orderByChild("t").endAt((System.currentTimeMillis() - Relay.KEEP_MS).toDouble()).get().addOnSuccessListener { snap ->
            snap.children.forEach { c ->
                c.key?.let { selfRemoved.add(it) }
                c.ref.removeValue()
            }
        }
    }

    /** A hidden-text nudge arrived: the connection may have gone stale while the phone slept, so reconnect. */
    fun wake() = runCatching {
        db().goOffline()
        db().goOnline()
    }

    @Volatile private var appContext: Context? = null
    @Volatile private var heardAt = 0L // SystemClock.elapsedRealtime of the server's last word to us
    @Volatile private var probing = false
    @Volatile private var netListening = false
    private const val QUIET_MS = 4 * 60_000L
    private const val PROBE_MS = 20_000L

    private fun heard() {
        heardAt = SystemClock.elapsedRealtime()
    }

    /**
     * "Connected", but nothing from the server for 4 minutes: while the phone slept a carrier may have dropped the
     * connection without either side noticing, and then their messages wait until something else wakes us. A tiny read
     * of our own test box proves it alive; no answer within 20 s and the connection is renewed at once.
     */
    fun check(context: Context) {
        if (!ready || !connected || probing || SystemClock.elapsedRealtime() - heardAt < QUIET_MS) return
        val box = links.keys.firstOrNull()?.let { ref(it, 't') } ?: return
        probing = true
        scope.launch {
            val ok = withTimeoutOrNull(PROBE_MS) { runCatching { box.child("x").get().await() }.isSuccess } == true
            if (ok) heard() else wake()
            probing = false
        }
    }

    /**
     * Once per process: when a network comes back (or Wi-Fi hands over to mobile data), reconnect now instead of after
     * Firebase's own back-off, and send whatever waited, both the internet copy and any SMS due.
     */
    fun listenNetwork(context: Context) {
        if (netListening) return
        netListening = true
        val app = context.applicationContext
        runCatching {
            app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var first = app.getSystemService(ConnectivityManager::class.java).activeNetwork != null // the first call only reports the network we already have

                override fun onAvailable(network: Network) {
                    if (first) return run { first = false }
                    if (ready) wake()
                    scope.launch { Sms.flush(app) }
                }
            })
        }.onFailure { netListening = false }
    }

    private val pings = ConcurrentHashMap<String, (Long) -> Unit>()

    /**
     * Dev (Settings > Testing): a sealed "opened" naming no SOS of theirs, so their app takes it and shows nothing.
     * [written] when the server has it, [picked] (unix ms) when their phone took it. False if not connected.
     */
    fun ping(person: String, written: (Long) -> Unit, picked: (Long) -> Unit): Boolean {
        val p = links[person]?.p ?: return false
        val box = ref(person, 'm') ?: return false
        val id = Messages.newId()
        pings[id] = picked
        box.child(id).setValue(node(Messages.seal(p.sendKey, 'O', "s=${Messages.newId()}", id = id))) { e, _ ->
            if (e == null) written(System.currentTimeMillis()) else pings.remove(id)
        }
        return true
    }

    /** [person]'s SOS screen is open on this phone: tell their phone (internet only, M14). Older apps ignore it. */
    fun sendOpened(person: String, sosId: String): Boolean {
        val p = links[person]?.p ?: return false
        val box = ref(person, 'm') ?: return false // not connected yet (a cold start from the notification): the screen tries again
        val id = Messages.newId()
        box.child(id).setValue(node(Messages.seal(p.sendKey, 'O', "s=$sosId", id = id)))
        return true
    }

    // Live view, viewer side: the person whose map is open.

    /** False if the relay isn't attached yet. */
    fun wantLive(person: String): Boolean {
        val p = links[person]?.p ?: return false
        val box = ref(person, 'w') ?: return false
        box.child("x").setValue(node(Messages.seal(p.sendKey, 'W', "n=1")))
        return true
    }

    fun stopWanting(person: String) {
        ref(person, 'w')?.child("x")?.removeValue()
    }

    /** Calls [onFix] with each genuine, newer live message from [person]. Returns the stop handle, null if the relay isn't attached yet. */
    fun watchLive(person: String, onFix: (Live.Fix) -> Unit): (() -> Unit)? {
        val p = links[person]?.p ?: return null
        val q = ref(person, 'v', partner = true)?.child("x") ?: return null
        var last = Messages.now() - Live.FRESH_S // a leftover old fix is not "live"
        val l = value { s ->
            val m = s.child("d").getValue(String::class.java)?.let { Messages.open(p.recvKey, Relay.text(it)) }
            Live.accept(m, last, Messages.now())?.let {
                last = it.time
                onFix(it)
            }
        }
        q.addValueEventListener(l)
        return { q.removeEventListener(l) }
    }

    // Live view, sharing side (driven by SyncService), one person at a time.

    fun sendLive(person: String, c: CheckIn, s: Live.Share) {
        val p = links[person]?.p ?: return
        ref(person, 'v')?.child("x")?.setValue(node(Messages.seal(p.sendKey, 'V', Live.body(c, s))))
    }

    fun endLive(person: String) {
        ref(person, 'v')?.child("x")?.removeValue()
    }

    // Live SOS audio (M23a): one sealed signal each way in box c ([LiveAudio]), internet only, never SMS.

    /** Our offer, answer or hang-up in [person]'s room (it replaces the last one). False if the relay isn't attached yet. */
    fun sendCall(person: String, body: String): Boolean {
        val p = links[person]?.p ?: return false
        val box = ref(person, 'c') ?: return false
        box.child("x").setValue(node(Messages.seal(p.sendKey, 'F', body, plain = LiveAudio.PLAIN)))
        return true
    }

    /** Calls [on] with every signal [person] puts in their box (opened, or null if it doesn't open). Null if not attached yet; else the stop handle. */
    fun watchCall(person: String, on: (Message?) -> Unit): (() -> Unit)? {
        val p = links[person]?.p ?: return null
        val q = ref(person, 'c', partner = true)?.child("x") ?: return null
        val l = quiet { s -> on(s.child("d").getValue(String::class.java)?.let { Messages.open(p.recvKey, Relay.text(it), LiveAudio.PLAIN) }) }
        q.addValueEventListener(l)
        return { q.removeEventListener(l) }
    }

    // Trails (sharing side): whoever is in [trailTo] has our trail in their room.

    private val trailTo: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Puts the trail [body] in each of [people]'s rooms, and takes it out of everyone else's it was in. */
    fun sendTrail(people: Set<String>, body: String) {
        (trailTo - people).forEach { ref(it, 'h')?.child("x")?.removeValue() }
        trailTo.retainAll(people)
        people.forEach { id ->
            val p = links[id]?.p ?: return@forEach
            val box = ref(id, 'h') ?: return@forEach
            box.child("x").setValue(node(Messages.seal(p.sendKey, 'Y', body, plain = Messages.TRAIL_PLAIN)))
            trailTo += id
        }
    }

    /** Puts the emergency card [body] in each of [people]'s rooms (once per change), and takes it out of everyone else's. */
    fun sendMedical(people: Set<String>, body: String) {
        (medicalSent.keys - people).forEach {
            ref(it, 'e')?.child("x")?.removeValue()
            medicalSent.remove(it)
        }
        people.forEach { id ->
            if (medicalSent[id] == body) return@forEach
            val p = links[id]?.p ?: return@forEach
            val box = ref(id, 'e') ?: return@forEach
            box.child("x").setValue(node(Messages.seal(p.sendKey, 'I', body, plain = Medical.PLAIN)))
            medicalSent[id] = body
        }
    }

    /** This phone's profile picture into everyone's room, or out of it when there is none. */
    fun sendPhoto(context: Context) {
        val app = context.applicationContext
        links.values.forEach { putPhoto(app, it) }
    }

    private fun putPhoto(app: Context, l: Link) {
        val box = ref(l.id, 'p')?.child("x") ?: return
        val (body, at) = Photos.outgoing(app) ?: return run { box.removeValue() }
        box.setValue(node(Messages.seal(l.p.sendKey, 'Q', body, time = at, plain = Photo.PLAIN)))
    }

    /** Received points (a trail, or live view) for this phone's copy, kept [Trail.KEEP_S]. */
    suspend fun keepTrail(app: Context, person: String, points: List<TrailPoint>) {
        if (points.isEmpty()) return
        val dao = Db.get(app).trail()
        dao.add(points)
        dao.prune(Messages.now() - Trail.KEEP_S)
    }
}

internal fun Context.battery() = getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)

/** "<name> is viewing your location" with a Stop button, while sharing (never during a hidden duress SOS). */
object LiveNote {
    private const val CHANNEL = "live"
    private const val ID = 30
    const val ACTION_STOP = "app.safecircle.STOP_LIVE"

    @SuppressLint("MissingPermission")
    fun show(context: Context, viewers: List<SharedPreferences>) {
        val nm = NotificationManagerCompat.from(context)
        if (viewers.isEmpty()) return nm.cancel(ID)
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName(context.getString(R.string.live_view))
                .setSound(null, null).setVibrationEnabled(false).build(),
        )
        val stop = android.app.PendingIntent.getBroadcast(
            context, 0, Intent(context, LiveReceiver::class.java).setAction(ACTION_STOP), android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_sync)
            .setContentTitle(plural(R.plurals.live_viewing, viewers.size, People.names(viewers)).get(context))
            .setContentText(context.getString(R.string.live_viewing_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, context.getString(R.string.stop), stop)
            .build()
        runCatching { nm.notify(ID, n) }
    }
}

/** The Stop button: no more sharing with whoever is watching until they close the map (their next Live view asks again). */
class LiveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != LiveNote.ACTION_STOP) return
        RelayLink.want.value.keys.forEach { People.get(context.prefs(), it).edit(commit = true) { putBoolean("liveDeclined", true) } }
        LiveNote.show(context, emptyList())
    }
}
