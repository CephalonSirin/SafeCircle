package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Circles (M10): several people, each paired one to one, and who gets what. */
class M10Test {
    private val now = 1_790_000_000_000L // unix ms
    private val nowS = now / 1000
    private val c = CheckIn(70, 28.6, 77.2, 12, nowS)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    /** Me paired with Sam (the first person, plain keys, circle Partner), then Mum (Family) and Rita (Friends). */
    private class World(val me: FakePrefs, val sam: FakePrefs, val mum: FakePrefs, val rita: FakePrefs) {
        fun view(name: String) = People.confirmed(me).first { People.name(it) == name }
    }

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

    private fun world(): World {
        val (me, sam) = paired()
        return World(me, sam, pairWith(me, "family", "Mum", "9000000001"), pairWith(me, "friends", "Rita", "9000000002"))
    }

    private fun rows(o: FakeOutbox, w: World) = o.rows.values.map { People.name(People.get(w.me, it.person)) }.sorted()

    // ---- Storage ----

    @Test fun aPersonsKeysLiveUnderTheirIdAndEverythingElseIsShared() {
        val main = FakePrefs()
        val p = PersonPrefs(main, "x1")
        p.edit().putString("partnerName", "Mum").putLong("pauseUntil", 5).commit()
        assertEquals("Mum", main.map["p.x1.partnerName"])
        assertEquals(5L, main.map["pauseUntil"]) // this phone's own state, the same for everyone
        assertFalse(main.map.containsKey("partnerName"))
        assertEquals("Mum", p.getString("partnerName", null))
    }

    @Test fun thePairingFromBeforeCirclesIsTheFirstPersonWithNoMigration() {
        val (me, _) = paired()
        val first = People.confirmed(me).single()
        assertEquals("", first.id)
        assertEquals("Partner", People.circle(first).name.en) // the old pairing was "the partner": everything shared
        // Same keys and the same relay room as the single partner had, so the other phone notices nothing.
        assertEquals(Relay.room(Pairing.load(me)!!), Relay.room(Pairing.load(first)!!))
        assertTrue(Pairing.load(me)!!.sendKey.contentEquals(Pairing.load(first)!!.sendKey))
    }

    @Test fun everyPersonHasTheirOwnKeysAndRoom() {
        val w = world()
        val keys = People.confirmed(w.me).map { b64(Pairing.load(it)!!.sendKey) }
        val rooms = People.confirmed(w.me).map { Relay.room(Pairing.load(it)!!) }
        assertEquals(3, keys.toSet().size)
        assertEquals(3, rooms.toSet().size)
        val mine = People.confirmed(w.me).map { b64(Pairing.load(it)!!.myPub) }
        assertEquals(3, mine.toSet().size) // a fresh key pair for each pairing
    }

    @Test fun aTextForMumCantBeOpenedOnSamsPhone() = runBlocking {
        val w = world()
        val o = FakeOutbox()
        queueText(w.view("Mum"), o, 'C', c.encode(), now)
        val text = o.rows.values.single().text
        // Over the relay (an SMS would only ever reach Mum's number anyway).
        assertEquals(Inbound.IGNORED, Inbox.process(w.sam, FakeSeen(), "relay", text, nowS, samePhone = same))
        assertEquals(Inbound.APPLIED, Inbox.process(w.mum, FakeSeen(), "relay", text, nowS, samePhone = same))
    }

    // ---- Who gets what ----

    @Test fun textsGoToTheCirclesThatShareThem() = runBlocking {
        val w = world()
        fun to(row: Char) = FakeOutbox().also { runBlocking { queueText(w.me, it, row, c.encode(), now) } }.let { rows(it, w) }
        assertEquals(listOf("Mum", "Sam"), to('C')) // Friends don't get check-ins
        assertEquals(listOf("Mum", "Rita", "Sam"), to('S')) // everyone gets an SOS
        assertEquals(listOf("Mum", "Sam"), to('N')) // alerts
        assertEquals(listOf("Mum", "Rita", "Sam"), to('U')) // a reset tells everyone
    }

    @Test fun eachCopyOpensOnlyOnItsOwnPhoneAndCountsThere() = runBlocking {
        val w = world()
        val o = FakeOutbox()
        Sos.start(w.me, o, now, c)
        val phones = mapOf("Sam" to w.sam, "Mum" to w.mum, "Rita" to w.rita)
        for (row in o.rows.values) {
            val name = People.name(People.get(w.me, row.person))
            phones.forEach { (who, phone) ->
                val r = Inbox.process(phone, FakeSeen(), "relay", row.text, nowS, samePhone = same)
                assertEquals("$name's copy on $who's phone", if (who == name) Inbound.APPLIED else Inbound.IGNORED, r)
            }
        }
        phones.values.forEach { assertTrue(PartnerStatus.load(it).sos!!.active) }
    }

