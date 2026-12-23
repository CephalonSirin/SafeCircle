package app.safecircle

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.SmsMessage
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import kotlin.math.max

// ---- Rules (Android-free, unit-tested) ----

/** "k=v k=v" message bodies; null if a field appears twice (refuse to guess). Unknown fields are the caller's to ignore. */
fun fields(body: String): Map<String, String>? {
    val pairs = body.split(' ').map { it.substringBefore('=') to it.substringAfter('=', "") }
    return if (pairs.map { it.first }.toSet().size != pairs.size) null else pairs.toMap()
}

/** What a check-in says. The location is the sender's last saved fix, which can be older than the check-in. */
data class CheckIn(val battery: Int, val lat: Double? = null, val lon: Double? = null, val accuracy: Int = -1, val fixTime: Long = 0) {
    fun encode(): String = buildString {
        append("b=$battery")
        if (lat != null && lon != null) append(" p=${coord(lat)},${coord(lon)},$accuracy,$fixTime")
    }

    companion object {
        private fun coord(d: Double) = String.format(Locale.ROOT, "%.5f", d) // ~1 m

        fun parse(body: String): CheckIn? {
            val f = fields(body) ?: return null
            val battery = f["b"]?.toIntOrNull()?.takeIf { it in 0..100 } ?: return null
            val p = f["p"] ?: return CheckIn(battery)
            val q = p.split(',')
            if (q.size != 4) return null
            val lat = q[0].toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
            val lon = q[1].toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
            val accuracy = q[2].toIntOrNull() ?: return null
            val fixTime = q[3].toLongOrNull() ?: return null
            return CheckIn(battery, lat, lon, accuracy, fixTime)
        }
    }
}

/** The newest thing we know about the partner. Times are the messages' own (event) times, unix seconds. */
data class PartnerStatus(
    val heard: Long = 0,
    val checkInTime: Long = 0,
    val checkIn: CheckIn? = null,
    val sos: PartnerSos? = null,
    val practice: Long = 0, // time of the newest practice alert
    val pause: PartnerPause? = null,
    val alert: PartnerAlert? = null,
    val left: Long = 0, // time of the newest "I set up again" notice: they unpaired from this phone
    val shares: Int = -1, // what their circle for us shares (People bits, from their K), -1 = never said (an older app: everything)
    val sharesTime: Long = 0,
    val tempUntil: Long = 0, // route and live map for a while, until this (unix s, M17); 0 = none
    val tempTrip: Boolean = false, // ... or until their journey ends (then [tempUntil] is the latest it can last)
    val prec: Int = Fuzzy.EXACT, // how exact their calm spots are (M17)
) {
    /** What they share with us at [nowS]: their circle plus a share for a while. -1 = never said. */
    fun sharesAt(nowS: Long) = if (shares < 0) -1 else shares or if (tempUntil > nowS) TempShare.BITS else 0

    /**
     * Any genuine message counts as hearing from them; an older message never overwrites newer news, and a
     * check-in without a location keeps the last known one (that's what matters when someone goes quiet).
     * Every text type carries a check-in, so they all count as checking in. A quick message (G) is only words: it
     * carries no check-in and isn't "heard from", so it can never silence a missed check-in.
     */
    fun apply(m: Message): PartnerStatus {
        var s = if (m.type != 'G' && m.time > heard) copy(heard = m.time) else this
        s = s.copy(sos = PartnerSos.apply(s.sos, m))
        if (m.type == 'T' && m.time > practice) s = s.copy(practice = m.time)
        if (m.type == 'U' && m.time > left) s = s.copy(left = m.time)
        if (m.type == 'K' && m.time > sharesTime) fields(m.body)?.let { f ->
            val k = f["k"]?.toIntOrNull()?.takeIf { it in 0..63 } // room for the M11 bits (route, places)
            if (k != null && f["d"] != "1") { // under duress the change only looks real
                // M17: a share for a while ("t" minutes, or "a": until their journey ends, at the latest), and precision.
                val min = (f["t"] ?: f["a"])?.toLongOrNull()?.takeIf { it in 1..TempShare.MAX_MS / 60_000 }
                val prec = f["q"]?.toIntOrNull()?.takeIf { it in Fuzzy.EXACT..Fuzzy.WRONG } ?: Fuzzy.EXACT
                val was = s.prec
                s = s.copy(shares = k, sharesTime = m.time, tempUntil = min?.let { m.time + it * 60 } ?: 0, tempTrip = min != null && f["t"] == null, prec = prec)
                // Less exact from now on: the exact spot they sent before goes too, so it can't stay on show as "their spot".
                if (prec > was) s = s.copy(checkIn = s.checkIn?.copy(lat = null, lon = null, accuracy = -1, fixTime = 0))
            }
        }
        // Check-ins only come from someone who shares them, so a newer one proves it (the K that said so may be lost).
        if (m.type == 'C' && s.shares >= 0 && s.shares and People.CHECKINS == 0 && m.time > s.sharesTime) {
            s = s.copy(shares = s.shares or People.CHECKINS, sharesTime = m.time)
        }
        s = s.copy(pause = PartnerPause.apply(s.pause, m), alert = PartnerAlert.apply(s.alert, m))
        if (m.time > checkInTime) CheckIn.parse(m.body)?.let { c ->
            val old = s.checkIn
            val kept = if (c.lat == null && old?.lat != null) c.copy(lat = old.lat, lon = old.lon, accuracy = old.accuracy, fixTime = old.fixTime) else c
            s = s.copy(checkInTime = m.time, checkIn = kept)
        }
        return s
    }

    fun saveTo(e: SharedPreferences.Editor) {
        e.putLong("partnerHeard", heard)
        e.putLong("partnerCheckInTime", checkInTime)
        checkIn?.let { e.putString("partnerCheckIn", it.encode()) }
        sos?.let { e.putString("partnerSos", it.encode()) }
        e.putLong("partnerPractice", practice)
        pause?.let { e.putString("partnerPause", it.encode()) }
        alert?.let { e.putString("partnerAlert", it.encode()) }
        e.putLong("partnerLeft", left)
        if (shares >= 0) e.putString("partnerShares", "$shares,$sharesTime,$tempUntil,${if (tempTrip) 1 else 0},$prec")
    }

    companion object {
        fun load(p: SharedPreferences) = PartnerStatus(
            p.getLong("partnerHeard", 0), p.getLong("partnerCheckInTime", 0),
            p.getString("partnerCheckIn", null)?.let(CheckIn::parse),
            p.getString("partnerSos", null)?.let(PartnerSos::decode),
            p.getLong("partnerPractice", 0),
            p.getString("partnerPause", null)?.let(PartnerPause::decode),
            p.getString("partnerAlert", null)?.let(PartnerAlert::decode),
            p.getLong("partnerLeft", 0),
            shares(p, 0)?.toIntOrNull() ?: -1,
            shares(p, 1)?.toLongOrNull() ?: 0,
            shares(p, 2)?.toLongOrNull() ?: 0,
            shares(p, 3) == "1",
            shares(p, 4)?.toIntOrNull() ?: Fuzzy.EXACT,
        )

        /** One field of "partnerShares" ("shares,time" before M17, then ",tempUntil,tempTrip,prec"). */
        private fun shares(p: SharedPreferences, i: Int) = p.getString("partnerShares", null)?.split(',')?.getOrNull(i)
    }
}

