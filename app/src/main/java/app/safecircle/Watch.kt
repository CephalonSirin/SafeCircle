package app.safecircle

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

// ---- Rules (Android-free, unit-tested) ----

/*
 * M6 texts, sealed like all others (same length, so nobody can tell them apart). Each carries a check-in.
 *   P  pause         "u=<until unix s> [d=1] <check-in>"   u=0: resumed early. d=1: paused with the duress PIN
 *   N  night watch   "m=1 <check-in>" moved away from home, "m=0 <check-in>" all clear ("I'm fine")
 *   R  journey       "o=1 [w=<why>] [y=<reason>] <check-in>" not there in time (w=1 stopped, w=2 heading away; y = JourneyReason, M15),
 *                    "o=0 [a=1] <check-in>" back (a=1: arrived)
 *   A  place         "e=1|0 n=<name> <check-in>" arrived at / left a saved place (Journey.kt)
 *   Z  inactivity: not moved or used for hours, and no answer to "Are you OK?"  "<check-in>"  (Inactive)
 *   L  location turned off   "<check-in>" (the last location before it went off)
 *   B  battery low           "<check-in>"
 * A duress PIN at "I'm fine" or "I'm back" sends a hidden-SOS text (S d=1) in the same outbox slot instead.
 */

/** Great-circle distance in metres. */
fun metres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = Math.toRadians(1.0)
    val a = sin((lat2 - lat1) * r / 2).let { it * it } + cos(lat1 * r) * cos(lat2 * r) * sin((lon2 - lon1) * r / 2).let { it * it }
    return 2 * 6_371_000 * asin(sqrt(a))
}

/** Hours of the night window, local time. It can cross midnight (23 to 6). Equal hours mean no window. */
data class NightWindow(val start: Int, val end: Int) {
    private fun inside(h: Int) = if (start < end) h in start until end else h >= start || h < end

    /** Start (unix ms) of the window [now] is in, or null outside it. */
    fun startOf(now: Long, zone: ZoneId): Long? {
        if (start == end) return null
        val t = Instant.ofEpochMilli(now).atZone(zone)
        if (!inside(t.hour)) return null
        val s = t.toLocalDate().atTime(start, 0).atZone(zone)
        return (if (s.toInstant().toEpochMilli() > now) s.minusDays(1) else s).toInstant().toEpochMilli()
    }

    fun nextStart(now: Long, zone: ZoneId) = nextHour(start, now, zone)

    companion object {
        fun load(p: SharedPreferences) = NightWindow(p.getInt("nightStart", 23), p.getInt("nightEnd", 6))

        /** The next time (after [now]) the clock shows [hour]:00. */
        fun nextHour(hour: Int, now: Long, zone: ZoneId): Long {
            val t = Instant.ofEpochMilli(now).atZone(zone)
            val s = t.toLocalDate().atTime(hour, 0).atZone(zone)
            // Ask for tomorrow's hour afresh: adding a day to a time shifted by a clock change would keep the shift.
            return (if (s.toInstant().toEpochMilli() > now) s else t.toLocalDate().plusDays(1).atTime(hour, 0).atZone(zone)).toInstant().toEpochMilli()
        }
    }
}

/**
 * Pause: no check-ins, no saved locations, no night watch, no low-battery or location-off texts. SOS always works.
 * State (unix ms): pauseUntil, pauseDuress. A duress pause looks and sends exactly the same; only the partner's phone knows.
 */
object Pause {
    const val MAX_MS = 26 * 3600_000L // "until morning" is the longest (25 h on a clocks-go-back night); more means the clock moved back

    fun until(prefs: SharedPreferences) = prefs.getLong("pauseUntil", 0)
    fun active(prefs: SharedPreferences, now: Long) = until(prefs) - now in 1..MAX_MS
    fun duress(prefs: SharedPreferences) = prefs.getBoolean("pauseDuress", false)

    /** Paused and quiet. A duress pause only looks paused: check-ins, places and night watch keep going (duress-R). */
    fun silent(prefs: SharedPreferences, now: Long) = active(prefs, now) && !duress(prefs)

    suspend fun start(prefs: SharedPreferences, outbox: OutboxDao, now: Long, until: Long, duress: Boolean, c: CheckIn): Boolean {
        // The real PIN also ends a hidden duress SOS (the quiet way out of one).
        if (!duress && Sos.active(prefs) && !Sos.shown(prefs)) Sos.end(prefs, outbox, now, c, duress = false)
        prefs.edit(commit = true) {
            note(prefs, now) // one still on, or over but not cleared yet: its hours stay out of your route too
            putLong("pauseUntil", until)
            putBoolean("pauseDuress", duress)
            putLong("pauseFrom", now)
            if (duress) remove("nightAsk") else NightWatch.clear(this) // duress-R: night watch goes on from the same anchor
            Places.load(prefs).forEach { remove("place.${it.id}") } // afterwards, where you are is learnt silently
        }
        return queueText(prefs, outbox, 'P', "u=${until / 1000} " + (if (duress) "d=1 " else "") + c.encode(), now)
    }

    /** "Resume" needs no PIN: it only makes things safer. Tells the partner, unlike running out by itself. */
    suspend fun resume(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn): Boolean {
        if (!active(prefs, now)) return false
        val d = if (duress(prefs)) "d=1 " else "" // anyone can tap Resume: it must not erase the duress mark on the partner's phone
        clear(prefs, now)
        return queueText(prefs, outbox, 'P', "u=0 " + d + c.encode(), now)
    }

    /** The time ran out: back to normal silently (the partner's phone knows the end time too). */
    fun expireIfDue(prefs: SharedPreferences, now: Long): Boolean {
        if (until(prefs) == 0L || active(prefs, now)) return false
        clear(prefs, now)
        return true
    }

    /**
     * When pauses were on (unix ms), the running one included: your own route leaves those times out. A real pause saves
     * nothing, a duress one keeps saving, and the route would show the difference; both are noted, so the notes don't
     * either. Kept as long as the locations themselves; [Covert.reveal] (the real PIN) forgets them.
     */
    fun hidden(prefs: SharedPreferences, now: Long): List<LongRange> =
        noted(prefs) + listOfNotNull(prefs.getLong("pauseFrom", 0).takeIf { it > 0 }?.let { it..(if (active(prefs, now)) Long.MAX_VALUE else until(prefs)) }) // also between its end and the alarm that notes it

    private fun noted(prefs: SharedPreferences): List<LongRange> =
        prefs.getString("pauseHid", "")!!.split(';').mapNotNull { w -> w.split('-').mapNotNull { it.toLongOrNull() }.takeIf { it.size == 2 }?.let { it[0]..it[1] } }

    /** Notes the pause in [prefs], up to [now], for [hidden]. */
    private fun SharedPreferences.Editor.note(prefs: SharedPreferences, now: Long) {
        val from = prefs.getLong("pauseFrom", 0)
        if (from == 0L) return
        val all = noted(prefs).filter { it.last > Retention.cutoff(now) } + listOf(from..minOf(now, until(prefs)))
        putString("pauseHid", all.joinToString(";") { "${it.first}-${it.last}" })
    }

