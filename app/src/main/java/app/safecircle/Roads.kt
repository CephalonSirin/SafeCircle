package app.safecircle

import java.util.PriorityQueue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sinh
import kotlin.math.tan

// ---- Rules (Android-free, unit-tested) ----

/**
 * Puts a trip on the streets it was most likely made on. Everything happens on this phone, with the same map tiles the
 * map itself is drawn from ([RoadTiles]): the route is never sent anywhere. Only for drawing; where no street fits
 * (a park, a field, a new road) the line stays as it was recorded.
 *
 * How: every point may belong to a few streets near it; the best chain is the one whose streets are close to the points
 * and whose way along the streets is about as long as the way between the points (a hidden Markov model, Newson & Krumm 2009).
 */
class Roads(tiles: List<Tile>, near: List<TrailPoint>) {
    /** One map tile's streets, in its own units. */
    class Tile(val x: Int, val y: Int, val lines: List<IntArray>) // x0, y0, x1, y1, ...

    private class Edge(val a: Int, val b: Int, val length: Double)
    /** A place on [edge], [at] metres from its start. */
    private class Spot(val edge: Int, val at: Double, val x: Double, val y: Double, val off: Double)

    private val lat0 = near.firstOrNull()?.lat ?: 0.0
    private val unit = 2 * PI * 6378137.0 * cos(Math.toRadians(lat0)) / WORLD // metres in one tile unit, here
    private val x0 = near.firstOrNull()?.let { floor(gx(it.lon)) } ?: 0.0
    private val y0 = near.firstOrNull()?.let { floor(gy(it.lat)) } ?: 0.0
    private val xs = ArrayList<Double>()
    private val ys = ArrayList<Double>()
    private val edges = ArrayList<Edge>()
    private val out = ArrayList<MutableList<Int>>() // the edges at each node
    private val grid = HashMap<Long, MutableList<Int>>() // edges by square

    private fun px(p: TrailPoint) = (gx(p.lon) - x0) * unit
    private fun py(p: TrailPoint) = (gy(p.lat) - y0) * unit
    private fun cell(cx: Int, cy: Int) = (cx.toLong() shl 32) xor (cy.toLong() and 0xffffffffL)
    private fun c(v: Double) = floor(v / CELL).toInt()

    init {
        // Only the streets along the way: every square within reach of the line between the points.
        val wanted = HashSet<Long>()
        val mark = { x: Double, y: Double -> for (i in -REACH..REACH) for (j in -REACH..REACH) wanted += cell(c(x) + i, c(y) + j) }
        near.zipWithNext { a, b ->
            val way = hypot(px(b) - px(a), py(b) - py(a))
            val steps = if (way > FAR) 1 else (way / CELL).toInt() + 1 // a jump: only its two ends, or its millions of squares fill the memory
            for (s in 0..steps) mark(px(a) + (px(b) - px(a)) * s / steps, py(a) + (py(b) - py(a)) * s / steps)
        }
        val ids = HashMap<Long, Int>()
        val node = { gx: Long, gy: Long ->
            ids.getOrPut(gx * WORLD.toLong() + gy) { xs += (gx - x0) * unit; ys += (gy - y0) * unit; xs.size - 1 }
        }
        val segs = ArrayList<IntArray>()
        val ends = HashSet<Int>()
        for (t in tiles) for (l in t.lines) {
            for (i in 0 until l.size - 3 step 2) {
                val ax = t.x.toLong() * EXTENT + l[i]; val ay = t.y.toLong() * EXTENT + l[i + 1]
                val bx = t.x.toLong() * EXTENT + l[i + 2]; val by = t.y.toLong() * EXTENT + l[i + 3]
                // Any part of it on the way counts: a long straight road may have its corners far off.
                val x = (ax - x0) * unit; val y = (ay - y0) * unit
                val dx = (bx - ax) * unit; val dy = (by - ay) * unit
                val steps = (hypot(dx, dy) / CELL).toInt() + 1
                if ((0..steps).none { cell(c(x + dx * it / steps), c(y + dy * it / steps)) in wanted }) continue
                val m = node(ax, ay)
                val n = node(bx, by)
                if (m != n) segs += intArrayOf(m, n)
                if (i == 0) ends += m
                if (i + 4 >= l.size - 1) ends += n
            }
        }
        // A side street often ends on the middle of another one (or a street is cut at a tile's edge): join them there.
        val byCell = HashMap<Long, MutableList<Int>>()
        segs.forEachIndexed { i, s -> cells(s[0], s[1]) { byCell.getOrPut(it) { ArrayList() } += i } }
        val cuts = HashMap<Int, MutableList<Pair<Double, Int>>>()
        for (n in ends) byCell[cell(c(xs[n]), c(ys[n]))]?.forEach { i ->
            val s = segs[i]
            if (s[0] != n && s[1] != n) {
                val (t, d) = project(xs[n], ys[n], s[0], s[1])
                if (d <= JOIN) cuts.getOrPut(i) { ArrayList() } += t to n
            }
        }
        repeat(xs.size) { out += ArrayList<Int>(3) }
        segs.forEachIndexed { i, s ->
            var from = s[0]
            for ((_, n) in cuts[i].orEmpty().sortedBy { it.first }) { edge(from, n); from = n }
            edge(from, s[1])
        }
    }

