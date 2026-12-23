package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** First run and learning (M18): optional duress PIN, one-time intros, History as one timeline. */
class M18Test {
    private val t = 1_790_000_000_000L // a whole minute, so +59 s stays in it

    // ---- Duress PIN set up later ----

    @Test fun noDuressPinNeverMatchesAsDuress() {
        val r = Pins.create("4321", "")
        assertEquals(PinResult.NORMAL, r.check("4321"))
        for (p in listOf("0000", "1234", "4322", "43210000", "9999")) assertEquals(p, PinResult.WRONG, r.check(p))
        // Same record after a save and load.
        assertEquals(PinResult.NORMAL, PinRecord.decode(r.encode()).check("4321"))
    }

    @Test fun duressSetLaterKeepsTheNormalPin() {
        val r = Pins.create("4321", "").withDuress("8765")!!
        assertEquals(PinResult.NORMAL, r.check("4321"))
        assertEquals(PinResult.DURESS, r.check("8765"))
        assertEquals(PinResult.WRONG, r.check("1111"))
    }

    @Test fun duressMustDifferAndBeValid() {
        val r = Pins.create("4321", "")
        assertNull(r.withDuress("4321"))
        assertNull(r.withDuress("12"))
        assertNull(r.withDuress("abcd"))
    }


    // ---- Feature intros ----

    @Test fun introShowsOnceUntilReset() {
        val p = FakePrefs()
        Intro.Feature.entries.forEach { assertTrue(Intro.due(p, it)) }
        Intro.seen(p, Intro.Feature.NIGHT)
        assertFalse(Intro.due(p, Intro.Feature.NIGHT))
        assertTrue(Intro.due(p, Intro.Feature.JOURNEY))
        Intro.reset(p)
        assertTrue(Intro.due(p, Intro.Feature.NIGHT))
    }

    @Test fun nightStepsSayWhoAndWhen() {
        val s = Intro.steps(Intro.Feature.NIGHT, txt(R.string.names_two, "Mum", "Alex"), 22, 7).map { it.en }
        assertEquals(3, s.size)
        assertTrue(s[0].startsWith("From 22:00 to 07:00"))
        assertTrue(s[1].contains("150 m") && s[1].contains("Mum and Alex"))
        assertTrue(s[2].contains("2 minutes"))
    }

    @Test fun nobodyNeverReadsAsIfSomeoneIsTold() {
        for (f in listOf(Intro.Feature.NIGHT, Intro.Feature.JOURNEY, Intro.Feature.PLACES)) {
            val s = Intro.steps(f).joinToString(" ") { it.en }
            assertFalse(f.name, s.contains("nobody"))
            assertTrue(f.name, s.contains("Settings > Circles"))
        }
        assertFalse(Intro.steps(Intro.Feature.NIGHT).any { it.en.contains("SOS") })
    }

    @Test fun stepsAgreeInNumber() {
        val mum = txt(R.string.names_one, "Mum")
        assertTrue(Intro.steps(Intro.Feature.JOURNEY, mum).last().en.contains("Mum is told"))
        assertTrue(Intro.steps(Intro.Feature.JOURNEY, txt(R.string.names_two, "Mum", "Alex")).last().en.contains("Mum and Alex are told"))
        assertTrue(Intro.steps(Intro.Feature.PLACES, mum)[1].en.contains("Mum quietly hears"))
        assertTrue(Intro.steps(Intro.Feature.PLACES, plural(R.plurals.names_more, 2, "Mum", "Dad", 2))[1].en.contains("more quietly hear about"))
        assertTrue(Intro.steps(Intro.Feature.LIVE, them = "Mum")[0].en.startsWith("Mum can see"))
    }

    // ---- History as one timeline ----

    private fun out(id: String, time: Long, type: String, who: String) = Entry(id, time, true, type, who = who)

    @Test fun sameTextToSeveralIsOneLine() {
        val l = History.timeline(listOf(out("1", t, "C", "Mum"), out("2", t, "C", "Alex"), out("3", t, "C", "Dad")), "Your partner")
        assertEquals(1, l.size)
        assertEquals("Check-in sent to Mum, Alex and Dad", l[0].text.en)
    }

    @Test fun duressUpdatesGroupLikeCheckIns() {
        val real = History.timeline(listOf(out("1", t, "C", "Mum"), out("2", t, "C", "Alex")), "")
        val duress = History.timeline(listOf(out("1", t, "H", "Mum"), out("2", t, "C", "Alex")), "")
        assertEquals(real.map { Triple(it.text, it.tone, it.mark) }, duress.map { Triple(it.text, it.tone, it.mark) })
    }

    @Test fun differentMinuteKindOrDirectionStaySeparate() {
        val l = History.timeline(
            listOf(
                out("1", t + 1, "C", "Mum"), out("2", t, "C", "Alex"), // another send
                out("3", t, "P", "Alex"), // another kind
                Entry("4", t, false, "C", "50", "Alex"), Entry("5", t, false, "C", "60", "Mum"), // received
            ),
            "",
        )
        assertEquals(5, l.size)
        assertEquals("Check-in from Alex · battery 50%", l[3].text.en)
    }

    @Test fun samePersonTwiceIsNamedOnce() {
        val l = History.timeline(listOf(out("1", t, "S", "Mum"), out("2", t, "S", "Mum")), "")
        assertEquals("SOS sent to Mum", l.single().text.en)
    }

    @Test fun filterKeepsOneKind() {
        val e = listOf(Entry("1", t, false, "S", who = "Mum"), Entry("2", t, false, "C", who = "Mum"), Entry("3", t, false, "M", who = "Mum"))
        assertEquals(listOf("2"), History.timeline(e, "", setOf(History.Tab.CHECKINS)).map { it.id })
        assertEquals(listOf("3"), History.timeline(e, "", setOf(History.Tab.ALERTS)).map { it.id })
        assertEquals(3, History.timeline(e, "").size)
    }

    @Test fun redOnlyForSos() {
        assertEquals(Tone.ALARM, History.tone(Entry("1", t, false, "S")))
        assertEquals(Tone.OK, History.tone(Entry("1", t, false, "C")))
        assertEquals(Tone.WARN, History.tone(Entry("1", t, false, "M")))
        assertEquals(Tone.WARN, History.tone(Entry("1", t, false, "N", "1")))
        assertEquals(Tone.OK, History.tone(Entry("1", t, false, "N", "0"))) // "says they're fine" is good news
        assertNull(History.tone(Entry("1", t, true, "S"))) // your own sends are plain
        assertNotEquals(Tone.ALARM, History.tone(Entry("1", t, false, "T"))) // practice is never red
    }
}