    private fun clear(prefs: SharedPreferences, now: Long) = prefs.edit(commit = true) {
        note(prefs, now)
        remove("pauseFrom")
        remove("pauseUntil")
        remove("pauseDuress")
    }
}

/**
 * Night watch: the first location in the night window is the anchor. Two locations in a row more than 150 m away
 * (after allowing for both accuracies) text the partner calmly and ask "Are you OK?". No answer in 2 minutes: full SOS.
 * State: nightAnchor ("lat,lon,acc,time"), nightAnchorWin (window start), nightAway (count), nightAsk (unix ms).
 */
object NightWatch {
    const val MOVE_M = 150.0
    const val ASK_MS = 2 * 60_000L
    private const val STALE_MS = 10 * 60_000L
    private const val UNKNOWN_ACC = 100f // fused fixes always have one; be careful if not

    fun enabled(prefs: SharedPreferences) = prefs.getBoolean("nightWatch", true)
    fun askedAt(prefs: SharedPreferences) = prefs.getLong("nightAsk", 0)

    fun watching(prefs: SharedPreferences, now: Long, zone: ZoneId) =
        enabled(prefs) && Pairing.isConfirmed(prefs) && !Pause.silent(prefs, now) && !Sos.shown(prefs) &&
            NightWindow.load(prefs).startOf(now, zone) != null

    /** duress-R: it runs, but this phone shows it off or paused, so it never asks on screen. */
    fun secret(prefs: SharedPreferences, now: Long) = Pause.active(prefs, now) || Covert.hidden(prefs, "nightWatch")

    /** Night watch as the screens show it. */
    fun shown(prefs: SharedPreferences, now: Long, zone: ZoneId) = watching(prefs, now, zone) && !secret(prefs, now)

    /** The service stays awake for this: a high-accuracy location every 5 min, and the 2-minute answer deadline. */
    fun needsLoop(prefs: SharedPreferences, now: Long, zone: ZoneId) = watching(prefs, now, zone) || askedAt(prefs) > 0

    private fun acc(f: Fix) = if (f.accuracy < 0) UNKNOWN_ACC else f.accuracy

    /** Even at the closest points their accuracy circles allow, the two fixes are more than 150 m apart. */
    fun away(anchor: Fix, fix: Fix) = metres(anchor.lat, anchor.lon, fix.lat, fix.lon) - acc(anchor) - acc(fix) > MOVE_M

    private val ANCHOR_KEYS = listOf("nightAnchor", "nightOrigin", "nightAnchorWin", "nightAway", "nightAwayAt")
    const val CONFIRM_GAP_MS = 2 * 60_000L // the two "away" fixes must be this far apart (two sources save fixes)

    fun clear(e: SharedPreferences.Editor) {
        (ANCHOR_KEYS + "nightAsk").forEach { e.remove(it) }
    }

    private fun load(prefs: SharedPreferences, key: String) = savedFix(prefs.getString(key, null))

    /** [origin] is the night's first anchor: refinements must stay inside its circle, so the anchor can't walk away. */
    private fun SharedPreferences.Editor.putAnchor(f: Fix, win: Long, origin: Fix = f) {
        putString("nightAnchor", f.saved())
        putString("nightOrigin", origin.saved())
        putLong("nightAnchorWin", win)
        putInt("nightAway", 0)
    }

    /** A new saved location. True if it just asked "Are you OK?" (and queued the calm text to the partner). */
    suspend fun onFix(prefs: SharedPreferences, outbox: OutboxDao, fix: Fix, now: Long, zone: ZoneId, c: CheckIn): Boolean {
        if (!watching(prefs, now, zone)) {
            // Forget the anchor, but an unanswered "Are you OK?" still escalates after the window ends.
            if (prefs.contains("nightAnchor")) prefs.edit(commit = true) { ANCHOR_KEYS.forEach { remove(it) } }
            return false
        }
        if (askedAt(prefs) > 0 || now - fix.time > STALE_MS) return false
        val win = NightWindow.load(prefs).startOf(now, zone)!!
        val anchor = if (prefs.getLong("nightAnchorWin", 0) == win) load(prefs, "nightAnchor") else null
        if (anchor == null) {
            prefs.edit(commit = true) { putAnchor(fix, win) }
            return false
        }
        if (!away(anchor, fix)) {
            prefs.edit(commit = true) {
                // A sharper fix that agrees with the night's first anchor replaces the anchor, so a coarse first fix
                // doesn't blunt the night. Only within the first circle, so a slow walk can't drag the anchor along.
                val origin = load(prefs, "nightOrigin") ?: anchor
                if (acc(fix) < acc(anchor) && metres(origin.lat, origin.lon, fix.lat, fix.lon) <= acc(origin)) putAnchor(fix, win, origin)
                putInt("nightAway", 0)
            }
            return false
        }
        val first = prefs.getLong("nightAwayAt", 0)
        if (prefs.getInt("nightAway", 0) == 1 && kotlin.math.abs(fix.time - first) < CONFIRM_GAP_MS) return false // too soon to confirm
        val n = prefs.getInt("nightAway", 0) + 1
        if (n < 2) {
            prefs.edit(commit = true) {
                putInt("nightAway", n)
                putLong("nightAwayAt", fix.time)
            }
            return false
        }
        if (secret(prefs, now)) { // duress-R: no "Are you OK?" on screen; the circle hears at once, and the watch goes on from here
            prefs.edit(commit = true) { putAnchor(fix, win) }
            Covert.secretly(prefs, outbox, 'N', "m=1 " + c.encode(), now)
            return false
        }
        prefs.edit(commit = true) {
            putLong("nightAsk", now)
            putInt("nightAway", 0)
        }
        queueText(prefs, outbox, 'N', "m=1 " + c.encode(), now)
        return true
    }

    /** No answer in 2 minutes: the full SOS. A small clock jump back waits; a big one (a reset) doesn't stall. */
    suspend fun escalateIfDue(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn): Boolean {
        val ask = askedAt(prefs)
        if (ask == 0L) return false
        if (Sos.active(prefs)) { // an SOS already runs (a hidden one too): it says everything; don't replace or reveal it
            prefs.edit(commit = true) { clear(this) }
            return false
        }
        if (now - ask in 0 until ASK_MS || ask - now in 1..15 * 60_000L) return false
        prefs.edit(commit = true) { clear(this) }
        Sos.start(prefs, outbox, now, c)
        return true
    }

    /** "I'm fine" after the PIN: all clear, and the next location becomes the new anchor. Duress: a hidden SOS instead. */
    suspend fun fine(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, duress: Boolean): Boolean {
        if (askedAt(prefs) == 0L) return false
        prefs.edit(commit = true) { clear(this) }
        return allClear(prefs, outbox, now, c, duress, 'N', "m=0 ")
    }
}

/**
 * A PIN-confirmed all-clear. The real PIN queues [type] "[fields]<check-in>"; the duress PIN starts a hidden SOS
 * whose first text takes the same outbox slot, so the Messages app and the retry rhythm look identical.
 */