    private fun edge(a: Int, b: Int) {
        if (a == b) return
        val e = edges.size
        edges += Edge(a, b, hypot(xs[a] - xs[b], ys[a] - ys[b]))
        out[a] += e
        out[b] += e
        cells(a, b) { grid.getOrPut(it) { ArrayList() } += e }
    }

    private inline fun cells(a: Int, b: Int, use: (Long) -> Unit) {
        for (i in c(minOf(xs[a], xs[b]) - JOIN)..c(maxOf(xs[a], xs[b]) + JOIN)) for (j in c(minOf(ys[a], ys[b]) - JOIN)..c(maxOf(ys[a], ys[b]) + JOIN)) use(cell(i, j))
    }

    /** How far along [a]-[b] (0..1) the point is, and how far off. */
    private fun project(x: Double, y: Double, a: Int, b: Int): Pair<Double, Double> {
        val dx = xs[b] - xs[a]; val dy = ys[b] - ys[a]
        val len = dx * dx + dy * dy
        val t = if (len == 0.0) 0.0 else (((x - xs[a]) * dx + (y - ys[a]) * dy) / len).coerceIn(0.0, 1.0)
        return t to hypot(x - xs[a] - t * dx, y - ys[a] - t * dy)
    }

    private fun spots(p: TrailPoint, reach: Double): List<Spot> {
        val x = px(p); val y = py(p)
        val seen = HashSet<Int>()
        val n = (reach / CELL).toInt() + 1
        for (i in -n..n) for (j in -n..n) grid[cell(c(x) + i, c(y) + j)]?.let { seen += it }
        return seen.mapNotNull { e ->
            val (t, d) = project(x, y, edges[e].a, edges[e].b)
            if (d > reach) null else Spot(e, t * edges[e].length, xs[edges[e].a] + t * (xs[edges[e].b] - xs[edges[e].a]), ys[edges[e].a] + t * (ys[edges[e].b] - ys[edges[e].a]), d)
        }.sortedBy { it.off }.take(CHOICES)
    }

    /** The shortest ways along the streets from [s], up to [limit] metres: distance and where from, per node. */
    private fun ways(s: Spot, limit: Double): Pair<HashMap<Int, Double>, HashMap<Int, Int>> {
        val dist = HashMap<Int, Double>()
        val from = HashMap<Int, Int>()
        val todo = PriorityQueue<Pair<Double, Int>>(compareBy { it.first })
        val e = edges[s.edge]
        dist[e.a] = s.at; dist[e.b] = e.length - s.at
        todo += s.at to e.a; todo += (e.length - s.at) to e.b
        while (todo.isNotEmpty()) {
            val (d, n) = todo.poll()!!
            if (d > dist[n]!!) continue
            for (i in out[n]) {
                val o = edges[i]
                val m = if (o.a == n) o.b else o.a
                val nd = d + o.length
                if (nd <= limit && nd < (dist[m] ?: Double.MAX_VALUE)) { dist[m] = nd; from[m] = n; todo += nd to m }
            }
        }
        return dist to from
    }

