package app.safecircle

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToLong

// ---- Rules (Android-free, unit-tested) ----

/**
 * A day of saved points as people think of it: places they stopped at, the trips between them, and the times nothing
 * was saved. Only for showing: the saved points themselves are never changed. Standing still wobbles (indoors by 100 m
 * and more), so a stop is one dot instead of a scribble, and a trip is a smooth line instead of a jagged one.
 */
object RouteDay {
    const val STILL_M = 120.0 // this close together is the same spot
    const val STAY_S = 5 * 60L // shorter than this is part of the trip (a traffic light, a shop door)
    private const val BLIP_S = 180L // away for less than this, then back: the phone was wrong, not you
    private const val BLIP_M = 400.0 // ... unless it says you were further away than that
    private const val LONE_S = 120L // one point away and back within this, from lying still to lying still: the phone was wrong
    private const val LONE_M = 150.0
    private const val SLOW_S = 20 * 60L
    private const val SMOOTH_M = 12.0 // a bend smaller than this isn't drawn

    sealed interface Part { val from: Long; val to: Long } // unix s

    /** Stood still at a spot. */
    data class Stop(val lat: Double, val lon: Double, override val from: Long, override val to: Long) : Part

    /** On the way: [line] is ready to draw and runs from stop to stop; [points] are the saved ones it was made from. */
    data class Trip(val line: List<TrailPoint>, val metres: Double, override val from: Long, override val to: Long, val points: List<TrailPoint> = emptyList()) : Part

    /** Nothing was saved (phone off, no signal for a received route): never drawn as a line, never counted as a stop. */
    data class Gap(override val from: Long, override val to: Long) : Part

    /** The parts of [points] (oldest first), in order. */
    fun of(points: List<TrailPoint>): List<Part> {
        val out = mutableListOf<Part>()
        Trail.segments(withoutJumps(points)).forEach { seg ->
            out.lastOrNull()?.let { out += Gap(it.to, seg.first().time) }
            out += parts(seg).takeUnless { p -> p.all { it is Trip } && seg.all { metres(seg[0].lat, seg[0].lon, it.lat, it.lon) <= STILL_M } }
                ?: listOf(Stop(seg.last().lat, seg.last().lon, seg.first().time, seg.last().time)) // seen for a moment between two gaps, or just now
        }
        return out
    }

    private fun parts(p: List<TrailPoint>): List<Part> {
        val raw = mutableListOf<Any>() // Stop, or the points of a trip
        var trip = mutableListOf<TrailPoint>()
        var i = 0
        while (i < p.size) {
            val last = stayEnd(p, i)
            val still = if (p[last].time - p[i].time >= STAY_S) stop(p, i, last) else null
            if (still == null) {
                trip += p[i++]
                continue
            }
            if (trip.isNotEmpty()) { raw.add(trip); trip = mutableListOf() }
            val before = raw.lastOrNull() as? Stop
            // The same place twice with nothing in between is one stop.
            if (before != null && metres(before.lat, before.lon, still.lat, still.lon) <= 2 * STILL_M) {
                val longer = if (before.to - before.from >= still.to - still.from) before else still
                raw[raw.lastIndex] = longer.copy(from = before.from, to = still.to)
            } else raw += still
            i = last + 1
        }
        if (trip.isNotEmpty()) raw.add(trip)
        val out = mutableListOf<Part>()
        raw.forEachIndexed { n, r ->
            if (r is Stop) {
                val prev = raw.getOrNull(n - 1) as? Stop // two places with no point in between: still a way from one to the other
                if (prev != null) trip(listOf(prev.end(), r.start()))?.let { out += it }
                out += r
            } else {
                @Suppress("UNCHECKED_CAST") val own = r as List<TrailPoint>
                trip(listOfNotNull((raw.getOrNull(n - 1) as? Stop)?.end()) + own + listOfNotNull((raw.getOrNull(n + 1) as? Stop)?.start()))?.let { out += it }
            }
        }
        return out
    }

    private fun Stop.start() = TrailPoint("", from, lat, lon)
    private fun Stop.end() = TrailPoint("", to, lat, lon)