internal suspend fun allClear(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, duress: Boolean, type: Char, fields: String) =
    if (duress) Sos.startHidden(prefs, outbox, now, c, type.toString()) else queueText(prefs, outbox, type, fields + c.encode(), now)

/**
 * Trip timer: reminds this phone when it runs out, tells the partner 5 minutes later. "I'm back" before that is local
 * and needs no PIN; after the partner was told, it needs the PIN (duress: hidden SOS). State: tripDue (ms), tripStage.
 */
object Trip {
    const val GRACE_MS = 5 * 60_000L
    const val RUNNING = 0
    const val REMINDED = 1
    const val TOLD = 2

    fun due(prefs: SharedPreferences) = prefs.getLong("tripDue", 0)
    fun stage(prefs: SharedPreferences) = prefs.getInt("tripStage", RUNNING)
    fun told(prefs: SharedPreferences) = due(prefs) > 0 && stage(prefs) == TOLD

    fun start(prefs: SharedPreferences, now: Long, ms: Long) = prefs.edit(commit = true) {
        putLong("tripDue", now + ms)
        putInt("tripStage", RUNNING)
        remove("tripReminded")
        remove("tripClock") // [resync] takes the clock as it is now as the reference
        remove("tripBoot")
    }

    /** The partner is told 5 minutes after the reminder (not after the due time), as the reminder promises. */
    fun nextAt(prefs: SharedPreferences): Long? = due(prefs).takeIf { it > 0 }?.let {
        when (stage(prefs)) {
            RUNNING -> it
            REMINDED -> prefs.getLong("tripReminded", it) + GRACE_MS
            else -> null
        }
    }

    /** Moves the trip on if its time has come. Returns the new stage, or null if nothing happened. */
    suspend fun step(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn): Int? {
        val at = nextAt(prefs) ?: return null
        if (now < at) return null
        val next = stage(prefs) + 1
        prefs.edit(commit = true) {
            putInt("tripStage", next)
            if (next == REMINDED) putLong("tripReminded", now)
        }
        if (next == TOLD) {
            val why = Journey.why(prefs).let { if (it == Journey.LATE) "" else "w=$it " }
            val reason = JourneyReason.of(prefs).let { if (it == 0) "" else "y=$it " } // older apps ignore it
            queueText(prefs, outbox, 'R', "o=1 $why$reason" + c.encode(), now)
        }
        return next
    }

    /** The trip (journey) is over: every trace of it goes. */
    fun end(prefs: SharedPreferences) = prefs.edit(commit = true) {
        (listOf("tripDue", "tripStage", "tripReminded", "tripClock", "tripBoot") + Journey.KEYS).forEach { remove(it) }
    }

    private const val CLOCK_SLACK_MS = 2_000L

    /**
     * Keeps the trip on real elapsed time, like the PIN lock: the wall clock moved by hand (or a network time fix)
     * shifts the due time and the reminder by the same amount, so a clock change can neither fire the alert early nor
     * hold it back. [up] = SystemClock.elapsedRealtime, so now - up (when the phone started, by the wall clock) only
     * moves when the clock does. [boot] tells restarts apart (Settings.Global.BOOT_COUNT): after one only the wall
     * clock is left, and it becomes the new reference.
     */
    fun resync(prefs: SharedPreferences, now: Long, up: Long, boot: Int) {
        if (due(prefs) == 0L) return
        val base = now - up
        val same = prefs.contains("tripClock") && prefs.getInt("tripBoot", -1) == boot
        val shift = base - prefs.getLong("tripClock", base)
        if (same && kotlin.math.abs(shift) < CLOCK_SLACK_MS) return
        prefs.edit(commit = true) {
            if (same) {
                putLong("tripDue", due(prefs) + shift)
                if (prefs.contains("tripReminded")) putLong("tripReminded", prefs.getLong("tripReminded", 0) + shift)
            }
            putLong("tripClock", base)
            putInt("tripBoot", boot)
        }
    }

    /** "I'm back", after the PIN. With the duress PIN it only looks ended: the alert and "until I arrive" shares go on. */
    suspend fun back(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, duress: Boolean = false): Boolean {
        if (due(prefs) == 0L) return false
        val wasTold = told(prefs)
        if (duress) {
            TempShare.keepTrip(prefs, outbox, now, c)
            if (!wasTold) Covert.hideTrip(prefs)
        }
        end(prefs)
        return wasTold && allClear(prefs, outbox, now, c, duress, 'R', "o=0 ")
    }
}

/**
 * Inactivity (people who live alone, older family): this phone moved less than 150 m and wasn't unlocked for N hours
 * in the daytime (07:00 to 22:00). It asks "Are you OK?" first; if the PIN doesn't answer within 5 minutes, the people
 * with Alerts get a Z text (a check-in, nothing more). "I'm fine" needs the PIN: the duress PIN starts a hidden SOS,
 * as the real PIN sends nothing here. Pause, a journey, an SOS and the night hold the count; it starts afresh after.
 * State: inactiveSince (ms, last sign of life), inactiveAnchor ("lat,lon,acc"), inactiveAway (ms, the first location
 * away from it, still to be confirmed), inactiveAsk (ms).
 */
object Inactive {
    const val ASK_MS = 5 * 60_000L
    const val FROM = 7
    const val TO = 22
    const val ASKED = 1
    const val TOLD = 2
    const val NOBODY = 3 // unanswered, but nobody gets the alert

    fun enabled(prefs: SharedPreferences) = prefs.getBoolean("inactive", false)
    fun hours(prefs: SharedPreferences) = prefs.getInt("inactiveHours", 6).coerceIn(3, 12)
    fun askedAt(prefs: SharedPreferences) = prefs.getLong("inactiveAsk", 0)

    private fun daytime(now: Long, zone: ZoneId) = Instant.ofEpochMilli(now).atZone(zone).hour in FROM until TO
    // Sos.shown, not active: after a duress cancel the question must come back exactly as after a real one.
    private fun held(prefs: SharedPreferences, now: Long) = Pause.silent(prefs, now) || Sos.shown(prefs) || Trip.due(prefs) != 0L
    private fun counting(prefs: SharedPreferences, now: Long, zone: ZoneId) =
        enabled(prefs) && Pairing.isConfirmed(prefs) && !held(prefs, now) && daytime(now, zone)

    /** The count starts at the last sign of life ([key]), but never before this morning's 07:00. */
    private fun since(prefs: SharedPreferences, now: Long, zone: ZoneId, key: String = "inactiveSince"): Long {
        val morning = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atTime(FROM, 0).atZone(zone).toInstant().toEpochMilli()
        return max(prefs.getLong(key, 0), morning.takeIf { it <= now } ?: 0)
    }

    private fun sign(prefs: SharedPreferences, now: Long) = prefs.edit(commit = true) { putLong("inactiveSince", now); remove("inactiveKept"); remove("inactiveAway") }

