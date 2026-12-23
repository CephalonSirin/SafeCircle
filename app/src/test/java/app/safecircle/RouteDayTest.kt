package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** A day of points as stops, trips and gaps (RouteDay.kt). 0.001 degrees of latitude is about 111 m. */
class RouteDayTest {
    private val lat = 19.0
    private val lon = 72.8
    private fun p(t: Long, dLat: Double = 0.0, dLon: Double = 0.0) = TrailPoint("", t, lat + dLat, lon + dLon)

    /** Standing still from [from] for [min] minutes, a point every [step] s wobbling up to about 50 m. */
    private fun still(from: Long, min: Int, dLat: Double = 0.0, step: Long = 30): List<TrailPoint> {
        val r = Random(7)
        return (0..min * 60L / step).map { p(from + it * step, dLat + r.nextDouble(-0.0004, 0.0004), r.nextDouble(-0.0004, 0.0004)) }
    }

    /** Driving north from [a] to [b] degrees, about 220 m every 30 s. */
    private fun drive(from: Long, a: Double, b: Double): List<TrailPoint> {
        val n = Math.round(kotlin.math.abs(b - a) / 0.002).toInt()
        return (1 until n).map { p(from + it * 30L, a + (b - a) * it / n) }
    }

    @Test fun aDayAtHomeIsOneStopAndNoLine() {
        val d = RouteDay.of(still(0, 600))
        assertEquals(1, d.size)
        val s = d[0] as RouteDay.Stop
        assertEquals(0L, s.from)
        assertEquals(600 * 60L, s.to)
        assertTrue(metres(s.lat, s.lon, lat, lon) < 20)
        assertEquals(0.0, RouteDay.km(d), 0.0)
    }

    @Test fun oneWildPointIsNotATrip() {
        // The S24 on 2026-12-22: a lone point 244 m off at 17:55, back 30 s later.
        val day = still(0, 60)
        assertEquals(1, RouteDay.of(day.mapIndexed { i, x -> if (i == 50) p(x.time, 0.0022) else x }).size)
        assertEquals("far off and straight back", 1, RouteDay.of(day.mapIndexed { i, x -> if (i == 50) p(x.time, 0.02) else x }).size)
        val slow = still(0, 120, step = 300) // the 5-minute rhythm
        assertEquals(1, RouteDay.of(slow.mapIndexed { i, x -> if (i == 9) p(x.time, 0.0022) else x }).size)
    }

    @Test fun aLoneJumpWhileLyingStillIsNoTripButStaysInTheRecording() {
        // The S24 on 2026-12-18: 482 m off at 04:51, "35 m accurate", home again 39 s later.
        val day = still(0, 60)
        val jump = day.mapIndexed { i, x -> if (i == 50) p(x.time, 0.0043) else x }
        val d = RouteDay.of(jump)
        assertEquals("$d", 1, d.size)
        assertEquals(listOf(jump[50]), RouteDay.loose(jump, d))
        assertTrue(RouteDay.loose(day, RouteDay.of(day)).isEmpty())
        // The newest point is never taken for a mistake: it may be the last one before the phone was switched off.
        val last = day + p(day.last().time + 30, 0.0043)
        assertTrue(RouteDay.of(last).any { it is RouteDay.Trip })
        // Two points out there are a way, and so is a turn-round while driving.
        assertTrue(RouteDay.of(day.mapIndexed { i, x -> if (i in 50..51) p(x.time, 0.0043) else x }).any { it is RouteDay.Trip })
        val turn = drive(0, 0.0, 0.04) + drive(600, 0.04, 0.0)
        assertEquals(turn.size, RouteDay.of(turn).filterIsInstance<RouteDay.Trip>().sumOf { it.points.size })
    }

    @Test fun aRealTripIsNeverHidden() {
        // Ten minutes there and back at the 5-minute rhythm: one single point, but 2 km away.
        val slow = still(0, 120, step = 300)
        val d = RouteDay.of(slow.mapIndexed { i, x -> if (i == 9) p(x.time, 0.018) else x })
        assertTrue("$d", d.filterIsInstance<RouteDay.Trip>().any { it.metres > 3500 })
    }

