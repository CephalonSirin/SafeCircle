package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckInTest {
    @Test fun roundTripsWithAndWithoutLocation() {
        val full = CheckIn(84, 51.507351, -0.127758, 15, 1_759_449_000)
        assertEquals("b=84 p=51.50735,-0.12776,15,1759449000", full.encode())
        assertEquals(CheckIn(84, 51.50735, -0.12776, 15, 1_759_449_000), CheckIn.parse(full.encode()))
        assertEquals(CheckIn(7), CheckIn.parse(CheckIn(7).encode()))
        assertTrue(Messages.BODY.matches(full.encode())) // fits the SMS-safe body rules
    }

    @Test fun rejectsNonsenseAndAmbiguity() {
        listOf(
            "", "b=", "b=101", "b=-1", "x=5", "b=50 p=1,2,3", "b=50 p=1,2,3,4,5", "b=50 p=91,0,1,1",
            "b=50 p=0,181,1,1", "b=50 p=a,b,c,d", "b=50 p=NaN,0,1,1", "b=10 b=90", "b=50 p=", "b=50 p=0,0,1,1 p=1,1,1,1",
        ).forEach { assertNull("should reject: $it", CheckIn.parse(it)) }
        assertEquals(CheckIn(50), CheckIn.parse("b=50 z=9")) // unknown fields are ignored, so new ones can be added later
    }

    @Test fun worstCaseCheckInFitsOneSealedText() {
        val worst = CheckIn(100, -89.99999, -179.99999, 99999, 9_999_999_999).encode()
        assertEquals(159, Messages.seal(ByteArray(32), 'C', worst).length)
    }
}

class PartnerStatusTest {
    private fun msg(time: Long, type: Char = 'C', body: String = "b=50") = Message(type, "AAAAAAAA", time, body)

    @Test fun newestCheckInWins() {
        val s = PartnerStatus().apply(msg(200, body = "b=80")).apply(msg(100, body = "b=90")) // older arrives late
        assertEquals(200, s.checkInTime)
        assertEquals(80, s.checkIn!!.battery)
        assertEquals(200, s.heard)
    }

    @Test fun sameTimeKeepsTheFirstAndApplyingTwiceChangesNothing() {
        val once = PartnerStatus().apply(msg(100, body = "b=80"))
        assertEquals(once, once.apply(msg(100, body = "b=80")))
        assertEquals(80, once.apply(msg(100, body = "b=20")).checkIn!!.battery)
    }

    @Test fun anyMessageCountsAsHearingFromThem() {
        val s = PartnerStatus().apply(msg(100, body = "b=90")).apply(msg(300, type = 'S', body = "sos"))
        assertEquals(300, s.heard)
        assertEquals(100, s.checkInTime) // a non-check-in doesn't change the check-in details
        assertEquals(90, s.checkIn!!.battery)
    }

    @Test fun newerCheckInWithoutLocationKeepsLastKnownPosition() {
        val s = PartnerStatus().apply(msg(100, body = "b=90 p=51.5,-0.1,15,90")).apply(msg(200, body = "b=50"))
        assertEquals(50, s.checkIn!!.battery)
        assertEquals(51.5, s.checkIn.lat!!, 0.0)
        assertEquals(90, s.checkIn.fixTime) // still says how old that position is
    }

    @Test fun malformedCheckInBodyIsIgnoredButStillHeard() {
        val s = PartnerStatus().apply(msg(100, body = "rubbish"))
        assertEquals(100, s.heard)
        assertNull(s.checkIn)
    }
}

class ScheduleTest {
    private val now = 1_759_450_000_000L
    private val hour = 3600_000L
    private val min = 60_000L

    @Test fun checkInsAreHourlyAndCatchUpAtOnce() {
        assertEquals(now + 5_000, CheckIns.nextAt(0, now)) // never sent: now
        assertEquals(now - 10 * min + hour, CheckIns.nextAt(now - 10 * min, now)) // sent 10 min ago: in 50 min
        assertEquals(now + 5_000, CheckIns.nextAt(now - 3 * hour, now)) // phone was off for hours: straight away
    }

