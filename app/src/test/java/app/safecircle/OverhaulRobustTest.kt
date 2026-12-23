package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Overhaul v2, agent D: what can silently stop check-ins and alerts shows in Health; retention runs on every open. */
class OverhaulRobustTest {
    private val t0 = 1_800_000_000_000L
    private val h = 3600_000L

    @Test fun eachNewProblemIsReportedWithItsFix() {
        val cases = mapOf(
            HealthState(paired = false) to FixAction.PEOPLE,
            HealthState(backgroundOk = false) to FixAction.APP_SETTINGS,
            HealthState(sleptFrom = t0) to FixAction.SLEEP,
            HealthState(playServices = false) to FixAction.PLAY_SERVICES,
            HealthState(relayDown = true) to FixAction.NETWORK,
        )
        for ((state, fix) in cases) assertEquals(state.toString(), fix, Health.check(state).single().fix)
    }

    @Test fun nobodyPairedHidesTheProblemsThatOnlyMatterWithSomeone() {
        assertEquals(listOf(FixAction.PEOPLE), Health.check(HealthState(paired = false, smsFail = 4, relayDown = true)).map { it.fix })
    }

    @Test fun theStoppedWarningNamesWhenItStopped() {
        assertTrue(Health.check(HealthState(sleptFrom = t0)).single().text.en.contains(clock(t0)))
    }

    @Test fun aCheckInGapLongerThanTwoRoundsIsRecordedOnce() {
        val last = t0 - 3 * h
        assertEquals(last, Health.newGap(last, t0, paired = true, known = 0))
        assertNull(Health.newGap(last, t0, paired = true, known = last)) // already on record
        assertNull(Health.newGap(t0 - 2 * h, t0, paired = true, known = 0)) // one late alarm is not a gap
        assertNull(Health.newGap(last, t0, paired = false, known = 0)) // nobody to check in with: no alarm runs
        assertNull(Health.newGap(0, t0, paired = true, known = 0)) // never checked in yet
        assertNull(Health.newGap(t0 + h, t0, paired = true, known = 0)) // clock moved back
    }

    @Test fun theStoppedWarningShowsForADayOrUntilItsButtonIsTapped() {
        assertEquals(t0 - 3 * h, Health.slept(t0 - 3 * h, t0, t0 + 23 * h))
        assertEquals(0L, Health.slept(t0 - 3 * h, t0, t0 + 24 * h))
        assertEquals(0L, Health.slept(t0 - 3 * h, 0, t0)) // the button removes "seen"
        assertEquals(0L, Health.slept(0, t0, t0))
    }

    @Test fun theRelayIsDownOnlyAfterFifteenMinutesWhileItShouldBeUp() {
        val m = 60_000L
        assertTrue(Health.relayDown(enabled = true, paired = true, connected = false, since = t0 - 15 * m, now = t0))
        assertEquals(false, Health.relayDown(true, true, false, t0 - 14 * m, t0)) // a blip, or the app just started
        assertEquals(false, Health.relayDown(true, true, true, t0 - h, t0))
        assertEquals(false, Health.relayDown(false, true, false, t0 - h, t0)) // switched off on purpose
        assertEquals(false, Health.relayDown(true, false, false, t0 - h, t0)) // nobody to reach
    }

    @Test fun retentionSweepsFixesHistoryAndReceivedRoutes() {
        val sweep = Retention.sweep(t0).toMap()
        assertEquals(t0 - Retention.KEEP_MS, sweep.getValue("DELETE FROM fixes WHERE time < ?"))
        assertEquals(t0 - Retention.KEEP_MS, sweep.getValue("DELETE FROM events WHERE time < ?"))
        assertEquals(t0 / 1000 - Trail.KEEP_S, sweep.getValue("DELETE FROM trail WHERE time < ?")) // trail times are unix seconds
        assertTrue(sweep.keys.none { "seen" in it || "outbox" in it }) // replay protection and unsent texts keep their own rules
    }

    @Test fun theDevListNamesEveryCheck() {
        assertEquals(19, healthLines(HealthState()).lines().size)
        assertTrue(healthLines(HealthState(playServices = false)).contains("FIX  Play services"))
    }
}