object Outbox {
    private const val FIRST_RETRY_MS = 2 * 60 * 1000L
    private const val MAX_RETRY_MS = 15 * 60 * 1000L
    private const val URGENT_RETRY_MS = 2 * 60 * 1000L // stays under Android's 30-texts-in-30-minutes prompt
    private const val IN_FLIGHT_MS = 60 * 1000L // a text handed to Android this recently is still waiting for its verdict
    const val KEEP_MS = 7 * 24 * 3600 * 1000L // the receiver rejects anything older anyway
    const val DATA = 0
    const val TEXT = 1
    private const val URGENT_RECEIPT_MS = 90_000L // SOS and alerts: no delivery receipt by then, send a normal text too
    private const val FIRST_RECEIPT_MS = 2 * 60_000L // anything, until a hidden text has reached this partner once
    const val MAX_MISSES = 3
    // Texting limits. Prepaid plans allow ~100 texts a day, and Android asks the user before an app sends more than
    // 30 in 30 minutes (a prompt in the middle of an emergency). SOS repeats and check-ins give way first.
    const val QUIET_AT = 60 // texts today after which check-ins, practice and hidden updates stop going by SMS
    const val REPEATS_STOP_AT = 80 // ... and SOS repeats too, keeping the rest for first SOS texts, "I'm safe" and alerts
    const val HALF_HOUR_MS = 30 * 60_000L
    const val HALF_HOUR_MAX = 28 // texts in any 30 minutes (Android's prompt comes after 30)
    const val HALF_HOUR_REPEATS = 20 // ... of which SOS repeats and check-ins may use this many
    private const val PROBE_AT = 8 // texts in 30 minutes after which, without signal, only one try at a time goes out (a first round for 8 people always goes whole)

    /**
     * Hidden texts (data SMS to the app's port: never stored in Messages, no notification on either phone). On unless
     * switched off, or until 3 in a row went unconfirmed before any ever got through to this partner.
     */
    fun hidden(prefs: SharedPreferences?) =
        prefs != null && prefs.getBoolean("hideTexts", true) && prefs.getInt("dataMisses", 0) < MAX_MISSES

    /** A hidden text has reached this partner before, so a missing receipt most likely means their phone is off. */
    private fun proven(prefs: SharedPreferences?) = prefs != null && prefs.getLong("dataOkAt", 0) > 0

    private fun miss(prefs: SharedPreferences?) {
        if (prefs is PersonPrefs && prefs.id.isNotEmpty() && prefs.id !in People.ids(prefs)) return // removed since: nothing to learn about them
        if (prefs != null && !proven(prefs)) prefs.edit(commit = true) { putInt("dataMisses", prefs.getInt("dataMisses", 0) + 1) }
    }

    /**
     * SOS, "I'm safe" and every alert (pause, night watch, trip, location off, battery): sent before everything else
     * and retried every 2 minutes, never backed off. Check-ins, hidden duress updates and practice alerts back off.
     */
    fun urgent(type: String) = type != "C" && type != "H" && type != "T" && type != "K" && type != "A" && type != "G" && type != "D"