    private fun between(a: Spot, b: Spot, dist: Map<Int, Double>): Double {
        val e = edges[b.edge]
        val round = minOf(dist[e.a]?.plus(b.at) ?: Double.MAX_VALUE, dist[e.b]?.plus(e.length - b.at) ?: Double.MAX_VALUE)
        return if (a.edge == b.edge) minOf(abs(a.at - b.at), round) else round
    }

    private fun path(a: Spot, b: Spot, dist: Map<Int, Double>, from: Map<Int, Int>): List<Int> {
        val e = edges[b.edge]
        val viaA = dist[e.a]?.plus(b.at) ?: Double.MAX_VALUE
        val viaB = dist[e.b]?.plus(e.length - b.at) ?: Double.MAX_VALUE
        if (a.edge == b.edge && abs(a.at - b.at) <= minOf(viaA, viaB)) return emptyList()
        val nodes = ArrayList<Int>()
        var n: Int? = if (viaA <= viaB) e.a else e.b
        while (n != null) { nodes += n; n = from[n] }
        return nodes.asReversed()
    }

    /** The [i]th point's choices: what the best chain up to each costs, the step and choice before it, and the nodes in between. */
    private class Step(val i: Int, val spots: List<Spot>, val cost: DoubleArray) {
        val from = arrayOfNulls<Step>(spots.size)
        val back = IntArray(spots.size)
        val via = Array<List<Int>>(spots.size) { emptyList() }
    }

    /**
     * The line of [points] along the streets; where no street fits, straight from point to point. Null when none fits
     * anywhere. It starts and ends exactly at the first and last point (a stop is in a house, not on the street).
     */
    fun snap(points: List<TrailPoint>): List<TrailPoint>? {
        if (points.size < 2 || edges.isEmpty()) return null
        val p = ArrayList<TrailPoint>() // waiting at a light says nothing new
        points.forEach { if (p.isEmpty() || metres(p.last().lat, p.last().lon, it.lat, it.lon) >= STEP) p += it }
        if (p.last() !== points.last()) { if (p.size > 1) p.removeAt(p.lastIndex); p += points.last() }
        val line = arrayListOf(points.first())
        var fits = false
        var i = 0
        while (i < p.size) {
            val first = spots(p, i)
            if (first.isEmpty()) { line += p[i++]; continue }
            val run = arrayListOf(Step(i, first, off(first, p, i)))
            while (true) {
                val last = run.last().i
                run += (last + 1..minOf(last + 1 + SKIP, p.lastIndex)).firstNotNullOfOrNull { step(run, p, it) } ?: break
            }
            if (run.size > 1) { line += trace(run.last()); fits = true } else line += p[i]
            i = run.last().i + 1 // no street leads on from there: straight across
        }
        line += points.last()
        return if (fits) times(line, points.first().time, points.last().time) else null
    }

    /** A trip's ends are stops, indoors: often further off. */
    private fun end(p: List<TrailPoint>, i: Int) = i == 0 || i == p.lastIndex
    private fun spots(p: List<TrailPoint>, i: Int) = spots(p[i], if (end(p, i)) END_NEAR else NEAR)

    /** What being off the street costs. */
    private fun off(s: List<Spot>, p: List<TrailPoint>, i: Int) = (if (end(p, i)) END_SIGMA else SIGMA).let { m -> DoubleArray(s.size) { s[it].off * s[it].off / (2 * m * m) } }

