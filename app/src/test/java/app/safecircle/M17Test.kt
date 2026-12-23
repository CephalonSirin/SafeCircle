package app.safecircle

import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings and sharing control (M17): precision per circle, share for a while, the quiet pause for one person. */
class M17Test {
    private val now = 1_790_000_000_000L // unix ms
    private val nowS = now / 1000
    private val h = 3600_000L
    private val c = CheckIn(70, 28.61394, 77.20902, 12, nowS)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    private fun pairWith(me: FakePrefs, circle: String, name: String, phone: String): FakePrefs {
        val them = FakePrefs()
        val theirs = Pairing.ownCode(them, phone, name)
        val p = People.add(me, circle)
        val mine = Pairing.ownCode(p, "9000000009", "Robin")
        Pairing.complete(p, mine, theirs.encode())
        Pairing.complete(them, theirs, mine.encode())
        Pairing.confirm(p)
        Pairing.confirm(them)
        return them
    }

    /** Me, Sam (Partner: exact, live view) and Mum (Family). */
    private inner class World {
        val me: FakePrefs
        val sam: FakePrefs
        val mum: FakePrefs
        val outbox = FakeOutbox()

        init {
            val (a, b) = paired()
            me = a
            sam = b
            mum = pairWith(me, "family", "Mum", "9000000001")
        }

        fun view(name: String) = People.confirmed(me).first { People.name(it) == name }
        fun phone(name: String) = if (name == "Sam") sam else mum

        /** What [name]'s phone reads in each text queued for them, oldest first. */
        fun got(name: String): List<Message> = runBlocking {
            val key = Pairing.load(phone(name))!!.recvKey
            outbox.all().filter { it.person == view(name).id }.map { Messages.open(key, it.text)!! }
        }

        /** Hands everything queued to their phones. */
        fun deliver(at: Long = now) = runBlocking {
            outbox.all().forEach { o ->
                val them = if (o.person == view("Sam").id) sam else mum
                Inbox.process(them, FakeSeen(), "+919000000009", o.text, at / 1000, null, same)
            }
            outbox.rows.clear()
        }
    }

    // ---- Fuzzy ----

    @Test fun anAreaIsTheMiddleOfAFixedCellAboutTwoKmAcross() {
        val (a, b) = Fuzzy.snap(28.61394, 77.20902)
        assertTrue(metres(28.61394, 77.20902, a, b) < 1_600) // never more than half a cell's diagonal away
        assertEquals(a to b, Fuzzy.snap(28.6141, 77.2088)) // a few metres on: the same answer, nothing to average
        assertNotEquals(a to b, Fuzzy.snap(28.66, 77.25)) // 6 km on: a different area
        val (s, w) = Fuzzy.snap(-33.8688, 179.999) // south, and across the date line: still a real place
        assertTrue(s in -90.0..90.0 && w in -180.0..180.0)
    }

    @Test fun calmTextsGetTheAreaOrNoSpotButSosAndAlertsStayExact() {
        val body = c.encode()
        val area = Fuzzy.apply(Fuzzy.AREA, 'C', body)
        val back = CheckIn.parse(area)!!
        assertEquals(70, back.battery)
        assertEquals(Fuzzy.AREA_M, back.accuracy)
        assertNotEquals(c.lat, back.lat)
        assertNull(CheckIn.parse(Fuzzy.apply(Fuzzy.WRONG, 'C', body))!!.lat)
        assertEquals("u=123 b=70", Fuzzy.apply(Fuzzy.WRONG, 'P', "u=123 b=70"))
        listOf('S', 'E', 'N', 'R', 'L', 'B', 'Z').forEach { t -> assertEquals(body, Fuzzy.apply(Fuzzy.WRONG, t, body)) }
        assertEquals("b=70", Fuzzy.apply(Fuzzy.AREA, 'C', "b=70 p=x,y,1,2")) // unreadable: left out, never sent as it was
        assertTrue(Fuzzy.isArea(Fuzzy.AREA_M) && !Fuzzy.isArea(30))
    }

    @Test fun eachPersonGetsTheirOwnCirclesPrecision() = runBlocking {
        val w = World()
        People.setPrec(w.me, "family", Fuzzy.AREA)
        queueText(w.me, w.outbox, 'C', c.encode(), now)
        queueText(w.me, w.outbox, 'S', SosBody.encode("sosid123", false, c), now)
        val mum = w.got("Mum").map { CheckIn.parse(it.body)!! }
        val sam = w.got("Sam").map { CheckIn.parse(it.body)!! }
        assertEquals(Fuzzy.AREA_M, mum[0].accuracy) // Mum's check-in: the area
        assertEquals(c.lat, mum[1].lat) // Mum's SOS: exact
        assertEquals(c.lat, sam[0].lat) // Sam (Partner): exact
    }