    /** The last point still at the spot where point [i] is (a short blip away and back doesn't end it). */
    private fun stayEnd(p: List<TrailPoint>, i: Int): Int {
        var lat = p[i].lat
        var lon = p[i].lon
        var n = 1
        var last = i
        for (j in i + 1..p.lastIndex) {
            val away = metres(lat, lon, p[j].lat, p[j].lon)
            if (away <= STILL_M) {
                n = (n + 1).coerceAtMost(200)
                lat += (p[j].lat - lat) / n
                lon += (p[j].lon - lon) / n
                last = j
            } else if (away > BLIP_M || (p[j].time - p[last].time > BLIP_S && j - last > 1)) break
        }
        return last
    }

    /**
     * The stop from [i] to [last], or null when it was really a slow walk (its first half is somewhere else than its
     * second). Only for a short one: nobody walks on for longer within [STILL_M], but two buildings side by side look the same.
     */
    private fun stop(p: List<TrailPoint>, i: Int, last: Int): Stop? {
        val all = p.subList(i, last + 1)
        val (a, b) = all.chunked((all.size + 1) / 2).let { it[0] to it.getOrElse(1) { _ -> all } }
        if (p[last].time - p[i].time < SLOW_S && metres(a.mid { it.lat }, a.mid { it.lon }, b.mid { it.lat }, b.mid { it.lon }) > STILL_M / 2) return null
        return Stop(all.mid { it.lat }, all.mid { it.lon }, p[i].time, p[last].time)
    }

    /** The middle value: one wild point doesn't move it. */
    private inline fun List<TrailPoint>.mid(of: (TrailPoint) -> Double) = map(of).sorted()[size / 2]

    private fun trip(p: List<TrailPoint>): Trip? {
        if (p.size < 2) return null
        val s = simplify(p)
        return Trip(smooth(s), s.zipWithNext { a, b -> metres(a.lat, a.lon, b.lat, b.lon) }.sum(), p.first().time, p.last().time, p)
    }

    /**
     * Without the points nobody was at: far off and straight back again, faster than any turn-round; or one lone point
     * away while the phone lay in one place before and after (indoors it guesses from Wi-Fi and cell towers, and says it's
     * sure). The newest point always stays: it may be the last one ever saved. [loose] still shows the others.
     */
    private fun withoutJumps(p: List<TrailPoint>): List<TrailPoint> {
        val out = mutableListOf<TrailPoint>()
        p.forEachIndexed { i, x ->
            val a = out.lastOrNull()
            val b = p.getOrNull(i + 1)
            if (a != null && b != null) {
                val there = metres(a.lat, a.lon, x.lat, x.lon)
                val back = metres(x.lat, x.lon, b.lat, b.lon)
                val fast = there > 20 * (x.time - a.time) && back > 20 * (b.time - x.time) // metres per second
                val lone = b.time - a.time <= LONE_S && minOf(there, back) > LONE_M && metres(a.lat, a.lon, b.lat, b.lon) <= STILL_M &&
                    listOfNotNull(out.getOrNull(out.size - 2), p.getOrNull(i + 2)).let { l -> l.isNotEmpty() && l.all { metres(a.lat, a.lon, it.lat, it.lon) <= STILL_M } }
                if (lone || fast && metres(a.lat, a.lon, b.lat, b.lon) < minOf(there, back) / 2) return@forEachIndexed
            }
            out += x
        }
        return out
    }

    /** Douglas-Peucker: only the points that make a bend of [SMOOTH_M] or more. */
    private fun simplify(p: List<TrailPoint>): List<TrailPoint> {
        val keep = BooleanArray(p.size).also { it[0] = true; it[p.lastIndex] = true }
        val todo = ArrayDeque(listOf(0 to p.lastIndex))
        while (todo.isNotEmpty()) {
            val (a, b) = todo.removeLast()
            val far = (a + 1 until b).maxByOrNull { off(p[a], p[b], p[it]) } ?: continue
            if (off(p[a], p[b], p[far]) <= SMOOTH_M) continue
            keep[far] = true
            todo += a to far
            todo += far to b
        }
        return p.filterIndexed { i, _ -> keep[i] }
    }

    /** Metres from [x] to the straight line from [a] to [b]. */
    private fun off(a: TrailPoint, b: TrailPoint, x: TrailPoint): Double {
        val k = cos(Math.toRadians(a.lat))
        val bx = (b.lon - a.lon) * k; val by = b.lat - a.lat
        val px = (x.lon - a.lon) * k; val py = x.lat - a.lat
        val len = bx * bx + by * by
        val t = if (len == 0.0) 0.0 else ((px * bx + py * by) / len).coerceIn(0.0, 1.0)
        return hypot(px - t * bx, py - t * by) * 111_320
    }

