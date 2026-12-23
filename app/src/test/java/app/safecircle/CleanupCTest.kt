package app.safecircle

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cleanup pass, agent C (screens): the bugs fixed there, as pure rules. */
class CleanupCTest {
    @Test fun aPersonRemovedWithTheDuressPinLeavesTheirPageLikeARealRemoval() {
        val (me, _) = paired()
        val p = People.confirmed(me).single()
        assertFalse(removed(p))
        p.edit().putBoolean(Covert.GONE_KEY, true).commit() // removePerson(duress = true)
        assertTrue(removed(p)) // the page closes, as after the real PIN (which unpairs)
        assertTrue(removed(People.get(FakePrefs(), "x"))) // never paired / really removed
    }

    @Test fun setupNeverFinishesWithPinsLostToARotation() {
        assertFalse(pinsOk("", "", false, "", "")) // remember{} lost them: Finish goes back to the PIN page
        assertTrue(pinsOk("1234", "1234", false, "", ""))
        assertFalse(pinsOk("1234", "1243", false, "", ""))
        assertFalse(pinsOk("1234", "1234", true, "", "")) // duress wanted but lost
        assertFalse(pinsOk("1234", "1234", true, "1234", "1234"))
        assertTrue(pinsOk("1234", "1234", true, "5678", "5678"))
    }

    @Test fun resetPutsTheThemeBackToTheDefaults() {
        assertTrue(Look.changes(null)) // prefs.clear() tells listeners with a null key
        assertTrue(Look.changes("accent"))
        assertFalse(Look.changes("lastCheckIn"))
        assertTrue(Look.load(FakePrefs()).palette === PALETTES[0])
    }
}