    /** Send results that mean "no signal here", not "this text was refused". */
    private fun noSignal(code: Int) = code in setOf(
        SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_ERROR_RADIO_OFF, SmsManager.RESULT_RIL_RADIO_NOT_AVAILABLE, SmsManager.RESULT_RIL_NO_NETWORK_FOUND,
    )

    /**
     * Whether a row may show on this phone (History, "waiting for signal", the Messages app): not one it hides, nor the
     * updates of an SOS the duress PIN only looked like it ended.
     */
    fun shows(prefs: SharedPreferences, to: SharedPreferences, type: String, now: Long) =
        !covert(prefs, to, type, now) && History.logs(type, Sos.active(People.main(prefs)) && !Sos.shown(People.main(prefs)))

    /** duress-R: a row this phone hides. A duress removal's own text (U) looks like a real one, so it isn't. */
    private fun covert(prefs: SharedPreferences, to: SharedPreferences, type: String, now: Long) = type != "U" && !Covert.logs(prefs, to, type, now)

    /** Texts this phone has handed to Android today ([day] = local epoch day). */
    fun textsToday(prefs: SharedPreferences, day: Long) = if (prefs.getLong("smsDay", -1) == day) prefs.getInt("smsToday", 0) else 0

    fun countText(prefs: SharedPreferences, day: Long) = prefs.edit(commit = true) {
        putInt("smsToday", textsToday(prefs, day) + 1)
        putLong("smsDay", day)
    }

    /** When the texts of the last 30 minutes went out (a clock moved either way counts as recent). */
    fun recent(prefs: SharedPreferences, now: Long) =
        prefs.getString("smsRecent", "")!!.split(',').mapNotNull { it.toLongOrNull() }.filter { kotlin.math.abs(now - it) < HALF_HOUR_MS }

    /**
     * Back-off 2, 4, 8, then every 15 min. Android saves each failed attempt in the phone's Messages app, so
     * retrying fast would fill it with failures; only urgent texts accept that. Urgent texts share one budget: with
     * [urgentRows] waiting, each retries every 2 min x that many, so together they stay under Android's
     * 30-texts-in-30-minutes prompt. A last try "in the future" means the clock was moved back: due.
     */
    fun due(lastTry: Long, tries: Int, now: Long, urgent: Boolean = false, urgentRows: Int = 1) =
        tries == 0 || lastTry > now || now - lastTry >= retryMs(tries, urgent, urgentRows)

    /** How long after its [tries]th try a row goes again (see [due]). */
    fun retryMs(tries: Int, urgent: Boolean, urgentRows: Int = 1) =
        if (urgent) URGENT_RETRY_MS * urgentRows.coerceAtLeast(1) else minOf(FIRST_RETRY_MS shl (tries - 1).coerceIn(0, 10), MAX_RETRY_MS)

