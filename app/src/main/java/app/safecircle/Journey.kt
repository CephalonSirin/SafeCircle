package app.safecircle

import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.Locale

// ---- Rules (Android-free, unit-tested) ----

/** Where a journey goes, or a saved place: a circle on the map. [radius] metres. */
data class Spot(val lat: Double, val lon: Double, val radius: Int, val name: String = "") {
    fun encode() = String.format(Locale.ROOT, "%.6f,%.6f,%d,%s", lat, lon, radius, b64(name.toByteArray()))
    fun metresTo(f: Fix) = metres(lat, lon, f.lat, f.lon)

    companion object {
        fun decode(s: String?) = s?.split(',')?.takeIf { it.size == 4 }?.let { p ->
            Spot(
                p[0].toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null, p[1].toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null,
                p[2].toIntOrNull()?.takeIf { it in 1..10_000 } ?: return null,
                runCatching { String(b64d(p[3])) }.getOrDefault(""),
            )
        }
    }
}

/** A fix kept in prefs as "lat,lon,acc,time" (night watch's anchor, a journey's stop). */
internal fun Fix.saved(): String = String.format(Locale.ROOT, "%.6f,%.6f,%.1f,%d", lat, lon, accuracy, time)

internal fun savedFix(s: String?) = s?.split(',')?.takeIf { it.size == 4 }?.let {
    Fix(lat = it[0].toDouble(), lon = it[1].toDouble(), accuracy = it[2].toFloat(), time = it[3].toLong())
}

private const val MAX_ACC = 100f
/** For arriving and standing still, where a bigger accuracy makes the event easier: a 1 km guess counts as 100 m, so it can never "arrive". */
private fun acc(f: Fix) = if (f.accuracy < 0 || f.accuracy > MAX_ACC) MAX_ACC else f.accuracy
/** For heading away and leaving, where a bigger accuracy makes the event harder: the real one (unknown = 100 m). */
private fun realAcc(f: Fix) = if (f.accuracy < 0) MAX_ACC else f.accuracy

/**
 * Journeys (M11) = the trip timer with an optional destination (Trip keeps the timing: due, reminded, told). With a
 * destination this phone also watches its fixes (every 30 s, high accuracy): two in a row inside the
 * destination end the journey by itself; stopped for 10 minutes, or heading away for 10 minutes, asks "Are you OK?"
 * just like running late. No answer in 5 minutes: the people who get alerts are told (R o=1 w=<why>), never an
 * automatic SOS. Nobody is told a journey started.
 * State: tripDest (Spot), tripWhy, tripStill ("lat,lon,acc,time"), tripBest (m), tripAwayAt, tripIn, tripInAt.
 */
object Journey {
    const val LATE = 0
    const val STOPPED = 1
    const val AWAY = 2
    const val STOP_MS = 10 * 60_000L
    const val AWAY_MS = 10 * 60_000L
    const val STILL_M = 50.0 // moving less than this (beyond both accuracies) is standing still
    const val AWAY_M = 200.0 // further from the destination than the closest you've been, by this much
    const val CONFIRM_MS = 60_000L // the two fixes that confirm an arrival are at least this far apart
    const val ADD_MS = 15 * 60_000L
    private const val STALE_MS = 2 * 60_000L

    enum class Event { ARRIVED, ASKED }

    val KEYS = listOf("tripDest", "tripWhy", "tripStill", "tripBest", "tripAwayAt", "tripIn", "tripInAt", "tripOut", "tripReason")
    private val PROGRESS = listOf("tripStill", "tripBest", "tripAwayAt", "tripIn", "tripInAt")

    fun dest(prefs: SharedPreferences) = Spot.decode(prefs.getString("tripDest", null))

    /** What a viewer of the live map sees of a running journey (in the trail): "j=<due s>,<stage>[,<destination>]". */
    fun field(prefs: SharedPreferences): String? {
        val due = Trip.due(prefs).takeIf { it > 0 } ?: return null
        return "j=${due / 1000},${Trip.stage(prefs)}" + (dest(prefs)?.let { ",${it.encode()}" } ?: "")
    }

    /** Someone else's journey, from their trail. [due] unix s. */
    class Shared(val due: Long, val stage: Int, val dest: Spot?)

