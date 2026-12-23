package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SOS clarity (M14): the countdown preview, the per-person SOS timeline, "opened", duress parity, warmer copy. */
class M14Test {
    private val now = System.currentTimeMillis()
    private val c = CheckIn(70, 28.6, 77.2, 12, now / 1000)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    private fun pairWith(me: FakePrefs, circle: String, name: String, phone: String): FakePrefs {
        val them = FakePrefs()
        val theirs = Pairing.ownCode(them, phone, name)
        val p = People.add(me, circle)
        val mine = Pairing.ownCode(p, "9000000100", "Avery")
        assertNull(Pairing.complete(p, mine, theirs.encode()))
        assertNull(Pairing.complete(them, theirs, mine.encode()))
        Pairing.confirm(p)
        Pairing.confirm(them)
        return them
    }

    /** Me with Sam (Partner: SOS + live), Mum (Family: SOS, no live) and Rita in a circle that only shares check-ins. */
    private class World(val me: FakePrefs, val sam: FakePrefs, val mum: FakePrefs) {
        fun view(name: String) = People.confirmed(me).first { People.name(it) == name }
    }

    private fun world(): World {
        val (me, sam) = paired()
        val mum = pairWith(me, "family", "Mum", "9000000001")
        val work = People.addCircle(me, "Work")
        People.setShare(me, work.id, People.CHECKINS)
        pairWith(me, work.id, "Rita", "9000000002")
        return World(me, sam, mum)
    }

    private fun names(p: SosPreview) = p.people.map { People.name(it) }

    // ---- What the countdown says ----

    @Test fun theCountdownListsExactlyThePeopleWhoGetTheSos() {
        val w = world()
        val p = SosPreview.of(w.me)
        assertEquals(listOf("Sam", "Mum"), names(p))
        assertEquals("A text and an internet alert go to both, with your latest location", p.lines.first().en)
        assertEquals(SosPreview.REPEATS.en, p.lines.last().en)
    }

    @Test fun oneRecipientIsNamed() {
        val (me, _) = paired()
        assertEquals("A text and an internet alert go to Sam, with your latest location", SosPreview.of(me).lines.map { it.en }.first())
        assertEquals("Sam can open your live map", SosPreview.of(me).lines.map { it.en }[1]) // Partner circle shares live view
    }

    @Test fun theLiveLineOnlyNamesPeopleWithLiveView() {
        val w = world()
        assertTrue("Sam can open your live map" in SosPreview.of(w.me).lines.map { it.en }) // Mum's Family circle has no live view
        People.setShare(w.me, "family", People.SOS or People.LIVE)
        assertTrue("They can all open your live map" in SosPreview.of(w.me).lines.map { it.en })
        w.me.edit().putBoolean("liveShare", false).commit() // live view switched off: nobody can
        assertTrue(SosPreview.of(w.me).lines.map { it.en }.none { "live map" in it })
    }

    @Test fun withTheInternetOffItOnlyPromisesAText() {
        val w = world()
        w.me.edit().putBoolean("relay", false).commit()
        val lines = SosPreview.of(w.me).lines.map { it.en }
        assertEquals("A text goes to both, with your latest location", lines.first())
        assertTrue(lines.none { "live map" in it }) // live view needs the internet
    }

    @Test fun theEmergencyInfoLineOnlyWhenItIsSetAndShared() {
        val (me, _) = paired()
        assertTrue(SosPreview.of(me).lines.map { it.en }.none { "emergency info" in it })
        Medical.save(me, MedCard(blood = "O+"))
        assertTrue("Your emergency info goes with it" in SosPreview.of(me).lines.map { it.en })
        me.edit().putBoolean("medShare", false).commit()
        assertTrue(SosPreview.of(me).lines.map { it.en }.none { "emergency info" in it })
    }

    @Test fun theCountdownLooksTheSameWhileAHiddenDuressSosRuns() = runBlocking {
        val w = world()
        val before = SosPreview.of(w.me)
        assertTrue(Sos.startHidden(w.me, FakeOutbox(), now, c, null))
        val during = SosPreview.of(w.me)
        assertEquals(names(before), names(during))
        assertEquals(before.lines, during.lines)
    }

    // ---- The timeline ----

    private fun started(w: World, o: FakeOutbox = FakeOutbox()): FakeOutbox = runBlocking {
        Sos.start(w.me, o, now, c)
        o
    }

    private fun rows(w: World) = SosTrail.view(SosPreview.of(w.me).people, SosTrail.load(w.me)).associateBy { it.name }

