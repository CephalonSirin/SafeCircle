package app.safecircle

import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.Locale
import kotlin.math.roundToInt

// ---- Rules (Android-free, unit-tested in M15Test) ----

/*
 * Quick messages (M15): five fixed one-tap messages to one person, sealed type G "q=<code>". They are only words:
 * on neither phone do they start, end or change an SOS, a pause, a journey or a missed check-in (they don't even
 * count as "heard from", so a missed check-in still alerts). Relay first; by SMS only when that person's text backup
 * is on, and then inside the daily text budget like a check-in (see Outbox). No PIN: there is nothing to hide.
 */
object QuickReply {
    val TEXTS = listOf(R.string.quick_are_you_ok, R.string.quick_im_ok, R.string.quick_call_me, R.string.quick_on_my_way, R.string.quick_home_safe) // code = index + 1
    const val OK = 2
    const val CALL_ME = 3
    const val ASK = 1
    const val EVERY_MS = 10_000L // at most one per person per 10 s, each way
    const val FRESH_S = 30 * 60L // arriving later than this: History only, no notification; waiting longer here: dropped
    const val SHOW_S = 60 * 60L // on their row for an hour
    const val SKEW_S = 10 * 60L // a sender's clock may run this fast (Messages.inWindow allows it)
    // Their own share of the texting limits, far below what SOS repeats and hidden updates need (see Outbox.flush).
    const val TEXTS_TODAY = 30
    const val TEXTS_HALF_HOUR = 10

    fun body(code: Int) = "q=$code"
    fun text(code: Int) = TEXTS.getOrNull(code - 1)
    fun code(body: String) = fields(body)?.get("q")?.toIntOrNull()?.takeIf { text(it) != null }

    /** [p] can get one at all: over the internet, or by text backup. */
    fun reachable(p: SharedPreferences) = Relay.enabled(p) || People.textBackup(p)

    /** Queues [code] to [p] (one person), unless one went to them less than 10 s ago. False if nothing was queued. */
    suspend fun send(p: PersonPrefs, outbox: OutboxDao, code: Int, now: Long): Boolean {
        if (text(code) == null || !reachable(p)) return false
        if (limited(p, now)) return false
        if (!queueText(p, outbox, 'G', body(code), now)) return false
        p.edit(commit = true) { putLong("replyOutAt", now) }
        return true
    }

    /** One went to [p] less than 10 s ago (a clock moved back doesn't block). */
    fun limited(p: SharedPreferences, now: Long) = now - p.getLong("replyOutAt", 0) in 0 until EVERY_MS

    /** Keeps the newest one from them ("partnerReply" = "<code>,<time s>"). Unknown codes (a newer app) are ignored. */
    fun keep(p: SharedPreferences, e: SharedPreferences.Editor, m: Message) {
        val code = m.takeIf { it.type == 'G' }?.let { code(it.body) } ?: return
        if (m.time > (last(p)?.second ?: -1)) e.putString("partnerReply", "$code,${m.time}")
    }

    /** Their newest one: (code, time s). */
    fun last(p: SharedPreferences): Pair<Int, Long>? = p.getString("partnerReply", null)?.split(',')?.takeIf { it.size == 2 }?.let {
        (it[0].toIntOrNull()?.takeIf { c -> text(c) != null } ?: return null) to (it[1].toLongOrNull() ?: return null)
    }

    /** What their row says for the next hour: "“On my way” 2 min ago" (a fast clock on their side reads as "just now"). */
    fun shown(p: SharedPreferences, nowS: Long): Txt? {
        val (code, t) = last(p) ?: return null
        if (nowS - t !in -SKEW_S..SHOW_S) return null
        return txt(R.string.quick_shown, txt(text(code) ?: return null), ago(minOf(t, nowS) * 1000, nowS * 1000))
    }

    enum class Post { NONE, SILENT, ALERT }

    /**
     * What a new one does to the notification: nothing if it's old (it waited somewhere) or not their newest (an older
     * one that took the long way); else it shows, quietly re-posted if one came in the last 10 s ([lastNoted], ms).
     */
    fun post(m: Message, newest: Long?, nowMs: Long, lastNoted: Long) = when {
        m.time != newest || m.time < nowMs / 1000 - FRESH_S -> Post.NONE
        nowMs - lastNoted in 0 until EVERY_MS -> Post.SILENT
        else -> Post.ALERT
    }

    /** The one-tap answers that make sense: "Are you OK?" gets I'm OK and Call me; the rest only a call. */
    fun answers(code: Int) = if (code == ASK) listOf(OK, CALL_ME) else emptyList()
}