    fun parse(j: String?): Shared? {
        val p = j?.split(',', limit = 3) ?: return null
        return Shared(p[0].toLongOrNull() ?: return null, p.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 2) ?: return null, Spot.decode(p.getOrNull(2)))
    }
    fun why(prefs: SharedPreferences) = prefs.getInt("tripWhy", LATE)

    /**
     * Whether this phone should take a fix every 30 s: a journey with somewhere to get to, until people were told
     * (after that the normal 5-minute fixes still notice an arrival, without GPS running for ever).
     */
    fun tracking(prefs: SharedPreferences) = Trip.due(prefs) > 0 && dest(prefs) != null && !Trip.told(prefs)

    /** [reason]: a [JourneyReason] code, 0 = none. */
    fun start(prefs: SharedPreferences, now: Long, ms: Long, dest: Spot?, reason: Int = 0) {
        Trip.start(prefs, now, ms)
        prefs.edit(commit = true) {
            KEYS.forEach { remove(it) }
            dest?.let { putString("tripDest", it.encode()) }
        }
        JourneyReason.set(prefs, reason)
    }

    /** "I'm OK" before anyone was told: carry on (running late: 15 more minutes), watching afresh. */
    fun ok(prefs: SharedPreferences, now: Long) {
        if (Trip.due(prefs) == 0L || Trip.stage(prefs) != Trip.REMINDED) return
        val late = why(prefs) == LATE
        prefs.edit(commit = true) {
            putInt("tripStage", Trip.RUNNING)
            remove("tripReminded")
            remove("tripWhy")
            PROGRESS.forEach { remove(it) } // watched afresh: a long detour is asked about again only after 10 more minutes
            if (late) putLong("tripDue", maxOf(Trip.due(prefs), now) + ADD_MS)
        }
    }

    /** "Add 15 min", before anyone was told. It also answers a pending "Are you OK?" (they're using the app). */
    fun addTime(prefs: SharedPreferences, now: Long) {
        if (Trip.due(prefs) == 0L || Trip.told(prefs)) return
        if (Trip.stage(prefs) == Trip.REMINDED) {
            val late = why(prefs) == LATE
            ok(prefs, now) // running late: that already adds the 15 minutes
            if (late) return
        }
        prefs.edit(commit = true) { putLong("tripDue", Trip.due(prefs) + ADD_MS) }
    }

    private fun ask(prefs: SharedPreferences, now: Long, why: Int): Event {
        prefs.edit(commit = true) {
            putInt("tripStage", Trip.REMINDED)
            putLong("tripReminded", now)
            putInt("tripWhy", why)
        }
        return Event.ASKED
    }

    /** A saved fix during a journey. Arrival ends it (telling people only if they'd been told something). */
    suspend fun onFix(prefs: SharedPreferences, outbox: OutboxDao, fix: Fix, now: Long, c: CheckIn): Event? {
        val d = dest(prefs) ?: return null
        if (Trip.due(prefs) == 0L || now - fix.time > STALE_MS) return null
        val dist = d.metresTo(fix)
        // Only after having been clearly away from it: a journey started at its destination must not end by itself.
        if (dist - realAcc(fix) > d.radius + Places.EDGE_M && !prefs.getBoolean("tripOut", false)) prefs.edit(commit = true) { putBoolean("tripOut", true) }
        if (dist - acc(fix) <= d.radius && prefs.getBoolean("tripOut", false)) {
            val first = prefs.getLong("tripInAt", 0)
            if (prefs.getInt("tripIn", 0) == 0 || fix.time < first) {
                prefs.edit(commit = true) {
                    putInt("tripIn", 1)
                    putLong("tripInAt", fix.time)
                }
                return null
            }
            if (fix.time - first < CONFIRM_MS) return null
            val told = Trip.told(prefs)
            Trip.end(prefs)
            if (told) queueText(prefs, outbox, 'R', "o=0 a=1 " + c.encode(), now)
            return Event.ARRIVED
        }
        prefs.edit(commit = true) { remove("tripIn") }
        if (Trip.stage(prefs) != Trip.RUNNING) return null // asked already: waiting for the answer
        // Stopped: every fix for 10 minutes within 50 m of where it stopped (after both accuracies).
        val still = savedFix(prefs.getString("tripStill", null))
        if (still == null || still.time > fix.time || metres(still.lat, still.lon, fix.lat, fix.lon) - acc(still) - acc(fix) > STILL_M) {
            prefs.edit(commit = true) { putString("tripStill", fix.saved()) }
        } else if (fix.time - still.time >= STOP_MS) {
            return ask(prefs, now, STOPPED)
        }
        // Heading away: for 10 minutes, clearly further than the closest you can have been (the far edge of each fix).
        val best = prefs.getFloat("tripBest", -1f)
        when {
            best < 0 || dist + realAcc(fix) < best -> prefs.edit(commit = true) {
                putFloat("tripBest", (dist + realAcc(fix)).toFloat())
                remove("tripAwayAt")
            }
            dist - realAcc(fix) > best + AWAY_M -> {
                val since = prefs.getLong("tripAwayAt", 0)
                if (since == 0L || since > fix.time) prefs.edit(commit = true) { putLong("tripAwayAt", fix.time) }
                else if (fix.time - since >= AWAY_MS) return ask(prefs, now, AWAY)
            }
            else -> prefs.edit(commit = true) { remove("tripAwayAt") }
        }
        return null
    }
}

/**
 * Saved places (Home, Work, School...): on this phone only. Arriving or leaving tells the circles with
 * [People.PLACES] (a quiet "A" text: "e=1|0 n=<name> <check-in>"). It only counts after two fixes in a row on the
 * new side; "outside" means clearly outside (radius + 50 m, after the fix's accuracy), so jitter at the edge never
 * flips it. The first state after a place is made (or after a pause) is learnt silently.
 * Prefs: "places" (one Spot per line, id first), "place.<id>" = "<state>,<side voted for, -1 none>,<when>" (state 1 in, 0 out, -1 unknown).
 */