    @Test fun everyoneStartsWaitingThenEachStepShows() {
        val w = world()
        val o = started(w)
        val sam = w.view("Sam").id
        val mum = w.view("Mum").id
        assertEquals(SosTrail.State.WAITING, rows(w)["Sam"]!!.state)
        assertEquals("Waiting for signal to send", rows(w)["Sam"]!!.lines.single().text.en)

        val samRow = o.rows.values.first { it.person == sam }
        SosTrail.note(w.me, samRow, SosTrail.Event.TEXT, now + 1_000)
        assertEquals(SosTrail.State.SENT, rows(w)["Sam"]!!.state)
        assertEquals(listOf("Sent by text", "Not reached yet. We keep trying."), rows(w)["Sam"]!!.lines.map { it.text.en })

        SosTrail.note(w.me, samRow, SosTrail.Event.NET, now + 2_000)
        SosTrail.note(w.me, samRow, SosTrail.Event.RECEIPT, now + 3_000)
        val r = rows(w)["Sam"]!!
        assertEquals(SosTrail.State.REACHED, r.state)
        assertEquals(listOf("Sent by text and internet", "Reached Sam's phone (text receipt)"), r.lines.map { it.text.en })
        assertEquals(now + 1_000, r.lines[0].time) // sent: the first channel's time

        val mumRow = o.rows.values.first { it.person == mum }
        SosTrail.note(w.me, mumRow, SosTrail.Event.NET, now + 1_000)
        SosTrail.note(w.me, mumRow, SosTrail.Event.ONLINE, now + 4_000)
        assertEquals(listOf("Sent by internet", "Picked up online"), rows(w)["Mum"]!!.lines.map { it.text.en })
    }

    @Test fun theFirstTimeWinsAndTheEarlierOfReceiptAndPickUpIsShown() {
        val w = world()
        val o = started(w)
        val row = o.rows.values.first { it.person == w.view("Sam").id }
        SosTrail.note(w.me, row, SosTrail.Event.ONLINE, now + 2_000)
        SosTrail.note(w.me, row, SosTrail.Event.RECEIPT, now + 5_000)
        SosTrail.note(w.me, row, SosTrail.Event.ONLINE, now + 9_000) // a later repeat picked up: still the first time
        val reached = rows(w)["Sam"]!!.lines.single { it.text.en == "Picked up online" }
        assertEquals(now + 2_000, reached.time)
    }

    @Test fun onlyRowsOfTheRunningSosCount() = runBlocking {
        val w = world()
        val o = started(w)
        val sam = w.view("Sam").id
        val old = Outgoing("OLDROW01", "1", "x", now - 1, type = "S", person = sam) // queued for an earlier SOS
        SosTrail.note(w.me, old, SosTrail.Event.RECEIPT, now)
        SosTrail.note(w.me, old.copy(created = now, type = "C"), SosTrail.Event.RECEIPT, now) // a check-in
        assertEquals(SosTrail.State.WAITING, rows(w)["Sam"]!!.state)
    }

    @Test fun aNewSosStartsAFreshTimeline() = runBlocking {
        val w = world()
        val o = started(w)
        SosTrail.note(w.me, o.rows.values.first(), SosTrail.Event.TEXT, now)
        Sos.end(w.me, o, now + 1_000, c, duress = false)
        Sos.start(w.me, o, now + 2_000, c)
        assertTrue(rows(w).values.all { it.state == SosTrail.State.WAITING })
    }

    @Test fun aRemovedPersonLeavesTheTimeline() {
        val w = world()
        val o = started(w)
        val mum = w.view("Mum")
        SosTrail.note(w.me, o.rows.values.first { it.person == mum.id }, SosTrail.Event.TEXT, now)
        People.forget(mum)
        assertEquals(setOf("Sam"), rows(w).keys)
    }

    @Test fun updatesAreCountedForTheScreen() = runBlocking {
        val w = world()
        val o = started(w)
        assertEquals(1, w.me.getInt("mySosCount", 0))
        Sos.update(w.me, o, now + 2 * 60_000, c)
        assertEquals(2, w.me.getInt("mySosCount", 0))
    }

    // ---- Opened ----

    private fun openedBy(from: FakePrefs, sosId: String, t: Long = now / 1000) = Messages.seal(Pairing.load(from)!!.sendKey, 'O', "s=$sosId", t)