/**
 * The "Check in now" button on your row: gone when nobody gets check-ins or your SOS is showing (its updates take
 * their place), greyed while paused or for a minute after one went (each would be another text). A hidden duress
 * SOS shows nothing, so the button looks exactly as without one.
 */
object CheckInButton {
    enum class State { HIDDEN, PAUSED, JUST_SENT, READY }
    const val AGAIN_MS = 60_000L

    fun state(anyone: Boolean, sosShown: Boolean, paused: Boolean, lastCheckIn: Long, now: Long) = when {
        !anyone || sosShown -> State.HIDDEN
        paused -> State.PAUSED
        now - lastCheckIn in 0 until AGAIN_MS -> State.JUST_SENT
        else -> State.READY
    }
}

/** How their newest message got here (M15): over the internet or by text. "partnerVia" = "<1|2>,<time s>". */
object Via {
    const val NET = 1
    const val TEXT = 2

    fun keep(p: SharedPreferences, e: SharedPreferences.Editor, m: Message, fromRelay: Boolean) {
        if (m.type == 'W') return // a wake-up nudge says nothing about them
        val t = p.getString("partnerVia", null)?.substringAfter(',')?.toLongOrNull() ?: -1
        if (m.time >= t) e.putString("partnerVia", "${if (fromRelay) NET else TEXT},${m.time}")
    }

    fun of(p: SharedPreferences) = p.getString("partnerVia", null)?.substringBefore(',')?.toIntOrNull() ?: 0

    fun word(via: Int) = when (via) {
        NET -> R.string.via_internet
        TEXT -> R.string.via_text
        else -> null
    }
}

/*
 * Where someone is, worked out on this phone (M15): "At Home since 21:30" from their newest place text, else
 * "2.1 km from you". No reverse geocoding: that would send their spot to Google.
 */
object Whereabouts {
    /**
     * A newer spot this much further than their arrival spot (beyond its accuracy) means they left. A place is at most
     * 500 m across its radius and the arrival may have been at its edge, so the far edge can be 1 km away.
     */
    const val GONE_M = 1000.0

    /** One known position: degrees, accuracy in metres (-1 unknown), unix s. */
    class Spot(val lat: Double, val lon: Double, val accuracy: Int, val time: Long)

    class At(val name: String, val since: Long)

    /** Whether [m] is the newest place text there is from them (after [keep]). */
    fun newest(p: SharedPreferences, m: Message) = p.getString("partnerPlace", null)?.split(',')?.getOrNull(1)?.toLongOrNull()?.let { it <= m.time } ?: true

    /** Keeps their newest place text: "partnerPlace" = "<1|0>,<time s>,<lat>,<lon>,<name field>" (lat/lon empty if it had none). */
    fun keep(p: SharedPreferences, e: SharedPreferences.Editor, m: Message) {
        if (m.type != 'A') return
        val f = fields(m.body) ?: return
        val inside = f["e"]?.takeIf { it == "0" || it == "1" } ?: return
        val old = p.getString("partnerPlace", null)?.split(',')?.getOrNull(1)?.toLongOrNull() ?: -1
        if (m.time <= old) return
        val c = CheckIn.parse(m.body)
        val at = if (c?.lat != null) String.format(Locale.ROOT, "%.5f,%.5f", c.lat, c.lon) else ","
        e.putString("partnerPlace", "$inside,${m.time},$at,${f["n"] ?: ""}")
    }

    /**
     * The place they are at, if their newest place text says they arrived and nothing newer says otherwise: a pause
     * since (their phone sends no place texts while paused, so after one we can't know; it reads as distance until
     * their next arrival), sharing without place arrivals, or a newer spot ([newest]) clearly away from where they arrived.
     */
    fun place(p: SharedPreferences, s: PartnerStatus, newest: Spot?): At? {
        val q = p.getString("partnerPlace", null)?.split(',')?.takeIf { it.size == 5 && it[0] == "1" } ?: return null
        val since = q[1].toLongOrNull() ?: return null
        if (s.shares >= 0 && s.shares and People.PLACES == 0) return null
        if ((s.pause?.time ?: 0) > since) return null
        val lat = q[2].toDoubleOrNull()
        val lon = q[3].toDoubleOrNull()
        if (lat != null && lon != null && newest != null && newest.time > since &&
            metres(lat, lon, newest.lat, newest.lon) - newest.accuracy.coerceAtLeast(0) > GONE_M
        ) return null
        return At(Places.nameOf(q[4]), since)
    }

    /** "At Home · 10 min", "At Work · 3 h": how long they've been there (M21). A place with no name reads "a saved place". */
    fun line(a: At, nowMs: Long): Txt = txt(R.string.where_at, a.name.ifEmpty { null } ?: txt(R.string.where_saved_place), span(a.since * 1000, nowMs))