    /**
     * Hands every due row to [send] (the SmsManager call), urgent ones first, and counts the try. The row it gets says
     * how to send it: [DATA] (hidden) or [TEXT]. Without [prefs] everything goes as a normal text.
     * A hidden text waiting for its receipt is left alone, unless it's urgent and 90 s have passed, or hidden texts
     * haven't reached this partner yet and 2 min have passed: then it goes again as a normal text.
     * Each row is for one person ([Outgoing.person]); their own state decides hidden texts and holding.
     * [connected] (see [Relay.holdSms]): check-ins, practice alerts, hidden updates and SOS repeats not yet tried by
     * SMS wait 2 min for that person to pick them up over the internet. The first SOS text, "I'm safe" and alerts never wait.
     * Check-ins and practice alerts to someone without text backup go over the internet only (while the relay is on
     * and has reached them). Limits, see [QUIET_AT]: first SOS texts, "I'm safe" and alerts go first and always.
     * An SOS repeat whose hidden text got no receipt from a phone that had answered before (so it's off) isn't sent
     * again as a normal text: the next update replaces it anyway.
     * Returns when a waiting row is next due by time alone (its back-off, receipt wait or internet hold ends), so the
     * caller can wake up then instead of waiting for the next location (null: nothing waits on time).
     * duress-R: a row this phone hides ([Covert.logs]: to someone removed with the duress PIN, a duress pause's updates,
     * a [Covert.secretly] alert) never goes as a visible text: internet and hidden texts only (disguise over backup).
     */
    suspend fun flush(
        dao: OutboxDao, now: Long, prefs: SharedPreferences? = null, connected: Boolean = false, textsToday: Int = 0,
        send: (Outgoing) -> Unit,
    ): Long? {
        dao.expire(now - KEEP_MS)
        val rows = dao.all()
        val urgentRows = rows.count { urgent(it.type) }
        var used = textsToday
        val times = prefs?.let { recent(it, now) }.orEmpty().toMutableList()
        var wake: Long? = null
        fun at(t: Long) {
            if (t > now && (wake == null || t < wake!!)) wake = t
        }
        // Stable: oldest first within each group. First SOS texts, "I'm safe" and alerts, then SOS repeats, then the rest.
        for (o in rows.sortedBy { if (!urgent(it.type)) 2 else if (it.relayFirst) 1 else 0 }) {
            var row = o
            val p = prefs?.let { People.get(it, o.person) }
            val netFirst = !urgent(o.type) || o.relayFirst
            val covert = prefs != null && p != null && covert(prefs, p, o.type, now)
            val hold = if (urgent(o.type)) Relay.SOS_WAIT_MS else Relay.NET_WAIT_MS
            if (netFirst && p != null && Relay.holdSms(p, connected) && o.tries == 0 && now - o.created in 0 until hold) {
                at(o.created + hold)
                continue
            }
            val netOnly = p != null && !People.textBackup(p) && Relay.enabled(p) && Relay.proven(p)
            if ((o.type == "C" || o.type == "T" || o.type == "A") && netOnly) continue
            if (o.type == "G") {
                if (now - o.created > QuickReply.FRESH_S * 1000) { // too late to mean anything: dropped
                    dao.sent(o.id)
                    continue
                }
                // By text only with text backup, and only inside their own small share of the limits.
                if (p != null && !People.textBackup(p)) continue
                if (used >= QuickReply.TEXTS_TODAY || (prefs != null && times.size >= QuickReply.TEXTS_HALF_HOUR)) continue
            }
            if (if (urgent(o.type)) o.relayFirst && used >= REPEATS_STOP_AT else used >= QUIET_AT) continue
            if (prefs != null && times.size >= if (netFirst) HALF_HOUR_REPEATS else HALF_HOUR_MAX) {
                if (urgent(o.type)) times.minOrNull()?.let { at(it + HALF_HOUR_MS) } // room again once the oldest is 30 min old
                continue
            }
            if (o.via == DATA && o.sentAt > 0) {
                if (o.relayFirst && proven(p) || covert) continue // their phone is off: the next update replaces this one (covert: never a text)
                val wait = if (urgent(o.type)) URGENT_RECEIPT_MS else if (proven(p)) continue else FIRST_RECEIPT_MS
                if (now - o.sentAt in 0 until wait) { // a clock moved back counts as waited long enough
                    at(o.sentAt + wait)
                    continue
                }
                miss(p)
                dao.toText(o.id)
                row = o.copy(via = TEXT, sentAt = 0, tries = 0, lastTry = 0)
            }
            // Turned down moments ago: straight to a normal text, or every update would use up two of the limited texts.
            if (row.via == DATA && prefs != null && p != null && urgent(row.type) && now - prefs.getLong("dataRefusedAt", 0) in 0 until HALF_HOUR_MS && shows(prefs, p, row.type, now)) {
                dao.toText(row.id)
                row = row.copy(via = TEXT, sentAt = 0, tries = 0, lastTry = 0)
            }
            if (covert && !(row.via == DATA && hidden(p))) continue // the internet copy only
            // No signal, and a first round has failed: one try every 2 minutes for everyone together, so the texts of this
            // half hour aren't used up before the signal is back. The first that gets through releases the rest.
            if (prefs != null && urgent(row.type) && times.size >= PROBE_AT && noSignal(prefs.getInt("smsFail", 0))) {
                val last = times.filter { now - it in 0 until URGENT_RETRY_MS }.maxOrNull()
                if (last != null) {
                    at(last + URGENT_RETRY_MS)
                    continue
                }
            } else if (!due(row.lastTry, row.tries, now, urgent(row.type), urgentRows)) {
                at(row.lastTry + retryMs(row.tries, urgent(row.type), urgentRows))
                continue
            }
            dao.tried(row.id, now)
            used++
            times += now
            send(row.copy(via = if (row.via == DATA && hidden(p)) DATA else TEXT))
            at(now + retryMs(row.tries + 1, urgent(row.type), urgentRows)) // no verdict from Android by then: tried again
        }
        if (used > textsToday) prefs?.let { pr -> People.main(pr).edit(commit = true) { putString("smsRecent", times.joinToString(",")) } }
        return wake
    }

    /**
     * Android's verdict on one send. Only a success counts; it also wakes rows waiting out a back-off. A normal text
     * is then done; a hidden one waits for its delivery receipt.
     */
    suspend fun onResult(dao: OutboxDao, id: String, ok: Boolean, now: Long, data: Boolean = false): Boolean {
        if (!ok) return false
        if (data) dao.handedOver(id, now) else dao.sent(id)
        dao.retryWaiting(now - IN_FLIGHT_MS)
        return true
    }

    /**
     * The network turned down a hidden text ([code], with signal): some don't carry them at all. An SOS, "I'm safe" or an
     * alert goes again as a normal text; a check-in keeps trying hidden, and so does a row that must never show. True if it changed.
     */
    suspend fun onRefused(dao: OutboxDao, prefs: SharedPreferences, id: String, code: Int, now: Long): Boolean {
        if (noSignal(code) || code == SmsManager.RESULT_ERROR_LIMIT_EXCEEDED) return false
        val row = dao.all().firstOrNull { it.id == id && it.via == DATA } ?: return false
        if (!urgent(row.type) || !shows(prefs, People.get(prefs, row.person), row.type, now)) return false
        prefs.edit(commit = true) { putLong("dataRefusedAt", now) }
        dao.toText(id)
        return true
    }

