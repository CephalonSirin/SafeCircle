package app.safecircle

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * The streets for [Roads], from the server the map itself comes from (OpenFreeMap). It is asked for the whole rectangle
 * around a route, never for the points: it learns the area, as it does when that area is looked at on the map. Kept on
 * this phone ([dir]) for a month, so a day seen once needs no internet; deleted with the location history.
 */
object RoadTiles {
    private const val INFO = "https://tiles.openfreemap.org/planet"
    private const val MOST = 64 // tiles at once (each about 2 km across)
    private const val PIECE = 16 // ... for a long way, piece by piece: smaller areas along it are far less to load
    private const val KEEP_MS = 30L * 24 * 3600_000
    private const val BIGGEST = 4 shl 20
    private val io = Dispatchers.IO.limitedParallelism(6)
    @Volatile private var address: String? = null
    private var wipes = 0 // under [done]'s lock: how often [clear] ran, so a load it overtook keeps nothing

    /** Trips already done, so a route that grows by a point doesn't do the whole day again. */
    private val done = object : LinkedHashMap<String, RouteDay.Trip>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, RouteDay.Trip>) = size > 200
    }

    private fun key(t: RouteDay.Trip) = "${t.from},${t.to},${t.points.size},${t.points.firstOrNull()?.lat},${t.points.lastOrNull()?.lon}"

    fun dir(context: Context) = File(context.cacheDir, "roads")

    fun clear(context: Context) {
        synchronized(done) {
            wipes++
            done.clear()
            dir(context).deleteRecursively()
        }
    }

    /** [parts] with the trips that were done before, at once. */
    fun known(parts: List<RouteDay.Part>): List<RouteDay.Part> = synchronized(done) { parts.map { p -> if (p is RouteDay.Trip) done[key(p)] ?: p else p } }

    /** [parts] with every trip on the streets; as they are when the streets can't be had now. */
    suspend fun snap(context: Context, parts: List<RouteDay.Part>): List<RouteDay.Part> {
        val new = parts.filterIsInstance<RouteDay.Trip>().filter { synchronized(done) { key(it) !in done } }
        if (new.isEmpty()) return known(parts)
        val wipe = synchronized(done) { wipes }
        val areas = Roads.areas(new.flatMap { it.points }, MOST)
        val together = if (areas.size == 1) load(context, areas[0], wipe) ?: return known(parts) else null // most days: once for all trips
        withContext(Dispatchers.Default) {
            new.forEach { t ->
                val tiles = together ?: along(context, t.points, wipe) ?: return@forEach
                val on = RouteDay.onRoads(t, Roads(tiles, t.points))
                synchronized(done) { if (wipe == wipes) done[key(t)] = on }
            }
        }
        return known(parts)
    }

    /** The streets along a long way, area by area. Only the tiles next to the way are kept, so a whole day's drive fits in memory. */
    private suspend fun along(context: Context, points: List<TrailPoint>, wipe: Int): List<Roads.Tile>? {
        val beside = Roads.beside(points)
        val out = HashMap<Pair<Int, Int>, Roads.Tile>()
        for (area in Roads.areas(points, PIECE)) (load(context, area, wipe) ?: return null).forEach { if (it.x to it.y in beside) out[it.x to it.y] = it }
        return out.values.toList()
    }

    private suspend fun load(context: Context, need: List<Pair<Int, Int>>, wipe: Int): List<Roads.Tile>? {
        if (need.isEmpty()) return null
        return try {
            coroutineScope {
                val dir = dir(context).apply { mkdirs() }
                val old = System.currentTimeMillis() - KEEP_MS
                withContext(io) { dir.listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() } }
                need.map { (x, y) -> async(io) { tile(dir, x, y, wipe) } }.awaitAll()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // no internet, or a broken tile: the recorded line stays, and the next look tries again
        }
    }

    private fun tile(dir: File, x: Int, y: Int, wipe: Int): Roads.Tile {
        val f = File(dir, "$x-$y")
        if (f.exists()) try {
            return Roads.read(x, y, f.readBytes())
        } catch (_: Exception) {
            f.delete() // damaged on disk: asked for again, not broken for a month
        }
        val data = try {
            val from = address ?: JSONObject(String(get(INFO))).getJSONArray("tiles").getString(0).also {
                require(it.startsWith("https://tiles.openfreemap.org/")) { "elsewhere" }
                address = it
            }
            get(from.replace("{z}", "${Roads.ZOOM}").replace("{x}", "$x").replace("{y}", "$y"))
        } catch (e: Exception) {
            address = null // it names a map version that goes away, and this process runs for weeks: looked up again next time
            throw e
        }
        val tile = Roads.read(x, y, data) // throws when it's no tile: never keep that
        runCatching { keep(dir, f, data, wipe) } // no room to keep it: still good for now
        return tile
    }

    private fun keep(dir: File, f: File, data: ByteArray, wipe: Int) {
        val part = File.createTempFile("tile", null, dir)
        try {
            part.writeBytes(data)
            synchronized(done) { if (wipe == wipes) part.renameTo(f) }
        } finally {
            part.delete() // nothing there once it was renamed
        }
    }

    private fun get(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000
        c.readTimeout = 8_000
        try {
            if (c.responseCode == 204) return ByteArray(0) // nothing there (the sea)
            check(c.responseCode == 200) { "no" }
            return c.inputStream.use { s ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16_384)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    check(out.size() <= BIGGEST) { "too big" }
                }
                out.toByteArray()
            }
        } finally {
            c.disconnect()
        }
    }
}
