package app.safecircle

import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** Cleanup pass, agent A: per-person duress state must stay with that one person. */
class CleanupATest {
    private val now = 1_790_000_000_000L
    private val c = CheckIn(70, 28.6, 77.2, 12, now / 1000)

    /** Me paired with Sam (plain keys) and Mum (her own id). */
    private fun two(): Pair<FakePrefs, List<PersonPrefs>> {
        val (me, _) = paired()
        val mum = FakePrefs()
        val theirs = Pairing.ownCode(mum, "9000000001", "Mum")
        val p = People.add(me, "family")
        val mine = Pairing.ownCode(p, "9000000100", "Avery")
        assertNull(Pairing.complete(p, mine, theirs.encode()))
        Pairing.complete(mum, theirs, mine.encode())
        Pairing.confirm(p)
        return me to People.confirmed(me)
    }

    @Test fun removingOnePersonWithTheDuressPinHidesOnlyThem() {
        val (me, people) = two()
        val (sam, mum) = people
        mum.edit().putBoolean(Covert.GONE_KEY, true).commit() // what removePerson(duress = true) leaves
        assertEquals(listOf(sam), Covert.shown(me))
        assertFalse(Covert.gone(sam))
        // Sam's texts are not disguised: an SOS to him may still fall back to a visible text.
        assertTrue(Covert.logs(me, sam, "S", now))
        assertFalse(Covert.logs(me, mum, "S", now))
        Covert.reveal(me)
        assertEquals(2, Covert.shown(me).size)
    }

    @Test fun aDuressCircleMoveShowsOnlyThatPersonElsewhere() {
        val (me, people) = two()
        val (sam, mum) = people
        People.move(mum, "friends", keep = true)
        assertEquals("friends", People.circle(mum, cover = true).id)
        assertEquals("partner", People.circle(sam, cover = true).id)
        assertTrue(People.anySos(me))
    }

    @Test fun seeingOnePersonsSosDoesNotMarkAnothersSeen() {
        val (_, people) = two()
        val (sam, mum) = people
        sam.edit().putString("sosSeen", "AAAAAAAA").commit()
        assertNull(mum.getString("sosSeen", null))
    }

    @Test fun forgettingAPersonTakesTheirDuressStateToo() {
        val (me, people) = two()
        val mum = people[1]
        mum.edit().putBoolean(Covert.GONE_KEY, true).putString("circleShown", "friends").commit()
        People.forget(mum)
        assertFalse(me.map.keys.any { it.endsWith(Covert.GONE_KEY) || it.endsWith("circleShown") })
    }

    @Test fun aRemovedPersonsHiddenUpdatesStillReachTheOthers() {
        val (me, people) = two()
        people[1].edit().putBoolean(Covert.GONE_KEY, true).commit()
        val o = FakeOutbox()
        runBlocking { Sos.start(me, o, now, c) }
        assertEquals(2, o.rows.size) // both still get the SOS
    }

    // ---- The review of 0.34.0 ----

    private val zone = ZoneId.of("Asia/Kolkata")
    private val hour = 3600_000L
    private fun at(day: Int, h: Int, m: Int = 0) = LocalDateTime.of(2026, 9, day, h, m).atZone(zone).toInstant().toEpochMilli()

    /** Me, checked for inactivity after 6 hours, last seen moving at [since]. */
    private fun still(since: Long) = paired().first.also { me ->
        me.edit(commit = true) { putBoolean("inactive", true).putInt("inactiveHours", 6).putLong("inactiveSince", since) }
    }

    /** Paused again before the alarm that clears the pause before: that one's hours would show on your own route. */
    @Test fun aNewPauseKeepsTheHoursOfTheOneBefore() = runBlocking {
        val (me, _) = paired()
        Pause.start(me, FakeOutbox(), now, now + hour, duress = true, c)
        Pause.start(me, FakeOutbox(), now + hour + 5, now + 3 * hour, duress = false, c) // over, not cleared yet
        assertTrue(Pause.hidden(me, now + 2 * hour).any { now + 5 in it })
        Pause.start(me, FakeOutbox(), now + 2 * hour, now + 4 * hour, duress = true, c) // still on
        assertTrue(Pause.expireIfDue(me, now + 4 * hour))
        assertEquals(listOf(now..now + hour, now + hour + 5..now + 2 * hour, now + 2 * hour..now + 4 * hour), Pause.hidden(me, now + 5 * hour))
    }

    /** The night doesn't count as lying still, also in the count a duress pause left running. */
    @Test fun aDuressPauseUntilMorningRaisesNoAlertAtSeven() = runBlocking {
        val me = still(since = at(21, 19))
        val o = FakeOutbox()
        Pause.start(me, o, at(21, 20), at(22, 7), duress = true, c)
        o.clear()
        Watch.due(me, o, at(22, 7), c, zone)
        assertTrue(o.rows.isEmpty())
        assertEquals(at(22, 13), Inactive.nextAt(me, at(22, 7), zone))
        Watch.due(me, o, at(22, 13), c, zone)
        assertEquals(listOf("J"), o.all().map { it.type })
    }

    /** One wrong location before the night and one after it are not two that agree. */
    @Test fun aStrayLocationFromLastNightConfirmsNothing() {
        val me = still(since = at(21, 19))
        fun fix(lat: Double, t: Long) = Inactive.onFix(me, Fix(time = t, lat = lat, lon = 77.2, accuracy = 10f), t, zone)
        fix(28.60, at(21, 20))
        fix(28.65, at(21, 21, 58))
        fix(28.60, at(22, 3)) // night: only restarts the count
        fix(28.65, at(22, 9))
        assertEquals(at(22, 3), me.getLong("inactiveSince", 0))
    }

    /** The duress PIN typed just as the time ran out still starts the hidden SOS. */
    @Test fun aDuressPinThatComesTooLateStillCounts() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        assertFalse(Inactive.fine(me, o, now, c, duress = true))
        assertTrue(Sos.active(me) && !Sos.shown(me))
        assertTrue(o.rows.isEmpty())
    }

    /** Nobody could be told that something was turned "off" with the duress PIN: they are once someone can be. */
    @Test fun aDuressNoticeWaitsUntilSomeoneCanBeTold() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        Quiet.start(People.confirmed(me).single(), o, now, now + hour, sos = false, duress = false, c)
        o.clear()
        Covert.set(me, "relay", false, duress = true)
        assertFalse(CheckIns.queue(me, o, now + 60_000, c))
        assertTrue(me.getBoolean(Covert.NOTE_KEY, false))
        assertTrue(CheckIns.queue(me, o, now + 2 * hour, c))
        assertEquals(listOf("H"), o.all().map { it.type })
        assertFalse(me.getBoolean(Covert.NOTE_KEY, false))
    }

    @Test fun aDuressShutdownNoticeWaitsToo() = runBlocking {
        val (me, _) = paired()
        val o = FakeOutbox()
        Quiet.start(People.confirmed(me).single(), o, now, now + hour, sos = false, duress = false, c)
        o.clear()
        Shutdown.set(me, Shutdown.OFF_KEY, false, duress = true)
        assertFalse(Shutdown.checkIn(me, o, now + 60_000, c))
        assertTrue(me.getBoolean(Shutdown.NOTE_KEY, false))
        assertTrue(Shutdown.checkIn(me, o, now + 2 * hour, c))
        assertFalse(me.getBoolean(Shutdown.NOTE_KEY, false))
    }
}
