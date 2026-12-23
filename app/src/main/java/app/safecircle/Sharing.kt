package app.safecircle

import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor

// ---- Rules (Android-free, unit-tested in M17Test) ----

/*
 * M17 sharing control, all decided on this phone before anything is sealed:
 *   Fuzzy      how exact your spot is in each circle's check-ins (exact / an area of about 2 km / only when something's wrong)
 *   TempShare  your route and live map for one person, for a while (1 h, until morning, or until your journey ends)
 *   Quiet      a pause for one person that looks like any pause on their phone (for someone leaving a controlling partner)
 * The other phone learns through K ("q=", "t=", "a=") and P texts. SOS, alerts, live map and route are always exact.
 */

/** How exact your spot is in the calm texts a circle gets. */
object Fuzzy {
    const val EXACT = 0
    const val AREA = 1
    const val WRONG = 2 // only when something's wrong: calm texts carry no spot at all
    const val AREA_M = 2000 // the accuracy an area spot carries, so the other phone draws it as an area
    private const val CELL = 0.02 // degrees of latitude, about 2.2 km
    private const val STICK = 0.003 // ~300 m: how far into a new cell before an area moves there

    /**
     * Texts that only say "I'm here and fine": check-in, pause, what you share, removed, place, practice, and the
     * all-clears ("I'm fine" at night watch, back or arrived from a journey). Alerts and SOS stay exact.
     */
    private fun calm(type: Char, body: String) =
        type in "CPKUAT" || (type == 'N' && body.startsWith("m=0")) || (type == 'R' && body.startsWith("o=0"))

    /**
     * The middle of the ~2 km grid cell [lat],[lon] is in. A fixed grid, not random noise: the same place always gives
     * the same answer, so many check-ins averaged together learn nothing more. See [apply] for living on an edge.
     */
    fun snap(lat: Double, lon: Double): Pair<Double, Double> {
        val la = ((floor(lat / CELL) + 0.5) * CELL).coerceIn(-89.99, 89.99)
        val step = CELL / cos(Math.toRadians(la)).coerceAtLeast(0.02) // cells stay roughly square away from the equator
        val lo = (floor(lon / step) + 0.5) * step
        return la to ((lo + 540.0) % 360.0 - 180.0)
    }

    /**
     * The area for [lat],[lon], sticking to [last] (the area this person was last sent) until the spot is ~300 m into
     * another cell, so someone living on a cell edge doesn't flip between two areas (the flips would tell how close
     * to the edge they are).
     */
    fun area(lat: Double, lon: Double, last: Pair<Double, Double>?): Pair<Double, Double> {
        if (last != null) {
            val step = CELL / cos(Math.toRadians(last.first)).coerceAtLeast(0.02)
            if (abs(lat - last.first) <= CELL / 2 + STICK && abs(lon - last.second) <= step / 2 + STICK * step / CELL) return last
        }
        return snap(lat, lon)
    }

    /**
     * [body] as [level] lets a [type] text say it: the area's middle (sticking to [last]), or no spot. Anything
     * unreadable is left out, never sent exact.
     */
    fun apply(level: Int, type: Char, body: String, last: Pair<Double, Double>? = null): String {
        if (level == EXACT || !calm(type, body)) return body
        return body.split(' ').mapNotNull { f ->
            if (!f.startsWith("p=")) return@mapNotNull f
            if (level != AREA) return@mapNotNull null
            val q = f.removePrefix("p=").split(',')
            val lat = q.getOrNull(0)?.toDoubleOrNull() ?: return@mapNotNull null
            val lon = q.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
            val (a, b) = area(lat, lon, last)
            String.format(Locale.ROOT, "p=%.5f,%.5f,%d,%s", a, b, AREA_M, q.getOrNull(3) ?: "0")
        }.joinToString(" ")
    }

    /** The area [p] was last sent ("areaCell"), or null. */
    fun last(p: SharedPreferences) = p.getString("areaCell", null)?.split(',')?.takeIf { it.size == 2 }?.let { (a, b) ->
        a.toDoubleOrNull()?.let { x -> b.toDoubleOrNull()?.let { y -> x to y } }
    }

    /** Remembers the area in a text just sealed for [p] (so the next one sticks to it). */
    fun keep(p: SharedPreferences, said: String) {
        val q = fields(said)?.get("p")?.split(',') ?: return
        if (q.size == 4 && q[2] == AREA_M.toString()) p.edit(commit = true) { putString("areaCell", "${q[0]},${q[1]}") }
    }

    /** How exact [p]'s calm texts are now: their circle's choice, or no spot at all while sharing with them is paused. */
    fun level(p: SharedPreferences, now: Long) = if (Quiet.blocks(p, now)) WRONG else People.circle(p).prec