    /**
     * A pause ran out: its hours don't count as lying still, so the question comes as late as after any pause. After a
     * [duress] one the count from before really goes on too ("inactiveKept"): when it's up, the circle is told secretly.
     */
    fun unpaused(prefs: SharedPreferences, now: Long, duress: Boolean) {
        if (!enabled(prefs) || askedAt(prefs) > 0) return
        val since = prefs.getLong("inactiveSince", 0)
        sign(prefs, now)
        if (duress && since > 0) prefs.edit(commit = true) { putLong("inactiveKept", since) }
    }

    private fun keptAt(prefs: SharedPreferences, now: Long, zone: ZoneId) =
        if (prefs.contains("inactiveKept")) since(prefs, now, zone, "inactiveKept") + hours(prefs) * 3600_000L else null

    /** The phone was unlocked. Ignored while asking: only the PIN answers. */
    fun activity(prefs: SharedPreferences, now: Long) {
        if (enabled(prefs) && askedAt(prefs) == 0L) sign(prefs, now)
    }

    /**
     * A saved location: far from the last one counts as a sign of life, once a second one 2 minutes later agrees (one
     * alone is often the phone guessing wrong, and would put off a real alert); while the count is held it restarts.
     */
    fun onFix(prefs: SharedPreferences, fix: Fix, now: Long, zone: ZoneId) {
        if (!enabled(prefs) || askedAt(prefs) > 0) return
        if (!counting(prefs, now, zone)) return sign(prefs, now)
        val a = prefs.getString("inactiveAnchor", null)?.split(',')?.takeIf { it.size == 3 }
            ?.let { Fix(time = 0, lat = it[0].toDouble(), lon = it[1].toDouble(), accuracy = it[2].toFloat()) }
        val first = prefs.getLong("inactiveAway", 0)
        if (a != null && !NightWatch.away(a, fix)) {
            if (first > 0) prefs.edit(commit = true) { remove("inactiveAway") }
            return
        }
        if (a != null) {
            if (first == 0L || fix.time < first) return prefs.edit(commit = true) { putLong("inactiveAway", fix.time) }
            if (fix.time - first < NightWatch.CONFIRM_GAP_MS) return
        }
        prefs.edit(commit = true) {
            putString("inactiveAnchor", String.format(Locale.ROOT, "%.6f,%.6f,%.1f", fix.lat, fix.lon, fix.accuracy))
            remove("inactiveAway")
        }
        if (a != null) sign(prefs, now)
    }

    private fun answered(prefs: SharedPreferences, now: Long) = prefs.edit(commit = true) {
        remove("inactiveAsk")
        putLong("inactiveSince", now)
    }

    /** Asks when the time is up; tells the circle if the ask goes unanswered. Returns [ASKED], [TOLD] or null. */
    suspend fun step(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, zone: ZoneId): Int? {
        val ask = askedAt(prefs)
        if (!enabled(prefs) || (ask > 0 && held(prefs, now))) { // switched off, paused, in an SOS or on a journey: nothing to answer
            if (ask > 0) prefs.edit(commit = true) { remove("inactiveAsk") }
            return null
        }
        if (ask == 0L) {
            if (!counting(prefs, now, zone)) {
                if (enabled(prefs)) sign(prefs, now)
                return null
            }
            val since = since(prefs, now, zone)
            val raw = prefs.getLong("inactiveSince", 0)
            if (raw == 0L || raw > now) return sign(prefs, now).let { null } // never seeded, or the clock went back
            if (keptAt(prefs, now, zone)?.let { now >= it } == true) {
                prefs.edit(commit = true) { remove("inactiveKept") }
                return if (Covert.secretly(prefs, outbox, 'Z', c.encode(), now)) TOLD else null
            }
            if (now - since < hours(prefs) * 3600_000L) return null
            if (Pause.active(prefs, now) || Covert.hidden(prefs, "inactive")) { // duress-R: looks off, so no question on screen
                answered(prefs, now)
                return if (Covert.secretly(prefs, outbox, 'Z', c.encode(), now)) TOLD else null
            }
            prefs.edit(commit = true) { putLong("inactiveAsk", now) }
            return ASKED
        }
        if (now - ask in 0 until ASK_MS || ask - now in 1..15 * 60_000L) return null
        answered(prefs, now)
        // Nobody's circle gets this alert (or nobody has a number): say so on this phone rather than end quietly.
        return if (queueText(prefs, outbox, 'Z', c.encode(), now)) TOLD else NOBODY
    }

    /** "I'm fine" after the PIN. Nobody was told yet, so the real PIN sends nothing; the duress PIN starts a hidden SOS. */
    suspend fun fine(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, duress: Boolean): Boolean {
        if (duress) Sos.startHidden(prefs, outbox, now, c, null) // also when the time ran out while the PIN was typed
        if (askedAt(prefs) == 0L) return false
        answered(prefs, now)
        return true
    }

    /** When [step] next has something to do. */
    fun nextAt(prefs: SharedPreferences, now: Long, zone: ZoneId): Long? {
        val ask = askedAt(prefs)
        if (ask > 0) return ask + ASK_MS // also when switched off or unpaired: step then clears the question
        if (!enabled(prefs) || !Pairing.isConfirmed(prefs)) return null
        if (!daytime(now, zone)) return NightWindow.nextHour(FROM, now, zone) // the count starts afresh in the morning
        if (held(prefs, now)) return null
        return if (prefs.getLong("inactiveSince", 0) == 0L) now else minOf(since(prefs, now, zone).coerceAtMost(now) + hours(prefs) * 3600_000L, keptAt(prefs, now, zone) ?: Long.MAX_VALUE)
    }
}

/** One "battery low" text at 10%, armed again once the battery is back above 15%. */
object LowBattery {
    const val AT = 10
    const val REARM = 15

    /** Whether [check] could do anything at this level: Android also reports every change of temperature and voltage. */
    fun matters(prefs: SharedPreferences, level: Int) = prefs.getBoolean("lowBatterySent", false).let { sent -> if (sent) level >= REARM else level <= AT }

    fun check(prefs: SharedPreferences, level: Int, now: Long): Boolean {
        val sent = prefs.getBoolean("lowBatterySent", false)
        if (level >= REARM) {
            if (sent) prefs.edit(commit = true) { remove("lowBatterySent") }
            return false
        }
        if (level > AT || sent || !prefs.getBoolean("lowBattery", true) || Pause.silent(prefs, now)) return false
        prefs.edit(commit = true) { putBoolean("lowBatterySent", true) }
        return true
    }
}

/** One "location turned off" text (with the last location) each time location goes off. */
object LocationOff {
    fun check(prefs: SharedPreferences, enabled: Boolean, now: Long): Boolean {
        val sent = prefs.getBoolean("locationOffSent", false)
        if (enabled) {
            if (sent) prefs.edit(commit = true) { remove("locationOffSent") }
            return false
        }
        if (sent || !prefs.getBoolean("locationOff", true) || Pause.silent(prefs, now)) return false
        prefs.edit(commit = true) { putBoolean("locationOffSent", true) }
        return true
    }
}

