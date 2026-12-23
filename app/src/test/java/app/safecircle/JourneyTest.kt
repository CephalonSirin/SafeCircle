package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos

/** M11 journeys and saved places: arrival, late / stopped / heading away, I'm OK, place enter/leave with jitter. */
internal class JourneyTest : TwoPhones() {
    private val t0 = 1_759_480_000_000L
    private val min = 60_000L
    private val home = Spot(28.6000, 77.2000, 150, "Home")

    /** A fix [north] and [east] metres from [home], at minute [m] of the journey. */
    private fun fix(m: Int, north: Double = 0.0, east: Double = 0.0, acc: Float = 10f) = Fix(
        time = t0 + m * min, lat = home.lat + north / 111_320.0, lon = home.lon + east / (111_320.0 * cos(Math.toRadians(home.lat))), accuracy = acc,
    )

    private fun on(f: Fix) = runBlocking { Journey.onFix(me, outbox, f, f.time, c) }
    private fun sealed() = outbox.rows.values.map { Messages.open(Pairing.load(sam)!!.recvKey, it.text)!! }

    private fun startTo(dest: Spot? = home, ms: Long = 60 * min) = Journey.start(me, t0, ms, dest)

    // ---- Journeys ----

    @Test fun twoFixesInsideAMinuteApartEndTheJourneyQuietly() {
        startTo()
        assertTrue(Journey.tracking(me))
        assertNull(on(fix(1, north = 3000.0)))
        assertNull(on(fix(20, north = 100.0))) // inside: first of two
        assertNull(on(fix(20, north = 90.0).copy(time = t0 + 20 * min + 30_000))) // too soon to confirm
        assertEquals(Journey.Event.ARRIVED, on(fix(21, north = 80.0)))
        assertEquals(0L, Trip.due(me))
        assertTrue(Journey.KEYS.none { me.contains(it) })
        assertTrue(outbox.rows.isEmpty()) // nobody was told anything, so nobody hears about arriving
    }

    @Test fun oneFixInsideThenOutsideIsNotAnArrival() {
        startTo()
        on(fix(10, north = 100.0))
        on(fix(11, north = 600.0))
        assertNull(on(fix(12, north = 100.0))) // starts counting again
        assertTrue(Trip.due(me) > 0)
    }

    @Test fun aVagueFixNeverArrives() {
        startTo()
        on(fix(10, north = 300.0, acc = 2000f)) // a 2 km guess counts as 100 m: 300 - 100 > 150
        assertNull(on(fix(11, north = 300.0, acc = 2000f)))
        assertTrue(Trip.due(me) > 0)
    }

    @Test fun arrivingAfterTheyWereToldTellsThemQuietly() {
        startTo(ms = 10 * min)
        runBlocking {
            Trip.step(me, outbox, t0 + 10 * min, c)
            Trip.step(me, outbox, t0 + 15 * min, c)
        }
        assertTrue(Trip.told(me))
        outbox.rows.clear()
        on(fix(19, north = 900.0)) // on the way
        on(fix(20, north = 50.0))
        assertEquals(Journey.Event.ARRIVED, on(fix(21, north = 50.0)))
        assertEquals("R", outbox.rows.values.single().type)
        deliver(t0 + 21 * min)
        assertFalse(samSees().alert!!.on)
    }

    @Test fun standingStillForTenMinutesAsksThenTellsWithTheReason() {
        startTo()
        for (m in 0..9) assertNull(on(fix(m, north = 2000.0 + m % 2 * 20))) // shuffling about in one spot
        assertEquals(Journey.Event.ASKED, on(fix(10, north = 2000.0)))
        assertEquals(Journey.STOPPED, Journey.why(me))
        assertEquals(t0 + 10 * min + Trip.GRACE_MS, Trip.nextAt(me)) // 5 minutes to answer
        assertTrue(outbox.rows.isEmpty()) // asked here first
        assertEquals(Trip.TOLD, runBlocking { Trip.step(me, outbox, t0 + 15 * min, c) })
        assertEquals("o=1 w=1", sealed().single().body.substringBefore(" b="))
        deliver(t0 + 15 * min)
        assertEquals(Journey.STOPPED, samSees().alert!!.why)
        assertTrue(samSees().alert!!.on)
    }

    @Test fun walkingNeverCountsAsStopped() {
        startTo()
        for (m in 0..30) assertNull(on(fix(m, north = 4000.0 - m * 80))) // 80 m a minute towards home
    }

    @Test fun headingAwayForTenMinutesAsks() {
        startTo()
        for (m in 0..5) on(fix(m, north = 3000.0 - m * 100)) // closest: 2500 m
        for (m in 6..15) assertNull(on(fix(m, north = 2500.0 + (m - 5) * 100, east = (m % 2) * 60.0)))
        // Over 200 m further than the closest since minute 8; ten minutes later:
        for (m in 16..17) assertNull(on(fix(m, north = 2500.0 + (m - 5) * 100)))
        assertEquals(Journey.Event.ASKED, on(fix(18, north = 3800.0)))
        assertEquals(Journey.AWAY, Journey.why(me))
    }

