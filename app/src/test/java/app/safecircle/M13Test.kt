package app.safecircle

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Home redesign (M13): profile pictures on the wire, the circle tabs, the sheet's snap rule, when the top chip shows. */
class M13Test {
    private val nowS = 1_790_000_000L
    private val key = ByteArray(32) { it.toByte() }

    /** A stand-in "JPEG" of [n] bytes: the right first two bytes, then anything. */
    private fun jpeg(n: Int) = ByteArray(n) { (it * 7).toByte() }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }

    private fun sealed(bytes: ByteArray, t: Long = nowS, type: Char = 'Q') = Messages.seal(key, type, Photo.body(bytes), t, plain = Photo.PLAIN)

    // ---- Pictures on the wire ----

    @Test fun everyPictureIsExactlyTheSizeTheDatabaseRulesAllow() {
        listOf(4, 1000, Photo.MAX_BYTES).forEach { n ->
            assertEquals(8232, Relay.payload(sealed(jpeg(n), t = 999_999_999_999)).length) // 12-digit time: the longest header
        }
    }

    @Test fun theBiggestAllowedPictureFitsAndOneByteMoreIsRefused() {
        assertNotNull(Messages.open(key, sealed(jpeg(Photo.MAX_BYTES), t = 999_999_999_999), Photo.PLAIN))
        assertTrue(runCatching { Photo.body(jpeg(Photo.MAX_BYTES + 1)) }.isFailure)
    }

    @Test fun aPictureComesBackAsSent() {
        val j = jpeg(3000)
        assertArrayEquals(j, Photo.accept(Messages.open(key, sealed(j), Photo.PLAIN), 0, nowS))
    }

    @Test fun theSizeIsAuthenticatedSoAPictureCantPassAsAnythingElse() {
        val wire = sealed(jpeg(100))
        assertNull(Messages.open(key, wire)) // not a text
        assertNull(Messages.open(key, wire, Messages.TRAIL_PLAIN))
        assertNull(Messages.open(key, wire, Medical.PLAIN))
        assertNull(Messages.open(ByteArray(32), wire, Photo.PLAIN)) // nor someone else's
        // and a text-sized message can't be opened as a picture
        assertNull(Messages.open(key, Messages.seal(key, 'C', "b=50"), Photo.PLAIN))
    }

    @Test fun tamperingIsRefused() {
        val wire = sealed(jpeg(100))
        val i = wire.length / 2
        val bad = wire.substring(0, i) + (if (wire[i] == 'A') 'B' else 'A') + wire.substring(i + 1)
        assertNull(Messages.open(key, bad, Photo.PLAIN))
    }

    @Test fun onlyANewerPictureReplacesTheOneKept() {
        val m = Messages.open(key, sealed(jpeg(100), t = nowS - 100), Photo.PLAIN)
        assertNotNull(Photo.accept(m, 0, nowS))
        assertNotNull(Photo.accept(m, nowS - 101, nowS))
        assertNull(Photo.accept(m, nowS - 100, nowS)) // the same one put back after a restart: nothing to do
        assertNull(Photo.accept(m, nowS, nowS)) // an older one replayed
    }

    @Test fun anOldPictureIsStillFineButOneFromTheFutureIsNot() {
        assertNotNull(Photo.accept(Message('Q', "abcd1234", nowS - 400 * 86400, Photo.body(jpeg(10))), 0, nowS)) // picked a year ago
        assertNotNull(Photo.accept(Message('Q', "abcd1234", nowS + 600, Photo.body(jpeg(10))), 0, nowS))
        assertNull(Photo.accept(Message('Q', "abcd1234", nowS + 601, Photo.body(jpeg(10))), 0, nowS))
    }

    @Test fun garbageIsRefusedBeforeAnythingIsDecoded() {
        fun m(body: String, type: Char = 'Q') = Message(type, "abcd1234", nowS, body)
        assertNull(Photo.accept(null, 0, nowS))
        assertNull(Photo.accept(m(Photo.body(jpeg(10)), 'C'), 0, nowS)) // wrong type
        assertNull(Photo.accept(m("j=" + b64(ByteArray(100) { 1 })), 0, nowS)) // not a JPEG
        assertNull(Photo.accept(m("j=" + b64(jpeg(Photo.MAX_BYTES + 1))), 0, nowS)) // too big
        assertNull(Photo.accept(m("j=" + b64(jpeg(3))), 0, nowS)) // too small to be a picture
        assertNull(Photo.accept(m("j=***"), 0, nowS)) // not base64
        assertNull(Photo.accept(m("x=" + b64(jpeg(10))), 0, nowS))
        assertNull(Photo.accept(m(Photo.body(jpeg(10)) + " k=1"), 0, nowS)) // extra fields
        assertNull(Photo.accept(m(Photo.body(jpeg(10)) + " j=AA"), 0, nowS)) // two pictures
    }

    @Test fun picturesBiggerThanAPinAreRefusedBeforeDecoding() {
        assertTrue(Photo.sideOk(96, 96))
        assertTrue(Photo.sideOk(256, 1))
        assertFalse(Photo.sideOk(257, 96))
        assertFalse(Photo.sideOk(96, 20_000))
        assertFalse(Photo.sideOk(0, 96))
        assertFalse(Photo.sideOk(-1, -1)) // what Android reports when it can't read the header
    }

    @Test fun theCropIsTheCentredSquare() {
        assertArrayEquals(intArrayOf(500, 0, 3000), Photo.square(4000, 3000))
        assertArrayEquals(intArrayOf(0, 500, 3000), Photo.square(3000, 4000))
        assertArrayEquals(intArrayOf(0, 0, 96), Photo.square(96, 96))
        assertArrayEquals(intArrayOf(0, 0, 1), Photo.square(1, 2)) // odd sizes round down, never off the edge
    }

    @Test fun bigPhotosAreDecodedSmallButNeverBelowTwiceThePinSize() {
        assertEquals(1, Photo.sample(300, 300))
        assertEquals(8, Photo.sample(4000, 3000)) // 3000 / 8 = 375 >= 192; / 16 would be 187
        assertEquals(16, Photo.sample(8160, 6120)) // 50 MP: 6120 / 16 = 382, / 32 would be 191
        assertEquals(1, Photo.sample(100, 50)) // already small
        val n = Photo.sample(6000, 9000)
        assertTrue(6000 / n >= 192 && 6000 / (n * 2) < 192)
    }

    // ---- Circle tabs ----

    private val circles = listOf("partner", "family", "friends", "x").map { Circle(it, txt(R.string.names_one, it), 0) }

    @Test fun noTabsWhileEveryoneIsInOneCircle() {
        assertTrue(Tabs.of(circles, listOf("family", "family")).isEmpty())
        assertTrue(Tabs.of(circles, emptyList()).isEmpty())
    }

    @Test fun tabsAreTheCirclesInUseInSettingsOrderWithNoEmptyOnes() {
        assertEquals(listOf("partner", "x"), Tabs.of(circles, listOf("x", "partner", "x")).map { it.id })
        assertEquals(listOf("partner", "family", "friends"), Tabs.of(circles, listOf("friends", "family", "partner")).map { it.id })
    }

    @Test fun aTabShowsOnlyItsCircleAndAllShowsEveryone() {
        assertTrue(Tabs.shows(Tabs.ALL, "family"))
        assertTrue(Tabs.shows("family", "family"))
        assertFalse(Tabs.shows("family", "partner"))
    }

    @Test fun aTabThatWentAwayFallsBackToEveryone() {
        val tabs = Tabs.of(circles, listOf("partner", "family"))
        assertEquals("family", Tabs.current("family", tabs))
        assertEquals(Tabs.ALL, Tabs.current("friends", tabs)) // its last person moved
        assertEquals(Tabs.ALL, Tabs.current("family", Tabs.of(circles, listOf("family")))) // tabs gone altogether
    }

    // ---- The sheet ----

    @Test fun aFlickGoesWhereItWasFlicked() {
        assertEquals(0f, Sheet.settle(900f, -Sheet.FLING - 1, 1000f)) // flicked up from near the bottom: opens
        assertEquals(1000f, Sheet.settle(100f, Sheet.FLING + 1, 1000f)) // flicked down from near the top: peeks
    }

    @Test fun aSlowLetGoGoesToTheNearerEnd() {
        assertEquals(0f, Sheet.settle(400f, 0f, 1000f))
        assertEquals(1000f, Sheet.settle(600f, 0f, 1000f))
        assertEquals(0f, Sheet.settle(500f, Sheet.FLING, 1000f)) // exactly half, not quite a flick: open
    }

    @Test fun withNothingToDragTheSheetStaysOpen() {
        assertEquals(0f, Sheet.settle(0f, 5000f, 0f))
        assertEquals(0f, Sheet.settle(0f, 0f, -10f))
    }

    // ---- The top chip ----

    @Test fun theChipOnlyShowsWhenSomeoneNeedsALook() {
        assertFalse(chipShown(null)) // nobody added: the sheet says so
        assertFalse(chipShown(Tone.OK))
        assertTrue(chipShown(Tone.WARN))
        assertTrue(chipShown(Tone.ALARM))
    }

    // ---- The pill on each row says what's wrong ----

    private fun pill(sos: Boolean = false, duress: Boolean = false, alert: Char? = null, why: Int = 0, repair: Boolean = false, paused: Boolean = false, waiting: Boolean = false, late: Boolean = false) =
        txt(PersonLook.pill(sos, duress, alert, why, repair, paused, waiting, late)).en

    @Test fun thePillNamesTheProblem() {
        assertEquals("OK", pill())
        assertEquals("Late", pill(late = true))
        assertEquals("Waiting", pill(waiting = true))
        assertEquals("Paused", pill(paused = true))
        assertEquals("Pair again", pill(repair = true))
        assertEquals("Moved", pill(alert = 'N'))
        assertEquals("Location off", pill(alert = 'L'))
        assertEquals("Low battery", pill(alert = 'B'))
        assertEquals("Stopped", pill(alert = 'R', why = Journey.STOPPED))
        assertEquals("Off track", pill(alert = 'R', why = Journey.AWAY))
        assertEquals("Late", pill(alert = 'R'))
    }

    @Test fun theMostSeriousWordWins() {
        assertEquals("SOS", pill(sos = true, duress = true, alert = 'L', paused = true, late = true))
        assertEquals("Duress", pill(duress = true, alert = 'N', paused = true))
        assertEquals("Moved", pill(alert = 'N', paused = true, late = true))
        assertEquals("Paused", pill(paused = true, late = true)) // a pause explains the silence
    }

    @Test fun pictureTimeIsAPersonKeySoEachPersonKeepsTheirOwn() {
        assertTrue("partnerPhoto" in People.KEYS)
    }
}