    @Test fun theHelperOpeningItShowsAndNeverGoesInHistory() = runBlocking {
        val w = world()
        started(w)
        val text = openedBy(w.sam, w.me.getString("mySos", null)!!)
        assertTrue(Messages.open(Pairing.load(w.sam)!!.sendKey, text) != null) // fits one sealed message
        val events = FakeEntries()
        assertEquals(Inbound.APPLIED, Inbox.process(w.me, FakeSeen(), "relay", text, now / 1000, events, same))
        assertTrue(events.rows.isEmpty())
        val sam = w.view("Sam")
        SosTrail.opened(w.me, sam.id, Messages.open(Pairing.load(sam)!!.recvKey, text)!!, now + 5_000)
        val r = rows(w)["Sam"]!!
        assertEquals(SosTrail.State.OPENED, r.state)
        assertEquals("Opened your SOS", r.lines.last().text.en)
        assertTrue(r.lines.last().strong)
    }

    @Test fun anOpenedForAnotherSosIsIgnored() {
        val w = world()
        started(w)
        val sam = w.view("Sam")
        SosTrail.opened(w.me, sam.id, Messages.open(Pairing.load(sam)!!.recvKey, openedBy(w.sam, "OTHERSOS"))!!, now)
        assertEquals(SosTrail.State.WAITING, rows(w)["Sam"]!!.state)
    }

    // ---- Duress ----

    @Test fun aHiddenDuressSosKeepsNoTimeline() = runBlocking {
        val w = world()
        val o = FakeOutbox()
        Sos.startHidden(w.me, o, now, c, null)
        val sam = w.view("Sam")
        SosTrail.mark(w.me, sam.id, SosTrail.Event.TEXT, now)
        SosTrail.opened(w.me, sam.id, Messages.open(Pairing.load(sam)!!.recvKey, openedBy(w.sam, w.me.getString("mySos", null)!!))!!, now)
        assertNull(w.me.getString("mySosTrail", null))
        assertFalse(Sos.shown(w.me))
    }

    @Test fun cancellingLooksTheSameWithEitherPin() = runBlocking {
        val real = world()
        val duress = world()
        listOf(real, duress).forEach { w ->
            val o = started(w)
            SosTrail.note(w.me, o.rows.values.first(), SosTrail.Event.TEXT, now)
            Sos.update(w.me, o, now + 2 * 60_000, c)
        }
        Sos.end(real.me, FakeOutbox(), now + 3 * 60_000, c, duress = false)
        Sos.end(duress.me, FakeOutbox(), now + 3 * 60_000, c, duress = true)
        listOf(real, duress).forEach { w ->
            assertFalse(Sos.shown(w.me))
            assertNull(w.me.getString("mySosTrail", null))
            assertEquals(0, w.me.getInt("mySosCount", 0))
            assertEquals("We've told Sam and Mum you're safe.", Sos.cancelledLine(w.me).en)
        }
        assertEquals(SosPreview.of(real.me).lines.map { it.en }, SosPreview.of(duress.me).lines.map { it.en })
        // and after the duress PIN nothing more is recorded, though the SOS goes on hidden
        SosTrail.mark(duress.me, duress.view("Sam").id, SosTrail.Event.RECEIPT, now + 4 * 60_000)
        assertNull(duress.me.getString("mySosTrail", null))
    }

    // ---- Small fixes and copy ----