    @Test fun jitterAroundOneRoadIsNotHeadingAway() {
        startTo()
        on(fix(0, north = 2000.0))
        for (m in 1..40) assertNull(on(fix(m, north = 2000.0 - m * 10 + (m % 3) * 150, east = (m % 2) * 100.0)))
    }

    @Test fun imOkCarriesOnAndOnlyAsksAgainAfterAnotherTenMinutes() {
        startTo()
        for (m in 0..10) on(fix(m, north = 2000.0))
        assertEquals(Trip.REMINDED, Trip.stage(me))
        Journey.ok(me, t0 + 11 * min)
        assertEquals(Trip.RUNNING, Trip.stage(me))
        for (m in 11..20) assertNull(on(fix(m, north = 2000.0)))
        assertEquals(Journey.Event.ASKED, on(fix(21, north = 2000.0)))
    }

    @Test fun runningLateThenImOkAddsFifteenMinutes() {
        startTo(ms = 30 * min)
        assertEquals(Trip.REMINDED, runBlocking { Trip.step(me, outbox, t0 + 30 * min, c) })
        assertEquals(Journey.LATE, Journey.why(me))
        Journey.ok(me, t0 + 31 * min)
        assertEquals(t0 + 46 * min, Trip.due(me))
        assertEquals(Trip.RUNNING, Trip.stage(me))
    }

    @Test fun addTimeWorksUntilTheyAreToldThenNot() {
        startTo(ms = 30 * min)
        Journey.addTime(me, t0)
        assertEquals(t0 + 45 * min, Trip.due(me))
        runBlocking {
            Trip.step(me, outbox, t0 + 45 * min, c)
            Trip.step(me, outbox, t0 + 50 * min, c)
        }
        Journey.addTime(me, t0 + 51 * min)
        assertEquals(t0 + 45 * min, Trip.due(me))
        assertTrue(Trip.told(me))
    }

    @Test fun withoutADestinationItIsTheOldTripTimer() {
        startTo(dest = null, ms = 30 * min)
        assertFalse(Journey.tracking(me))
        assertNull(on(fix(5)))
        assertEquals(Trip.REMINDED, runBlocking { Trip.step(me, outbox, t0 + 30 * min, c) })
        assertEquals(Trip.TOLD, runBlocking { Trip.step(me, outbox, t0 + 35 * min, c) })
        assertEquals("o=1", sealed().single().body.substringBefore(" b=")) // no reason: an older app reads it the same
    }

    @Test fun imHereUnderDuressLooksLikeTheRealOneAfterTheyWereTold() {
        val real = Pair(FakeOutbox(), paired().first)
        val duress = Pair(FakeOutbox(), paired().first)
        listOf(real, duress).forEach { (o, p) ->
            Journey.start(p, t0, 10 * min, home)
            runBlocking {
                Trip.step(p, o, t0 + 10 * min, c)
                Trip.step(p, o, t0 + 15 * min, c)
            }
            o.rows.clear()
        }
        runBlocking {
            Trip.back(real.second, real.first, t0 + 20 * min, c, duress = false)
            Trip.back(duress.second, duress.first, t0 + 20 * min, c, duress = true)
        }
        val a = real.first.rows.values.single()
        val b = duress.first.rows.values.single()
        assertEquals(a.type, b.type) // same outbox slot: same channel, same retry rhythm
        assertEquals(a.via, b.via)
        assertEquals(a.text.length, b.text.length)
        assertTrue(Sos.active(duress.second))
        assertFalse(Sos.shown(duress.second))
    }

    @Test fun staleFixesAreIgnored() {
        startTo()
        assertNull(runBlocking { Journey.onFix(me, outbox, fix(0, north = 50.0), t0 + 10 * min, c) })
        assertFalse(me.contains("tripIn"))
    }

    @Test fun aViewerSeesTheJourneyInTheTrail() {
        assertNull(Journey.field(me))
        startTo(Spot(home.lat, home.lon, 200, "Grandma's house"))
        val body = Trail.body(listOf(TrailPoint("", t0 / 1000, 28.6, 77.2)), Journey.field(me)!!)
        Messages.seal(ByteArray(32), 'Y', body, t0 / 1000, plain = Messages.TRAIL_PLAIN) // fits
        val j = Journey.parse(fields(body)!!["j"])!!
        assertEquals((t0 + 60 * min) / 1000, j.due)
        assertEquals(Trip.RUNNING, j.stage)
        assertEquals("Grandma's house", j.dest!!.name)
        assertEquals(200, j.dest!!.radius)
        assertEquals(1, Trail.decode(body, "")!!.size)
        Journey.start(me, t0, 30 * min, null)
        assertNull(Journey.parse(fields(Journey.field(me)!!)!!["j"])!!.dest)
        assertNull(Journey.parse("x,1"))
    }

    @Test fun anOlderAppsAlertStillDecodes() {
        assertEquals(PartnerAlert('R', 5, true, 0), PartnerAlert.decode("R,5,true"))
        assertEquals(PartnerAlert('R', 5, true, 2), PartnerAlert.decode(PartnerAlert('R', 5, true, 2).encode()))
    }