    /**
     * A spot the sender chose to send as an area ([apply] writes exactly [AREA_M]; a real fix never says it, see
     * [Locate.said]). A rough real fix is not an area: it shows as itself, with its real accuracy.
     */
    fun isArea(accuracy: Int) = accuracy == AREA_M
}

/**
 * Share for a while: route and live map for one person until a time, or until your journey ends ("until I arrive").
 * It ends by itself; both phones know when. Keys (per person): tempUntil (ms), tempTrip (ends with the journey),
 * tempCover (stopped with the duress PIN: looks ended here, but goes on until tempUntil, and their phone was told).
 */
object TempShare {
    const val BITS = People.LIVE or People.ROUTE
    const val MAX_MS = 26 * 3600_000L // "until morning" is the longest (25 h on a clocks-go-back night)
    const val TRIP_EXTRA_MS = 2 * 3600_000L // "until I arrive" ends at the latest this long after the journey was due

    fun until(p: SharedPreferences) = p.getLong("tempUntil", 0)
    fun trip(p: SharedPreferences) = p.getBoolean("tempTrip", false)

    /** Going on right now (whatever this phone shows). A journey share ends with the journey. */
    fun active(p: SharedPreferences, now: Long) = until(p) - now in 1..MAX_MS && (!trip(p) || Trip.due(p) > 0)

    /** As this phone shows it: a share stopped with the duress PIN looks ended. */
    fun shown(p: SharedPreferences, now: Long) = active(p, now) && !p.getBoolean("tempCover", false)

    fun bits(p: SharedPreferences, now: Long, cover: Boolean = false) = if (if (cover) shown(p, now) else active(p, now)) BITS else 0

    /** When a journey share ends at the latest. */
    fun tripEnd(prefs: SharedPreferences, now: Long) = minOf(Trip.due(prefs) + TRIP_EXTRA_MS, now + MAX_MS)

    /** The K field: "t=<minutes left> " or, for a journey, "a=<minutes left at most> ". Empty when there's none. */
    fun field(p: SharedPreferences, now: Long): String {
        if (!active(p, now)) return ""
        val min = (until(p) - now + 59_999) / 60_000
        return if (trip(p)) "a=$min " else "t=$min "
    }

    /**
     * Starts sharing with [p] until [until] (or the journey's end, [trip]) and tells them. The same for the duress PIN:
     * the one being shared with may be the one forcing it, so the caller starts a hidden SOS for everyone instead.
     */
    suspend fun start(p: PersonPrefs, outbox: OutboxDao, now: Long, until: Long, trip: Boolean, c: CheckIn): Boolean {
        if (until - now !in 1..MAX_MS || (trip && Trip.due(p) == 0L)) return false
        p.edit(commit = true) {
            putLong("tempUntil", until)
            putBoolean("tempTrip", trip)
            remove("tempCover")
        }
        return People.announce(p, outbox, now, c)
    }

    /**
     * Stop now. The real PIN ends it and tells them. The duress PIN makes it look ended here, but it goes on until its
     * time and their phone is told it was under duress (the same-looking K).
     */
    suspend fun stop(p: PersonPrefs, outbox: OutboxDao, now: Long, duress: Boolean, c: CheckIn): Boolean {
        if (!shown(p, now)) return false
        if (duress) p.edit(commit = true) { putBoolean("tempCover", true) } else clear(p)
        return People.announce(p, outbox, now, c, duress)
    }

    /**
     * The journey is about to be ended with the duress PIN: every "until I arrive" share goes on until its latest time,
     * looks ended here, and their phone is told like in [stop]. Before [Trip.end], or there is no journey share left.
     */
    suspend fun keepTrip(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn) =
        People.confirmed(prefs).filter { trip(it) && active(it, now) }.forEach { p ->
            val told = !shown(p, now) // stopped with the duress PIN before
            p.edit(commit = true) { putBoolean("tempTrip", false); putBoolean("tempCover", true) }
            if (!told) People.announce(p, outbox, now, c, duress = true)
        }

    /**
     * Forgets shares that ended. A journey that ended before the time their phone was given (arrival) tells them;
     * a time running out needs no text (their phone knows it too). Returns how many were told.
     */
    suspend fun expire(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn): Int {
        var told = 0
        People.confirmed(prefs).filter { until(it) > 0 && !active(it, now) }.forEach { p ->
            // A share stopped with the duress PIN already looks ended here: telling them now would leave a trace the real stop doesn't.
            val early = trip(p) && until(p) > now && !p.getBoolean("tempCover", false)
            clear(p)
            if (early && People.announce(p, outbox, now, c)) told++
        }
        return told
    }

    /** When [expire] next has something to do: now for a journey that already ended. */
    fun nextAt(prefs: SharedPreferences, now: Long): Long? =
        People.confirmed(prefs).filter { until(it) > 0 }.minOfOrNull { if (active(it, now)) until(it) else now }

    private fun clear(p: SharedPreferences) = p.edit(commit = true) {
        remove("tempUntil")
        remove("tempTrip")
        remove("tempCover")
    }
}

