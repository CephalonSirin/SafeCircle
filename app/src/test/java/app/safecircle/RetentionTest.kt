package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetentionTest {
    private val now = 1_759_450_000_000L
    private val day = 24 * 3600 * 1000L

    @Test fun keepsThirtyDaysExactly() {
        val cutoff = Retention.cutoff(now)
        assertEquals(now - 30 * day, cutoff)
        // deleteBefore uses "time < cutoff": a fix exactly 30 days old stays, one a millisecond older goes.
        assertFalse(now - 30 * day < cutoff)
        assertTrue(now - 30 * day - 1 < cutoff)
    }

    @Test fun skipsRepeatedOrOlderFixes() {
        assertTrue(Retention.isNew(now, 0))
        assertTrue(Retention.isNew(now + 1, now))
        assertFalse(Retention.isNew(now, now))
        assertFalse(Retention.isNew(now - 1, now))
    }
}
