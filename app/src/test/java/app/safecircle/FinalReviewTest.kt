package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** The fixes after the two reviews of 2026-12-23. */
class FinalReviewTest {
    private val now = 1_790_000_000_000L
    private val sec = 1000L
    private val min = 60_000L
    private val c = CheckIn(70, 28.6, 77.2, 12, now / 1000)
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }
    private val me = FakePrefs()
    private val outbox = FakeOutbox()

    /** Pairs [n] people into [circle]; their own phones' prefs come back. */
    private fun pair(n: Int, circle: String = "family") = (1..n).map { i ->
        val them = FakePrefs()
        val theirs = Pairing.ownCode(them, "900000000$i", "P$i")
        val p = People.add(me, circle)
        val mine = Pairing.ownCode(p, "9000000100", "Avery")
        Pairing.complete(p, mine, theirs.encode())
        Pairing.complete(them, theirs, mine.encode())
        Pairing.confirm(p)
        Pairing.confirm(them)
        them
    }

    private fun flush(at: Long, connected: Boolean = false, today: Int = 0) =
        mutableListOf<Outgoing>().also { out -> runBlocking { Outbox.flush(outbox, at, me, connected, today) { out += it } } }

    // ---- The clock set back during an SOS ----

    @Test fun aClockSetBackDuringAnSosSendsOnceThenKeepsItsRhythm() = runBlocking {
        pair(1)
        Sos.start(me, outbox, now, c)
        val back = now - 60 * min
        assertTrue(Sos.update(me, outbox, back, c))
        for (s in 10..110 step 10) assertFalse(Sos.update(me, outbox, back + s * sec, c))
        assertTrue(Sos.update(me, outbox, back + 2 * min, c)) // and the repeats go on
        assertTrue(outbox.rows.values.isNotEmpty())
    }

    // ---- No signal ----

    private fun noSignal(code: Int = 4) = me.edit().putInt("smsFail", code).commit()

    @Test fun anSosWithoutSignalKeepsTextsForWhenItIsBack() = runBlocking {
        pair(8)
        Sos.start(me, outbox, now, c)
        assertEquals(8, flush(now).size) // the first round always goes whole
        noSignal()
        var t = now
        var tries = 0
        while (t < now + 12 * min) {
            t += 15 * sec
            Sos.update(me, outbox, t, c)
            tries += flush(t).size
        }
        assertTrue("$tries tries", tries in 5..6) // one every 2 min, for everyone together
        // Signal: the next try gets through, and everyone else's text goes at once.
        t += 2 * min
        val first = flush(t).single()
        Outbox.onResult(outbox, first.id, ok = true, now = t + sec, data = true)
        me.edit().remove("smsFail").commit()
        assertEquals(7, flush(t + sec).map { it.person }.toSet().size)
    }

    @Test fun aStaleNoSignalFailureNeverHoldsAFirstSos() = runBlocking {
        pair(8)
        noSignal()
        Sos.start(me, outbox, now, c)
        assertEquals(8, flush(now).size)
    }

    @Test fun imSafeStillGoesOutWithoutSignal() = runBlocking {
        pair(8)
        Sos.start(me, outbox, now, c)
        flush(now)
        noSignal()
        Sos.end(me, outbox, now + min, c, duress = false)
        assertEquals(1, flush(now + 2 * min).size) // still trying
        me.edit().remove("smsFail").commit()
        assertTrue(flush(now + 2 * min + sec).any { it.type == "E" })
    }

    // ---- The network turns down hidden texts ----

    private fun refused(id: String, code: Int = 1) = runBlocking { Outbox.onRefused(outbox, me, id, code, now) }

    @Test fun aRefusedHiddenSosGoesAsANormalText() = runBlocking {
        pair(1)
        Sos.start(me, outbox, now, c)
        val row = flush(now).single()
        assertEquals(Outbox.DATA, row.via)
        assertFalse(refused(row.id, code = 4)) // no signal: hidden again later
        assertFalse(refused(row.id, code = 5)) // Android's own limit: a normal text would meet it too
        assertTrue(refused(row.id))
        assertEquals(Outbox.TEXT, flush(now + sec).single().via)
        assertFalse(refused(row.id)) // a normal text already
        outbox.clear()
        Sos.end(me, outbox, now + min, c, duress = false)
        assertEquals(Outbox.TEXT, flush(now + min).single().via) // no second try wasted on what the network just turned down
    }

    @Test fun aRefusedUpdateOfAnSosTheDuressPinHidNeverTurnsVisible() = runBlocking {
        pair(1)
        me.edit().putBoolean("duressFast", true).commit()
        Sos.start(me, outbox, now, c)
        Sos.end(me, outbox, now + sec, c, duress = true)
        outbox.clear()
        assertTrue(Sos.update(me, outbox, now + 2 * min, c))
        val row = flush(now + 2 * min).single()
        assertEquals("S", row.type)
        assertFalse(refused(row.id))
        assertFalse(Outbox.shows(me, People.confirmed(me).single(), "S", now + 2 * min))
    }

    @Test fun aRefusedCheckInOrHiddenAlertNeverTurnsVisible() = runBlocking {
        pair(1)
        val p = People.confirmed(me).single()
        queueText(me, outbox, 'C', c.encode(), now)
        queueText(p, outbox, 'N', "m=1 " + c.encode(), now, row = "J")
        flush(now).forEach { assertFalse(it.type, refused(it.id)) }
        assertTrue(outbox.rows.values.all { it.via == Outbox.DATA })
    }

    // ---- SOS repeats and the internet ----

    @Test fun aHeldSosRepeatGoesByTextBeforeTheNextOneReplacesIt() = runBlocking {
        pair(1)
        People.confirmed(me).forEach { it.edit().putLong("netOkAt", now).commit() }
        Sos.start(me, outbox, now, c)
        assertEquals(1, flush(now, connected = true).size)
        outbox.clear() // delivered
        val at = mutableListOf<Long>()
        var t = now + 2 * min
        while (t < now + 6 * min) {
            Sos.update(me, outbox, t, c)
            if (flush(t, connected = true).isNotEmpty()) at += t
            t += 15 * sec
        }
        assertEquals(now + 2 * min + Relay.SOS_WAIT_MS, at.first())
    }

    // ---- A hidden SOS when nobody gets check-ins ----

    @Test fun aHiddenSosReachesSosOnlyPeopleWithTheNextCheckIn() = runBlocking {
        val them = pair(2, "friends")
        assertTrue(Sos.startHidden(me, outbox, now, c, row = null))
        assertTrue(outbox.rows.isEmpty())
        assertTrue(CheckIns.queue(me, outbox, now + 60 * min, c))
        assertEquals(listOf("J", "J"), outbox.rows.values.map { it.type })
        assertTrue(CheckIns.queue(me, outbox, now + 120 * min, c)) // the older ones are replaced, never piled up
        assertEquals(2, outbox.rows.size)
        me.edit().putBoolean("hideTexts", false).commit()
        assertTrue(flush(now + 130 * min).isEmpty()) // never a visible text
        val text = outbox.rows.values.first().text
        assertEquals(Inbound.APPLIED, Inbox.process(them[0], FakeSeen(), "relay", text, now / 1000 + 7200, samePhone = same))
        assertTrue(PartnerStatus.load(them[0]).sos!!.duress)
    }

    @Test fun aHiddenSosStillTakesTheCheckInsPlaceWhenSomeoneGetsThem() = runBlocking {
        pair(1)
        pair(1, "friends")
        Sos.startHidden(me, outbox, now, c, row = null)
        assertTrue(CheckIns.queue(me, outbox, now + 60 * min, c))
        assertEquals(listOf("H"), outbox.rows.values.map { it.type })
    }

    // ---- A shutdown alert the duress PIN only made look off ----

    @Test fun aShutdownAlertThatLooksOffLeavesNoTrace() = runBlocking {
        pair(1)
        assertTrue(Shutdown.queue(me, outbox, now, c, on = false))
        assertEquals("X", outbox.rows.values.single().type)
        outbox.clear()
        Shutdown.set(me, Shutdown.OFF_KEY, on = false, duress = true)
        assertTrue(Shutdown.queue(me, outbox, now, c, on = false)) // still sent
        val row = outbox.rows.values.single()
        assertFalse(Outbox.shows(me, People.confirmed(me).single(), row.type, now))
        Shutdown.set(me, Shutdown.OFF_KEY, on = false)
        assertFalse(Shutdown.queue(me, outbox, now, c, on = false))
    }

    // ---- Silence during a duress pause ----

    @Test fun silenceDuringADuressPauseIsAMissedCheckIn() {
        val s = PartnerStatus(heard = 1000, pause = PartnerPause(until = 50_000, duress = true, time = 900))
        assertEquals(1_000_000, Missed.base(s))
        assertEquals(50_000_000, Missed.base(s.copy(pause = s.pause!!.copy(duress = false))))
    }

    // ---- Times from another day ----

    @Test fun aTimeFromAnotherDaySaysTheDay() {
        val noon = java.time.LocalDate.of(2026, 12, 23).atTime(12, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals("12:05", clockDay(noon, noon + 60 * min))
        assertEquals("23 Dec, 12:05", clockDay(noon, noon + 24 * 60 * min).replace("Dec.", "Dec"))
    }
}