    // ---- Places ----

    private fun placesFor(circleShare: Int = People.CHECKINS or People.SOS or People.PLACES) {
        People.setShare(me, "partner", circleShare)
        assertTrue(Places.put(me, null, home))
    }

    private fun place(f: Fix) = runBlocking { Places.onFix(me, outbox, f, f.time, c) }

    @Test fun whereYouAreAtFirstIsLearntSilently() {
        placesFor()
        place(fix(0))
        place(fix(2))
        assertTrue(outbox.rows.isEmpty())
    }

    @Test fun leavingAndArrivingTellThePlacesCircleWithTheName() {
        placesFor()
        place(fix(0)); place(fix(2)) // at home
        assertTrue(place(fix(10, north = 400.0)).isEmpty()) // one outside: not yet
        val left = place(fix(11, north = 500.0))
        assertEquals(listOf(false), left.map { it.second })
        place(fix(30, north = 20.0))
        assertEquals(listOf(true), place(fix(31, north = 10.0)).map { it.second })
        val bodies = sealed().map { it.type to it.body.substringBefore(" b=") }
        assertEquals(listOf('A' to "e=0 n=${Places.nameField("Home")}", 'A' to "e=1 n=${Places.nameField("Home")}"), bodies)
        deliver(t0 + 31 * min)
        assertEquals(28.6, samSees().checkIn!!.lat!!, 0.01) // counts as a check-in, with the location
    }

    @Test fun jitterAtTheEdgeNeverFlips() {
        placesFor()
        place(fix(0)); place(fix(2))
        for (m in 3..60) place(fix(m, north = 150.0 + (m % 4) * 15, acc = 30f)) // 150-195 m: the edge band
        place(fix(61, north = 200.0, acc = 100f)) // vague: 200 - 100 is not clearly outside
        place(fix(62, north = 220.0, acc = 100f))
        assertTrue(outbox.rows.isEmpty())
    }

    @Test fun onlyCirclesWithPlaceArrivalsHear() {
        placesFor(People.CHECKINS or People.SOS)
        place(fix(0)); place(fix(2))
        place(fix(10, north = 500.0)); place(fix(12, north = 500.0))
        assertTrue(outbox.rows.isEmpty())
    }

    @Test fun nothingWhilePausedAndAfterwardsItLearnsAfresh() {
        placesFor()
        place(fix(0)); place(fix(2))
        runBlocking { Pause.start(me, outbox, t0 + 3 * min, t0 + 60 * min, false, c) }
        outbox.rows.clear()
        place(fix(10, north = 600.0)); place(fix(12, north = 600.0))
        assertTrue(outbox.rows.isEmpty())
        // After the pause: away from home, learnt without a word.
        place(fix(70, north = 600.0)); place(fix(72, north = 600.0))
        assertTrue(outbox.rows.isEmpty())
    }

    @Test fun placesCantOverlapAndStayInBounds() {
        assertTrue(Places.put(me, null, home))
        assertFalse(Places.put(me, null, Spot(home.lat + 0.002, home.lon, 150, "Shop"))) // 222 m apart, radii 300
        assertTrue(Places.put(me, null, Spot(home.lat + 0.01, home.lon, 5000, "Park"))) // 1.1 km away, radius cut to 500
        assertEquals(Places.MAX_R, Places.load(me).first { it.spot.name == "Park" }.spot.radius)
        val tiny = FakePrefs()
        assertTrue(Places.put(tiny, null, Spot(0.0, 0.0, 1)))
        assertEquals(Places.MIN_R, Places.load(tiny).single().spot.radius)
        val many = FakePrefs()
        repeat(Places.MAX) { assertTrue(Places.put(many, null, Spot(it * 0.1, 0.0, 150, "P$it"))) }
        assertFalse(Places.put(many, null, Spot(5.0, 5.0, 150, "One more")))
    }

    @Test fun placeNamesFitTheTextAndCutBetweenCharacters() {
        assertEquals("Home", Places.nameOf(Places.nameField("Home")))
        assertEquals("Grandma's ", Places.nameOf(Places.nameField("Grandma's house")))
        assertEquals("घरघ", Places.nameOf(Places.nameField("घरघरघर"))) // 3 bytes each: 9 fit, never half a character
        val worst = CheckIn(100, -12.34567, -123.45678, 99_999, 1_759_480_000)
        Messages.seal(ByteArray(32), 'A', "e=1 n=${Places.nameField("Grandma's house")} " + worst.encode(), 9_999_999_999) // throws if too long
    }

    @Test fun placeTextsAreNotUrgentAndGoByInternetOnlyWithoutTextBackup() {
        assertFalse(Outbox.urgent("A"))
        assertEquals(People.PLACES, People.kind("A"))
        assertFalse(People.needsPin(People.SOS, People.SOS or People.PLACES)) // giving more: no PIN
        assertTrue(People.needsPin(People.SOS or People.PLACES, People.SOS)) // taking away: PIN
    }
}