    @Test fun aDuressAllClearReachesExactlyThePeopleTheRealOneWould() = runBlocking {
        val w = world()
        fun fine(duress: Boolean) = FakeOutbox().also { o ->
            runBlocking {
                w.me.edit().putLong("nightAsk", now - 60_000).remove("mySos").remove("mySosDuress").commit()
                assertTrue(NightWatch.fine(w.me, o, now, c, duress))
            }
        }
        val real = fine(false)
        val duress = fine(true)
        assertEquals(rows(real, w), rows(duress, w))
        assertEquals(real.rows.values.map { it.type }.toSet(), duress.rows.values.map { it.type }.toSet()) // same outbox label
        assertEquals(listOf("Mum", "Sam"), rows(duress, w)) // Rita (Friends) gets no alerts, so not this either
    }

    @Test fun hiddenDuressUpdatesTakeTheCheckInsPlaceForTheSamePeople() = runBlocking {
        val w = world()
        val o = FakeOutbox()
        Sos.start(w.me, o, now, c)
        Sos.end(w.me, o, now + 1000, c, duress = true)
        o.clear()
        assertTrue(CheckIns.queue(w.me, o, now + 3_600_000, c))
        assertEquals(listOf("Mum", "Sam"), rows(o, w)) // exactly who a check-in would go to
        assertTrue(o.rows.values.all { it.type == "H" })
    }

    @Test fun liveViewFollowsTheCircle() {
        val w = world()
        assertEquals(Live.Share.YES, Live.share(w.view("Sam"), now))
        assertEquals(Live.Share.OFF, Live.share(w.view("Mum"), now)) // Family: live view off by default
        People.setShare(w.me, "family", People.circles(w.me).first { it.id == "family" }.share or People.LIVE)
        assertEquals(Live.Share.YES, Live.share(w.view("Mum"), now))
    }

    // ---- Receiving ----

    @Test fun aTextIsAppliedToTheRightPersonOnly() = runBlocking {
        val w = world()
        val mumKey = Pairing.load(w.mum)!!.sendKey
        val text = Messages.seal(mumKey, 'C', CheckIn(33).encode(), nowS)
        assertEquals(Inbound.APPLIED, Inbox.process(w.me, FakeSeen(), "+919000000001", text, nowS, samePhone = same))
        assertEquals(33, PartnerStatus.load(w.view("Mum")).checkIn?.battery)
        assertEquals(0L, PartnerStatus.load(w.view("Sam")).heard)
        assertEquals(0L, PartnerStatus.load(w.view("Rita")).heard)
    }

    @Test fun aForgeryFromMumsNumberWarnsAboutMumOnly() = runBlocking {
        val w = world()
        val forged = Messages.seal(ByteArray(32), 'S', "s=AAAAAAAA b=5", nowS)
        assertEquals(Inbound.UNVERIFIED, Inbox.process(w.me, FakeSeen(), "+919000000001", forged, nowS, samePhone = same))
        assertTrue(w.view("Mum").getLong("partnerUnverified", 0) > 0)
        assertEquals(0L, w.view("Sam").getLong("partnerUnverified", 0))
        assertEquals(Inbound.IGNORED, Inbox.process(w.me, FakeSeen(), "+911111111111", forged, nowS, samePhone = same))
    }

    @Test fun theRelaySaysWhoItIsFromSoAnotherPersonsKeyNeverCounts() = runBlocking {
        val w = world()
        val samText = Messages.seal(Pairing.load(w.sam)!!.sendKey, 'C', CheckIn(50).encode(), nowS)
        assertEquals(Inbound.IGNORED, Inbox.process(w.view("Mum"), FakeSeen(), "relay", samText, nowS, samePhone = same))
        assertEquals(0L, w.view("Mum").getLong("partnerUnverified", 0)) // relay junk never warns
    }

    @Test fun someoneWhoSharesSosOnlyIsNeverReportedMissing() = runBlocking {
        val w = world()
        val o = FakeOutbox()
        People.announce(w.view("Rita"), o, now, c) // Rita's phone learns what she gets from me: SOS only
        val k = o.rows.values.single()
        assertEquals("K", k.type)
        assertEquals(Inbound.APPLIED, Inbox.process(w.rita, FakeSeen(), "+919000000100", k.text, nowS, samePhone = same))
        val s = PartnerStatus.load(w.rita)
        assertEquals(People.SOS, s.shares)
        assertTrue(s.heard > 0) // it carries a check-in, so an older app just sees a check-in
        assertEquals(0L, Missed.base(s)) // no missed check-in alerts about me on Rita's phone
        assertTrue(Missed.base(PartnerStatus(heard = nowS)) > 0) // an older app that never says: alerts as before
    }