/**
 * Pause sharing with one person (the quiet stop). They get the same "P" any pause sends, so it looks like a normal
 * pause; nothing says it's only for them. Until it ends they get no check-ins, route, live map, alerts or place
 * arrivals, and no SOS unless allowed ([sos]). Both ways out of it (Resume) and in need the PIN.
 * Duress PIN: starting looks the same here, but their phone is told (d=1) and nothing is held back from them;
 * resuming looks resumed here, but the pause goes on. The caller also starts a hidden SOS for everyone.
 * Keys (per person): quietUntil (ms), quietSos, quietDuress, quietHidden (resumed with the duress PIN), quietSaid
 * (the end their phone was given, unix s).
 */
object Quiet {
    fun until(p: SharedPreferences) = p.getLong("quietUntil", 0)
    private fun running(p: SharedPreferences, now: Long) = until(p) - now in 1..Pause.MAX_MS

    /** As this phone shows it. */
    fun on(p: SharedPreferences, now: Long) = running(p, now) && !p.getBoolean("quietHidden", false)

    /** Really holding things back from them. */
    fun blocks(p: SharedPreferences, now: Long) = running(p, now) && !p.getBoolean("quietDuress", false)
    fun sos(p: SharedPreferences) = p.getBoolean("quietSos", false)
    private fun duress(p: SharedPreferences) = p.getBoolean("quietDuress", false)

    /** Someone who never gets check-ins never sees a pause either, so they're never told about this one. */
    private fun told(p: SharedPreferences) = People.circle(p).share and People.CHECKINS != 0

    suspend fun start(p: PersonPrefs, outbox: OutboxDao, now: Long, until: Long, sos: Boolean, duress: Boolean, c: CheckIn): Boolean {
        if (until - now !in 1..Pause.MAX_MS) return false
        if (!duress) { // what's already waiting for them goes too (a check-in with your spot, a place arrival), except an allowed SOS
            outbox.all().filter { it.person == p.id && People.kind(it.type).let { k -> k != 0 && !(sos && (k == People.SOS || it.type == "H" || it.type == "J")) } }
                .forEach { outbox.sent(it.id) }
        }
        // A pause for everyone that lasts longer is the one they'd see anyway.
        val u = maxOf(until, if (Pause.active(p, now)) Pause.until(p) else 0) / 1000
        // Queued first, so it carries their usual spot exactly as a normal pause would (nothing about it differs).
        val queued = told(p) && queueText(p, outbox, 'P', "u=$u " + (if (duress) "d=1 " else "") + c.encode(), now)
        p.edit(commit = true) {
            putLong("quietUntil", until)
            putBoolean("quietSos", sos)
            putBoolean("quietDuress", duress)
            remove("quietHidden")
            putLong("quietSaid", u)
        }
        return queued
    }

    /**
     * Resume, behind the PIN. They're told, like after a normal pause, keeping any duress mark. The duress PIN: it
     * looks resumed here, but nothing is sent and the pause goes on until its time.
     */
    suspend fun resume(p: PersonPrefs, outbox: OutboxDao, now: Long, duress: Boolean, c: CheckIn): Boolean {
        if (!on(p, now)) return false
        if (duress) {
            p.edit(commit = true) { putBoolean("quietHidden", true) }
            return true
        }
        val d = duress(p)
        clear(p)
        return tellPause(p, outbox, now, c, d, said = -1)
    }

    /**
     * Ran out: back to normal silently (their phone knows the end time), except that a pause for everyone still going
     * that they weren't given yet is now theirs too, so they're told about that one.
     */
    suspend fun expire(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn) {
        People.confirmed(prefs).filter { until(it) > 0 && !running(it, now) }.forEach { p ->
            val said = p.getLong("quietSaid", 0)
            clear(p)
            if (Pause.active(p, now)) tellPause(p, outbox, now, c, false, said)
        }
    }

    fun nextAt(prefs: SharedPreferences): Long? = People.confirmed(prefs).map { until(it) }.filter { it > 0 }.minOrNull()

    /** The pause they should see now: everyone's pause if one runs (unless they were given that end already), else "resumed". */
    private suspend fun tellPause(p: PersonPrefs, outbox: OutboxDao, now: Long, c: CheckIn, duress: Boolean, said: Long): Boolean {
        if (!told(p)) return false
        val all = Pause.active(p, now)
        val u = if (all) Pause.until(p) / 1000 else 0
        if (all && u == said) return false
        val d = duress || (all && Pause.duress(p))
        return queueText(p, outbox, 'P', "u=$u " + (if (d) "d=1 " else "") + c.encode(), now)
    }

    private fun clear(p: SharedPreferences) = p.edit(commit = true) {
        listOf("quietUntil", "quietSos", "quietDuress", "quietHidden", "quietSaid").forEach { remove(it) }
    }
}
