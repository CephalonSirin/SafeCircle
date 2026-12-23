package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Milestone 7: History log, the "unpaired" notice, clock-skew flag, Health rules. */
class M7Test {
    private val now = 1_759_450_000L // unix seconds
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }

    /** Sam sends [type]/[body] at [at]; returns the sealed text as it arrives on the user's phone. */
    private fun fromSam(sam: FakePrefs, type: Char, body: String, at: Long = now): Pair<String, String> {
        val id = Messages.newId()
        return id to Messages.seal(Pairing.load(sam)!!.sendKey, type, body, at, id)
    }

    private fun receive(me: FakePrefs, seen: FakeSeen, events: FakeEntries, text: String, at: Long = now) =
        runBlocking { Inbox.process(me, seen, "+919000000200", text, at, events, same) }

    // ---- History ----

    @Test fun receivedTextsBecomeHistoryLinesWithoutCoordinates() {
        val (me, sam) = paired()
        val events = FakeEntries()
        val seen = FakeSeen()
        val (id, text) = fromSam(sam, 'C', "b=80 p=51.50000,-0.10000,15,90")
        assertEquals(Inbound.APPLIED, receive(me, seen, events, text))
        val e = events.rows.getValue(id)
        assertEquals("80", e.detail) // battery only
        assertFalse(e.outgoing)
        assertEquals(now * 1000, e.time)
        assertEquals("Check-in from Sam · battery 80%", History.describe(e, "Sam").en)
    }

    @Test fun aTextDeliveredTwiceIsOneLine() {
        val (me, sam) = paired()
        val events = FakeEntries()
        val seen = FakeSeen()
        val (_, text) = fromSam(sam, 'C', "b=80")
        receive(me, seen, events, text)
        assertEquals(Inbound.DUPLICATE, receive(me, seen, events, text))
        assertEquals(1, events.rows.size)
    }

    @Test fun descriptionsForEachKind() {
        fun inc(type: String, detail: String = "") = History.describe(Entry("x", 0, false, type, detail), "Sam").en
        assertEquals("Sam sent an SOS", inc("S"))
        assertEquals("Sam used their duress PIN", inc("S", "duress"))
        assertEquals("Sam resumed", inc("P", "0"))
        assertEquals("Sam paused under duress", inc("P", "900 duress"))
        assertEquals("Sam moved away during the night", inc("N", "1"))
        assertEquals("Sam says they're fine", inc("N", "0"))
        assertEquals("Sam was late on their journey", inc("R", "1"))
        assertEquals("Sam stopped on their journey", inc("R", "1:1"))
        assertEquals("Sam was heading away on their journey", inc("R", "1:2"))
        assertEquals("Sam said they're OK on their journey", inc("R", "0"))
        assertEquals("Sam arrived", inc("R", "0:a"))
        assertEquals("Sam arrived at Home", inc("A", "1:Home"))
        assertEquals("Sam left a saved place", inc("A", "0:"))
        assertEquals("No check-in from Sam", inc("M"))
    }

    @Test fun tabsGroupByKind() {
        assertEquals(History.Tab.CHECKINS, History.tab("C"))
        assertEquals(History.Tab.CHECKINS, History.tab("H"))
        assertEquals(History.Tab.SOS, History.tab("S"))
        assertEquals(History.Tab.SOS, History.tab("E"))
        assertEquals(History.Tab.SOS, History.tab("T"))
        assertEquals(History.Tab.PAUSES, History.tab("P"))
        assertEquals(History.Tab.JOURNEYS, History.tab("R"))
        assertEquals(History.Tab.PLACES, History.tab("A"))
        for (t in listOf("N", "L", "B", "U", "M")) assertEquals(History.Tab.ALERTS, History.tab(t))
    }

    /** A hidden duress SOS and its hourly updates are logged under the labels a real cancel and a check-in use. */
    @Test fun duressRowsReadLikeTheRealThing() {
        val events = FakeEntries()
        val real = Outgoing("a", "x", "SC2", now * 1000, type = "E")
        val duress = Outgoing("b", "x", "SC2", now * 1000 + 1, type = "E") // Sos.startHidden labels its row "E"
        val hourly = Outgoing("c", "x", "SC2", now * 1000 + 2, type = "H")
        runBlocking { listOf(real, duress, hourly).forEach { History.sent(events, it, "Sam", now * 1000) } }
        assertEquals(History.describe(events.rows.getValue("a"), "Sam"), History.describe(events.rows.getValue("b"), "Sam"))
        assertEquals("Check-in sent to Sam", History.describe(events.rows.getValue("c"), "Sam").en)
        assertTrue(events.rows.values.all { it.detail.isEmpty() })
    }

    @Test fun sentIsLoggedOnceEvenIfSentAgainAsText() {
        val events = FakeEntries()
        val row = Outgoing("a", "x", "SC2", now * 1000, type = "C")
        runBlocking {
            History.sent(events, row, "Sam", now * 1000)
            History.sent(events, row.copy(via = Outbox.TEXT), "Sam", now * 1000 + 5000) // the fallback text
        }
        assertEquals(1, events.rows.size)
    }

    @Test fun linesOlderThan30DaysAreDropped() {
        val events = FakeEntries()
        val old = now * 1000 - Retention.KEEP_MS - 1
        runBlocking {
            events.add(Entry("old", old, true, "C"))
            History.log(events, Entry("new", now * 1000, true, "C"), now * 1000)
        }
        assertEquals(setOf("new"), events.rows.keys)
    }

    // ---- Unpaired notice ----

    @Test fun unpairedNoticeReachesThePartnerAndSilencesMissedAlerts() {
        val (me, sam) = paired()
        // Sam resets: the real PIN queues a "U" text.
        val outbox = FakeOutbox()
        runBlocking { queueText(sam, outbox, 'U', CheckIn(70).encode(), now * 1000) }
        assertTrue(Outbox.urgent(outbox.rows.values.single().type))
        val text = outbox.rows.values.single().text
        val events = FakeEntries()
        assertEquals(Inbound.APPLIED, receive(me, FakeSeen(), events, text))
        val status = PartnerStatus.load(me)
        assertEquals(now, status.left)
        assertEquals("Sam set up SafeCircle again and unpaired", History.describe(events.rows.values.single(), "Sam").en)
        // Days later nothing is heard, but that's no missed check-in: they left on purpose.
        val later = (now + 3 * 24 * 3600) * 1000
        assertFalse(Missed.overdueNow(me, later, java.time.ZoneId.of("UTC")))
        assertNull(Missed.nextAt(me, java.time.ZoneId.of("UTC"), later))
    }

    @Test fun withoutTheNoticeSilenceIsStillAMissedCheckIn() {
        val (me, sam) = paired()
        val (_, text) = fromSam(sam, 'C', "b=80")
        receive(me, FakeSeen(), FakeEntries(), text)
        assertTrue(Missed.overdueNow(me, (now + 3 * 24 * 3600) * 1000, java.time.ZoneId.of("UTC")))
    }

    // ---- Clock skew ----

    @Test fun aPartnerClockFarOffIsFlaggedUntilTheyAreHeardAgain() {
        val (me, sam) = paired()
        val seen = FakeSeen()
        val (_, skewed) = fromSam(sam, 'C', "b=80", now + 3600) // an hour ahead
        assertEquals(Inbound.OUT_OF_WINDOW, receive(me, seen, FakeEntries(), skewed))
        assertTrue(me.getLong("partnerClockOff", 0) > 0)
        val (_, fine) = fromSam(sam, 'C', "b=79")
        assertEquals(Inbound.APPLIED, receive(me, seen, FakeEntries(), fine))
        assertFalse(me.contains("partnerClockOff"))
    }

    // ---- Health ----

    private fun titles(s: HealthState) = Health.check(s).map { it.title.en }

    @Test fun healthyPhoneHasNoProblems() {
        assertEquals(emptyList<String>(), titles(HealthState()))
    }

    @Test fun eachMissingThingIsReportedWithAFix() {
        val cases = mapOf(
            HealthState(locationOn = false) to FixAction.LOCATION,
            HealthState(preciseLocation = false, alwaysLocation = false) to FixAction.APP_SETTINGS,
            HealthState(alwaysLocation = false) to FixAction.APP_SETTINGS,
            HealthState(serviceRunning = false) to FixAction.RESTART,
            HealthState(sms = false) to FixAction.APP_SETTINGS,
            HealthState(smsFail = 4) to FixAction.APP_SETTINGS,
            HealthState(exactAlarms = false) to FixAction.EXACT_ALARMS,
            HealthState(batteryFree = false) to FixAction.BATTERY,
            HealthState(permsKept = false) to FixAction.AUTO_REVOKE,
            HealthState(notifications = false) to FixAction.NOTIFICATIONS,
            HealthState(alertChannels = false) to FixAction.NOTIFICATIONS,
            HealthState(fullScreen = false) to FixAction.FULL_SCREEN,
            HealthState(partnerClockOff = true) to FixAction.DATE,
            HealthState(hiddenGaveUp = true) to FixAction.APP_SETTINGS,
        )
        for ((state, fix) in cases) {
            val p = Health.check(state)
            assertEquals(state.toString(), 1, p.size)
            assertEquals(fix, p.single().fix)
        }
    }

    @Test fun noLocationPermissionDoesNotAlsoSayTheServiceIsDead() {
        assertEquals(1, Health.check(HealthState(preciseLocation = false, alwaysLocation = false, serviceRunning = false)).size)
    }

    @Test fun smsFailureIsNamedInPlainWords() {
        assertTrue(Health.smsReason(4).en.contains("No signal"))
        assertTrue(Health.smsReason(2).en.contains("airplane"))
        assertTrue(Health.smsReason(-1).en.contains("SIM"))
        assertTrue(Health.smsReason(1).en.contains("error 1"))
        assertTrue(Health.check(HealthState(smsFail = 4)).single().text.en.contains("No signal"))
    }

    @Test fun smsFailureIsIgnoredWhenNotPaired() {
        assertEquals(listOf("Nobody gets your check-ins or SOS"), titles(HealthState(paired = false, smsFail = 4))) // overhaul D: being unpaired is itself the problem
    }

    @Test fun aShortSendFailureIsABlipButALongOneIsReported() {
        val t0 = 1_000_000_000L
        assertNull(Health.lastingFailure(4, 0, t0)) // no failure on record
        assertNull(Health.lastingFailure(4, t0, t0 + 29 * 60_000))
        assertEquals(4, Health.lastingFailure(4, t0, t0 + 30 * 60_000))
    }

    @Test fun theUnpairNoticeCanGoAsANormalText() {
        val (me, _) = paired()
        val outbox = FakeOutbox()
        runBlocking {
            queueText(me, outbox, 'U', CheckIn(70).encode(), now * 1000, via = Outbox.TEXT)
            queueText(me, outbox, 'C', CheckIn(70).encode(), now * 1000 + 1)
        }
        val (u, c) = outbox.rows.values.toList()
        assertEquals(Outbox.TEXT, u.via)
        assertEquals(Outbox.DATA, c.via) // everything else stays hidden by default
    }

    @Test fun mostSeriousFirst() {
        val t = titles(HealthState(locationOn = false, batteryFree = false, notifications = false))
        assertEquals("Location is switched off", t.first())
        assertEquals(3, t.size)
    }
}
