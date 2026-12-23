package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** M22a History: the day verdict, check-in folding, the hour ruler, who and which day, and the route distance. */
class M22Test {
    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 10, 25)
    private fun at(h: Int, m: Int = 0) = day.atTime(h, m).toInstant(zone).toEpochMilli()
    private fun inc(id: String, h: Int, type: String, detail: String = "", who: String = "Mum") = Entry(id, at(h), false, type, detail, who)
    private fun out(id: String, h: Int, type: String, who: String = "Mum") = Entry(id, at(h), true, type, who = who)
    private fun lines(vararg e: Entry) = History.timeline(e.sortedByDescending { it.time }, "Mum")

    // ---- Day verdict ----

    @Test fun emptyDayHasNoVerdictNeverQuiet() = assertNull(History.verdict(emptyList()))

    @Test fun routineOnlyIsQuiet() =
        assertEquals(History.Verdict(0, Tone.OK), History.verdict(lines(inc("1", 8, "C", "80"), inc("2", 9, "A", "1:Home"), out("3", 10, "C"))))

    @Test fun alertsCountAmber() =
        assertEquals(History.Verdict(2, Tone.WARN), History.verdict(lines(inc("1", 8, "M"), inc("2", 9, "B", "10"), inc("3", 10, "C"))))

    @Test fun anySosTurnsTheDayRedEvenYoursCancelled() {
        assertEquals(History.Verdict(2, Tone.ALARM), History.verdict(lines(inc("1", 8, "M"), inc("2", 9, "S"))))
        // Your own SOS that you then cancelled: the SOS is red, the "I'm safe" after it is routine.
        assertEquals(History.Verdict(1, Tone.ALARM), History.verdict(lines(out("1", 21, "S"), out("2", 21, "E"))))
    }

    @Test fun yourSentAlertsNeedAttention() = assertEquals(Tone.WARN, History.verdict(lines(out("1", 13, "Z")))!!.tone)

    @Test fun practiceAndGoodNewsAreRoutine() =
        assertEquals(Tone.OK, History.verdict(lines(inc("1", 8, "T"), inc("2", 9, "E"), inc("3", 10, "N", "0"), inc("4", 11, "R", "0:5:a")))!!.tone)

    @Test fun duressWeighsLikeTheRealThing() {
        // Sender side: a duress hidden update ("H") looks and weighs exactly like a check-in.
        val real = lines(out("1", 8, "C"), out("2", 9, "C"))
        val duress = lines(out("1", 8, "H"), out("2", 9, "C"))
        assertEquals(History.verdict(real), History.verdict(duress))
        assertEquals(History.rows(real, false).size, History.rows(duress, false).size)
        // Receiver side: their duress is an SOS and is never folded away.
        assertEquals(Tone.ALARM, History.verdict(lines(inc("1", 8, "K", "duress"), inc("2", 9, "C"), inc("3", 10, "C")))!!.tone)
    }

    // ---- Folding ----

    @Test fun checkInsFoldWhereTheNewestWas() {
        val l = lines(inc("1", 7, "C"), inc("2", 8, "C"), inc("3", 9, "A", "1:Home"), inc("4", 10, "C"), inc("5", 11, "P", "0"))
        val r = History.rows(l, every = false)
        assertEquals(listOf("5", "fold", "3"), r.map { it.id })
        assertEquals(listOf("4", "2", "1"), (r[1] as History.Fold).lines.map { it.id })
    }

    @Test fun missedAndAlertsNeverFold() {
        val r = History.rows(lines(inc("1", 7, "C"), inc("2", 8, "M"), inc("3", 9, "C"), inc("4", 10, "G", "1"), inc("5", 11, "K", "duress")), every = false)
        assertEquals(listOf("5", "4", "fold", "2"), r.map { it.id })
    }

    @Test fun everyOrSingleCheckInDoesNotFold() {
        val l = lines(inc("1", 7, "C"), inc("2", 8, "C"))
        assertTrue(History.rows(l, every = true).all { it is History.One })
        assertTrue(History.rows(lines(inc("1", 7, "C"), inc("2", 8, "M")), every = false).all { it is History.One })
    }

    @Test fun unfoldingKeepsTimeOrder() {
        val l = lines(inc("1", 7, "C"), inc("2", 9, "A", "1:Home"), inc("3", 10, "C"))
        val open = History.unfold(History.rows(l, every = false))
        assertEquals(listOf("fold", "3", "2", "1"), open.map { it.id })
        assertEquals(listOf("2"), History.unfold(History.rows(lines(inc("2", 9, "A", "1:Home")), false)).map { it.id })
    }

    @Test fun rulerTapFindsTheLineOrItsFold() {
        val l = lines(inc("1", 7, "C"), inc("2", 9, "A", "1:Home"), inc("3", 10, "C"))
        val closed = History.rows(l, every = false)
        assertEquals(0, History.indexOf(closed, "1")) // inside the fold
        assertEquals(1, History.indexOf(closed, "2"))
        assertEquals(3, History.indexOf(History.unfold(closed), "1")) // the line itself once open
        assertEquals(-1, History.indexOf(closed, "nope"))
    }

    // ---- Ruler ----

    @Test fun hoursBucketAndPickTheWeightiest() {
        val h = History.hours(lines(Entry("1", at(13, 5), false, "C", who = "Mum"), Entry("2", at(13, 40), false, "M", who = "Mum"), inc("3", 21, "S"), inc("4", 21, "C")), zone)
        assertEquals(24, h.size)
        assertEquals(History.Hour(2, Tone.WARN, "2"), h[13])
        assertEquals(History.Hour(2, Tone.ALARM, "3"), h[21])
        assertEquals(History.Hour(0, null, null), h[0])
        assertEquals(History.Hour(1, null, "9"), History.hours(lines(inc("9", 6, "C")), zone)[6])
    }

    // ---- Who and which day ----

    @Test fun whoPicksLines() {
        val e = listOf(inc("1", 8, "C", who = "Mum"), inc("2", 8, "C", who = ""), inc("3", 8, "C", who = "Alex"), out("4", 9, "C", "Alex"))
        assertEquals(e, History.of(e, null, "Mum"))
        assertEquals(listOf("4"), History.of(e, History.YOU, "Mum").map { it.id })
        assertEquals(listOf("1", "2"), History.of(e, "Mum", "Mum").map { it.id }) // "" = the first person, from before circles
        assertEquals(listOf("3"), History.of(e, "Alex", "Mum").map { it.id })
    }

    @Test fun onDayKeepsThatDayOnly() {
        val e = listOf(Entry("1", at(0), false, "C"), Entry("2", at(23, 59), false, "C"), Entry("3", at(0) - 1, false, "C"))
        assertEquals(listOf("1", "2"), History.onDay(e, day, zone).map { it.id })
    }

    @Test fun showSheetKindsFilter() {
        val e = listOf(inc("1", 8, "R", "0"), inc("2", 9, "A", "1:Home"), inc("3", 10, "P", "0"))
        assertEquals(listOf("2"), History.timeline(e, "Mum", setOf(History.Tab.PLACES)).map { it.id })
        assertEquals(listOf("1"), History.timeline(e, "Mum", setOf(History.Tab.JOURNEYS)).map { it.id })
    }

    // ---- Review fixes (M22a) ----

    @Test fun relayDeletesOnlyWhatTheReceiverTook() {
        // Deleting is what the sender reads as "Reached": never for a message turned down.
        assertTrue(Relay.shouldDelete(Inbound.APPLIED, paired = true))
        assertTrue(Relay.shouldDelete(Inbound.DUPLICATE, paired = true))
        assertTrue(Relay.shouldDelete(Inbound.IGNORED, paired = true))
        assertEquals(false, Relay.shouldDelete(Inbound.IGNORED, paired = false))
        assertEquals(false, Relay.shouldDelete(Inbound.OUT_OF_WINDOW, paired = true))
        assertEquals(false, Relay.shouldDelete(Inbound.UNVERIFIED, paired = true))
    }

    @Test fun anOldEmergencyCardCantComeBack() {
        val card = MedCard(blood = "O+").encode()
        val nowS = 1_790_000_000L
        assertTrue(Medical.accept(Message('I', "a", nowS - 100, card), nowS, last = nowS - 200) != null)
        assertNull(Medical.accept(Message('I', "b", nowS - 3000, card), nowS, last = nowS - 200)) // older than the one we have
    }

    @Test fun pairingNamesCantHideCharacters() {
        val key = b64(newKeyPair().public.encoded)
        assertTrue(PairCode.parse("SCP1|$key|0000000|Mum") != null)
        assertNull(PairCode.parse("SCP1|$key|0000000|Mu​m")) // a zero-width space makes a lookalike
    }

    @Test fun hiddenDuressUpdatesStayOutOfHistory() {
        assertEquals(false, History.logs("S", hiddenSos = true)) // fast duress updates after a duress "I'm safe"
        assertTrue(History.logs("E", hiddenSos = true)) // the "I'm safe" itself shows, exactly like a real one
        assertTrue(History.logs("C", hiddenSos = true))
        assertTrue(History.logs("S", hiddenSos = false)) // a real, shown SOS is logged
    }

    @Test fun aPartnersPauseCantSilenceMissedCheckInsForLong() {
        val sent = 1_790_000_000L
        val far = PartnerPause.apply(null, Message('P', "p", sent, "u=${sent + 30 * 24 * 3600}"))!!
        assertEquals(sent + Pause.MAX_MS / 1000, far.until)
        assertEquals(sent + 3600, PartnerPause.apply(null, Message('P', "p", sent, "u=${sent + 3600}"))!!.until)
    }

    @Test fun smsFailureShowsAtOnceDuringYourSos() {
        assertEquals(4, Health.lastingFailure(4, 1_000, 2_000, sos = true))
        assertNull(Health.lastingFailure(4, 1_000, 2_000))
    }

    // ---- Route ----

    @Test fun kmSkipsGapsBetweenSegments() {
        // 0.01 degrees of latitude is about 1.11 km; the 3 h gap before the last point is not travelled.
        val p = listOf(TrailPoint("", 0, 19.00, 72.80), TrailPoint("", 60, 19.01, 72.80), TrailPoint("", 10_860, 19.50, 72.80))
        assertEquals(1.11, RouteDay.km(RouteDay.of(p)), 0.01)
        assertEquals(0.0, RouteDay.km(RouteDay.of(emptyList())), 0.0)
    }

    @Test fun jitterAtHomeAddsNothing() {
        // Ten spots wobbling 11 m around one place: no distance.
        val p = (0 until 10).map { TrailPoint("", it * 60L, 19.0 + (it % 2) * 0.0001, 72.8) }
        assertEquals(0.0, RouteDay.km(RouteDay.of(p)), 0.0)
    }
}