    @Test fun clockMovedBackDoesNotStallCheckIns() {
        assertEquals(now + hour, CheckIns.nextAt(now + 5 * hour, now)) // last one stamped "in the future"
    }

    @Test fun outboxBacksOffTwoFourEightThenEveryFifteenMinutes() {
        assertTrue(Outbox.due(0, 0, now)) // never tried
        assertTrue(Outbox.due(now, 0, now)) // reset by "signal is back"
        listOf(1 to 2, 2 to 4, 3 to 8, 4 to 15, 5 to 15, 40 to 15).forEach { (tries, wait) ->
            assertFalse("tries=$tries", Outbox.due(now - wait * min + 1, tries, now))
            assertTrue("tries=$tries", Outbox.due(now - wait * min, tries, now))
        }
        assertTrue(Outbox.due(now + 10 * min, 3, now)) // clock moved back: retry, don't freeze
    }

    @Test fun seenIdsOutliveTheAcceptWindow() {
        val stillAccepted = 7 * 24 * 3600L + 10 * 60 // 7 days back + 10 min ahead
        assertTrue(Inbox.SEEN_KEEP_S > stillAccepted)
    }
}

class OutboxTest {
    private val now = 1_759_450_000_000L
    private val min = 60_000L
    private val dao = FakeOutbox()
    private fun row(id: String, created: Long = now, lastTry: Long = 0, tries: Int = 0, type: String = "C") =
        Outgoing(id, "9000000200", "SC2 $id", created, lastTry, tries, type)

    private fun flush(at: Long = now) = mutableListOf<String>().also { sent -> runBlocking { Outbox.flush(dao, at) { sent += it.id } } }

    @Test fun flushSendsOnlyDueRowsAndCountsTheTry() = runBlocking {
        dao.add(row("a"))
        dao.add(row("b", lastTry = now - min, tries = 1)) // still backing off
        assertEquals(listOf("a"), flush())
        assertEquals(1, dao.rows["a"]!!.tries)
        assertEquals(now, dao.rows["a"]!!.lastTry)
    }

    @Test fun onlySuccessDeletesAndOnlyThatText() = runBlocking {
        dao.add(row("a"))
        dao.add(row("b"))
        flush()
        assertFalse(Outbox.onResult(dao, "a", ok = false, now = now))
        assertEquals(setOf("a", "b"), dao.rows.keys)
        assertTrue(Outbox.onResult(dao, "a", ok = true, now = now))
        assertEquals(setOf("b"), dao.rows.keys)
    }

    @Test fun oneConfirmationDoesNotResendTextsStillInFlight() = runBlocking {
        listOf("a", "b", "c").forEach { dao.add(row(it)) }
        assertEquals(3, flush().size)
        Outbox.onResult(dao, "a", ok = true, now = now + 5_000) // b and c have no verdict yet
        assertEquals(emptyList<String>(), flush(now + 5_000))
    }

    @Test fun confirmationWakesTextsWaitingOutTheirBackOff() = runBlocking {
        dao.add(row("a"))
        dao.add(row("d", lastTry = now - 10 * min, tries = 4)) // would wait 15 min
        flush()
        Outbox.onResult(dao, "a", ok = true, now = now + 5_000)
        assertEquals(listOf("d"), flush(now + 5_000))
    }

    @Test fun textsExpireAfterSevenDays() = runBlocking {
        dao.add(row("old", created = now - Outbox.KEEP_MS - 1))
        dao.add(row("edge", created = now - Outbox.KEEP_MS))
        assertEquals(listOf("edge"), flush())
    }

    @Test fun newCheckInReplacesQueuedCheckInsButNeverAlerts() = runBlocking {
        dao.add(row("c1"))
        dao.add(row("sos", type = "S"))
        dao.dropType("C")
        assertEquals(setOf("sos"), dao.rows.keys)
    }
}

class InboxTest {
    private val samNumber = "+919000000200" // how the carrier presents Sam's "9000000200"
    private val now = 1_759_450_000L
    private val seen = FakeSeen()
    private val samePhone = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    private val phones = paired()
    private val me = phones.first
    private val sam = phones.second

