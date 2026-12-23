package app.safecircle

import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

private val IST: ZoneId = ZoneId.of("Asia/Kolkata")
private const val MIN = 60_000L

private fun at(h: Int, m: Int = 0, day: Int = 0) = ZonedDateTime.of(2026, 10, 3 + day, h, m, 0, 0, IST).toInstant().toEpochMilli()

/** M16 Inactivity: asks first, tells the circle only if the PIN doesn't answer, never at night, held by pause/SOS/journey. */
internal class InactivityTest : TwoPhones() {
    private fun on(since: Long = at(8)) = me.edit(commit = true) {
        putBoolean("inactive", true)
        putLong("inactiveSince", since)
    }

    private fun queued() = runBlocking { outbox.all() }
    private fun step(now: Long) = runBlocking { Inactive.step(me, outbox, now, c, IST) }
    private fun fix(lat: Double, t: Long = 0) = Fix(time = t, lat = lat, lon = 77.2, accuracy = 10f)

    @Test fun offByDefaultNeverAsks() {
        me.edit(commit = true) { putLong("inactiveSince", at(8)) }
        assertNull(step(at(20)))
        assertEquals(0L, Inactive.askedAt(me))
    }

    @Test fun asksAfterTheHoursThenTellsTheCircleOnlyIfUnanswered() {
        on()
        assertNull(step(at(13, 59)))
        assertEquals(Inactive.ASKED, step(at(14)))
        assertEquals(at(14), Inactive.askedAt(me))
        assertTrue(queued().isEmpty()) // nobody is told by the question
        assertNull(step(at(14, 4)))
        assertEquals(Inactive.TOLD, step(at(14, 5)))
        assertEquals(0L, Inactive.askedAt(me))
        assertEquals(listOf('Z'), deliver(at(14, 5)))
        val a = samSees().alert!!
        assertEquals('Z', a.type)
        assertTrue(a.on)
        assertNull(step(at(14, 6))) // the count starts afresh: not asked again at once
    }

    @Test fun unlockingOrMovingStartsTheCountAgain() {
        on()
        Inactive.activity(me, at(12))
        assertNull(step(at(14)))
        assertEquals(Inactive.ASKED, step(at(18)))
        assertTrue(runBlocking { Inactive.fine(me, outbox, at(18), c, duress = false) })
        // a first fix only sets the anchor; a small move does nothing; a far one counts as a sign of life
        Inactive.onFix(me, fix(28.6000), at(18, 10), IST)
        Inactive.onFix(me, fix(28.6002), at(19), IST)
        Inactive.onFix(me, fix(28.7000, at(20, 57)), at(20, 57), IST)
        Inactive.onFix(me, fix(28.7100, at(21)), at(21), IST)
        assertEquals(at(21), me.getLong("inactiveSince", 0))
    }

    @Test fun oneFalseLocationDoesNotPutOffTheAlert() {
        on()
        val since = me.getLong("inactiveSince", 0)
        Inactive.onFix(me, fix(28.6000, at(9)), at(9), IST)
        Inactive.onFix(me, fix(28.6050, at(10)), at(10), IST) // 550 m away, for one location
        Inactive.onFix(me, fix(28.6050, at(10, 1)), at(10, 1), IST) // too soon to confirm it
        Inactive.onFix(me, fix(28.6000, at(10, 2)), at(10, 2), IST)
        Inactive.onFix(me, fix(28.6050, at(12)), at(12), IST) // another, hours later: the first one is forgotten
        Inactive.onFix(me, fix(28.6000, at(12, 5)), at(12, 5), IST)
        assertEquals(since, me.getLong("inactiveSince", 0))
        assertEquals(Inactive.ASKED, step(at(14)))
    }

    @Test fun unlockingDoesNotAnswerAQuestionAlreadyAsked() {
        on()
        assertEquals(Inactive.ASKED, step(at(14)))
        Inactive.activity(me, at(14, 2))
        assertEquals(at(14), Inactive.askedAt(me))
        assertEquals(Inactive.TOLD, step(at(14, 5)))
    }

