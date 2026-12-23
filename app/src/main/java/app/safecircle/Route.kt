package app.safecircle

import android.content.SharedPreferences
import kotlin.math.roundToLong

// ---- Rules (Android-free, unit-tested) ----

/*
 * Trails (M11). A sealed "Y" message, internet only (never an SMS, so it may be bigger: [Messages.TRAIL_PLAIN]):
 *   [j=<journey>] q=<t>:<lat>:<lon>;<dt>:<dlat>:<dlon>;...
 * the sharer's saved fixes of the last 30 minutes, oldest first, the first point absolute and each next one as a
 * difference, in seconds and 1e-5 degrees (about 1 m). It sits at r/<room>/h/<dir>/x, overwritten each time.
 */
object Trail {
    const val WINDOW_MS = 30 * 60_000L // a trail carries the last 30 minutes
    const val KEEP_S = 7 * 24 * 3600L // received points are deleted after a week (user, 2026-10-25: enough to retrace someone who went missing)
    const val GAP_S = 15 * 60L // a longer gap breaks the line, so it never jumps straight across town
    private const val E5 = 100_000.0
    private const val SKEW_S = 60L
    private const val HEADER = 24 // "Y <id> <time> "

    private fun e5(d: Double) = (d * E5).roundToLong()

    private fun encode(points: List<TrailPoint>): String {
        if (points.isEmpty()) return ""
        val first = points[0]
        return buildString {
            append("${first.time}:${e5(first.lat)}:${e5(first.lon)}")
            points.zipWithNext { a, b -> append(";${b.time - a.time}:${e5(b.lat) - e5(a.lat)}:${e5(b.lon) - e5(a.lon)}") }
        }
    }

    /** The newest of [points] (oldest first) that fit, after the [extra] fields. */
    fun body(points: List<TrailPoint>, extra: String = ""): String {
        val room = Messages.TRAIL_PLAIN - HEADER - extra.length - 3
        val own = points.distinctBy { it.time } // two fixes in the same second: [decode] would refuse the whole trail
        var from = 0
        var q = encode(own)
        while (q.length > room) q = encode(own.subList(++from, own.size))
        return (if (extra.isEmpty()) "" else "$extra ") + "q=$q"
    }

    /** The points in a body, for [person]; null if it's malformed. */
    fun decode(body: String, person: String): List<TrailPoint>? {
        val q = fields(body)?.get("q") ?: return null
        if (q.isEmpty()) return emptyList()
        var t = 0L
        var lat = 0L
        var lon = 0L
        return q.split(';').mapIndexed { i, p ->
            val v = p.split(':').takeIf { it.size == 3 }?.map { it.toLongOrNull() ?: return null } ?: return null
            if (i == 0) {
                t = v[0]; lat = v[1]; lon = v[2]
            } else {
                if (v[0] <= 0 || v[0] > 365 * 86_400L) return null // oldest first, one point per second at most; capped so the sum can't wrap around
                t += v[0]; lat += v[1]; lon += v[2]
            }
            if (lat !in -9_000_000..9_000_000 || lon !in -18_000_000..18_000_000) return null
            TrailPoint(person, t, lat / E5, lon / E5)
        }
    }

    /** A genuine trail's points worth keeping: from the last [Trail.KEEP_S], none later than the message itself. [nowS] unix s. */
    fun accept(m: Message?, person: String, nowS: Long): List<TrailPoint>? {
        if (m == null || m.type != 'Y' || m.time > nowS + SKEW_S) return null
        return decode(m.body, person)?.filter { it.time in (nowS - KEEP_S)..(m.time + SKEW_S) }
    }

    /** The line to draw: [points] (oldest first) split wherever two are more than [GAP_S] apart. */
    fun segments(points: List<TrailPoint>): List<List<TrailPoint>> {
        val out = mutableListOf<MutableList<TrailPoint>>()
        points.forEach { p ->
            val last = out.lastOrNull()?.last()
            if (last == null || p.time - last.time > GAP_S) out += mutableListOf(p) else out.last() += p
        }
        return out
    }
}

/**
 * "Always share route": people whose circle has [People.ROUTE] get this phone's trail about every 30 s, not only
 * while their map is open. Same rules as live view otherwise (the switch, pauses, a hidden SOS shares silently).
 */
object Route {
    const val EVERY_MS = 30_000L // this phone's own fixes while sharing a route: high accuracy, every 30 s (was a minute)

    fun shares(p: SharedPreferences, now: Long) = Live.share(p, now, bit = People.ROUTE).let { it == Live.Share.YES || it == Live.Share.SILENT }

    /** What this phone shows ("Sharing your route with ..."), as if there were no hidden SOS, so a duress PIN changes nothing. */
    fun shown(p: SharedPreferences, now: Long) = Live.share(p, now, cover = true, bit = People.ROUTE) == Live.Share.YES

    /** The service's location rhythm goes to every 30 s while anyone gets the route. */
    fun active(prefs: SharedPreferences, now: Long) = People.confirmed(prefs).any { shares(it, now) }
}
