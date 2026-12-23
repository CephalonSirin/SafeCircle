package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Safety card says "SOS ready" only when an SOS could really go out. */
class SettingsHomeTest {
    @Test
    fun readyOnlyWhenItCanSend() {
        assertNull(sosBlocker(HealthState()))
        assertEquals(R.string.sos_pill_people, sosBlocker(HealthState(paired = false)))
        assertEquals(R.string.sos_pill_sms, sosBlocker(HealthState(sms = false)))
        assertEquals(R.string.sos_pill_location, sosBlocker(HealthState(locationOn = false)))
        assertEquals(R.string.sos_pill_location, sosBlocker(HealthState(preciseLocation = false)))
        assertEquals(R.string.sos_pill_people, sosBlocker(HealthState(paired = false, sms = false, locationOn = false)))
    }
}