    /**
     * A hidden text's delivery receipt (GSM TP-Status): 0-31 delivered, 32-63 the network is still trying, 64 and up
     * failed for good, so it goes again as a normal text. True if delivered.
     * ponytail: GSM/3GPP status values (Indian carriers, IMS too); CDMA phones would report differently.
     */
    suspend fun onDelivered(dao: OutboxDao, prefs: SharedPreferences, id: String, status: Int, now: Long): Boolean {
        when (status) {
            in 0..31 -> {
                dao.sent(id)
                prefs.edit(commit = true) {
                    putLong("dataOkAt", now)
                    remove("dataMisses")
                }
                return true
            }
            in 32..63 -> return false
        }
        miss(prefs)
        dao.toText(id)
        return false
    }
}

enum class Inbound { IGNORED, UNVERIFIED, OUT_OF_WINDOW, DUPLICATE, APPLIED }

object Inbox {
    internal const val SEEN_KEEP_S = 8 * 24 * 3600L // a day longer than the 7-day window, after which replays are rejected anyway
    private val lock = Mutex() // one text at a time, so load-apply-save of the status never interleaves

    /** [person]: the relay already knows who it came from; a text is matched by key. */
    suspend fun handle(context: Context, from: String, text: String, person: String? = null) = lock.withLock {
        val prefs = context.prefs()
        val same = { a: String, b: String -> PhoneNumberUtils.compare(a, b) }
        val who = route(person?.let { People.get(prefs, it) } ?: prefs, from, text, same)
        val before = who?.let { PartnerStatus.load(it) }
        // From the relay, only that person's key counts: never fall back to trying everyone.
        val r = process(who ?: person?.let { People.get(prefs, it) } ?: prefs, Db.get(context).seen(), from, text, Messages.now(), Db.get(context).events(), same)
        if (r == Inbound.APPLIED && who != null && before != null) {
            // duress-R: someone removed with the duress PIN never shows in routine notes, but their SOS still rings
            // and shows (child safety beats the disguise), and the plumbing below keeps running for them.
            val hide = Covert.gone(who)
            // A hidden-text nudge: they opened Live view and our relay connection may be asleep.
            val m = Pairing.load(who)?.let { Messages.open(it.recvKey, text) }
            if (m?.type == 'W') RelayLink.wake()
            if (!hide && m?.type == 'A') Notes.place(context, who, m)
            if (!hide && m?.type == 'G') Notes.reply(context, who, m)
            if (!hide && m?.type == 'D') LiveAudio.told(context, who, m) // m23a-W: their live audio switch
            if (!hide && m?.type == Shutdown.TYPE) Shutdown.received(context, who, m, before)
            if (m?.type == 'O' && from == "relay") SosTrail.opened(prefs, who.id, m, System.currentTimeMillis()) // internet only, as documented
            val after = PartnerStatus.load(who)
            if (after.prec > before.prec) { // less exact from now on (M17): their old exact place and route go too
                who.edit(commit = true) { remove("partnerPlace") }
                Db.get(context).trail().forget(who.id)
            }
            if (!hide || after.sos?.active == true || before.sos?.active == true) Alerts.onPartnerUpdate(context, who, before, after)
            if (!hide) Notes.onPartnerUpdate(context, who, before, after)
            Watch.schedule(context) // the missed check-in clock starts again
        }
        r
    }

    /**
     * Who a text is from: the person whose key opens it (the encryption proves who wrote it, so a carrier that
     * rewrites the sender number can't make us drop real texts), else the person with that number (a text we can't
     * verify, worth a warning), else nobody. [prefs] = everyone, or one person.
     */
    fun route(prefs: SharedPreferences, from: String, text: String, samePhone: (String, String) -> Boolean): PersonPrefs? {
        val people = People.confirmed(prefs)
        return people.firstOrNull { p -> Pairing.load(p)?.let { Messages.open(it.recvKey, text) } != null }
            ?: people.firstOrNull { p -> p.getString("partnerPhone", null)?.let { it.isNotEmpty() && samePhone(from, it) } == true }
    }

    /** The whole receive rule. [now] is unix seconds. [prefs] = everyone (routed by [route]) or one person. */
    suspend fun process(
        prefs: SharedPreferences, seen: SeenDao, from: String, text: String, now: Long, events: EntryDao? = null,
        samePhone: (String, String) -> Boolean,
    ): Inbound {
        val p = route(prefs, from, text, samePhone) ?: return Inbound.IGNORED
        val paired = Pairing.load(p) ?: return Inbound.IGNORED
        val msg = Messages.open(paired.recvKey, text)
        if (msg == null) {
            p.edit(commit = true) { putLong("partnerUnverified", now * 1000) } // keys differ (one-sided re-pair) or a forgery
            return Inbound.UNVERIFIED
        }
        if (!Messages.inWindow(msg.time, now)) {
            p.edit(commit = true) { putLong("partnerClockOff", now * 1000) } // the Health tab says "check the clocks"
            return Inbound.OUT_OF_WINDOW
        }
        if (seen.has(msg.id)) return Inbound.DUPLICATE
        // Save the effect before marking it seen, so being killed in between means "apply again", never "lost".
        val status = PartnerStatus.load(p).apply(msg)
        p.edit(commit = true) {
            status.saveTo(this)
            QuickReply.keep(p, this, msg)
            Via.keep(p, this, msg, fromRelay = from == "relay")
            Whereabouts.keep(p, this, msg)
            LiveAudio.keep(p, this, msg) // m23a-W
            remove("partnerUnverified")
            remove("partnerClockOff")
        }
        seen.add(Seen(msg.id, msg.time))
        seen.prune(now - SEEN_KEEP_S)
        // "opened your SOS" shows on the SOS screen only, never in History; someone removed with the duress PIN only
        // shows when they send an SOS or end one (duress-R: child safety beats the disguise)
        if (msg.type != 'W' && msg.type != 'O' && (!Covert.gone(p) || msg.type == 'S' || msg.type == 'E')) {
            events?.let { History.log(it, Entry(msg.id, msg.time * 1000, false, msg.type.toString(), History.detail(msg.type, msg.body), People.name(p)), now * 1000) }
        }
        return Inbound.APPLIED
    }
}

