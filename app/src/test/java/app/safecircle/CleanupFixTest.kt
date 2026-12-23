package app.safecircle

import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** Review fixes after the cleanup pass: duress parity for inactivity, hidden SOS rows, one fix step, per-person sosSeen. */
class CleanupFixTest {
    private val ist = ZoneId.of("Asia/Kolkata")
    private fun at(h: Int, m: Int = 0) = ZonedDateTime.of(2026, 10, 3, h, m, 0, 0, ist).toInstant().toEpochMilli()
    private val now = at(12)
    private val c = CheckIn(70, 28.6, 77.2, 12, now / 1000)

    /** An SOS cancelled at 09:01 with either PIN, then still until 16:00; [fine] answers the question, else nobody does. */
    private fun inactiveAfterCancel(duress: Boolean, fine: Boolean) = runBlocking {
        val ph = object : TwoPhones() {}
        val (me, o) = ph.me to ph.outbox
        me.edit(commit = true) { putBoolean("inactive", true) }
        Sos.start(me, o, at(9), c)
        Sos.end(me, o, at(9, 1), c, duress)
        val sos = me.getString("mySos", null)
        o.clear()
        me.edit(commit = true) { putLong("inactiveSince", at(9, 1)) }
        val asked = Inactive.step(me, o, at(16), c, ist)
        val then = if (fine) Inactive.fine(me, o, at(16, 1), c, duress) else Inactive.step(me, o, at(16, 5), c, ist)
        assertEquals(sos, me.getString("mySos", null)) // a hidden SOS is never replaced
        listOf(asked, then, o.all().map { it.type })
    }

    @Test fun inactivityAsksAfterADuressCancelExactlyAsAfterARealOne() {
        for (fine in listOf(true, false)) {
            val real = inactiveAfterCancel(duress = false, fine = fine)
            assertEquals(Inactive.ASKED, real[0])
            assertEquals(real, inactiveAfterCancel(duress = true, fine = fine))
        }
        assertEquals(listOf("Z"), inactiveAfterCancel(duress = true, fine = false)[2]) // unanswered: the same Z, nothing more
    }

    @Test fun aHiddenUpdateReplacesOnlyItsOwnRowsNotTheDuressNotices() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        Sos.start(me, o, now, c)
        Sos.end(me, o, now + 1, c, duress = true)
        o.clear()
        queueText(me, o, 'K', "d=1 " + c.encode(), now + 2, row = "H") // as Covert queues it
        val k = o.rows.keys.single()
        repeat(3) { assertTrue(Sos.update(me, o, now + 10 + it, c, checkIn = true)) }
        assertTrue(k in o.rows)
        assertEquals(2, o.rows.values.count { it.type == "H" }) // the notice and the newest update
        Sos.end(me, o, now + 20, c, duress = false)
        assertNull(me.getString("mySosRows", null))
    }

    @Test fun aBrokenJourneyStillLetsPlacesAndNightWatchRun() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        val home = Spot(28.6, 77.2, 150, "Home")
        assertTrue(Places.put(me, null, home))
        Journey.start(me, now, 3600_000L, home)
        me.edit(commit = true) { putString("tripStill", "x,y,z,w") } // corrupt: the journey throws
        val far = Fix(time = now, lat = 28.7, lon = 77.2, accuracy = 10f)
        assertTrue(runCatching { Journey.onFix(me, o, far, now, c) }.isFailure)
        assertEquals(false to null, Watch.onFix(me, o, far, now, ist, c))
        assertTrue(me.contains("place.${Places.load(me).single().id}")) // places still ran
    }

    @Test fun anSosSeenBeforeTheUpdateDoesNotRingAgainFromSomeoneElse() {
        val (me, _) = paired()
        val mum = FakePrefs()
        val theirs = Pairing.ownCode(mum, "9000000001", "Mum")
        val p = People.add(me, "family")
        val mine = Pairing.ownCode(p, "9000000002", "Me")
        assertNull(Pairing.complete(p, mine, theirs.encode()))
        Pairing.confirm(p)
        p.edit(commit = true) { putString("partnerSos", PartnerSos("AAAAAAAA", 1, true, false).encode()) }
        me.edit(commit = true) { putString("sosSeen", "AAAAAAAA") } // the one key everyone shared before
        Alerts.splitSeen(me)
        assertEquals("AAAAAAAA", p.getString("sosSeen", null))
        assertEquals("AAAAAAAA", me.getString("sosSeen", null)) // still the first person's own
        p.edit(commit = true) { remove("sosSeen") }
        Alerts.splitSeen(me) // once only
        assertNull(p.getString("sosSeen", null))
    }
}
