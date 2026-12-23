package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/** A trip put on the streets (Roads.kt), on a made-up town: a street every 200 units (about 113 m) both ways. */
class RoadsTest {
    private val tx = 11_500
    private val ty = 7_300
    private val world = (1 shl 14) * 4096.0

    /** The place at tile units [x], [y]. */
    private fun at(x: Double, y: Double, t: Long = 0): TrailPoint {
        val lon = (tx * 4096 + x) / world * 360 - 180
        val lat = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * (ty * 4096 + y) / world))))
        return TrailPoint("", t, lat, lon)
    }

    private fun units(p: TrailPoint): Pair<Double, Double> {
        val r = Math.toRadians(p.lat)
        return (p.lon + 180) / 360 * world - tx * 4096 to (1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * world - ty * 4096
    }

    private fun near(p: TrailPoint, x: Int, y: Int) = units(p).let { abs(it.first - x) < 2 && abs(it.second - y) < 2 }

    private val town = Roads.Tile(tx, ty, (1..9).flatMap { n ->
        listOf((1..9).flatMap { listOf(n * 200, it * 200) }.toIntArray(), (1..9).flatMap { listOf(it * 200, n * 200) }.toIntArray())
    })

    /** Points about 100 units apart along [corners], each up to 15 units (8 m) off. */
    private fun walk(vararg corners: Pair<Int, Int>): List<TrailPoint> {
        val r = kotlin.random.Random(3)
        val out = mutableListOf<TrailPoint>()
        corners.toList().zipWithNext { a, b ->
            val n = maxOf(abs(a.first - b.first), abs(a.second - b.second)) / 100
            for (i in 0 until n) out += at(
                a.first + (b.first - a.first) * i / n + r.nextDouble(-15.0, 15.0), a.second + (b.second - a.second) * i / n + r.nextDouble(-15.0, 15.0), out.size * 30L,
            )
        }
        return out + at(corners.last().first.toDouble(), corners.last().second.toDouble(), out.size * 30L)
    }

    private fun offStreet(p: TrailPoint) = units(p).let { (x, y) -> minOf(abs(x - Math.round(x / 200) * 200), abs(y - Math.round(y / 200) * 200)) }

    @Test fun aWalkRoundTheBlockIsDrawnOnTheStreetsWithSharpCorners() {
        val p = walk(400 to 400, 1000 to 400, 1000 to 1000, 600 to 1000)
        val l = Roads(listOf(town), p).snap(p)!!
        assertTrue(l.drop(1).dropLast(1).all { offStreet(it) < 0.6 })
        assertTrue(l.any { near(it, 1000, 400) }) // the corner itself
        assertEquals(p.first().lat, l.first().lat, 0.0) // from door to door
        assertEquals(p.last().lon, l.last().lon, 0.0)
        assertTrue(l.zipWithNext().all { (a, b) -> a.time <= b.time })
        assertEquals(p.last().time, l.last().time)
    }

    @Test fun offTheStreetsTheRecordedLineStays() {
        val field = (0..10).map { at(3000.0 + it * 60, 3000.0, it * 30L) }
        assertNull(Roads(listOf(town), field).snap(field))
        assertNull(Roads(emptyList(), field).snap(field))
        assertNull(Roads(listOf(town), emptyList()).snap(emptyList()))
    }

    @Test fun noStreetsNobodyWasOn() {
        // Two dead ends about 110 m apart that only meet far away: across is a straight line, not the long way round.
        val u = Roads.Tile(tx, ty, listOf(intArrayOf(400, 400, 400, 1500, 400, 3000, 600, 3000, 600, 1500, 600, 400)))
        val p = walk(400 to 1000, 400 to 500) + walk(600 to 500, 600 to 1000).map { it.copy(time = it.time + 400) }
        val l = Roads(listOf(u), p).snap(p)!!
        assertTrue(l.all { units(it).second < 1100 })
    }

    @Test fun oneStrayPointMakesNoSpur() {
        val p = walk(400 to 400, 1600 to 400).toMutableList()
        p[6] = at(1000.0, 480.0, p[6].time) // 45 m up a side street, and back
        val l = Roads(listOf(town), p).snap(p)!!
        assertTrue(l.drop(1).dropLast(1).all { units(it).second < 402 })
    }

    @Test fun aWrongPointFarAsideMakesNoDetour() {
        // 170 m off to the side, near a street that only joins far away.
        val t = Roads.Tile(tx, ty, listOf(intArrayOf(0, 400, 3000, 400), intArrayOf(700, 700, 1100, 700, 1100, 1500, 2600, 1500, 2600, 400)))
        val p = walk(100 to 400, 2000 to 400).toMutableList()
        p[8] = at(900.0, 700.0, p[8].time)
        val l = Roads(listOf(t), p).snap(p)!!
        assertTrue(l.all { units(it).second < 420 })
    }

    @Test fun awayForLongIsNeverLeftOut() {
        // Three points on open land beside the street: a visit, not a mistake. The line goes there.
        val road = Roads.Tile(tx, ty, listOf(intArrayOf(0, 400, 3000, 400)))
        val p = (0..28).map { at(100.0 + it * 100, if (it in 12..15) 700.0 else 405.0, it * 30L) }
        val l = Roads(listOf(road), p).snap(p)!!
        assertTrue((12..15).any { i -> l.any { it.lat == p[i].lat && it.lon == p[i].lon } })
        assertTrue(l.filter { units(it).first < 1000 && it != l.first() }.all { abs(units(it).second - 400) < 1 })
    }

    @Test fun fromTheDoorAlongTheStreetEvenALongWayRound() {
        // The first saved point is round two corners, well over 1.3 times as far as straight.
        val t = Roads.Tile(tx, ty, listOf(intArrayOf(400, 400, 1000, 400, 1000, 900, 400, 900, 400, 1500)))
        val p = listOf(at(450.0, 420.0), at(450.0, 900.0, 40), at(400.0, 1200.0, 70), at(400.0, 1480.0, 100))
        val l = Roads(listOf(t), p).snap(p)!!
        assertTrue(l.any { near(it, 1000, 400) } && l.any { near(it, 1000, 900) })
        assertEquals(p.first().lat, l.first().lat, 0.0)
    }

    @Test fun aSideStreetThatEndsOnTheMiddleOfAnotherIsJoined() {
        val t = Roads.Tile(tx, ty, listOf(intArrayOf(200, 400, 1600, 400), intArrayOf(900, 401, 900, 1400))) // no shared point
        val p = walk(300 to 400, 900 to 400, 900 to 1300)
        val l = Roads(listOf(t), p).snap(p)!!
        assertTrue(l.any { near(it, 900, 400) })
    }

    @Test fun theMapServerIsAskedForAWholeRectangle() {
        val all = Roads.tiles(listOf(at(100.0, 100.0), at(4096 * 2 + 100.0, 4096 * 3 + 100.0)))
        val w = all.map { it.first }.distinct().size
        val h = all.map { it.second }.distinct().size
        assertEquals(w * h, all.size)
        assertTrue(w >= 3 && h >= 4)
        assertTrue(Roads.tiles(emptyList()).isEmpty())
    }

    @Test fun aLongTripIsLoadedPieceByPieceAndFollowsTheRoadAllTheWay() {
        // About 230 km diagonally: a road in steps, one corner every 2048 units, a point every 1024 (580 m).
        val n = 100
        fun corner(i: Int) = ((i + 1) / 2 * 4096 + 2000) to (i / 2 * 4096 + 2000)
        val p = (0 until 2 * n).flatMap { i ->
            val (a, b) = corner(i) to corner(i + 1)
            (0..3).map { k -> at(a.first + (b.first - a.first) * k / 4.0 + 10, a.second + (b.second - a.second) * k / 4.0 - 10, (i * 4 + k) * 30L) }
        }
        val areas = Roads.areas(p, 16)
        assertTrue(areas.size > 10 && areas.all { it.size <= 16 })
        val loaded = areas.flatten().toSet()
        assertTrue(loaded.size < 2500) // the whole rectangle would be over 10,000
        assertTrue(p.flatMap { Roads.tiles(listOf(it)) }.all { it in loaded })
        val tiles = (0..n).map { i -> // each tile's own piece of the road: in along x, then down along y
            Roads.Tile(tx + i, ty + i, listOf(intArrayOf(2000, 2000, 4096, 2000), intArrayOf(2000, 0, 2000, 2000)))
        } + (0..n).map { i -> Roads.Tile(tx + i + 1, ty + i, listOf(intArrayOf(0, 2000, 2000, 2000, 2000, 4096))) }
        assertTrue(tiles.dropLast(1).all { it.x to it.y in Roads.beside(p) })
        val l = Roads(tiles, p).snap(p)!!
        assertTrue(l.drop(1).dropLast(1).all { q -> units(q).let { (x, y) -> minOf(abs(Math.floorMod(Math.round(x), 4096L) - 2000), abs(Math.floorMod(Math.round(y), 4096L) - 2000)) < 3 } })
    }

    @Test fun aFlightAsksForNoTilesInBetween() {
        val p = listOf(at(0.0, 0.0), at(500.0, 0.0, 60), at(4096.0 * 900, 4096.0 * 900, 900), at(4096.0 * 900 + 500, 4096.0 * 900, 960))
        val areas = Roads.areas(p, 16)
        assertTrue(areas.isNotEmpty() && areas.all { it.size <= 16 } && areas.sumOf { it.size } < 40)
    }

    // ---- Reading a tile ----

    private class Out {
        val b = ByteArrayOutputStream()

        fun varint(v: Int) {
            var n = v
            while (n and 0x7f.inv() != 0) {
                b.write(n and 0x7f or 0x80)
                n = n ushr 7
            }
            b.write(n)
        }

        fun bytes(field: Int, d: ByteArray) {
            varint(field shl 3 or 2)
            varint(d.size)
            b.write(d)
        }

        fun number(field: Int, v: Int) {
            varint(field shl 3)
            varint(v)
        }
    }

    private fun make(f: Out.() -> Unit) = Out().apply(f).b.toByteArray()
    private fun packed(vararg v: Int) = make { v.forEach(::varint) }
    private fun zig(v: Int) = (v shl 1) xor (v shr 31)

    private val tile = make {
        bytes(3, make {
            bytes(1, "transportation".toByteArray())
            for (kind in 0..1) bytes(2, make {
                bytes(2, packed(0, kind))
                number(3, 2)
                bytes(4, packed(9, zig(10), zig(20), 18, zig(5), zig(-3), zig(300), zig(0)))
            })
            bytes(3, "class".toByteArray())
            bytes(4, make { bytes(1, "minor".toByteArray()) })
            bytes(4, make { bytes(1, "rail".toByteArray()) })
            number(5, 4096)
        })
        bytes(3, make {
            bytes(1, "water".toByteArray())
            bytes(2, make { number(3, 2); bytes(4, packed(9, 2, 2, 10, 2, 2)) })
        })
    }

    @Test fun readsTheStreetsAndNothingElse() {
        val t = Roads.read(1, 2, tile)
        assertEquals(1, t.lines.size) // not the railway, not the water
        assertEquals(listOf(10, 20, 15, 17, 315, 17), t.lines[0].toList())
        assertTrue(Roads.read(1, 2, ByteArray(0)).lines.isEmpty())
    }

    @Test fun aBrokenTileThrows() {
        assertThrows(Exception::class.java) { Roads.read(1, 2, tile.copyOf(tile.size - 3)) }
        assertThrows(Exception::class.java) { Roads.read(1, 2, "<html>not found</html>".toByteArray()) }
    }

    // ---- Work mode ends ----

    @Test fun workModeCanEndQuietly() {
        val p = FakePrefs()
        assertFalse(WorkMode.staysQuiet(p)) // rings, unless switched off
        p.edit().putBoolean("workEndRing", false).commit()
        assertTrue(WorkMode.staysQuiet(p))
        WorkMode.start(p, 0)
        assertFalse(WorkMode.staysQuiet(p)) // still on: it buzzes the Work mode way
    }
}