    /**
     * On to point [i] from the end of [run], or null when no street leads there in the time it took. One or two points
     * before it may be left out, at a price: they were the phone being wrong. Never one far from the way.
     */
    private fun step(run: List<Step>, p: List<TrailPoint>, i: Int): Step? {
        val s = spots(p, i)
        if (s.isEmpty()) return null
        val near = off(s, p, i)
        val step = Step(i, s, DoubleArray(s.size) { Double.MAX_VALUE })
        for (last in run.asReversed()) {
            val skipped = i - last.i - 1
            if (skipped > SKIP) break
            val q = p[last.i]
            if ((last.i + 1 until i).any { aside(q, p[i], p[it]) > ASIDE }) continue
            val straight = metres(q.lat, q.lon, p[i].lat, p[i].lon)
            val limit = maxOf(1.3 * straight, minOf(FASTEST * (p[i].time - q.time), DETOUR * straight)) + SLACK
            last.spots.forEachIndexed { h, a ->
                if (last.cost[h] == Double.MAX_VALUE) return@forEachIndexed
                val (dist, from) = ways(a, limit)
                s.forEachIndexed { j, b ->
                    val way = between(a, b, dist)
                    if (way > limit) return@forEachIndexed
                    val total = last.cost[h] + near[j] + abs(way - straight) / BETA + skipped * SKIP_COST
                    if (total < step.cost[j]) { step.cost[j] = total; step.from[j] = last; step.back[j] = h; step.via[j] = path(a, b, dist, from) }
                }
            }
        }
        return step.takeIf { it.from.any { f -> f != null } }
    }

    /** How far [x] is from the straight way from [a] to [b]. */
    private fun aside(a: TrailPoint, b: TrailPoint, x: TrailPoint): Double {
        val dx = px(b) - px(a); val dy = py(b) - py(a)
        val len = dx * dx + dy * dy
        val t = if (len == 0.0) 0.0 else (((px(x) - px(a)) * dx + (py(x) - py(a)) * dy) / len).coerceIn(0.0, 1.0)
        return hypot(px(x) - px(a) - t * dx, py(x) - py(a) - t * dy)
    }

    /** The best chain that ends at [last], as a line. */
    private fun trace(last: Step): List<TrailPoint> {
        val back = ArrayList<Pair<Double, Double>>()
        var s: Step? = last
        var j = last.cost.indices.minBy { last.cost[it] }
        while (s != null) {
            back += s.spots[j].x to s.spots[j].y
            s.via[j].asReversed().forEach { back += xs[it] to ys[it] }
            val h = s.back[j]
            s = s.from[j]
            j = h
        }
        return withoutSpurs(back.asReversed()).map { (x, y) -> TrailPoint("", 0, lat(y / unit + y0), (x / unit + x0) / WORLD * 360 - 180) }
    }

    /** Without the ways of up to [SPUR] into a side street and straight back out. */
    private fun withoutSpurs(l: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val kept = ArrayList<Pair<Double, Double>>()
        val gone = ArrayList<Double>() // how long the way already cut off behind each kept point is
        val far = { a: Pair<Double, Double>, b: Pair<Double, Double> -> hypot(a.first - b.first, a.second - b.second) }
        for (p in l) {
            if (kept.isNotEmpty() && far(kept.last(), p) < 0.5) continue
            kept += p
            gone += 0.0
            while (kept.size >= 3 && far(kept[kept.size - 1], kept[kept.size - 3]) < 0.5) {
                val n = kept.size
                val deep = gone[n - 2] + far(kept[n - 2], kept[n - 3])
                if (deep > SPUR) break
                kept.removeAt(n - 1); kept.removeAt(n - 2)
                gone.removeAt(n - 1); gone.removeAt(n - 2)
                gone[n - 3] = maxOf(gone[n - 3], deep)
            }
        }
        return kept
    }

    private fun length(l: List<TrailPoint>) = l.zipWithNext { a, b -> metres(a.lat, a.lon, b.lat, b.lon) }.sum()

    /** The times spread along the line, so it still runs forward. */
    private fun times(l: List<TrailPoint>, from: Long, to: Long): List<TrailPoint> {
        val all = length(l).coerceAtLeast(1.0)
        var d = 0.0
        return l.mapIndexed { i, p ->
            if (i > 0) d += metres(l[i - 1].lat, l[i - 1].lon, p.lat, p.lon)
            p.copy(time = from + ((to - from) * (d / all).coerceAtMost(1.0)).toLong())
        }
    }