object CheckIns {
    const val INTERVAL_MS = 60 * 60 * 1000L

    /**
     * An hour after the last one; straight away (5 s) if that's already past, e.g. after the phone was off.
     * A last check-in "in the future" (clock moved back) counts as now, so the chain can't stall for hours.
     */
    fun nextAt(last: Long, now: Long) = max(now + 5_000, minOf(last, now) + INTERVAL_MS)

    /** A last check-in "in the future" becomes now, once: read again later as "now" it would push the next one away each time. */
    fun settle(prefs: SharedPreferences, now: Long) {
        if (prefs.getLong("lastCheckIn", 0) > now) prefs.edit(commit = true) { putLong("lastCheckIn", now) }
    }
}

// ---- Android glue ----

internal fun Context.prefs(): SharedPreferences = getSharedPreferences("safecircle", Context.MODE_PRIVATE)

internal fun BroadcastReceiver.runAsync(block: suspend () -> Unit) {
    val pending = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
        try {
            block()
        } catch (_: Exception) {
            // Never crash the process from a receiver; the next alarm, fix or app open tries again.
        } finally {
            pending.finish()
        }
    }
}

object Sms {
    const val EXTRA_ID = "id"
    const val EXTRA_DATA = "data"
    const val ACTION_DELIVERED = "app.safecircle.DELIVERED"
    const val ACTION_FLUSH = "app.safecircle.FLUSH"
    const val PORT: Short = 7101 // hidden texts go to SafeCircle on this port, never to the Messages app
    private val lock = Mutex() // one flush at a time, so a text is never sent twice in parallel

    internal fun manager(context: Context): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java) else @Suppress("DEPRECATION") SmsManager.getDefault()

    /** Gives one outbox row to Android as an SMS (also [Shutdown]'s last-second texts). */
    fun hand(context: Context, o: Outgoing) {
        val data = o.via == Outbox.DATA
        val sent = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, SmsSentReceiver::class.java)
                .setData(Uri.parse("safecircle://sent/${o.id}")) // one PendingIntent per text, never shared
                .putExtra(EXTRA_ID, o.id).putExtra(EXTRA_DATA, data),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // No permission, no SIM, airplane mode: it stays queued and is tried again later.
        runCatching {
            if (data) {
                val delivered = PendingIntent.getBroadcast(
                    context, 0,
                    Intent(context, SmsSentReceiver::class.java).setAction(ACTION_DELIVERED)
                        .setData(Uri.parse("safecircle://delivered/${o.id}")).putExtra(EXTRA_ID, o.id),
                    // Mutable so Android can attach the receipt; the intent is explicit, so nobody else can use it.
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0) or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                manager(context).sendDataMessage(o.to, null, PORT, b64d(o.text.removePrefix(Messages.PREFIX)), sent, delivered)
            } else {
                manager(context).sendTextMessage(o.to, null, o.text, sent, null)
            }
        }.onFailure { noteSmsFailure(context, -1) } // the Health tab names it
    }

    /**
     * Runs on queue, every location delivery, every check-in alarm, airplane mode off, the network coming back, every
     * confirmed send, and its own alarm for the next row due (a retry, a receipt wait or the internet hold ending).
     */
    suspend fun flush(context: Context) = lock.withLock {
        val dao = Db.get(context).outbox()
        val prefs = context.prefs()
        RelayLink.listenNetwork(context) // once per process: the network coming back sends at once
        RelayLink.start(context) // no-op when already attached; re-attaches after a dropped listener or failed sign-in
        RelayLink.check(context) // a connection that went quiet while the phone slept is tested, and renewed if dead
        RelayLink.push(context, dao.all()) // the internet copy goes first; no-op while the relay is off or offline
        val day = java.time.LocalDate.now().toEpochDay()
        val now = System.currentTimeMillis()
        val next = Outbox.flush(dao, now, prefs, RelayLink.connected, Outbox.textsToday(prefs, day)) { o ->
            Outbox.countText(prefs, day)
            hand(context, o)
        }
        // One alarm for the next row due, so a retry or the SMS after the internet hold isn't left to the next location
        // (5 min, or much later while the phone sleeps). Nothing waiting on time: no alarm.
        val pi = PendingIntent.getBroadcast(
            context, 1, Intent(context, SmsSentReceiver::class.java).setAction(ACTION_FLUSH), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (next == null) context.getSystemService(AlarmManager::class.java).cancel(pi) else context.alarmAt(max(next, now + 1_000), pi)
        nextWake = next ?: 0
    }

    /** When the outbox's own alarm goes next (unix ms, 0 = none), for Settings > Testing. */
    @Volatile var nextWake = 0L
        private set
}

