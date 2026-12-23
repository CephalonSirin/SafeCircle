package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/*
 * M10 review tests (circles: storage, fan-out, routing, the text budget, missed check-ins, live view). Tests marked
 * @Ignore("bug: ...") describe what the rules SHOULD do and fail today; un-ignore them when the bug is fixed.
 */
class M10ReviewTest {
    private val now = 1_790_000_000_000L // unix ms
    private val nowS = now / 1000
    private val min = 60_000L
    private val c = CheckIn(70, 28.6, 77.2, 12, nowS)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }
    private val utc = ZoneOffset.UTC

    private fun pairWith(me: FakePrefs, circle: String, name: String, phone: String): FakePrefs {
        val them = FakePrefs()
        val theirs = Pairing.ownCode(them, phone, name)
        val p = People.add(me, circle)
        val mine = Pairing.ownCode(p, "9000000100", "Avery")
        Pairing.complete(p, mine, theirs.encode())
        Pairing.complete(them, theirs, mine.encode())
        Pairing.confirm(p)
        Pairing.confirm(them)
        return them
    }

    /** Me + Sam (Partner, plain keys), Mum (Family), Rita (Friends). Their phones by name. */
    private class World(val me: FakePrefs, val phones: Map<String, FakePrefs>) {
        fun view(name: String) = People.confirmed(me).first { People.name(it) == name }
        fun key(name: String) = Pairing.load(phones.getValue(name))!!.sendKey // what their phone seals with
    }

    private fun world(): World {
        val (me, sam) = paired()
        val mum = pairWith(me, "family", "Mum", "9000000001")
        val rita = pairWith(me, "friends", "Rita", "9000000002")
        me.edit().putInt("nightStart", 0).putInt("nightEnd", 0).putBoolean("nightWatch", false).commit() // day rules only
        return World(me, mapOf("Sam" to sam, "Mum" to mum, "Rita" to rita))
    }

    /** Me + Sam + [extra] more people in Family: [extra] + 1 people get every SOS. */
    private fun crowd(extra: Int): FakePrefs {
        val (me, _) = paired()
        repeat(extra) { pairWith(me, "family", "P$it", "90000001%02d".format(it)) }
        return me
    }

    private fun who(me: FakePrefs, o: Outgoing) = People.name(People.get(me, o.person))
    private fun names(me: FakePrefs, rows: Collection<Outgoing>) = rows.map { who(me, it) }.sorted()

    private fun flush(o: FakeOutbox, prefs: FakePrefs, at: Long, connected: Boolean = false, today: Int = 0) =
        mutableListOf<Outgoing>().also { out -> runBlocking { Outbox.flush(o, at, prefs, connected, today) { out += it } } }

    private suspend fun from(w: World, name: String, type: Char, body: String, at: Long, seen: FakeSeen = FakeSeen()) =
        Inbox.process(w.me, seen, "relay", Messages.seal(w.key(name), type, body, at), at, samePhone = same) // routed by key

    // ---- Storage ----

    @Test fun everythingTheRulesWriteAboutOnePersonStaysUnderTheirId() = runBlocking {
        val w = world()
        val mum = w.view("Mum")
        val before = HashMap(w.me.map)
        val seen = FakeSeen()
        val mumKey = w.key("Mum")
        var t = nowS - 3600
        fun next() = (++t)
        // One genuine text of every kind from Mum (by key, so the number doesn't matter).
        listOf(
            'C' to c.encode(), 'S' to "s=AAAAAAAA " + c.encode(), 'E' to "s=AAAAAAAA " + c.encode(), 'P' to "u=${nowS + 600} " + c.encode(),
            'N' to "m=1 " + c.encode(), 'R' to "o=1 " + c.encode(), 'L' to c.encode(), 'B' to c.encode(), 'T' to c.encode(), 'K' to "k=15 " + c.encode(),
        ).forEach { (type, body) ->
            assertEquals("$type", Inbound.APPLIED, Inbox.process(w.me, seen, "relay", Messages.seal(mumKey, type, body, next()), nowS, samePhone = same))
        }
        Inbox.process(w.me, seen, "+919000000001", Messages.seal(ByteArray(32), 'C', "b=1", nowS), nowS, samePhone = same) // forged
        Inbox.process(w.me, seen, "relay", Messages.seal(mumKey, 'C', "b=1", nowS + 3600), nowS, samePhone = same) // clock off
        assertTrue(Missed.check(mum, now + 5 * 3600_000, utc))
        val o = FakeOutbox()
        queueText(mum, o, 'C', c.encode(), now)
        queueText(mum, o, 'C', c.encode(), now)
        val (a, b) = o.rows.keys.toList()
        Outbox.onDelivered(o, mum, a, 70, now) // a miss
        Outbox.onDelivered(o, mum, b, 0, now) // delivered
        Relay.onAck(o, mum, "nothing1", now, ours = true)
        mum.edit().putBoolean("liveDeclined", true).commit()
        Inbox.process(w.me, seen, "relay", Messages.seal(mumKey, 'U', c.encode(), nowS), nowS, samePhone = same)
        val changed = (before.keys + w.me.map.keys).filter { before[it] != w.me.map[it] }
        assertTrue(changed.isNotEmpty())
        assertEquals(emptyList<String>(), changed.filter { !it.startsWith("p.${mum.id}.") }) // nothing leaked to Sam's plain keys or the phone's own
    }

    @Test fun thePeopleListStaysCleanThroughAddsAndRemovals() {
        val w = world()
        val pending = People.add(w.me, "friends")
        People.forget(pending)
        People.forget(pending) // twice (Back pressed twice): no harm
        assertEquals(3, People.ids(w.me).size)
        assertTrue(w.me.getString("people", "")!!.split(',').all { it.isNotEmpty() })
        val again = People.add(w.me, "friends")
        assertNotEquals(pending.id, again.id)
        assertEquals(4, People.ids(w.me).size)
    }

    @Test fun theFreedFirstSlotStartsEmptyForTheNextPerson() = runBlocking {
        val w = world()
        val sam = w.view("Sam")
        from(w, "Sam", 'S', "s=AAAAAAAA " + c.encode(), nowS)
        from(w, "Sam", 'K', "k=2 " + c.encode(), nowS + 1)
        sam.edit().putLong("netOkAt", now).putLong("dataOkAt", now).putLong("missedFor", 5).putBoolean("liveDeclined", true).commit()
        People.forget(sam)
        val next = People.add(w.me, "family")
        assertNotEquals("", next.id) // (after the review) a removed first person's slot is never reused
        val s = PartnerStatus.load(next)
        assertEquals(0L, s.heard)
        assertEquals(null, s.sos)
        assertEquals(-1, s.shares)
        assertFalse(Relay.proven(next))
        assertEquals(0L, next.getLong("dataOkAt", 0))
        assertFalse(next.getBoolean("liveDeclined", false))
        assertFalse(People.textBackup(next)) // others are paired, so check-ins go over the internet
        assertEquals("family", People.circle(next).id)
    }

    @Test fun aCircleWithOnlyAnUnfinishedPairingCantBeDeleted() {
        val (me, _) = paired()
        val work = People.addCircle(me, "Work")
        People.add(me, work.id) // pairing not finished yet
        assertFalse(People.deleteCircle(me, work.id))
    }

    @Test fun changingOneCirclesSharingLeavesTheOthersAndUnknownIdsChangeNothing() {
        val me = FakePrefs()
        val before = People.circles(me).map { it.id to it.share }
        People.setShare(me, "nope", 0)
        assertEquals(before, People.circles(me).map { it.id to it.share })
        People.setShare(me, "friends", People.SOS or People.ALERTS)
        assertEquals(before.map { if (it.first == "friends") it.first to (People.SOS or People.ALERTS) else it }, People.circles(me).map { it.id to it.share })
    }

    // ---- Who gets what ----

    @Test fun everyOutboxLabelReachesExactlyItsCircles() = runBlocking {
        val w = world()
        val checkins = listOf("Mum", "Sam")
        val all = listOf("Mum", "Rita", "Sam")
        val expected = mapOf(
            "C" to checkins, "H" to checkins, "P" to checkins,
            "S" to all, "E" to all, "T" to all,
            "N" to checkins, "R" to checkins, "L" to checkins, "B" to checkins,
            "U" to all, "K" to all,
        )
        expected.forEach { (row, people) ->
            val o = FakeOutbox()
            queueText(w.me, o, 'S', "s=AAAAAAAA " + c.encode(), now, row)
            assertEquals(row, people, names(w.me, o.rows.values))
            assertEquals(row, people, People.confirmed(w.me).filter { People.gets(it, row) }.map { People.name(it) }.sorted()) // what screens name
        }
    }

    @Test fun someoneWithoutANumberIsSkippedButTheOthersStillGetIt() = runBlocking {
        val w = world()
        w.view("Mum").edit().remove("partnerPhone").commit() // like the dev stand-in
        val o = FakeOutbox()
        assertTrue(queueText(w.me, o, 'C', c.encode(), now))
        assertEquals(listOf("Sam"), names(w.me, o.rows.values))
        assertFalse(queueText(w.view("Mum"), FakeOutbox(), 'K', c.encode(), now))
    }

    // ---- Receiving with several people ----

    @Test fun aClockWarningLandsOnTheSenderOnly() = runBlocking {
        val w = world()
        assertEquals(Inbound.OUT_OF_WINDOW, Inbox.process(w.me, FakeSeen(), "relay", Messages.seal(w.key("Mum"), 'C', "b=5", nowS + 3600), nowS, samePhone = same))
        assertTrue(w.view("Mum").getLong("partnerClockOff", 0) > 0)
        assertEquals(0L, w.view("Sam").getLong("partnerClockOff", 0))
        assertEquals(0L, w.view("Rita").getLong("partnerClockOff", 0))
    }

    @Test fun aGenuineTextFromSomeoneElsesNumberStillLandsByKeyAndWarnsNobody() = runBlocking {
        val w = world()
        val text = Messages.seal(w.key("Mum"), 'C', "b=44", nowS)
        assertEquals(Inbound.APPLIED, Inbox.process(w.me, FakeSeen(), "+919000000002", text, nowS, samePhone = same)) // Rita's number
        assertEquals(44, PartnerStatus.load(w.view("Mum")).checkIn?.battery)
        assertEquals(0L, w.view("Rita").getLong("partnerUnverified", 0))
        assertEquals(0L, PartnerStatus.load(w.view("Rita")).heard)
    }

    @Test fun aGenuineTextClearsOnlyThatPersonsWarnings() = runBlocking {
        val w = world()
        listOf("Sam", "Mum").forEach { w.view(it).edit().putLong("partnerUnverified", 1).putLong("partnerClockOff", 1).commit() }
        assertEquals(Inbound.APPLIED, from(w, "Mum", 'C', "b=44", nowS))
        assertEquals(0L, w.view("Mum").getLong("partnerUnverified", 0))
        assertEquals(1L, w.view("Sam").getLong("partnerUnverified", 0))
        assertEquals(1L, w.view("Sam").getLong("partnerClockOff", 0))
    }

    @Test fun theSameTextTwiceIsADuplicateButAnotherPersonsTextStillApplies() = runBlocking {
        val w = world()
        val seen = FakeSeen()
        val mums = Messages.seal(w.key("Mum"), 'C', "b=44", nowS)
        assertEquals(Inbound.APPLIED, Inbox.process(w.me, seen, "relay", mums, nowS, samePhone = same))
        assertEquals(Inbound.DUPLICATE, Inbox.process(w.me, seen, "+919000000001", mums, nowS, samePhone = same)) // the SMS copy
        assertEquals(Inbound.APPLIED, from(w, "Sam", 'C', "b=55", nowS, seen))
    }

    @Test fun anUnfinishedPairingsTextsAreIgnoredAndWarnNobody() = runBlocking {
        val (me, _) = paired()
        val them = FakePrefs()
        val theirs = Pairing.ownCode(them, "9000000009", "New")
        val p = People.add(me, "family")
        val mine = Pairing.ownCode(p, "9000000100", "Avery")
        Pairing.complete(p, mine, theirs.encode())
        Pairing.complete(them, theirs, mine.encode())
        Pairing.confirm(them) // they tapped "Codes match", I haven't yet
        val text = Messages.seal(Pairing.load(them)!!.sendKey, 'C', "b=5", nowS)
        assertEquals(Inbound.IGNORED, Inbox.process(me, FakeSeen(), "+919000000009", text, nowS, samePhone = same))
        assertEquals(0L, PartnerStatus.load(p).heard)
        assertEquals(0L, People.get(me, "").getLong("partnerUnverified", 0))
    }

    // ---- Channels and the daily budget ----

    @Test fun theDailyBudgetIsCountedInsideOneFlush() = runBlocking {
        val w = world()
        listOf("Mum", "Rita").forEach { w.view(it).edit().putBoolean("textBackup", true).commit() }
        People.setShare(w.me, "friends", People.SOS or People.CHECKINS)
        val o = FakeOutbox()
        queueText(w.me, o, 'C', c.encode(), now)
        assertEquals(3, o.rows.size)
        assertEquals(1, flush(o, w.me, now, today = Outbox.QUIET_AT - 1).size)
    }

    @Test fun sosAndAlertsGoFirstAndUseTheLastTextsOfTheDay() = runBlocking {
        val w = world()
        w.view("Mum").edit().putBoolean("textBackup", true).commit()
        val o = FakeOutbox()
        queueText(w.me, o, 'C', c.encode(), now)
        queueText(w.me, o, 'S', "s=AAAAAAAA " + c.encode(), now + 1)
        val sent = flush(o, w.me, now + 1, today = Outbox.QUIET_AT - 2)
        assertEquals(listOf("S", "S", "S"), sent.map { it.type }) // all three SOS copies, even past the budget; no check-ins
    }

    @Test fun withoutTextBackupSosAlertsAndPausesStillGoBySms() = runBlocking {
        val w = world()
        assertFalse(People.textBackup(w.view("Mum")))
        w.view("Mum").edit().putLong("netOkAt", now).commit() // (after the review) internet-only needs a relay that has reached her
        val o = FakeOutbox()
        listOf("C", "T", "S", "E", "N", "R", "L", "B", "P", "U").forEachIndexed { i, row ->
            queueText(w.view("Mum"), o, 'S', "s=AAAAAAAA " + c.encode(), now + i, row)
        }
        assertEquals(listOf("B", "E", "L", "N", "P", "R", "S", "U"), flush(o, w.me, now + 100).map { it.type }.sorted())
    }

    @Test fun eachPersonsRelayDecidesTheirOwnWait() = runBlocking {
        val w = world()
        w.view("Sam").edit().putLong("netOkAt", now).commit() // only Sam's app has picked something up over the internet
        val o = FakeOutbox()
        queueText(w.me, o, 'S', "s=AAAAAAAA " + c.encode(), now, relayFirst = true)
        assertEquals(listOf("Mum", "Rita"), names(w.me, flush(o, w.me, now, connected = true)))
    }

    @Test fun aHiddenTextWaitingForItsReceiptIsNotCountedAgain() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        queueText(me, o, 'S', "s=AAAAAAAA " + c.encode(), now)
        val s = o.rows.values.single()
        flush(o, me, now)
        Outbox.onResult(o, s.id, ok = true, now = now, data = true) // handed over, waiting for the receipt
        queueText(me, o, 'C', c.encode(), now + 1000)
        assertEquals(listOf("C"), flush(o, me, now + 30_000, today = Outbox.QUIET_AT - 1).map { it.type })
    }

    @Test fun checkInsStillReachSomeoneWithoutTextBackupWhenTheRelayIsOff() = runBlocking {
        val w = world()
        w.me.edit().putBoolean("relay", false).commit() // Settings > Internet: "Use internet relay" off
        val o = FakeOutbox()
        queueText(w.me, o, 'C', c.encode(), now)
        assertEquals(listOf("Mum", "Sam"), names(w.me, flush(o, w.me, now + 3 * min)))
    }

    @Test fun sosRepeatsStillGoBySmsAfterTheDaysTextsWhenTheInternetCantCarryThem() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        queueText(me, o, 'S', "s=AAAAAAAA " + c.encode(), now, relayFirst = true)
        assertEquals(1, flush(o, me, now, connected = false, today = Outbox.QUIET_AT).size)
    }

    // ---- SOS repeats and relay pick-ups ----

    @Test fun onePersonStillWaitingDoesNotSendEveryonesRepeatBySms() = runBlocking {
        val w = world()
        People.confirmed(w.me).forEach { it.edit().putLong("netOkAt", now).commit() }
        val o = FakeOutbox()
        Sos.start(w.me, o, now, c)
        flush(o, w.me, now, connected = true)
        o.rows.values.filter { who(w.me, it) != "Mum" }.forEach { o.sent(it.id) } // Mum's phone is off: hers is still waiting
        assertTrue(Sos.update(w.me, o, now + 2 * min, c))
        val first = o.rows.values.associate { who(w.me, it) to it.relayFirst }
        assertEquals(mapOf("Mum" to false, "Rita" to true, "Sam" to true), first)
    }

    @Test fun aRelayPickUpFinishesOnlyWhatMayWaitForTheInternet() = runBlocking {
        val w = world()
        val sam = w.view("Sam")
        val o = FakeOutbox()
        val labels = listOf("C", "H", "T", "K", "S", "E", "N", "R", "L", "B", "P", "U")
        labels.forEachIndexed { i, row -> queueText(sam, o, 'S', "s=AAAAAAAA " + c.encode(), now + i, row) }
        queueText(sam, o, 'S', "s=AAAAAAAA " + c.encode(), now + 99, "S", relayFirst = true)
        o.rows.keys.toList().forEach { Relay.onAck(o, sam, it, now + 1000, ours = true) }
        assertEquals(listOf("B", "E", "L", "N", "P", "R", "S", "U"), o.rows.values.map { it.type }.sorted())
        assertTrue(o.rows.values.none { it.relayFirst })
    }

    // ---- The SMS limits during a real SOS with no internet ----

    /**
     * Runs an SOS for [minutes] with no internet: the service loop every 15 s (update, then flush). [reached]: their
     * phones answer hidden texts with a delivery receipt; otherwise they're off (hidden texts worked before).
     * Returns the time of every text handed to Android.
     */
    private fun sosSends(me: FakePrefs, minutes: Int, reached: Boolean): List<Long> = runBlocking {
        if (!reached) People.confirmed(me).forEach { it.edit().putLong("dataOkAt", now - 3600_000).commit() }
        val o = FakeOutbox()
        val sends = mutableListOf<Long>()
        var t = now
        while (t <= now + minutes * min) {
            if (t == now) Sos.start(me, o, t, c) else Sos.update(me, o, t, c)
            val day = t / 86_400_000
            for (row in flush(o, me, t, connected = false, today = Outbox.textsToday(me, day))) {
                Outbox.countText(me, day)
                sends += t
                val data = row.via == Outbox.DATA
                Outbox.onResult(o, row.id, ok = true, now = t, data = data)
                if (data && reached) Outbox.onDelivered(o, People.get(me, row.person), row.id, 0, t)
            }
            t += 15_000
        }
        sends
    }

    /** Most texts inside any 30 minutes (Android asks the user to allow more than 30). */
    private fun busiestHalfHour(sends: List<Long>) = sends.maxOf { s -> sends.count { it in (s - 30 * min + 1)..s } }

    @Test fun anSosToThreePeopleStaysUnderAndroidsThirtyTextsInThirtyMinutes() {
        assertTrue(busiestHalfHour(sosSends(crowd(2), 40, reached = true)) <= 30)
    }

    @Test fun anSosToEightPeopleStaysUnderAndroidsThirtyTextsInThirtyMinutes() {
        assertTrue(busiestHalfHour(sosSends(crowd(7), 40, reached = true)).let { println("8 people: $it texts in the busiest 30 min"); it } <= 30)
    }

    @Test fun anSosToThreePeopleWhosePhonesAreOffStaysUnderAndroidsLimit() {
        assertTrue(busiestHalfHour(sosSends(crowd(2), 40, reached = false)).let { println("3 people, phones off: $it texts in the busiest 30 min"); it } <= 30)
    }

    @Test fun aDayLongSosToThreePeopleFitsTheDailyCap() {
        val sends = sosSends(crowd(2), 24 * 60, reached = true)
        // Carriers count texts per calendar day (the simulated 24 h cross midnight), so check each day.
        val perDay = sends.groupingBy { it / 86_400_000 }.eachCount()
        println("3 people, 24 h: ${sends.size} texts, per day $perDay, first hour ${sends.count { it < now + 60 * min }}")
        assertTrue(perDay.values.all { it <= 100 })
    }

    // ---- Missed check-ins, per person ----

    @Test fun onlyThePersonWhoWentQuietIsReported() = runBlocking {
        val w = world()
        from(w, "Sam", 'C', "b=50", nowS)
        from(w, "Mum", 'C', "b=50", nowS)
        from(w, "Mum", 'C', "b=50", nowS + 3600)
        val missed = mutableListOf<PersonPrefs>()
        val events = Watch.due(w.me, FakeOutbox(), now + 76 * min, c, utc, missed)
        assertTrue(Watch.Event.MISSED in events)
        assertEquals(listOf("Sam"), missed.map { People.name(it) })
        missed.clear()
        Watch.due(w.me, FakeOutbox(), now + 77 * min, c, utc, missed)
        assertEquals(emptyList<PersonPrefs>(), missed) // once per silence
    }

    @Test fun theWatchAlarmWakesForTheSoonestPersonAndSkipsSosOnlyOnes() = runBlocking {
        val w = world()
        from(w, "Mum", 'K', "k=2 b=50", nowS - 1800) // Mum's circle for me is SOS only, and she was heard earliest
        from(w, "Sam", 'C', "b=50", nowS - 600)
        from(w, "Rita", 'C', "b=50", nowS - 300) // an older app: no K, so everything as before
        assertEquals(now - 10 * min + Missed.DAY_MS, Watch.nextAt(w.me, now, utc))
    }

    @Test fun aNewerSharesMessageTurnsMissedAlertsBackOnButALateOlderOneDoesNot() = runBlocking {
        val w = world()
        val mum = w.view("Mum")
        from(w, "Mum", 'K', "k=2 b=50", nowS - 600)
        assertEquals(null, Missed.nextAt(mum, utc, now))
        from(w, "Mum", 'K', "k=15 b=50", nowS - 300)
        assertEquals(now - 5 * min + Missed.DAY_MS, Missed.nextAt(mum, utc, now))
        from(w, "Mum", 'K', "k=2 b=50", nowS - 450) // the older one arrives late
        assertEquals(now - 5 * min + Missed.DAY_MS, Missed.nextAt(mum, utc, now))
    }

    @Test fun anSosFromOnePersonSilencesOnlyTheirMissedAlert() = runBlocking {
        val w = world()
        from(w, "Sam", 'S', "s=AAAAAAAA b=50", nowS)
        from(w, "Mum", 'C', "b=50", nowS)
        val missed = mutableListOf<PersonPrefs>()
        Watch.due(w.me, FakeOutbox(), now + 80 * min, c, utc, missed)
        assertEquals(listOf("Mum"), missed.map { People.name(it) }) // Sam's SOS alarm already says it all
    }

    // ---- Live view ----

    @Test fun stoppingOneViewerLeavesTheOthersSharing() {
        val w = world()
        People.setShare(w.me, "family", People.circles(w.me).first { it.id == "family" }.share or People.LIVE)
        w.view("Sam").edit().putBoolean("liveDeclined", true).commit()
        assertEquals(Live.Share.STOPPED, Live.share(w.view("Sam"), now))
        assertEquals(Live.Share.YES, Live.share(w.view("Mum"), now))
        assertEquals(Live.Share.OFF, Live.share(w.view("Rita"), now))
    }

    @Test fun aHiddenSosSharesSilentlyButOnlyWithLiveCircles() {
        val w = world()
        w.me.edit().putString("mySos", "AAAAAAAA").putBoolean("mySosDuress", true).putLong("pauseUntil", now + 3600_000).commit()
        w.view("Sam").edit().putBoolean("liveDeclined", true).commit()
        assertEquals(Live.Share.SILENT, Live.share(w.view("Sam"), now))
        assertEquals(Live.Share.PAUSED, Live.share(w.view("Sam"), now, cover = true)) // what this phone shows: as if no SOS
        assertEquals(Live.Share.OFF, Live.share(w.view("Mum"), now)) // the circle always wins
    }
}