object Places {
    const val MIN_R = 100
    const val MAX_R = 500
    const val DEFAULT_R = 150
    const val MAX = 10
    const val EDGE_M = 50.0
    const val NAME_BYTES = 10 // what fits in a text next to a check-in

    class Place(val id: String, val spot: Spot)

    fun load(prefs: SharedPreferences): List<Place> = prefs.getString("places", "")!!.split('\n').mapNotNull { line ->
        val id = line.substringBefore(' ', "")
        Spot.decode(line.substringAfter(' ', "")).takeIf { id.isNotEmpty() }?.let { Place(id, it) }
    }

    private fun save(prefs: SharedPreferences, list: List<Place>) =
        prefs.edit(commit = true) { putString("places", list.joinToString("\n") { "${it.id} ${it.spot.encode()}" }) }

    /** Two places may not overlap: then "arrived at Home" and "left Work" could be the same step. */
    fun overlaps(list: List<Place>, id: String, s: Spot) = list.any { it.id != id && metres(it.spot.lat, it.spot.lon, s.lat, s.lon) < it.spot.radius + s.radius }

    /** Adds or changes one ([id] null = new). False if it would overlap another or there are too many. */
    fun put(prefs: SharedPreferences, id: String?, s: Spot): Boolean {
        val list = load(prefs)
        val spot = s.copy(radius = s.radius.coerceIn(MIN_R, MAX_R), name = s.name.trim().take(24).ifEmpty { "?" }) // lang-ok: the editor never saves an empty name
        if (overlaps(list, id ?: "", spot) || (id == null && list.size >= MAX)) return false
        val pid = id ?: b64(randomBytes(6))
        save(prefs, if (id == null) list + Place(pid, spot) else list.map { if (it.id == id) Place(id, spot) else it })
        prefs.edit(commit = true) { remove("place.$pid") } // learn where you are afresh
        return true
    }

    fun delete(prefs: SharedPreferences, id: String) {
        save(prefs, load(prefs).filter { it.id != id })
        prefs.edit(commit = true) { remove("place.$id") }
    }

    /** The name as sent: at most [NAME_BYTES] bytes of UTF-8, cut between whole characters (an emoji too), base64url. */
    fun nameField(name: String): String {
        var n = name
        while (n.toByteArray().size > NAME_BYTES) n = n.substring(0, n.offsetByCodePoints(n.length, -1))
        return b64(n.toByteArray())
    }

    /** "Mum got home" for Home, "Mum got to Work" for any other place, "Mum left Work" on the way out. */
    fun arrivalTitle(name: String, place: String, arrived: Boolean) = when {
        !arrived -> txt(R.string.place_left, name, place)
        place.equals("Home", ignoreCase = true) -> txt(R.string.place_got_home, name) // lang-ok: the place's own name
        else -> txt(R.string.place_got_to, name, place)
    }

    fun nameOf(field: String?) = field?.let { runCatching { String(b64d(it)) }.getOrNull() } ?: ""

    /**
     * Which side of [s] a fix is on: 1 inside (and sharp enough to say so), 0 clearly outside even at the near edge
     * of its real accuracy, null when it can't tell.
     */
    fun side(s: Spot, f: Fix): Int? {
        val d = s.metresTo(f)
        return when {
            d <= s.radius && realAcc(f) <= s.radius + EDGE_M -> 1
            d - realAcc(f) > s.radius + EDGE_M -> 0
            else -> null
        }
    }

    /** A saved fix: queues an "A" for each place just arrived at or left. Returns those (place, arrived). */
    suspend fun onFix(prefs: SharedPreferences, outbox: OutboxDao, fix: Fix, now: Long, c: CheckIn): List<Pair<Place, Boolean>> {
        val changed = mutableListOf<Pair<Place, Boolean>>()
        if (Pause.silent(prefs, now) || now - fix.time > 2 * 60_000L) return changed // paused, or an old fix
        for (p in load(prefs)) {
            // "<state>,<side voted for (-1 none)>,<when>": two votes for the same side, a minute apart, change it.
            val st = prefs.getString("place.${p.id}", null)?.split(',')?.mapNotNull { it.toLongOrNull() }?.takeIf { it.size == 3 } ?: listOf(-1L, -1L, 0L)
            val state = st[0].toInt()
            val side = side(p.spot, fix)
            val next = when {
                side == null || side == state -> "$state,-1,0" // can't tell, or where we already are: no change on the way
                st[1].toInt() != side || fix.time < st[2] -> "$state,$side,${fix.time}" // the first vote for this side
                fix.time - st[2] < Journey.CONFIRM_MS -> continue // too soon after the first
                else -> {
                    if (state != -1) changed += p to (side == 1)
                    "$side,-1,0"
                }
            }
            prefs.edit(commit = true) { putString("place.${p.id}", next) }
        }
        changed.forEach { (p, arrived) ->
            queueText(prefs, outbox, 'A', "e=${if (arrived) 1 else 0} n=${nameField(p.spot.name)} " + c.encode(), now)
        }
        return changed
    }
}