    companion object {
        const val ZOOM = 14 // the map's most detailed tiles
        const val EXTENT = 4096
        private const val WORLD = (1 shl ZOOM).toDouble() * EXTENT
        private const val CELL = 60.0
        private const val REACH = 7 // squares: a street this far off the straight line between two points still counts
        private const val FAR = 200_000.0 // metres: wider than any of [areas], so there are no tiles in between
        private const val NEAR = 55.0
        private const val CHOICES = 8
        private const val SIGMA = 14.0 // how far off a point usually is, metres
        private const val BETA = 35.0 // how much longer than straight a street usually is between two points
        private const val STEP = 25.0
        private const val SPUR = 100.0 // into a side street and straight back, no further than this: one point that was off
        private const val SLACK = 60.0
        private const val DETOUR = 4.0 // a longer way round than this isn't believed
        private const val FASTEST = 25.0 // ... nor one that needs more than this, metres per second, unless it's nearly straight
        private const val SKIP = 2 // points in a row that may be left out
        private const val SKIP_COST = 9.0 // each: about 300 m of going round
        private const val ASIDE = 300.0
        private const val END_NEAR = 150.0
        private const val END_SIGMA = 40.0
        private const val JOIN = 3.0

        private fun gx(lon: Double) = (lon + 180) / 360 * WORLD
        private fun gy(lat: Double) = Math.toRadians(lat).let { (1 - ln(tan(it) + 1 / cos(it)) / PI) / 2 * WORLD }
        private fun lat(gy: Double) = Math.toDegrees(atan(sinh(PI * (1 - 2 * gy / WORLD))))

        /** The tiles covering all of [points], a street's width around: the whole rectangle, so not even the map server sees which way it went. */
        fun tiles(points: List<TrailPoint>): List<Pair<Int, Int>> {
            if (points.isEmpty()) return emptyList()
            val m = 0.004
            val x = (gx(points.minOf { it.lon } - m) / EXTENT).toInt()..(gx(points.maxOf { it.lon } + m) / EXTENT).toInt()
            val y = (gy(points.maxOf { it.lat } + m) / EXTENT).toInt()..(gy(points.minOf { it.lat } - m) / EXTENT).toInt()
            return x.flatMap { a -> y.map { b -> a to b } }
        }

        /**
         * [points] as areas of at most [most] tiles each, one after the other along the way: a long trip is asked for piece
         * by piece, each still a whole rectangle. A jump too wide for one area (a flight) has none: no street was taken there.
         */
        fun areas(points: List<TrailPoint>, most: Int): List<List<Pair<Int, Int>>> {
            val out = ArrayList<List<Pair<Int, Int>>>()
            var from = 0
            while (from < points.size) {
                var n = 0 // points further on that still fit
                var minLat = points[from].lat; var maxLat = minLat
                var minLon = points[from].lon; var maxLon = minLon
                var area = tiles(listOf(points[from]))
                for (i in from + 1..points.lastIndex) {
                    val p = points[i]
                    minLat = minOf(minLat, p.lat); maxLat = maxOf(maxLat, p.lat)
                    minLon = minOf(minLon, p.lon); maxLon = maxOf(maxLon, p.lon)
                    val corners = listOf(TrailPoint("", 0, minLat, minLon), TrailPoint("", 0, maxLat, maxLon))
                    if (count(corners) > most) break
                    area = tiles(corners)
                    n++
                }
                out += area
                from += n.coerceAtLeast(1) // the next one starts at the last point, so the way across is in one of them
                if (from == points.lastIndex && n > 0) break
            }
            return out
        }

        /** The tiles the way through [points] runs in, and those next to them. */
        fun beside(points: List<TrailPoint>): Set<Pair<Int, Int>> {
            val out = HashSet<Pair<Int, Int>>()
            fun add(x: Double, y: Double) { for (i in -1..1) for (j in -1..1) out += (x / EXTENT).toInt() + i to (y / EXTENT).toInt() + j }
            points.forEach { add(gx(it.lon), gy(it.lat)) }
            points.zipWithNext { a, b ->
                val steps = (hypot(gx(b.lon) - gx(a.lon), gy(b.lat) - gy(a.lat)) / EXTENT).toInt() + 1
                for (s in 1 until steps) add(gx(a.lon) + (gx(b.lon) - gx(a.lon)) * s / steps, gy(a.lat) + (gy(b.lat) - gy(a.lat)) * s / steps)
            }
            return out
        }

        /** How many [tiles] there would be, without making them (a flight has millions). */
        private fun count(points: List<TrailPoint>): Long {
            val m = 0.004
            val w = (gx(points.maxOf { it.lon } + m) / EXTENT).toLong() - (gx(points.minOf { it.lon } - m) / EXTENT).toLong() + 1
            val h = (gy(points.minOf { it.lat } - m) / EXTENT).toLong() - (gy(points.maxOf { it.lat } + m) / EXTENT).toLong() + 1
            return w * h
        }

        private val NOT_STREETS = setOf("rail", "transit", "ferry", "aerialway", "pier", "raceway")

        /** The streets and paths in a map tile (Mapbox vector tile, layer "transportation"). */
        fun read(x: Int, y: Int, data: ByteArray): Tile {
            val lines = ArrayList<IntArray>()
            Proto(data).each { field, tile ->
                if (field != 3) return@each
                var name = ""
                val features = ArrayList<Proto>()
                val keys = ArrayList<String>()
                val values = ArrayList<String>()
                tile.bytes().each { f, l ->
                    when (f) {
                        1 -> name = l.bytes().text()
                        2 -> features += l.bytes()
                        3 -> keys += l.bytes().text()
                        4 -> { var v = ""; l.bytes().each { g, s -> if (g == 1) v = s.bytes().text() }; values += v }
                    }
                }
                if (name != "transportation") return@each
                val kind = keys.indexOf("class")
                features.forEach { feature ->
                    var type = 0
                    var tags = IntArray(0)
                    var shape = IntArray(0)
                    feature.each { f, v -> when (f) { 2 -> tags = v.bytes().ints(); 3 -> type = v.number().toInt(); 4 -> shape = v.bytes().ints() } }
                    val cls = (0 until tags.size - 1 step 2).firstOrNull { tags[it] == kind }?.let { values.getOrNull(tags[it + 1]) }
                    if (type == 2 && cls !in NOT_STREETS) lines(shape, lines)
                }
            }
            return Tile(x, y, lines)
        }

        /** Drawing commands to points: move (1) starts a line, line (2) goes on. */
        private fun lines(shape: IntArray, to: MutableList<IntArray>) {
            var i = 0
            var x = 0
            var y = 0
            var line = ArrayList<Int>()
            while (i < shape.size) {
                val cmd = shape[i] and 7
                val n = shape[i++] ushr 3
                if (cmd == 7) continue
                repeat(n) {
                    if (i + 1 >= shape.size) return@repeat
                    x += (shape[i] ushr 1) xor -(shape[i] and 1)
                    y += (shape[i + 1] ushr 1) xor -(shape[i + 1] and 1)
                    i += 2
                    if (cmd == 1) { if (line.size >= 4) to += line.toIntArray(); line = ArrayList() }
                    line += x
                    line += y
                }
            }
            if (line.size >= 4) to += line.toIntArray()
        }
    }
}