/**
 * Live view hasn't started: one hidden text wakes [prefs]'s relay connection. Fire and forget, never a
 * visible text, and only to someone whose app already has the relay.
 */
fun Sms.nudge(context: Context, prefs: PersonPrefs) {
    if (!Outbox.hidden(prefs) || !Relay.proven(prefs) || !Pairing.isConfirmed(prefs)) return
    val p = Pairing.load(prefs) ?: return
    val to = prefs.getString("partnerPhone", null)?.takeIf { it.isNotEmpty() } ?: return
    val sealed = b64d(Messages.seal(p.sendKey, 'W', "n=1").removePrefix(Messages.PREFIX))
    runCatching { Sms.manager(context).sendDataMessage(to, null, Sms.PORT, sealed, null, null) }
}

/** Remembers why the newest send failed (an SmsManager result code, -1 = Android threw); the next success clears it. */
internal fun noteSmsFailure(context: Context, code: Int) =
    context.prefs().edit {
        putInt("smsFail", code)
        if (context.prefs().getLong("smsFailSince", 0) == 0L) putLong("smsFailSince", System.currentTimeMillis()) // the Health tab ignores short blips
    }

/** Android's verdict on one sent text, the delivery receipts of hidden ones, and the outbox's own wake-up alarm. */
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Sms.ACTION_FLUSH) return runAsync { Sms.flush(context) }
        val id = intent.getStringExtra(Sms.EXTRA_ID) ?: return
        // Matched by its outbox row: a reset clears the outbox, so a late receipt never writes into the wiped (or the
        // next) pairing. A removed person's last text still gets its verdict, or it would be sent again and again.
        if (intent.action == Sms.ACTION_DELIVERED) {
            val pdu = intent.getByteArrayExtra("pdu") ?: return
            val status = runCatching { SmsMessage.createFromPdu(pdu, intent.getStringExtra("format"))?.status }.getOrNull() ?: return
            return runAsync {
                val dao = Db.get(context).outbox()
                val row = dao.all().firstOrNull { it.id == id } ?: return@runAsync // done already
                if (row.person !in People.ids(context.prefs())) return@runAsync dao.sent(id) // removed since: their last text arrived, best effort
                val now = System.currentTimeMillis()
                if (Outbox.onDelivered(dao, People.get(context.prefs(), row.person), id, status, now)) SosTrail.note(context.prefs(), row, SosTrail.Event.RECEIPT, now)
                Sms.flush(context) // a failed one goes again as a normal text straight away
            }
        }
        val ok = resultCode == Activity.RESULT_OK
        if (!ok) {
            val code = resultCode
            noteSmsFailure(context, code) // stays queued, retried after its back-off
            if (intent.getBooleanExtra(Sms.EXTRA_DATA, false)) runAsync {
                if (Outbox.onRefused(Db.get(context).outbox(), context.prefs(), id, code, System.currentTimeMillis())) Sms.flush(context)
            }
            return
        }
        runAsync {
            val db = Db.get(context)
            val now = System.currentTimeMillis()
            val data = intent.getBooleanExtra(Sms.EXTRA_DATA, false)
            context.prefs().edit { // before the row is looked up: a newer SOS update may have replaced it already
                putLong("lastSentOk", now)
                remove("smsFail")
                remove("smsFailSince")
                if (data) remove("dataRefusedAt") // the network does carry them
            }
            val row = db.outbox().all().firstOrNull { it.id == id } ?: return@runAsync Sms.flush(context)
            val p = People.get(context.prefs(), row.person)
            val hidden = Sos.active(context.prefs()) && !Sos.shown(context.prefs())
            if (row.person in People.ids(context.prefs()) && History.logs(row.type, hidden) && Covert.logs(context.prefs(), p, row.type, now)) History.sent(db.events(), row, People.name(p), now) // before a normal text's row is deleted
            SosTrail.note(context.prefs(), row, SosTrail.Event.TEXT, now)
            Outbox.onResult(db.outbox(), id, ok = true, now = now, data = data)
            Sms.flush(context) // one got through, so the ones waiting probably can too
        }
    }
}