    @Test fun anOlderSharesMessageNeverOverridesANewerOne() {
        val key = ByteArray(32) { 1 }
        val newer = Messages.open(key, Messages.seal(key, 'K', "k=15 b=50", nowS))!!
        val older = Messages.open(key, Messages.seal(key, 'K', "k=2 b=50", nowS - 60))!!
        assertEquals(15, PartnerStatus().apply(newer).apply(older).shares)
    }

    // ---- Channels and the daily text budget ----

    private fun flush(o: FakeOutbox, prefs: FakePrefs, at: Long, connected: Boolean = false, today: Int = 0) =
        mutableListOf<Outgoing>().also { out -> runBlocking { Outbox.flush(o, at, prefs, connected, today) { out += it } } }

    @Test fun laterPeopleGetCheckInsOverTheInternetOnlyUnlessTextBackupIsOn() = runBlocking {
        val w = world()
        assertTrue(People.textBackup(w.view("Sam"))) // the first person: as before
        assertFalse(People.textBackup(w.view("Mum"))) // added once someone was paired
        w.view("Mum").edit().putLong("netOkAt", now).commit() // her app uses the relay, so her check-ins can go that way only
        val o = FakeOutbox()
        queueText(w.me, o, 'C', c.encode(), now)
        queueText(w.me, o, 'S', "s=AAAAAAAA " + c.encode(), now)
        val sent = flush(o, w.me, now).map { People.name(People.get(w.me, it.person)) + ":" + it.type }.sorted()
        assertEquals(listOf("Mum:S", "Rita:S", "Sam:C", "Sam:S"), sent)
        o.rows.values.filter { it.type == "S" || it.person == "" }.forEach { o.sent(it.id) } // those went out
        w.view("Mum").edit().putBoolean("textBackup", true).commit()
        assertEquals(listOf("Mum:C"), flush(o, w.me, now + 3_600_000).map { People.name(People.get(w.me, it.person)) + ":" + it.type })
    }