    // ---- Quiet pause for one person ----

    @Test fun aQuietPauseLooksLikeAnyPauseAndHoldsBackEverythingButAllowedSos() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        Quiet.start(mum, w.outbox, now, now + 4 * h, sos = false, duress = false, c = c)
        val p = w.got("Mum").single()
        assertEquals('P', p.type)
        assertEquals("u=${nowS + 4 * 3600} " + c.encode(), p.body) // byte for byte what a normal pause sends
        w.outbox.rows.clear()
        queueText(w.me, w.outbox, 'C', c.encode(), now + 1)
        queueText(w.me, w.outbox, 'S', SosBody.encode("sosid123", false, c), now + 1)
        queueText(w.me, w.outbox, 'N', "m=1 " + c.encode(), now + 1)
        assertTrue(w.got("Mum").isEmpty())
        assertEquals(listOf('C', 'S', 'N'), w.got("Sam").map { it.type }) // everyone else as before
        // Her SOS allowed: the SOS (and a hidden duress update in a check-in's place) reach her, nothing else.
        mum.edit().putBoolean("quietSos", true).commit()
        assertTrue(People.gets(mum, "S", now + 1) && People.gets(mum, "H", now + 1) && !People.gets(mum, "C", now + 1))
        // A circle change still tells her, but with no spot in it.
        w.outbox.rows.clear()
        People.announce(mum, w.outbox, now + 1, c)
        assertNull(CheckIn.parse(w.got("Mum").single().body)!!.lat)
        // Her live map and route read "paused", as in any pause.
        People.setShare(w.me, "family", People.circles(w.me).first { it.id == "family" }.share or People.LIVE)
        assertEquals(Live.Share.PAUSED, Live.share(mum, now + 1))
        assertEquals(Live.Share.YES, Live.share(w.view("Sam"), now + 1))
    }

    @Test fun aQuietPauseWithTheDuressPinLooksTheSameHereButHoldsNothingBack() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        People.setShare(w.me, "family", People.circles(w.me).first { it.id == "family" }.share or People.LIVE)
        Quiet.start(mum, w.outbox, now, now + 4 * h, sos = false, duress = true, c = c)
        assertTrue(w.got("Mum").single().body.startsWith("u=${nowS + 4 * 3600} d=1 ")) // her phone is told
        assertTrue(Quiet.on(mum, now + 1)) // this phone shows it paused...
        assertEquals(Live.Share.PAUSED, Live.share(mum, now + 1, cover = true))
        assertEquals(Live.Share.YES, Live.share(mum, now + 1)) // ...but she still gets everything
        assertTrue(People.gets(mum, "C", now + 1))
        // Every screen that says who is told reads as if the pause were real (they read the real clock).
        assertFalse(People.gets(mum, "S", now + 1, cover = true))
        val wall = System.currentTimeMillis()
        Quiet.start(mum, FakeOutbox(), wall, wall + h, sos = false, duress = true, c = c)
        assertEquals("Sam", People.who(w.me, "S").en)
        assertEquals(listOf("Sam"), SosPreview.of(w.me).people.map { People.name(it) })
        Quiet.start(mum, FakeOutbox(), now, now + 4 * h, sos = false, duress = true, c = c) // back to this test's clock
        // Resume keeps the duress mark on her phone.
        w.outbox.rows.clear()
        Quiet.resume(mum, w.outbox, now + 2, duress = false, c = c)
        assertTrue(w.got("Mum").single().body.startsWith("u=0 d=1 "))
    }

    @Test fun aQuietPauseRunsOutSilentlyOrHandsOverAPauseForEveryone() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        Quiet.start(mum, w.outbox, now, now + h, sos = false, duress = false, c = c)
        w.outbox.rows.clear()
        Quiet.expire(w.me, w.outbox, now + h + 1, c)
        assertTrue(w.outbox.rows.isEmpty()) // both phones knew the end time
        assertFalse(Quiet.on(mum, now + h + 1))
        // A pause for everyone that started meanwhile never reached her: she gets it when hers ends.
        Quiet.start(mum, w.outbox, now, now + h, sos = false, duress = false, c = c)
        Pause.start(w.me, w.outbox, now + 1, now + 3 * h, false, c)
        assertEquals(1, w.got("Mum").size) // only her own pause so far
        w.outbox.rows.clear()
        Quiet.expire(w.me, w.outbox, now + h + 1, c)
        assertEquals("u=${(now + 3 * h) / 1000}", w.got("Mum").single().body.substringBefore(' '))
    }

    @Test fun resumeWithTheDuressPinLooksResumedButThePauseGoesOn() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        Quiet.start(mum, w.outbox, now, now + 4 * h, sos = false, duress = false, c = c)
        w.outbox.rows.clear()
        assertTrue(Quiet.resume(mum, w.outbox, now + 1, duress = true, c = c))
        assertFalse(Quiet.on(mum, now + 2)) // this phone: resumed
        assertTrue(Quiet.blocks(mum, now + 2)) // really: still paused
        assertTrue(w.outbox.rows.isEmpty()) // and she isn't told it ended
        assertFalse(People.gets(mum, "C", now + 2))
        assertTrue(People.gets(mum, "C", now + 2, cover = true))
    }

    @Test fun aQuietPauseDropsWhatWasWaitingForThemAndNeverReachesSomeoneWhoGetsNoPauses() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        queueText(w.me, w.outbox, 'C', c.encode(), now)
        queueText(w.me, w.outbox, 'S', SosBody.encode("sosid123", false, c), now)
        Quiet.start(mum, w.outbox, now + 1000, now + h, sos = true, duress = false, c = c)
        assertEquals(listOf('S', 'P'), w.got("Mum").map { it.type }) // her check-in went, her (allowed) SOS stays
        // Someone who only gets your SOS never sees a pause, so a quiet one tells them nothing either.
        val sos = World()
        People.setShare(sos.me, "family", People.SOS)
        Quiet.start(sos.view("Mum"), sos.outbox, now, now + h, sos = false, duress = false, c = c)
        assertTrue(sos.got("Mum").isEmpty())
        assertTrue(Quiet.on(sos.view("Mum"), now + 1))
    }

    @Test fun anAreaSticksUntilYouAreWellIntoAnother() {
        val first = Fuzzy.area(28.6199, 77.2090, null) // just under a cell edge (28.62)
        assertEquals(first, Fuzzy.area(28.6201, 77.2090, first)) // a few metres over the edge: still the same area
        assertNotEquals(first, Fuzzy.area(28.6260, 77.2090, first)) // ~700 m in: the new area
        val calm = Fuzzy.apply(Fuzzy.AREA, 'R', "o=0 a=1 " + c.encode())
        assertEquals(Fuzzy.AREA_M, CheckIn.parse(calm)!!.accuracy) // "arrived" is calm: the area
        assertEquals(c.lat, CheckIn.parse(Fuzzy.apply(Fuzzy.AREA, 'R', "o=1 " + c.encode()))!!.lat) // "late" is an alert: exact
        assertEquals(Fuzzy.AREA_M, CheckIn.parse(Fuzzy.apply(Fuzzy.AREA, 'N', "m=0 " + c.encode()))!!.accuracy)
    }

    @Test fun movingSomeoneToACircleWithOtherPrecisionNeedsThePin() {
        assertFalse(People.needsPin(People.SOS, People.SOS, Fuzzy.AREA, Fuzzy.EXACT)) // more exact: no PIN
        assertTrue(People.needsPin(People.SOS, People.SOS, Fuzzy.EXACT, Fuzzy.WRONG))
        assertFalse(People.needsPin(People.SOS, People.SOS, Fuzzy.AREA, Fuzzy.AREA))
    }

    // ---- Share for a while ----

    @Test fun shareForAWhileAddsRouteAndLiveUntilItsTimeAndBothPhonesKnowIt() = runBlocking {
        val w = World()
        val mum = w.view("Mum") // Family: no live view, no route
        assertEquals(Live.Share.OFF, Live.share(mum, now))
        assertTrue(TempShare.start(mum, w.outbox, now, now + h, trip = false, c = c))
        assertEquals(Live.Share.YES, Live.share(mum, now + 1))
        assertTrue(Route.shares(mum, now + 1))
        assertTrue(w.got("Mum").single().body.contains("t=60 "))
        w.deliver()
        val seen = PartnerStatus.load(People.confirmed(w.mum).single())
        assertEquals(nowS + 3600, seen.tempUntil)
        assertTrue(seen.sharesAt(nowS + 10) and People.LIVE != 0)
        assertEquals(0, seen.sharesAt(nowS + 3601) and People.LIVE) // ends by itself on her phone too
        assertEquals(Live.Share.OFF, Live.share(mum, now + h + 1)) // and here
        assertEquals(0, TempShare.expire(w.me, w.outbox, now + h + 1, c)) // no text needed
        assertEquals(0L, TempShare.until(mum))
    }

    @Test fun untilIArriveEndsWithTheJourneyAndTellsThem() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        assertFalse(TempShare.start(mum, w.outbox, now, now + h, trip = true, c = c)) // no journey: nothing to end it
        Trip.start(w.me, now, 30 * 60_000L)
        assertTrue(TempShare.start(mum, w.outbox, now, TempShare.tripEnd(w.me, now), trip = true, c = c))
        assertTrue(w.got("Mum").single().body.contains("a=150 ")) // 30 min + 2 h at the latest
        w.deliver()
        assertTrue(PartnerStatus.load(People.confirmed(w.mum).single()).tempTrip)
        Trip.end(w.me) // arrived
        assertEquals(0, People.share(mum, now + 60_000) and People.LIVE)
        assertEquals(now + 60_000, TempShare.nextAt(w.me, now + 60_000)) // the watch alarm comes straight away
        assertEquals(1, TempShare.expire(w.me, w.outbox, now + 60_000, c))
        w.deliver(now + 60_000)
        assertEquals(0L, PartnerStatus.load(People.confirmed(w.mum).single()).tempUntil)
    }

    @Test fun stoppingAShareWithTheDuressPinLooksEndedButGoesOnAndTellsThem() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        TempShare.start(mum, w.outbox, now, now + h, trip = false, c = c)
        w.deliver()
        TempShare.stop(mum, w.outbox, now + 1, duress = true, c = c)
        assertFalse(TempShare.shown(mum, now + 2))
        assertEquals(0, People.share(mum, now + 2, cover = true) and People.LIVE) // this phone: ended
        assertTrue(Route.shares(mum, now + 2)) // but the route still goes to her
        assertTrue(w.got("Mum").single().body.contains("d=1 "))
        w.deliver(now + 1)
        val seen = PartnerStatus.load(People.confirmed(w.mum).single())
        assertEquals(nowS + 3600, seen.tempUntil) // her phone keeps the share
        assertEquals('K', seen.alert?.type) // and shows the duress sign
        // A journey share stopped this way sends nothing more when the journey ends (the real stop sent its last text already).
        Trip.start(w.me, now, h)
        TempShare.start(mum, w.outbox, now + 2000, TempShare.tripEnd(w.me, now + 2000), trip = true, c = c)
        TempShare.stop(mum, w.outbox, now + 3000, duress = true, c = c)
        w.outbox.rows.clear()
        Trip.end(w.me)
        assertEquals(0, TempShare.expire(w.me, w.outbox, now + 4000, c))
        // The real PIN ends it for both.
        val w2 = World()
        val mum2 = w2.view("Mum")
        TempShare.start(mum2, w2.outbox, now, now + h, trip = false, c = c)
        TempShare.stop(mum2, w2.outbox, now + 1000, duress = false, c = c) // a second later: texts are timed to the second
        assertFalse(Route.shares(mum2, now + 2000))
        w2.deliver(now + 1000)
        assertEquals(0L, PartnerStatus.load(People.confirmed(w2.mum).single()).tempUntil)
    }

    // ---- The K text ----

    @Test fun aJourneyEndedWithTheDuressPinKeepsSharingUntilIArrive() = runBlocking {
        for (told in listOf(false, true)) for (duress in listOf(false, true)) {
            val w = World()
            val mum = w.view("Mum")
            Trip.start(w.me, now, 30 * 60_000L)
            TempShare.start(mum, w.outbox, now, TempShare.tripEnd(w.me, now), trip = true, c = c)
            w.deliver()
            if (told) w.me.edit(commit = true) { putInt("tripStage", Trip.TOLD) }
            Trip.back(w.me, w.outbox, now + 1000, c, duress)
            TempShare.expire(w.me, w.outbox, now + 2000, c)
            assertEquals(0L, Trip.due(w.me)) // both look ended
            assertFalse(TempShare.shown(mum, now + 3000))
            assertEquals(duress, Route.shares(mum, now + 3000)) // only the real PIN stops the route
            assertEquals(duress, TempShare.active(mum, now + 2 * h)) // until its latest time, 2.5 hours in all
            assertFalse(TempShare.active(mum, now + 3 * h))
            w.deliver(now + 2000)
            assertEquals(if (duress) nowS + 9000 else 0L, PartnerStatus.load(People.confirmed(w.mum).single()).tempUntil)
        }
    }

    @Test fun theLongestKStillFitsOneText() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        People.setPrec(w.me, "family", Fuzzy.AREA)
        People.setShare(w.me, "family", 63)
        Trip.start(w.me, now, 23 * h)
        TempShare.start(mum, w.outbox, now, TempShare.tripEnd(w.me, now), trip = true, c = c)
        val worst = CheckIn(100, -89.12345, -179.12345, 99_999, 1_791_483_096)
        People.announce(mum, w.outbox, now, worst, duress = true) // would throw if too long
        assertEquals(2, w.got("Mum").size)
    }

    @Test fun lessExactFromNowOnDropsTheOldExactSpot() = runBlocking {
        val w = World()
        queueText(w.me, w.outbox, 'C', c.encode(), now)
        w.deliver()
        val mumsView = People.confirmed(w.mum).single()
        assertEquals(c.lat, PartnerStatus.load(mumsView).checkIn?.lat)
        People.setPrec(w.me, "family", Fuzzy.WRONG)
        People.announce(w.view("Mum"), w.outbox, now + 1000, c)
        queueText(w.me, w.outbox, 'C', c.encode(), now + 2000)
        w.deliver(now + 2000)
        val s = PartnerStatus.load(mumsView)
        assertEquals(Fuzzy.WRONG, s.prec)
        assertNull(s.checkIn?.lat) // no spot, old or new
        assertEquals(70, s.checkIn?.battery)
    }

    // ---- Who sees what ----

    @Test fun whoSeesWhatListsEachThingWithItsNotes() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        People.setPrec(w.me, "family", Fuzzy.AREA)
        val live = WhoSees.THINGS.first { it.key == "live" }
        val checkIns = WhoSees.THINGS.first { it.key == "checkins" }
        assertEquals(listOf("Sam"), WhoSees.who(w.me, live, now).map { People.name(it.first) }) // Partner has live view
        assertEquals("area, ~2 km", WhoSees.who(w.me, checkIns, now).first { it.first.id == mum.id }.second?.en)
        assertEquals("What each person can see", WhoSees.summary(w.me, now).en)
        TempShare.start(mum, w.outbox, now, now + h, trip = false, c = c)
        assertEquals("until ${clock(now + h)}", WhoSees.who(w.me, live, now + 1).first { it.first.id == mum.id }.second?.en)
        assertEquals("Mum sees your route until ${clock(now + h)}", WhoSees.summary(w.me, now + 1).en)
        assertEquals("Check-ins (area only) · SOS · Safety alerts", WhoSees.gets(mum).joinToString(" · ") { it.en })
    }

    @Test fun whoSeesWhatShowsWhatThisPhoneShowsSoTheDuressPinChangesNothingOnScreen() = runBlocking {
        val w = World()
        val mum = w.view("Mum")
        val sos = WhoSees.THINGS.first { it.key == "sos" }
        Quiet.start(mum, w.outbox, now, now + h, sos = false, duress = true, c = c)
        assertEquals("paused until ${clock(now + h)}", WhoSees.who(w.me, sos, now + 1).first { it.first.id == mum.id }.second?.en)
        assertEquals("What each person can see", WhoSees.summary(w.me, now + 1).en) // never on the Settings front page (user, M17)
        TempShare.start(mum, w.outbox, now, now + h, trip = false, c = c)
        TempShare.stop(mum, w.outbox, now + 1000, duress = true, c = c)
        val live = WhoSees.THINGS.first { it.key == "live" }
        assertTrue(WhoSees.who(w.me, live, now + 2000).none { it.first.id == mum.id }) // looks stopped, like the real PIN
    }

    @Test fun sharesSavedBeforeM17StillLoad() {
        val p = FakePrefs()
        p.edit().putString("partnerShares", "5,123").commit()
        val s = PartnerStatus.load(p)
        assertEquals(5, s.shares)
        assertEquals(123L, s.sharesTime)
        assertEquals(0L, s.tempUntil)
        assertEquals(Fuzzy.EXACT, s.prec)
    }
}