/** The partner paused (sec). [until] 0 = resumed. Newest wins. */
data class PartnerPause(val until: Long, val duress: Boolean, val time: Long) {
    fun encode() = "$until,$duress,$time"
    fun paused(nowS: Long) = until > nowS

    companion object {
        fun decode(s: String) = s.split(',').takeIf { it.size == 3 }?.let { p ->
            PartnerPause(p[0].toLongOrNull() ?: return null, p[1].toBoolean(), p[2].toLongOrNull() ?: return null)
        }

        fun apply(cur: PartnerPause?, m: Message): PartnerPause? {
            // Check-ins only go out again once a real pause is over, so a newer one proves it (the "u=0" may be lost).
            // After a duress pause hidden check-ins can continue, so those keep it.
            if (m.type == 'C' && cur != null && !cur.duress && cur.until > 0 && m.time > cur.time) return cur.copy(until = 0, time = m.time)
            if (m.type != 'P' || (cur != null && m.time <= cur.time)) return cur
            val f = fields(m.body) ?: return cur
            // Never longer than the longest pause from the moment it was sent: a far-off end would silence missed check-ins.
            val until = f["u"]?.toLongOrNull()?.takeIf { it >= 0 }?.coerceAtMost(m.time + Pause.MAX_MS / 1000) ?: return cur
            return PartnerPause(until, f["d"] == "1", m.time)
        }
    }
}

/**
 * The partner's newest alert: N (moved / all clear), R (journey overdue / back; [why] = Journey.LATE etc.),
 * L (location off), B (battery low), Z (phone still for hours), K (they changed what they share with the duress PIN).
 */
data class PartnerAlert(val type: Char, val time: Long, val on: Boolean, val why: Int = 0, val reason: Int = 0) {
    fun encode() = "$type,$time,$on,$why,$reason"

    companion object {
        const val ARRIVED = 3 // R off: the journey ended because they got there
        fun decode(s: String) = s.split(',').takeIf { it.size in 3..5 && it[0].length == 1 }?.let { p ->
            PartnerAlert(p[0][0], p[1].toLongOrNull() ?: return null, p[2].toBoolean(), p.getOrNull(3)?.toIntOrNull() ?: 0, p.getOrNull(4)?.toIntOrNull() ?: 0)
        }

        fun apply(cur: PartnerAlert?, m: Message): PartnerAlert? {
            if (m.type !in "NRLBKZ" || (cur != null && m.time <= cur.time)) return cur
            val f = fields(m.body) ?: return cur
            if (m.type == 'K' && f["d"] != "1") return cur // an ordinary sharing change is no alert
            val on = when (m.type) {
                'N' -> f["m"]?.takeIf { it == "0" || it == "1" }?.let { it == "1" } ?: return cur
                'R' -> f["o"]?.takeIf { it == "0" || it == "1" }?.let { it == "1" } ?: return cur
                else -> true
            }
            val why = when {
                m.type == 'K' -> if (f["k"] == null) 1 else 0 // duress-R: no "k" = they turned something off with the duress PIN
                m.type != 'R' -> 0
                on -> f["w"]?.toIntOrNull()?.takeIf { it in 0..2 } ?: 0 // an unknown reason reads as "late"
                f["a"] == "1" -> ARRIVED
                else -> 0
            }
            val reason = if (m.type == 'R' && on) f["y"]?.toIntOrNull()?.takeIf { JourneyReason.words(it) != null } ?: 0 else 0
            return PartnerAlert(m.type, m.time, on, why, reason)
        }
    }
}

/**
 * Missed check-in, on the receiving phone, per person: nothing heard for 75 min by day, 3 h at night (this phone's
 * own night window). A pause counts as heard until it ends, except one made with the duress PIN: their phone goes on
 * checking in through it, so silence then is real. One alert per silence; any genuine text starts a new one.
 * Nobody is missed whose circle (on their phone) doesn't share check-ins with us: they said so in a K message.
 */
object Missed {
    const val DAY_MS = 75 * 60_000L
    const val NIGHT_MS = 3 * 3600_000L

    fun enabled(prefs: SharedPreferences) = prefs.getBoolean("missedAlerts", true)

    /** When we last heard from them (ms), or when their pause ends if later. 0 = never heard. */
    fun base(s: PartnerStatus): Long =
        if (s.heard == 0L || s.left > 0 || (s.shares >= 0 && s.shares and People.CHECKINS == 0)) 0 else max(s.heard, s.pause?.takeUnless { it.duress }?.until ?: 0) * 1000

    fun overdue(base: Long, now: Long, night: (Long) -> Boolean) = base > 0 && now - base >= if (night(now)) NIGHT_MS else DAY_MS

    /**
     * First minute, from [from] on, the rule says overdue. Starting at "now" matters: once night begins the day rule's
     * moment is in the past but nothing is due yet. ponytail: a minute-by-minute scan, at most 105 steps.
     */
    fun dueAt(base: Long, night: (Long) -> Boolean, from: Long = 0): Long {
        var t = max(base + DAY_MS, from)
        while (t < base + NIGHT_MS && !overdue(base, t, night)) t += 60_000
        return t
    }

    private fun night(prefs: SharedPreferences, zone: ZoneId): (Long) -> Boolean {
        val w = NightWindow.load(prefs)
        return { w.startOf(it, zone) != null }
    }

    private fun pending(prefs: SharedPreferences): Long? {
        if (!enabled(prefs) || !Pairing.isConfirmed(prefs)) return null
        val s = PartnerStatus.load(prefs)
        if (s.sos?.active == true) return null // the SOS alarm already says it all
        return base(s).takeIf { it > 0 && prefs.getLong("missedFor", 0) != it }
    }

    fun overdueNow(prefs: SharedPreferences, now: Long, zone: ZoneId) = overdue(base(PartnerStatus.load(prefs)), now, night(prefs, zone))

    /** True once per silence, when it's time to alert. */
    fun check(prefs: SharedPreferences, now: Long, zone: ZoneId): Boolean {
        val b = pending(prefs) ?: return false
        if (!overdue(b, now, night(prefs, zone))) return false
        prefs.edit(commit = true) { putLong("missedFor", b) }
        return true
    }

    fun nextAt(prefs: SharedPreferences, zone: ZoneId, now: Long = 0) = pending(prefs)?.let { dueAt(it, night(prefs, zone), now) }
}

/** Everything time-driven in M6, behind one alarm. */
object Watch {
    enum class Event { RESUMED, ESCALATED, TRIP_REMINDED, TRIP_TOLD, MISSED, INACTIVE_ASKED, INACTIVE_NOBODY }