fun CheckIns.schedule(context: Context) {
    val prefs = context.prefs()
    // Nobody to check in with yet. (Without this, an unpaired phone re-armed the alarm every 5 seconds.)
    // Confirming a pairing reaches here again through SyncService.start when the app resumes.
    if (!Pairing.isConfirmed(prefs)) return
    CheckIns.settle(prefs, System.currentTimeMillis())
    val at = nextAt(prefs.getLong("lastCheckIn", 0), System.currentTimeMillis())
    val pi = PendingIntent.getBroadcast(
        context, 0, Intent(context, CheckInReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    // Exact + allowed while idle, so a sleeping phone doesn't make the partner think a check-in was missed.
    context.alarmAt(at, pi)
}

/** Exact and allowed while idle. ponytail: without "Alarms & reminders" Android may deliver it late; Health warns. */
internal fun Context.alarmAt(at: Long, pi: PendingIntent) {
    val am = getSystemService(AlarmManager::class.java)
    val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
    runCatching { if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) else error("no exact") }
        .onFailure { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
}

/**
 * An alarm clock: never deferred by Doze or a battery saver (Samsung included), but it shows the alarm icon and the
 * time on the lock screen, so only for deadlines that are on screen anyway (a countdown, an "Are you OK?").
 */
internal fun Context.alarmClockAt(at: Long, pi: PendingIntent) {
    val am = getSystemService(AlarmManager::class.java)
    val show = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    runCatching { if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi) else error("no exact") }
        .onFailure { alarmAt(at, pi) }
}

/** Battery and the best recent saved location ([Locate.pick]), as every outgoing check-in, SOS and "I'm safe" carries them. */
suspend fun Context.checkInNow(): CheckIn {
    val battery = getSystemService(BatteryManager::class.java)
        .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
    val fix = Locate.best(this)
    return CheckIn(battery, fix?.lat, fix?.lon, fix?.accuracy?.let(Locate::said) ?: -1, (fix?.time ?: 0) / 1000)
}

/**
 * Seals [body] and queues it under [row] (the outbox's own label), one sealed copy per person with its own id.
 * [prefs] = one person, or everyone whose circle gets [row] ([People.gets]). False if it went to nobody.
 * [relayFirst]: an SOS repeat, which may wait for the internet like a check-in (see [Outbox.flush]), except for the
 * people in [firstFor] (their first update never got out).
 */
suspend fun queueText(
    prefs: SharedPreferences, outbox: OutboxDao, type: Char, body: String, now: Long, row: String = type.toString(),
    via: Int = Outbox.DATA, relayFirst: Boolean = false, firstFor: Set<String> = emptySet(),
): Boolean {
    val to = if (prefs is PersonPrefs) listOf(prefs) else People.confirmed(prefs).filter { People.gets(it, row, now) }
    var queued = false
    for (p in to) {
        if (!Pairing.isConfirmed(p)) continue
        val paired = Pairing.load(p) ?: continue
        val phone = p.getString("partnerPhone", null)?.takeIf { it.isNotEmpty() } ?: continue // no number: a dev stand-in, nothing to send
        val id = Messages.newId()
        val said = Fuzzy.apply(Fuzzy.level(p, now), type, body, Fuzzy.last(p)) // each person's own precision (M17); SOS and alerts stay exact
        Fuzzy.keep(p, said)
        outbox.add(Outgoing(id, phone, Messages.seal(paired.sendKey, type, said, now / 1000, id), now, type = row, via = via, person = p.id, relayFirst = relayFirst && p.id !in firstFor))
        queued = true
    }
    return queued
}

/** What the hourly alarm queues. Returns true if it queued a text. */
suspend fun CheckIns.queue(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn): Boolean = when {
    // After a duress cancel the hidden SOS update takes the check-in's place, so the Messages app looks normal.
    // It keeps going through a duress pause too (user's call: an active emergency beats a perfect disguise).
    Sos.hiddenHourly(prefs) -> Sos.update(prefs, outbox, now, c, checkIn = true)
    Pause.silent(prefs, now) -> false // the partner's phone knows when the pause ends and expects nothing until then
    Sos.active(prefs) -> false // the SOS repeats already carry everything a check-in would
    else -> {
        outbox.dropType("C") // this check-in supersedes any still waiting; alerts are never dropped
        Shutdown.checkIn(prefs, outbox, now, c) || Covert.checkIn(prefs, outbox, now, c) || queueText(prefs, outbox, 'C', c.encode(), now) // m23a-duress, duress-R
    }
}

suspend fun CheckIns.send(context: Context) {
    val prefs = context.prefs()
    if (!Pairing.isConfirmed(prefs)) return
    prefs.edit { putLong("lastCheckIn", System.currentTimeMillis()) } // before queueing: a failure must not retry every 5 seconds
    Locate.freshen(context) // up to 15 s for a fresh high-accuracy fix when saved ones are old or rough; outside the SOS lock
    Sos.step(context) { p, o, n, c -> queue(p, o, n, c) }
}

class CheckInReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = runAsync {
        try {
            CheckIns.send(context)
        } finally {
            CheckIns.schedule(context) // whatever happened, keep the hourly chain alive
        }
    }
}

/** A hidden text (data SMS on [Sms.PORT]): turned back into the same "SC2 ..." text the normal path handles. */
class DataSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val from = parts.firstOrNull()?.originatingAddress ?: return
        val text = hiddenText(parts.singleOrNull()?.userData) ?: return
        runAsync { Inbox.handle(context, from, text) }
    }

    companion object {
        /** Null unless it is exactly one sealed message. */
        fun hiddenText(payload: ByteArray?) = payload?.takeIf { it.size == Messages.SIZE }?.let { Messages.PREFIX + b64(it) }
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val from = parts.firstOrNull()?.originatingAddress ?: return
        val text = parts.joinToString("") { it.messageBody ?: "" }.trim()
        if (!text.startsWith(Messages.PREFIX)) return // someone else's text: not ours to read
        runAsync { Inbox.handle(context, from, text) }
    }
}