    @Test fun neverAsksAtNightAndRestartsInTheMorning() {
        on(since = at(18))
        assertNull(step(at(23, 59)))
        assertNull(step(at(3, day = 1)))
        assertEquals(at(7, day = 1), Inactive.nextAt(me, at(3, day = 1), IST))
        assertNull(step(at(7, 0, day = 1))) // 07:00 starts the count
        assertNull(step(at(12, 59, day = 1)))
        assertEquals(Inactive.ASKED, step(at(13, 0, day = 1)))
    }

    @Test fun pauseJourneyAndSosHoldTheCountAndCancelTheQuestion() {
        on()
        me.edit(commit = true) { putLong("pauseUntil", at(15)) }
        assertNull(step(at(14))) // paused: no question
        assertEquals(at(14), me.getLong("inactiveSince", 0)) // and the count starts afresh
        me.edit(commit = true) { remove("pauseUntil") }
        assertEquals(Inactive.ASKED, step(at(20)))
        me.edit(commit = true) { putString("mySos", "abc") }
        assertNull(step(at(20, 1)))
        assertEquals(0L, Inactive.askedAt(me)) // an SOS answers it
    }

    @Test fun realPinSendsNothingDuressPinStartsAHiddenSos() {
        on()
        step(at(14))
        assertTrue(runBlocking { Inactive.fine(me, outbox, at(14, 1), c, duress = false) })
        assertTrue(queued().isEmpty())
        assertFalse(me.contains("mySos"))
        assertFalse(runBlocking { Inactive.fine(me, outbox, at(14, 2), c, duress = false) }) // nothing left to answer

        on(since = at(8))
        step(at(14))
        assertTrue(runBlocking { Inactive.fine(me, outbox, at(14, 1), c, duress = true) })
        assertTrue(me.contains("mySos")) // hidden duress SOS, no text yet: the real PIN sends nothing either
        assertTrue(queued().isEmpty())
        assertEquals(0L, Inactive.askedAt(me))
    }

    @Test fun hoursAreClampedAndAlertGoesToTheAlertsCircle() {
        me.edit(commit = true) { putInt("inactiveHours", 99) }
        assertEquals(12, Inactive.hours(me))
        me.edit(commit = true) { putInt("inactiveHours", 1) }
        assertEquals(3, Inactive.hours(me))
        assertEquals(People.ALERTS, People.kind("Z"))
        assertTrue(Outbox.urgent("Z"))
        assertEquals(159, Messages.seal(ByteArray(32), 'Z', CheckIn(100, -89.99999, -179.99999, 99999, 9_999_999_999).encode()).length)
    }
}

/** Review fixes: a freshly enabled switch must neither ask at once nor spin the alarm. */
internal class InactivityEnableTest : TwoPhones() {
    @Test fun enablingMidDayStartsTheCountAtOnceAndNeverReturnsNow() {
        me.edit(commit = true) { putBoolean("inactive", true) }
        assertEquals(at(14), Inactive.nextAt(me, at(14), IST)) // never seeded: one tick to seed it
        assertNull(runBlocking { Inactive.step(me, outbox, at(14), c, IST) })
        assertEquals(at(14), me.getLong("inactiveSince", 0))
        assertEquals(at(20), Inactive.nextAt(me, at(14), IST))
        assertNull(runBlocking { Inactive.step(me, outbox, at(19, 59), c, IST) })
    }

    @Test fun aQuestionOutlivesTheSwitchOnlyUntilTheNextTick() {
        me.edit(commit = true) { putLong("inactiveAsk", at(14)) } // asked, then switched off
        assertEquals(at(14, 5), Inactive.nextAt(me, at(14, 1), IST))
        assertNull(runBlocking { Inactive.step(me, outbox, at(14, 5), c, IST) })
        assertEquals(0L, Inactive.askedAt(me))
    }
}