    @Test fun aDoubleTapOnResumeSendsOneUpdate() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        me.edit().putLong("pauseUntil", now + 3_600_000).commit()
        assertTrue(Pause.resume(me, o, now, c))
        assertFalse(Pause.resume(me, o, now + 50, c))
        assertEquals(1, o.rows.values.count { it.type == "P" })
    }

    @Test fun arrivalsReadWarmly() {
        assertEquals("Mum got home", Places.arrivalTitle("Mum", "Home", arrived = true).en)
        assertEquals("Mum got home", Places.arrivalTitle("Mum", "home", arrived = true).en)
        assertEquals("Mum got to Work", Places.arrivalTitle("Mum", "Work", arrived = true).en)
        assertEquals("Mum left Home", Places.arrivalTitle("Mum", "Home", arrived = false).en)
    }

    @Test fun aJourneyEndedByArrivingIsTold() {
        fun r(body: String) = PartnerAlert.apply(null, Message('R', "MSGID000", 100, "$body b=50"))!!
        assertEquals(PartnerAlert.ARRIVED, r("o=0 a=1").why)
        assertEquals(0, r("o=0").why)
        assertEquals(1, r("o=1 w=1").why) // an alert keeps its reason
        assertEquals(0, r("o=1 a=1").why)
    }

    // ---- Review round (test-engineer) ----

    @Test fun aClockMovedBackStillRecordsTheRunningSos() = runBlocking {
        val w = world()
        val o = started(w)
        assertTrue(Sos.update(w.me, o, now - 5 * 60_000, c)) // clock set back 5 min: due() sends straight away
        val row = o.rows.values.first { it.person == w.view("Sam").id } // the first rows were dropped
        SosTrail.note(w.me, row, SosTrail.Event.RECEIPT, now - 4 * 60_000)
        assertEquals(SosTrail.State.REACHED, rows(w)["Sam"]!!.state)
    }

    @Test fun aLateReceiptFromAReplacedSosNeverLandsOnTheNewOne() = runBlocking {
        val w = world()
        val o = started(w)
        val old = o.rows.values.first { it.person == w.view("Sam").id }
        Sos.start(w.me, o, now - 60_000, c) // a new SOS after the clock moved back a minute
        SosTrail.note(w.me, old, SosTrail.Event.RECEIPT, now) // the old row's receipt arrives late
        SosTrail.note(w.me, old, SosTrail.Event.NET, now)
        assertEquals(SosTrail.State.WAITING, rows(w)["Sam"]!!.state)
    }

    @Test fun aRemovedPersonsLateReceiptIsIgnored() {
        val w = world()
        val o = started(w)
        val mum = w.view("Mum")
        val row = o.rows.values.first { it.person == mum.id }
        People.forget(mum)
        SosTrail.note(w.me, row, SosTrail.Event.RECEIPT, now)
        assertNull(w.me.getString("mySosTrail", null))
    }

    @Test fun fastUpdatesAfterADuressCancelLeaveTheSameCountAsTheRealPin() = runBlocking {
        val w = world()
        w.me.edit().putBoolean("duressFast", true).commit()
        val o = started(w)
        Sos.end(w.me, o, now + 60_000, c, duress = true)
        assertTrue(Sos.update(w.me, o, now + 2 * 60_000, c)) // the hidden SOS keeps sending fast
        assertEquals(0, w.me.getInt("mySosCount", 0))
        assertNull(w.me.getString("mySosTrail", null))
    }

    @Test fun openedUsesThisPhonesClock() {
        val w = world()
        started(w)
        val sam = w.view("Sam")
        val slow = openedBy(w.sam, w.me.getString("mySos", null)!!, now / 1000 - 3600) // helper's clock an hour slow
        SosTrail.opened(w.me, sam.id, Messages.open(Pairing.load(sam)!!.recvKey, slow)!!, now + 7_000)
        assertEquals(now + 7_000, rows(w)["Sam"]!!.lines.last().time)
    }

    @Test fun aDamagedOrStaleTrailIsIgnoredAndThenRewritten() {
        val w = world()
        started(w)
        val id = w.me.getString("mySos", null)!!
        val sam = w.view("Sam").id
        listOf("", ";", "OLDSOS01;$sam,1,1,1,1,1", "$id;garbage;$sam,1,2;,,,,,;$sam,x,y,z,w,v,u", "$id;$sam,-5,-5,-5,-5,-5").forEach { bad ->
            w.me.edit().putString("mySosTrail", bad).commit()
            assertTrue(bad, rows(w).values.all { it.state == SosTrail.State.WAITING })
        }
        SosTrail.mark(w.me, sam, SosTrail.Event.TEXT, now) // a negative time never blocks a real one
        assertEquals(SosTrail.State.SENT, rows(w)["Sam"]!!.state)
        assertTrue(w.me.getString("mySosTrail", null)!!.startsWith("$id;"))
    }

    @Test fun aReplayedOpenedIsADuplicateAndAnOpenedWithNoSosDoesNothing() = runBlocking {
        val w = world()
        started(w)
        val text = openedBy(w.sam, w.me.getString("mySos", null)!!)
        val seen = FakeSeen()
        val events = FakeEntries()
        assertEquals(Inbound.APPLIED, Inbox.process(w.me, seen, "relay", text, now / 1000, events, same))
        assertEquals(Inbound.DUPLICATE, Inbox.process(w.me, seen, "relay", text, now / 1000, events, same))
        assertTrue(events.rows.isEmpty())
        Sos.end(w.me, FakeOutbox(), now + 1_000, c, duress = false)
        val sam = w.view("Sam")
        SosTrail.opened(w.me, sam.id, Messages.open(Pairing.load(sam)!!.recvKey, openedBy(w.sam, "NOSOS001"))!!, now)
        assertNull(w.me.getString("mySosTrail", null))
    }

    @Test fun theHelperNeverSaysOpenedForADuressSos() {
        assertTrue(PartnerSos.sendsOpened(PartnerSos("SOSAAAAA", 1, active = true, duress = false)))
        assertFalse(PartnerSos.sendsOpened(PartnerSos("SOSAAAAA", 1, active = true, duress = true)))
        assertFalse(PartnerSos.sendsOpened(PartnerSos("SOSAAAAA", 1, active = false, duress = false)))
        assertFalse(PartnerSos.sendsOpened(null))
    }
}