    /** [missed] collects the people whose check-ins just went missing. */
    suspend fun due(
        prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, zone: ZoneId, missed: MutableList<PersonPrefs>? = null,
    ): Set<Event> = buildSet {
        WorkMode.expire(prefs, now)
        val duress = Pause.duress(prefs)
        if (Pause.expireIfDue(prefs, now)) {
            add(Event.RESUMED)
            Inactive.unpaused(prefs, now, duress)
        }
        Quiet.expire(prefs, outbox, now, c) // after the pause above, so a pause that ended with it isn't passed on
        TempShare.expire(prefs, outbox, now, c)
        if (NightWatch.escalateIfDue(prefs, outbox, now, c)) add(Event.ESCALATED)
        Covert.trip(prefs, outbox, now, c) // duress-R: a journey "ended" with the duress PIN
        when (Trip.step(prefs, outbox, now, c)) {
            Trip.REMINDED -> add(Event.TRIP_REMINDED)
            Trip.TOLD -> add(Event.TRIP_TOLD)
        }
        when (Inactive.step(prefs, outbox, now, c, zone)) {
            Inactive.ASKED -> add(Event.INACTIVE_ASKED)
            Inactive.NOBODY -> add(Event.INACTIVE_NOBODY)
        }
        // [Missed.check] comes first: it also marks the silence as dealt with, or [nextAt] would ask for it again every second.
        // duress-R: while the switch looks off, no local alert (the circle was told; an alert would show the switch is on)
        People.confirmed(prefs).filter { Missed.check(it, now, zone) && !Covert.gone(it) && !Covert.hidden(prefs, "missedAlerts") }.forEach {
            add(Event.MISSED)
            missed?.add(it)
        }
    }

    /** When [due] next has something to do (also wakes the service at the start of the night window). */
    fun nextAt(prefs: SharedPreferences, now: Long, zone: ZoneId): Long? = listOfNotNull(
        NightWatch.askedAt(prefs).takeIf { it > 0 }?.plus(NightWatch.ASK_MS),
        if (NightWatch.enabled(prefs) && Pairing.isConfirmed(prefs)) NightWindow.load(prefs).nextStart(now, zone) else null,
        Pause.until(prefs).takeIf { it > 0 },
        WorkMode.nextAt(prefs),
        Quiet.nextAt(prefs),
        TempShare.nextAt(prefs, now),
        Trip.nextAt(prefs),
        Covert.tripAt(prefs),
        Inactive.nextAt(prefs, now, zone),
        People.confirmed(prefs).mapNotNull { Missed.nextAt(it, zone, now) }.minOrNull(),
    ).minOrNull()

    // ---- Android glue ----

    private fun pi(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, WatchReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** An "Are you OK?" is waiting for its answer (night watch, inactivity, journey): its deadline is on screen. */
    fun asking(prefs: SharedPreferences) = NightWatch.askedAt(prefs) > 0 || Inactive.askedAt(prefs) > 0 || (Trip.due(prefs) > 0 && Trip.stage(prefs) == Trip.REMINDED)

    private fun resync(context: Context, now: Long) = Trip.resync(
        context.prefs(), now, android.os.SystemClock.elapsedRealtime(),
        runCatching { android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT) }.getOrDefault(0),
    )

    fun schedule(context: Context) {
        val now = System.currentTimeMillis()
        resync(context, now) // the clock may have moved (this runs on every clock change, see BootReceiver)
        val at = nextAt(context.prefs(), now, ZoneId.systemDefault())
        if (at == null) context.getSystemService(android.app.AlarmManager::class.java).cancel(pi(context))
        // While an "Are you OK?" waits, its deadline must not slip (escalation to SOS, telling people): an alarm clock.
        else if (asking(context.prefs())) context.alarmClockAt(max(at, now + 1000), pi(context))
        else context.alarmAt(max(at, now + 1000), pi(context))
    }

    /** Runs [due] and shows what it found. */
    suspend fun tick(context: Context) {
        val missed = mutableListOf<PersonPrefs>()
        val work = WorkMode.nextAt(context.prefs())
        val events = Sos.step(context) { p, o, n, c ->
            resync(context, n) // before the trip's times are compared: an alarm can fire just as the clock moves
            due(p, o, n, c, ZoneId.systemDefault(), missed)
        }
        if (work != null && WorkMode.nextAt(context.prefs()) == null) Siren.refresh(context) // a buzzing SOS rings now, even with the service stopped
        if (NightWatch.askedAt(context.prefs()) == 0L) Notes.ask(context, false) // escalated, or an SOS took over
        Notes.inactive(context, Event.INACTIVE_ASKED in events || Inactive.askedAt(context.prefs()) > 0)
        if (Event.INACTIVE_NOBODY in events) Notes.inactiveNobody(context)
        if (Event.TRIP_REMINDED in events || Event.TRIP_TOLD in events) Notes.trip(context)
        missed.forEach { p ->
            Notes.missed(context, p)
            val now = System.currentTimeMillis()
            History.log(Db.get(context).events(), Entry("missed-${p.id}-${PartnerStatus.load(p).heard}", now, false, "M", who = People.name(p)), now)
        }
    }

    /** A fix was saved: night watch, the journey and saved places look at it. */
    suspend fun onFix(context: Context, fix: Fix) {
        val zone = ZoneId.systemDefault()
        // One step (one fresh check-in, one flush) for all three, not one each.
        val (asked, journey) = Sos.step(context) { p, o, n, c -> onFix(p, o, fix, n, zone, c) }
        if (asked) Notes.ask(context, true)
        Inactive.onFix(context.prefs(), fix, System.currentTimeMillis(), zone)
        if (journey != null) {
            Notes.trip(context)
            if (journey == Journey.Event.ARRIVED) Notes.arrived(context)
        }
        if (asked || journey != null) schedule(context)
    }

    /** The three in order. A failure in the journey or places must not skip night watch's notification and alarm. */
    suspend fun onFix(p: SharedPreferences, o: OutboxDao, fix: Fix, n: Long, zone: ZoneId, c: CheckIn): Pair<Boolean, Journey.Event?> {
        val asked = NightWatch.onFix(p, o, fix, n, zone, c)
        val journey = runCatching { Journey.onFix(p, o, fix, n, c) }.getOrNull()
        runCatching { Places.onFix(p, o, fix, n, c) }
        return asked to journey
    }

    /** After a duress all-clear the hidden SOS may need the service (fast-updates setting) and its backstop alarm. */
    fun afterChange(context: Context) {
        schedule(context)
        Sos.keepAlive(context)
    }
}

/** The single alarm for [Watch], and the "I'm OK" button on the trip reminder. */
class WatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = runAsync {
        try {
            if (intent.action == ACTION_OK) {
                Sos.step(context) { p, _, n, _ -> Journey.ok(p, n) }
                Notes.trip(context)
            } else {
                Watch.tick(context)
            }
        } finally {
            Watch.schedule(context)
            SyncService.start(context, fromBackground = true) // night window start, pause over: the service adjusts
        }
    }

    companion object {
        const val ACTION_OK = "app.safecircle.TRIP_OK"
    }
}

/** Notifications for M6, on this phone ("Are you OK?", trip) and about each person. */
object Notes {
    private const val ASK_ID = 20
    private const val TRIP_ID = 21
    private const val PARTNER_ID = 22
    private const val MISSED_ID = 23
    private const val SHARES_ID = 24
    private const val PLACE_ID = 25
    private const val STILL_ID = 27
    const val REPLY_ID = 26