    @Test fun thereAndBackIsTwoTripsAndTwoDots() {
        val day = still(0, 60) + drive(3600, 0.0, 0.04) + still(4200, 45, 0.04) + drive(6900, 0.04, 0.0) + still(7500, 30)
        val d = RouteDay.of(day)
        assertEquals(listOf("Stop", "Trip", "Stop", "Trip", "Stop"), d.map { it::class.simpleName })
        assertEquals(8.9, RouteDay.km(d), 0.3)
        val dots = RouteDay.dots(d, listOf(Spot(lat, lon, 100, "Home")))
        assertEquals(listOf("Home", null), dots.map { it.name })
        assertEquals(listOf(0, 1), dots.map { it.number })
        assertEquals(2, dots[0].stops.size)
        // The line runs from dot to dot, and time never goes backwards.
        val trip = d[1] as RouteDay.Trip
        assertEquals((d[0] as RouteDay.Stop).lat, trip.line.first().lat, 0.0)
        assertEquals((d[2] as RouteDay.Stop).lat, trip.line.last().lat, 0.0)
        assertTrue(trip.line.zipWithNext().all { (a, b) -> a.time <= b.time })
        assertTrue(d.zipWithNext().all { (a, b) -> a.to <= b.from })
    }

    @Test fun aSlowWalkIsNotAStop() {
        // 0.7 m/s for half an hour, a point a minute.
        val d = RouteDay.of((0..30).map { p(it * 60L, it * 0.00038) })
        assertEquals(1, d.size)
        assertTrue(d[0] is RouteDay.Trip)
    }

    @Test fun twoBuildingsSideBySideAreNoTrip() {
        // Four hours in one, then four hours in the next, 90 m away.
        val d = RouteDay.of(still(0, 240) + still(240 * 60L + 30, 240, dLat = 0.0008))
        assertTrue("$d", d.filterIsInstance<RouteDay.Trip>().sumOf { it.to - it.from } < 10 * 60)
        assertTrue(d.filterIsInstance<RouteDay.Stop>().sumOf { it.to - it.from } > 460 * 60)
    }

    @Test fun seenForAMomentAfterAGapIsASpotNotAGapAtTheEnd() {
        val d = RouteDay.of(still(0, 60) + listOf(p(9000, 0.02), p(9030, 0.0201)))
        assertEquals(listOf("Stop", "Gap", "Stop"), d.map { it::class.simpleName })
        assertTrue(RouteDay.dots(d).last().last)
    }

    @Test fun missingTimeIsAGapNotAStop() {
        val d = RouteDay.of(still(0, 60) + still(10_000, 60))
        assertEquals(listOf("Stop", "Gap", "Stop"), d.map { it::class.simpleName })
        assertEquals(3600L, d[1].from)
        assertEquals(10_000L, d[1].to)
        assertEquals(0.0, RouteDay.km(d), 0.0)
    }

    @Test fun oddInputIsFine() {
        assertTrue(RouteDay.of(emptyList()).isEmpty())
        assertEquals(listOf(RouteDay.Stop(lat, lon, 0, 0)), RouteDay.of(listOf(p(0)))) // seen once
        assertEquals(1, RouteDay.of(List(50) { p(it * 30L) }).size) // never moved at all
        assertTrue(RouteDay.dots(emptyList()).isEmpty())
        assertTrue(RouteDay.lines(emptyList()).isEmpty())
    }

    @Test fun aBigDayIsQuick() {
        val day = (0 until 12).flatMap { h -> still(h * 7200L, 90, h * 0.02) + drive(h * 7200L + 5400, h * 0.02, (h + 1) * 0.02) }
        val t = System.nanoTime()
        repeat(5) { RouteDay.of(day) }
        assertTrue("${(System.nanoTime() - t) / 5_000_000} ms", System.nanoTime() - t < 5 * 200_000_000L)
    }

    @Test fun whereWereTheyAt() {
        val day = still(0, 60)
        assertNotNull(RouteDay.at(day, 1801))
        assertNull(RouteDay.at(day, 3600 + Trail.GAP_S + 1))
        assertNull(RouteDay.at(emptyList(), 5))
    }

    @Test fun lengths() {
        assertEquals(txt(R.string.minutes_short, 1), RouteDay.length(5))
        assertEquals(txt(R.string.minutes_short, 45), RouteDay.length(45 * 60))
        assertEquals(txt(R.string.hours_short, 17), RouteDay.length(17 * 3600 - 10))
        assertEquals(txt(R.string.route_hours_minutes, 1, 51), RouteDay.length(111 * 60))
    }
}