    /** Chaikin: rounds every corner off a little, three times; the ends stay where they are. */
    private fun smooth(p: List<TrailPoint>): List<TrailPoint> {
        var c = p
        repeat(3) {
            if (c.size > 2) c = listOf(c.first()) + c.zipWithNext { a, b -> listOf(between(a, b, 0.25), between(a, b, 0.75)) }.flatten() + c.last()
        }
        return c
    }

    private fun between(a: TrailPoint, b: TrailPoint, f: Double) =
        TrailPoint(a.person, a.time + ((b.time - a.time) * f).roundToLong(), a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f)

    /** [trip] drawn along the streets of [roads] where they lead, else as it was. */
    fun onRoads(trip: Trip, roads: Roads): Trip =
        roads.snap(trip.points)?.let { l -> trip.copy(line = l, metres = l.zipWithNext { a, b -> metres(a.lat, a.lon, b.lat, b.lon) }.sum()) } ?: trip

    /** The lines to draw, one per trip. */
    fun lines(parts: List<Part>) = parts.filterIsInstance<Trip>().map { it.line }

    /** The same trips through the points as the phone saved them. */
    fun recorded(parts: List<Part>) = parts.filterIsInstance<Trip>().map { it.points }

    /** The saved points that are in no trip and away from every stop: the phone said so for a moment, so they aren't kept from view. */
    fun loose(points: List<TrailPoint>, parts: List<Part>): List<TrailPoint> {
        val trips = parts.filterIsInstance<Trip>().flatMapTo(HashSet()) { t -> t.points.map { it.time } }
        val stops = parts.filterIsInstance<Stop>()
        return points.filter { p -> p.time !in trips && stops.none { metres(it.lat, it.lon, p.lat, p.lon) <= STILL_M } }
    }

    /** How far [p] is from the nearest stop or trip of the day, metres. */
    fun off(p: TrailPoint, parts: List<Part>) = parts.minOfOrNull { part ->
        when (part) {
            is Stop -> metres(part.lat, part.lon, p.lat, p.lon)
            is Trip -> part.points.minOf { metres(it.lat, it.lon, p.lat, p.lon) }
            is Gap -> Double.MAX_VALUE
        }
    } ?: 0.0

    fun km(parts: List<Part>) = parts.filterIsInstance<Trip>().sumOf { it.metres } / 1000

    /**
     * One dot on the map: every time they stopped at about the same spot. [name] = a saved place's, else null and
     * [number] counts the unnamed ones from 1. [last]: the day ends here. [faint]: a loose point ([loose]), no stop.
     */
    data class Dot(val lat: Double, val lon: Double, val stops: List<Stop>, val name: String?, val number: Int, val last: Boolean = false, val faint: Boolean = false)

    /** The dots of a day, in the order they were first reached. */
    fun dots(parts: List<Part>, places: List<Spot> = emptyList()): List<Dot> {
        val groups = mutableListOf<MutableList<Stop>>()
        parts.filterIsInstance<Stop>().forEach { s ->
            val g = groups.firstOrNull { metres(it[0].lat, it[0].lon, s.lat, s.lon) <= 1.5 * STILL_M }
            if (g != null) g += s else groups += mutableListOf(s)
        }
        var n = 0
        return groups.map { g ->
            val main = g.maxBy { it.to - it.from }
            val place = places.filter { it.name.isNotBlank() && metres(it.lat, it.lon, main.lat, main.lon) <= maxOf(it.radius.toDouble(), STILL_M) }
                .minByOrNull { metres(it.lat, it.lon, main.lat, main.lon) }
            Dot(main.lat, main.lon, g, place?.name, if (place == null) ++n else 0, last = g.last() == parts.last())
        }
    }

    /** Where they were at [time] (unix s): the nearest saved point, unless nothing was saved within [Trail.GAP_S] of it. */
    fun at(points: List<TrailPoint>, time: Long) = points.minByOrNull { kotlin.math.abs(it.time - time) }?.takeIf { kotlin.math.abs(it.time - time) <= Trail.GAP_S }

    /** "45 min", "3 h", "1 h 51 min". */
    fun length(s: Long): Txt {
        val min = ((s + 30) / 60).toInt().coerceAtLeast(1)
        return when {
            min < 60 -> txt(R.string.minutes_short, min)
            min % 60 == 0 -> txt(R.string.hours_short, min / 60)
            else -> txt(R.string.route_hours_minutes, min / 60, min % 60)
        }
    }
}