    @Test fun afterTheDaysTextsOnlySosAndAlertsStillGoBySms() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        listOf('C', 'T', 'S', 'N', 'P').forEach { queueText(me, o, it, c.encode(), now) }
        val sent = flush(o, me, now, today = Outbox.QUIET_AT).map { it.type }.toSet()
        assertEquals(setOf("S", "N", "P"), sent)
    }

    @Test fun theTextCountStartsAgainEachDay() {
        val p = FakePrefs()
        repeat(3) { Outbox.countText(p, 100) }
        assertEquals(3, Outbox.textsToday(p, 100))
        assertEquals(0, Outbox.textsToday(p, 101))
        Outbox.countText(p, 101)
        assertEquals(1, Outbox.textsToday(p, 101))
    }

    @Test fun sosRepeatsTryTheInternetFirstButTheFirstSosNeverWaits() = runBlocking {
        val w = world()
        People.confirmed(w.me).forEach { it.edit().putLong("netOkAt", now).commit() } // everyone's app uses the relay
        val o = FakeOutbox()
        Sos.start(w.me, o, now, c)
        assertTrue(o.rows.values.none { it.relayFirst })
        assertEquals(3, flush(o, w.me, now, connected = true).size) // the first SOS: SMS at once, to all three
        o.rows.values.toList().forEach { o.sent(it.id) }
        val repeat = now + 2 * 60_000
        assertTrue(Sos.update(w.me, o, repeat, c))
        assertTrue(o.rows.values.all { it.relayFirst })
        assertEquals(0, flush(o, w.me, repeat, connected = true).size) // waits for the internet
        // Sam's phone picks it up over the relay: done. The others still get it by SMS after 2 minutes.
        val sams = o.rows.values.first { it.person == "" }
        assertEquals(sams.id, Relay.onAck(o, w.view("Sam"), sams.id, repeat + 5_000, ours = true)?.id)
        assertFalse(o.rows.containsKey(sams.id))
        assertEquals(2, flush(o, w.me, repeat + 2 * 60_000, connected = true).size)
    }

    @Test fun aRepeatAfterAnSosThatNeverGotOutDoesNotWait() = runBlocking {
        val w = world()
        People.confirmed(w.me).forEach { it.edit().putLong("netOkAt", now).commit() }
        val o = FakeOutbox()
        Sos.start(w.me, o, now, c) // no signal: the first texts are still waiting
        assertTrue(Sos.update(w.me, o, now + 2 * 60_000, c))
        assertTrue(o.rows.values.none { it.relayFirst }) // this one may be someone's first
    }

    @Test fun aRelayPickUpStillNeverFinishesTheFirstSosOrAnAlert() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        Sos.start(me, o, now, c)
        val first = o.rows.values.single()
        Relay.onAck(o, People.get(me, ""), first.id, now, ours = true)
        assertTrue(o.rows.containsKey(first.id)) // SMS confirms it too
    }

    // ---- Adding and removing ----

    @Test fun removingOnePersonLeavesEveryoneElseUntouched() = runBlocking {
        val w = world()
        val o = FakeOutbox()
        queueText(w.me, o, 'S', "s=AAAAAAAA " + c.encode(), now)
        val mum = w.view("Mum")
        val before = w.me.map.filterKeys { !it.startsWith("p.${mum.id}.") && it != "people" }
        o.dropPerson(mum.id)
        People.forget(mum)
        assertEquals(listOf("Rita", "Sam"), People.confirmed(w.me).map { People.name(it) }.sorted())
        assertTrue(w.me.map.keys.none { it.startsWith("p.${mum.id}.") })
        assertEquals(before, w.me.map.filterKeys { it != "people" }) // Sam's plain keys, Rita's, PINs: all as they were
        assertEquals(listOf("Rita", "Sam"), rows(o, w))
    }

    @Test fun removingTheFirstPersonKeepsTheOthers() {
        val w = world()
        People.forget(w.view("Sam"))
        assertEquals(listOf("Mum", "Rita"), People.confirmed(w.me).map { People.name(it) }.sorted())
        assertTrue(Pairing.isConfirmed(w.me))
        val next = People.add(w.me, "friends") // never the plain slot again: late receipts for the old person must not land here
        assertNotEquals("", next.id)
    }

    @Test fun anUnfinishedPairingIsNobodyToSendTo() = runBlocking {
        val (me, _) = paired()
        val pending = People.add(me, "family")
        assertEquals(2, People.ids(me).size)
        assertEquals(1, People.confirmed(me).size)
        assertFalse(Pairing.isConfirmed(pending))
        val o = FakeOutbox()
        queueText(me, o, 'S', "s=AAAAAAAA b=1", now)
        assertEquals(listOf(""), o.rows.values.map { it.person })
    }

    @Test fun atMostEightPeople() {
        val me = FakePrefs()
        repeat(People.MAX) { People.add(me, "family") }
        assertFalse(People.canAdd(me))
        assertEquals(People.MAX, People.ids(me).size)
    }

    @Test fun mainPrefsMeanAnyoneAndAViewMeansThatPerson() {
        val (me, _) = paired()
        val pending = People.add(me, "family")
        assertTrue(Pairing.isConfirmed(me))
        assertFalse(Pairing.isConfirmed(pending))
        assertNotEquals(People.get(me, ""), pending)
    }

    // ---- Circles ----

    @Test fun anEmptyCircleCanGoButNotOneWithPeopleOrTheLastOne() {
        val w = world()
        assertFalse(People.deleteCircle(w.me, "family")) // Mum is in it
        val c2 = People.addCircle(w.me, "Work")
        assertEquals(People.SOS, c2.share) // a new circle starts with SOS only
        assertTrue(People.deleteCircle(w.me, c2.id))
        val me = FakePrefs()
        People.circles(me).drop(1).forEach { assertTrue(People.deleteCircle(me, it.id)) }
        assertFalse(People.deleteCircle(me, People.circles(me).single().id))
    }

    @Test fun someoneInADeletedCircleFallsBackToTheFirstCircle() {
        val me = FakePrefs()
        val p = People.add(me, "gone")
        assertEquals(People.circles(me).first().id, People.circle(p).id)
    }

    @Test fun namesReadNaturally() {
        fun n(vararg s: String) = People.names(s.map { FakePrefs().apply { edit().putString("partnerName", it).commit() } }).en
        assertEquals("nobody", n())
        assertEquals("Mum", n("Mum"))
        assertEquals("Mum and Dad", n("Mum", "Dad"))
        assertEquals("Mum, Dad and Rita", n("Mum", "Dad", "Rita"))
        assertEquals("Mum, Dad and 2 more", n("Mum", "Dad", "Rita", "Sam"))
    }
}