    /**
     * The spot to show of several (a route point, a check-in's spot): the one likely closest to where they are, as
     * [Locate.pick] chooses before sending. A route point carries no accuracy ([Spot.accuracy] -1) but the sender only
     * puts good fixes in a route ([Locate.clean]), so it counts as [Locate.GOOD_M]. The newer wins a tie.
     */
    fun best(vararg spots: Spot?): Spot? {
        val all = spots.filterNotNull()
        val newest = all.maxOfOrNull { it.time } ?: return null
        return all.filter { (newest - it.time) * 1000 <= Locate.WINDOW_MS }.sortedByDescending { it.time }
            .minBy { Locate.error(if (it.accuracy < 0) Locate.GOOD_M else it.accuracy.toFloat(), (newest - it.time) * 1000) }
    }

    /** "within 1.2 km": how exact a rough spot is, said honestly; null when it's exact enough to need no words (or an area). */
    fun within(accuracy: Int): Txt? = when {
        accuracy <= Locate.GOOD_M || Fuzzy.isArea(accuracy) -> null
        accuracy < 1000 -> txt(R.string.where_within_m, ((accuracy / 50.0).roundToInt() * 50).coerceAtLeast(50))
        else -> txt(R.string.where_within_km, String.format(Locale.ROOT, "%.1f", accuracy / 1000.0))
    }

    /** "2.1 km from you", "2.1 km from you · within 1.2 km", or only "within 1.2 km" when this phone's spot isn't known. */
    fun far(s: Spot, own: Pair<Double, Double>?): Txt? {
        val d = own?.let { distance(metres(it.first, it.second, s.lat, s.lon)) }
        val w = within(s.accuracy)
        return if (d != null && w != null) txt(R.string.where_rough, d, w) else d ?: w
    }

    /** "350 m from you", "2.1 km from you", "14 km from you". */
    fun distance(m: Double) = when {
        m < 1000 -> txt(R.string.where_m, ((m / 50).roundToInt() * 50).coerceAtLeast(50))
        m < 10_000 -> txt(R.string.where_km, String.format(Locale.ROOT, "%.1f", m / 1000))
        else -> txt(R.string.where_km, "${(m / 1000).roundToInt()}")
    }
}

/**
 * Map pins near each other on screen become one group (M15), which splits again as you zoom in. Greedy, in list
 * order: a pin joins the first group whose first pin is within [near] px, so the first pin (Home lists whoever needs
 * a look first) is the one a group shows. ponytail: O(n²), fine for 8 people.
 */
object PinGroups {
    const val NEAR_DP = 40

    fun of(points: List<Pair<Float, Float>>, near: Float): List<List<Int>> {
        val groups = mutableListOf<MutableList<Int>>()
        points.forEachIndexed { i, (x, y) ->
            val g = groups.firstOrNull { val (gx, gy) = points[it[0]]; (gx - x) * (gx - x) + (gy - y) * (gy - y) < near * near }
            if (g != null) g += i else groups += mutableListOf(i)
        }
        return groups
    }
}

/** Why someone is on a journey (M15, optional): a chip on Start a journey; it goes along with a journey alert as "y=<code>". */
object JourneyReason {
    val CHIPS = listOf(R.string.reason_walking, R.string.reason_cab, R.string.reason_running, R.string.reason_late_shift) // code = index + 1
    private val WORDS = listOf(R.string.reason_walking_words, R.string.reason_cab_words, R.string.reason_running_words, R.string.reason_late_shift_words)

    fun words(code: Int) = WORDS.getOrNull(code - 1)

    fun of(prefs: SharedPreferences) = prefs.getInt("tripReason", 0).takeIf { words(it) != null } ?: 0

    fun set(prefs: SharedPreferences, code: Int) = prefs.edit(commit = true) { if (words(code) != null) putInt("tripReason", code) else remove("tripReason") }
}

// ---- Android glue ----

/** A one-tap answer on a quick message's notification: sends it to that person, then clears the notification. */
class ReplyReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
        val id = intent.getStringExtra(PERSON) ?: return
        val code = intent.getIntExtra(CODE, 0)
        runAsync {
            val p = People.get(context.prefs(), id)
            if (!Pairing.isConfirmed(p)) return@runAsync // removed since
            // Not sent (one just went): the notification stays, so they can see it didn't go.
            if (Sos.step(context) { _, o, n, _ -> QuickReply.send(p, o, code, n) }) {
                androidx.core.app.NotificationManagerCompat.from(context).cancel(People.note(p, Notes.REPLY_ID))
            }
        }
    }

    companion object {
        const val PERSON = "person"
        const val CODE = "code"
    }
}