    private fun fromSam(body: String = "b=77", time: Long = now) = Messages.seal(Pairing.load(sam)!!.sendKey, 'C', body, time)
    private fun receive(text: String, from: String = samNumber, prefs: FakePrefs = me) =
        runBlocking { Inbox.process(prefs, seen, from, text, now, samePhone = samePhone) }

    private fun status() = PartnerStatus.load(me)
    private fun warned() = me.getLong("partnerUnverified", 0) > 0

    @Test fun genuineCheckInIsApplied() {
        assertEquals(Inbound.APPLIED, receive(fromSam()))
        assertEquals(77, status().checkIn!!.battery)
        assertEquals(now, status().checkInTime)
    }

    @Test fun ignoresEverythingBeforePairingIsConfirmed() {
        val (unconfirmed, _) = paired(confirm = false)
        assertEquals(Inbound.IGNORED, receive(fromSam(), prefs = unconfirmed))
        assertEquals(Inbound.IGNORED, receive("SC2 junk", prefs = unconfirmed))
        assertNull(PartnerStatus.load(unconfirmed).checkIn)
    }

    @Test fun sameTextTwiceIsAppliedOnce() {
        val text = fromSam()
        assertEquals(Inbound.APPLIED, receive(text))
        assertEquals(Inbound.DUPLICATE, receive(text))
    }

    @Test fun olderLateMessageDoesNotOverwriteNewer() {
        receive(fromSam("b=77", now))
        assertEquals(Inbound.APPLIED, receive(fromSam("b=50", now - 1800)))
        assertEquals(77, status().checkIn!!.battery)
        assertEquals(now, status().checkInTime)
    }

    @Test fun undecryptableFromPartnerWarnsButFromStrangerIsIgnored() {
        val tampered = fromSam().let { it.substring(0, 80) + (if (it[80] == 'A') 'B' else 'A') + it.substring(81) }
        assertEquals(Inbound.IGNORED, receive(tampered, from = "+919999999999"))
        assertFalse(warned())
        assertEquals(Inbound.UNVERIFIED, receive(tampered))
        assertTrue(warned())
        assertNull(status().checkIn)
    }

    @Test fun oneSidedRePairIsFlagged() {
        val (_, newSam) = paired() // Sam paired again with someone else: different keys
        assertEquals(Inbound.UNVERIFIED, receive(Messages.seal(Pairing.load(newSam)!!.sendKey, 'C', "b=77", now)))
        assertTrue(warned())
    }

    @Test fun ownTextBouncedBackIsNotAccepted() {
        val mine = Messages.seal(Pairing.load(me)!!.sendKey, 'C', "b=99", now)
        assertEquals(Inbound.UNVERIFIED, receive(mine))
        assertNull(status().checkIn)
    }

    @Test fun genuineMessageClearsTheWarning() {
        receive("SC2 junk")
        assertTrue(warned())
        receive(fromSam())
        assertFalse(warned())
    }

    @Test fun genuineTextFromRewrittenSenderIsStillApplied() {
        assertEquals(Inbound.APPLIED, receive(fromSam(), from = "AIRTEL"))
        assertEquals(77, status().checkIn!!.battery)
    }

    @Test fun outOfWindowIsNotAppliedAndNotMarkedSeen() {
        assertEquals(Inbound.OUT_OF_WINDOW, receive(fromSam(time = now - 8 * 24 * 3600)))
        assertEquals(Inbound.OUT_OF_WINDOW, receive(fromSam(time = now + 11 * 60)))
        assertTrue(seen.rows.isEmpty())
        assertNull(status().checkIn)
    }

    @Test fun messageAtTheEdgeOfTheWindowStillDedupesAfterPruning() {
        val edge = fromSam(time = now - 7 * 24 * 3600)
        assertEquals(Inbound.APPLIED, receive(edge))
        receive(fromSam()) // prunes
        assertEquals(Inbound.DUPLICATE, receive(edge))
    }
}