    private fun main(context: Context) =
        PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun check(context: Context) = PendingIntent.getActivity(
        context, 6, SosActivity.checkIntent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun cancel(context: Context, id: Int) = NotificationManagerCompat.from(context).cancel(id)

    /** "Are you OK?": over the lock screen, with sound, until answered or escalated. */
    fun ask(context: Context, show: Boolean) {
        if (!show) return cancel(context, ASK_ID)
        Alerts.post(
            context, ASK_ID,
            NotificationCompat.Builder(context, Alerts.CHECKS).setSmallIcon(R.drawable.ic_sos)
                .setContentTitle(context.getString(R.string.check_title))
                .setContentText(txt(R.string.check_night_text, People.who(context.prefs(), "S")).get(context))
                .setCategory(NotificationCompat.CATEGORY_ALARM).setPriority(NotificationCompat.PRIORITY_MAX)
                .setOngoing(true).setContentIntent(check(context)).setFullScreenIntent(check(context), true)
                .build(),
        )
    }

    /** Inactivity "Are you OK?": over the lock screen, until the PIN answers it or the circle is told. */
    fun inactive(context: Context, show: Boolean) {
        val p = context.prefs()
        if (!show || Inactive.askedAt(p) == 0L) return cancel(context, STILL_ID)
        val text = txt(R.string.check_still_text, Inactive.hours(p), People.who(p, "Z")).get(context)
        Alerts.post(
            context, STILL_ID,
            NotificationCompat.Builder(context, Alerts.CHECKS).setSmallIcon(R.drawable.ic_sos)
                .setContentTitle(context.getString(R.string.check_title)).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_ALARM).setPriority(NotificationCompat.PRIORITY_MAX)
                .setOngoing(true).setContentIntent(check(context)).setFullScreenIntent(check(context), true)
                .build(),
        )
    }

