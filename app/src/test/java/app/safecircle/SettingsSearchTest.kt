package app.safecircle

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings search: the pure matching rule, and the shipped search words. */
class SettingsSearchTest {
    private fun hit(q: String) = SettingsSearch.matches(q, "Alarms and alerts", "Loud · 80%", "sound, volume, ring, mute")

    @Test
    fun emptyQueryMatchesEverything() {
        assertTrue(hit(""))
        assertTrue(hit("   "))
    }

    @Test
    fun caseAccentsAndSpacesDontCount() {
        assertTrue(hit("ALARMS"))
        assertTrue(hit("  alerts   "))
        assertTrue(SettingsSearch.matches("cafe", "Café"))
        assertTrue(SettingsSearch.matches("Café", "cafe nearby"))
    }

    @Test
    fun everyWordMustAppearSomewhere() {
        assertTrue(hit("alarm volume")) // title + keyword
        assertTrue(hit("loud mute")) // line + keyword
        assertFalse(hit("alarm theme"))
    }

    @Test
    fun keywordsAloneFindIt() {
        assertTrue(hit("ring"))
        assertTrue(hit("vol"))
    }

    @Test
    fun noMatch() {
        assertFalse(hit("hindi"))
    }

    @Test
    fun hindiWorks() {
        assertTrue(SettingsSearch.matches("भाषा", "भाषा", "", "भाषा, हिंदी, language, hindi"))
        assertTrue(SettingsSearch.matches("hindi", "भाषा", "", "भाषा, हिंदी, language, hindi"))
        assertFalse(SettingsSearch.matches("रंग", "भाषा", "", "भाषा, हिंदी, language, hindi"))
    }

    @Test
    fun hindiSearchWordsKeepTheEnglishOnes() {
        val en = Strings.lang("values").strings
        val hi = Strings.lang("values-hi").strings
        val keys = en.keys.filter { it.startsWith("search_kw_") }
        assertTrue(keys.size >= 19)
        for (k in keys) {
            val hiWords = hi.getValue(k).lowercase()
            for (w in en.getValue(k).split(",").map { it.trim().lowercase() }.filter { it.any(Char::isLetter) && it.all { c -> c.code < 128 } })
                assertTrue("$k: Hindi lacks \"$w\"", w in hiWords)
        }
    }
}