/** Just enough of the protobuf format to read a map tile. Broken data throws, and the tile is left out. */
private class Proto(private val b: ByteArray, private var at: Int = 0, private val end: Int = b.size) {
    class Value(private val n: Long, private val p: Proto?) {
        fun number() = n
        fun bytes() = p ?: error("not bytes")
    }

    private fun varint(): Long {
        var r = 0L
        var shift = 0
        while (true) {
            check(at < end && shift < 64) { "cut off" }
            val v = b[at++].toInt()
            r = r or ((v and 0x7f).toLong() shl shift)
            if (v and 0x80 == 0) return r
            shift += 7
        }
    }

    fun each(use: (Int, Value) -> Unit) {
        while (at < end) {
            val tag = varint().toInt()
            when (tag and 7) {
                0 -> use(tag ushr 3, Value(varint(), null))
                1 -> at += 8
                2 -> {
                    val n = varint().toInt()
                    check(n >= 0 && n <= end - at) { "cut off" }
                    val from = at
                    at += n
                    use(tag ushr 3, Value(0, Proto(b, from, from + n)))
                }
                5 -> at += 4
                else -> error("unknown")
            }
        }
    }

    fun text() = String(b, at, end - at, Charsets.UTF_8)

    fun ints(): IntArray {
        val l = ArrayList<Int>()
        while (at < end) l += varint().toInt()
        return l.toIntArray()
    }
}