    /** The inactivity question went unanswered but nobody gets the alert: said on this phone, not dropped silently. */
    fun inactiveNobody(context: Context) {
        val text = context.getString(R.string.check_still_nobody_text)
        Alerts.post(
            context, STILL_ID,
            NotificationCompat.Builder(context, Alerts.CHECKS).setSmallIcon(R.drawable.ic_sos)
                .setContentTitle(context.getString(R.string.check_still_nobody)).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true).setContentIntent(main(context))
                .build(),
        )
    }

    /** Journey "Are you OK?" (with "I'm OK" and "I'm here"), then "they were told" (PIN screen), or gone once back. */
    fun trip(context: Context) {
        val p = context.prefs()
        if (Trip.due(p) == 0L || Trip.stage(p) == Trip.RUNNING) return cancel(context, TRIP_ID)
        val told = Trip.told(p)
        val ok = PendingIntent.getBroadcast(context, 8, Intent(context, WatchReceiver::class.java).setAction(WatchReceiver.ACTION_OK), PendingIntent.FLAG_IMMUTABLE)
        val dest = Journey.dest(p)
        val why = when (Journey.why(p)) {
            Journey.STOPPED -> context.getString(R.string.check_trip_stopped)
            Journey.AWAY -> dest?.name?.ifEmpty { null }?.let { context.getString(R.string.check_trip_away_from, it) } ?: context.getString(R.string.check_trip_away)
            else -> context.getString(R.string.check_trip_late, clock(Trip.due(p)))
        }
        val who = People.who(p, "R").get(context)
        val text = if (told) context.getString(R.string.check_trip_told, who) else context.getString(R.string.check_trip_text, why, who)
        Alerts.post(
            context, TRIP_ID,
            NotificationCompat.Builder(context, Alerts.CHECKS).setSmallIcon(R.drawable.ic_sos)
                .setContentTitle(context.getString(R.string.check_title)).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH).setOngoing(true)
                .setContentIntent(if (told) check(context) else main(context))
                .apply {
                    if (!told) {
                        addAction(0, context.getString(R.string.check_im_ok), ok)
                        addAction(0, context.getString(if (dest != null) R.string.check_im_here else R.string.check_im_back), check(context)) // asks for the PIN
                    }
                }
                .build(),
        )
    }

    /** The journey ended by itself: you got there. Quiet. */
    fun arrived(context: Context) = Alerts.post(
        context, TRIP_ID,
        NotificationCompat.Builder(context, Alerts.NORMAL).setSmallIcon(R.drawable.ic_sos)
            .setContentTitle(context.getString(R.string.trip_arrived)).setContentText(context.getString(R.string.trip_arrived_text))
            .setAutoCancel(true).setContentIntent(main(context)).build(),
    )

    fun missed(context: Context, p: PersonPrefs) {
        val s = PartnerStatus.load(p)
        partner(
            context, p, MISSED_ID, context.getString(R.string.alert_missed, People.name(p)),
            context.getString(R.string.alert_missed_text, clock(s.heard * 1000)) + lastSeen(context, s),
        )
    }

    /** Called when a genuine text from [p] arrives. */
    fun onPartnerUpdate(context: Context, p: PersonPrefs, before: PartnerStatus, after: PartnerStatus) {
        val n = People.name(p)
        stopped(context, p, before, after)
        // They started sharing their route for a while (M17): a quiet note, so you know you can follow them.
        val nowS = System.currentTimeMillis() / 1000
        if (after.sharesTime > before.sharesTime && after.tempUntil > nowS && after.tempUntil != before.tempUntil) {
            partner(
                context, p, SHARES_ID, context.getString(R.string.alert_sharing_route, n),
                if (after.tempTrip) context.getString(R.string.alert_sharing_route_trip) else context.getString(R.string.alert_sharing_route_until, clock(after.tempUntil * 1000)), quiet = true,
            )
        }
        if (after.heard > before.heard) cancel(context, People.note(p, MISSED_ID)) // heard from them again
        if (after.left > before.left) {
            partner(
                context, p, PARTNER_ID, context.getString(R.string.alert_set_up_again, n),
                context.getString(R.string.alert_set_up_again_text), quiet = true,
            )
        }
        val pz = after.pause
        if (pz != null && pz != before.pause && pz.duress && pz.until > 0 && pz.time != before.pause?.time) {
            partner(context, p, PARTNER_ID, context.getString(R.string.alert_paused_duress, n), context.getString(R.string.alert_paused_duress_text) + lastSeen(context, after), channel = Alerts.sosChannel(context.prefs()))
        }
        val a = after.alert ?: return
        if (a == before.alert) return
        val at = clock(a.time * 1000)
        when {
            a.type == 'N' && a.on -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_night_moved, n), context.getString(R.string.alert_night_moved_text, at) + lastSeen(context, after))
            a.type == 'N' -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_night_fine, n), context.getString(R.string.alert_night_fine_text, at), quiet = true)
            a.type == 'R' && a.on -> {
                val was = JourneyReason.words(a.reason)?.let { " " + context.getString(R.string.alert_they_were, context.getString(it)) } ?: ""
                when (a.why) {
                    Journey.STOPPED -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_trip_stopped, n), context.getString(R.string.alert_trip_stopped_text) + was + lastSeen(context, after))
                    Journey.AWAY -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_trip_away, n), context.getString(R.string.alert_trip_away_text) + was + lastSeen(context, after))
                    else -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_trip_late, n), context.getString(R.string.alert_trip_late_text) + was + lastSeen(context, after))
                }
            }
            a.type == 'R' && a.why == PartnerAlert.ARRIVED -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_trip_arrived, n), context.getString(R.string.alert_trip_arrived_text, at), quiet = true)
            a.type == 'R' -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_trip_ok, n), context.getString(R.string.alert_trip_ok_text, at), quiet = true)
            a.type == 'L' -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_location_off, n), context.getString(R.string.alert_location_off_text, at) + lastSeen(context, after))
            a.type == 'Z' -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_still, n), context.getString(R.string.alert_still_text, at) + lastSeen(context, after))
            a.type == 'B' -> partner(context, p, PARTNER_ID, context.getString(R.string.alert_battery, n), context.getString(R.string.alert_battery_text, after.checkIn?.battery ?: LowBattery.AT, at) + lastSeen(context, after))
            a.type == 'K' -> partner(
                context, p, PARTNER_ID, context.getString(R.string.alert_share_duress, n),
                context.getString(if (a.why == 1) R.string.duress_off_text else R.string.alert_share_duress_text) + lastSeen(context, after), channel = Alerts.sosChannel(context.prefs()),
            )
        }
    }

    /** "<name> arrived at Home" / "left Home": quiet. */
    fun place(context: Context, p: PersonPrefs, m: Message) {
        if (!Whereabouts.newest(p, m)) return // it waited somewhere, and they have been elsewhere since
        val f = fields(m.body) ?: return
        val late = System.currentTimeMillis() - m.time * 1000 > 5 * 60_000L
        val where = Places.nameOf(f["n"]).ifEmpty { context.getString(R.string.where_saved_place) }
        partner(context, p, PLACE_ID, Places.arrivalTitle(People.name(p), where, f["e"] == "1").get(context), if (late) clockDay(m.time * 1000) else context.getString(R.string.alert_just_now), quiet = true)
    }

    /**
     * A quick message from [p]: a quiet notification with two one-tap answers and a call. An old one (it waited
     * somewhere) or a burst only goes to History and their row ([QuickReply.post]). The answers need the phone
     * unlocked, so nobody else can say "I'm OK" from the lock screen.
     */
    fun reply(context: Context, p: PersonPrefs, m: Message) {
        val code = QuickReply.code(m.body) ?: return
        val text = QuickReply.text(code)?.let { context.getString(it) } ?: return
        val now = System.currentTimeMillis()
        val post = QuickReply.post(m, QuickReply.last(p)?.second, now, p.getLong("replyNoteAt", 0))
        if (post == QuickReply.Post.NONE) return
        p.edit(commit = true) { putLong("replyNoteAt", now) }
        val n = People.name(p)
        val id = People.note(p, REPLY_ID)
        val answer = { code: Int ->
            val pi = PendingIntent.getBroadcast(
                context, id * 8 + code,
                Intent(context, ReplyReceiver::class.java).setData(android.net.Uri.parse("safecircle://reply/${p.id}/$code"))
                    .putExtra(ReplyReceiver.PERSON, p.id).putExtra(ReplyReceiver.CODE, code),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            NotificationCompat.Action.Builder(0, QuickReply.text(code)?.let { context.getString(it) }, pi).setAuthenticationRequired(true).build()
        }
        val phone = p.getString("partnerPhone", null)?.takeIf { it.isNotEmpty() }
        // Before Android 12 an action can't insist on an unlocked phone, so there the answers are in the app only.
        val answers = if (android.os.Build.VERSION.SDK_INT >= 31) QuickReply.answers(code) else emptyList()
        val hidden = NotificationCompat.Builder(context, Alerts.NORMAL).setSmallIcon(R.drawable.ic_message).setContentTitle(context.getString(R.string.new_message)).build()
        Alerts.post(
            context, id,
            NotificationCompat.Builder(context, Alerts.NORMAL).setSmallIcon(R.drawable.ic_message).setContentTitle(n).setContentText(text)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE).setAutoCancel(true).setContentIntent(main(context))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(hidden) // the words only once unlocked
                .setSilent(post == QuickReply.Post.SILENT) // a burst updates the words without ringing again
                .apply {
                    answers.forEach { addAction(answer(it)) }
                    if (phone != null) addAction(
                        0, context.getString(R.string.call_person, n),
                        PendingIntent.getActivity(context, id, Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:$phone")), PendingIntent.FLAG_IMMUTABLE),
                    )
                }
                .build(),
        )
    }

    /** They stopped sharing check-ins or SOS with us (for real): worth knowing, not just a line in History. */
    private fun stopped(context: Context, p: PersonPrefs, before: PartnerStatus, after: PartnerStatus) {
        if (after.sharesTime <= before.sharesTime || after.shares < 0) return
        val was = if (before.shares < 0) People.CHECKINS or People.SOS else before.shares
        val lost = was and after.shares.inv()
        val title = when {
            lost and People.CHECKINS != 0 && lost and People.SOS != 0 -> R.string.alert_stopped_both
            lost and People.CHECKINS != 0 -> R.string.alert_stopped_checkins
            lost and People.SOS != 0 -> R.string.alert_stopped_sos
            else -> return
        }
        partner(
            context, p, SHARES_ID, context.getString(title, People.name(p)),
            context.getString(if (lost and People.CHECKINS != 0) R.string.alert_stopped_checkins_text else R.string.alert_stopped_sos_text),
        )
    }

    private fun lastSeen(context: Context, s: PartnerStatus) = s.checkIn?.takeIf { it.lat != null }?.let { " " + context.getString(R.string.alert_last_seen, clock(it.fixTime * 1000)) } ?: ""

    /** Partner alerts: normal sound (respects silent and Do Not Disturb) unless the user chose to have them ring through. */
    @SuppressLint("MissingPermission")
    private fun partner(context: Context, p: PersonPrefs, id: Int, title: String, text: String, quiet: Boolean = false, channel: String? = null) {
        val ch = channel ?: if (quiet) Alerts.NORMAL else if (context.prefs().getBoolean("partnerLoud", false)) Alerts.ALARM else Alerts.PARTNER
        Alerts.post(
            context, People.note(p, id),
            NotificationCompat.Builder(context, ch).setSmallIcon(R.drawable.ic_sos).setContentTitle(title)
                .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE).setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true).setContentIntent(main(context))
                .build(),
        )
    }
}

/** [clock], with the date in front when it isn't today: "22 Dec, 03:12". */
fun clockDay(ms: Long, now: Long = System.currentTimeMillis()): String {
    val day = { t: Long -> Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate() }
    return if (day(ms) == day(now)) clock(ms) else day(ms).format(java.time.format.DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())) + ", " + clock(ms) // lang-ok: a pattern
}

/** "03:12" in this phone's time zone. */
fun clock(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).let { String.format(Locale.ROOT, "%02d:%02d", it.hour, it.minute) }
