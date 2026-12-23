package app.safecircle

import androidx.core.content.edit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design language (M21a): the warm accent is its own pick, follows its pref live, and never touches status colours. */
class M21Test {
    @Test fun accentDefaultsToBlackAndWhiteAndFollowsItsPref() {
        val p = FakePrefs()
        assertEquals("mono", Look.load(p).accent.key)
        p.edit { putString("accent", "marigold") }
        assertEquals("indigo", Look.load(p).accent.key) // the old Marigold pick carries over
        p.edit { putString("accent", "neon") } // a pick from a later version, or rubbish: back to the default
        assertEquals("mono", Look.load(p).accent.key)
        assertTrue("the theme must redraw when the accent changes", "accent" in Look.KEYS)
    }

    @Test fun accentsAreNeverStatusColours() {
        val status = listOf(LightStatus, DarkStatus).flatMap { listOf(it.ok, it.okBg, it.warn, it.warnBg, it.alarm, it.alarmText, it.alarmBg) }
        for (a in ACCENTS) for (t in listOf(a.light, a.dark)) for (c in listOf(t.fill, t.bg, t.ink)) {
            assertTrue("${a.key} reuses a status colour", c !in status)
        }
    }
}
