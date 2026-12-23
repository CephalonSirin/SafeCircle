package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SOS upgrades (M12): the blood group in the SOS text, the emergency card, Call 112, Directions, the in-call beep, the fake call. */
class M12Test {
    private val now = 1_790_000_000_000L // unix ms
    private val nowS = now / 1000
    private val c = CheckIn(70, 28.6, 77.2, 12, nowS)

    private fun msg(type: Char, body: String, t: Long = nowS) = Message(type, "abcd1234", t, body)

    // ---- Blood group in the SOS text ----

    @Test fun theBloodGroupFitsEvenInTheLongestSosText() {
        val worst = CheckIn(100, -33.8688, -151.2093, 99_999, 1_999_999_999)
        val body = SosBody.encode("AbCdEf_-", true, worst, "AB-")
        assertTrue("m=AB-" in body)
        val key = ByteArray(32) { it.toByte() }
        Messages.seal(key, 'S', body, 1_999_999_999) // must not throw: an SOS has to be sendable
        assertEquals(88, "S AbCdEf_- 1999999999 $body".length) // the bytes: it just fits
    }

    @Test fun whenItWouldNotFitTheSosGoesWithoutItNeverBreaks() {
        val odd = CheckIn(100, -33.8688, -151.2093, 99_999, 999_999_999_999) // a 12-digit fix time, never real
        val body = SosBody.encode("AbCdEf_-", true, odd, "AB-")
        assertFalse("m=" in body)
        Messages.seal(ByteArray(32), 'S', body, 1_999_999_999)
    }

    @Test fun onlyRealBloodGroupsAreAccepted() {
        assertFalse("m=" in SosBody.encode("abcdefgh", false, c, "Z+"))
        assertFalse("m=" in SosBody.encode("abcdefgh", false, c, null))
        Medical.BLOOD.forEach { assertTrue("m=$it" in SosBody.encode("abcdefgh", false, c, it)) }
    }

    @Test fun theHelpersPhoneKeepsTheBloodGroupWithThatSos() {
        val first = PartnerSos.apply(null, msg('S', "s=sosid001 b=50 m=O+"))!!
        assertEquals("O+", first.blood)
        // Later updates and the "I'm safe" of the same SOS keep it; an update without it doesn't erase it mid-SOS.
        val again = PartnerSos.apply(first, msg('S', "s=sosid001 b=49", nowS + 60))!!
        assertEquals("O+", again.blood)
        assertEquals("O+", PartnerSos.apply(again, msg('E', "s=sosid001 b=49", nowS + 90))!!.blood)
        // A different SOS starts clean.
        assertEquals("", PartnerSos.apply(first, msg('S', "s=sosid002 b=40", nowS + 600))!!.blood)
        // Garbage is ignored.
        assertEquals("", PartnerSos.apply(null, msg('S', "s=sosid003 b=50 m=ZZ"))!!.blood)
        // Saved and loaded like before: an older 4-field value still reads.
        assertEquals(first, PartnerSos.decode(first.encode()))
        assertEquals(PartnerSos("x1234567", 5, true, false), PartnerSos.decode("x1234567,5,true,false"))
    }

    @Test fun theBloodGroupTravelsFromOnePhoneToTheOtherThroughRealEncryption() = runBlocking {
        val (me, sam) = paired()
        me.edit().putString("med.blood", "B-").commit()
        val o = FakeOutbox()
        Sos.start(me, o, now, c)
        val m = Messages.open(Pairing.load(sam)!!.recvKey, o.rows.values.first { it.type == "S" }.text)!!
        assertEquals("B-", PartnerStatus().apply(m).sos?.blood)
    }

    @Test fun aDuressSosCarriesItExactlyLikeARealOne() = runBlocking {
        val (me, sam) = paired()
        val (me2, sam2) = paired()
        listOf(me, me2).forEach { it.edit().putString("med.blood", "A+").commit() }
        val real = FakeOutbox().also { Sos.start(me, it, now, c) }
        val hidden = FakeOutbox().also { Sos.startHidden(me2, it, now, c, "S") }
        val a = Messages.open(Pairing.load(sam)!!.recvKey, real.rows.values.first().text)!!
        val b = Messages.open(Pairing.load(sam2)!!.recvKey, hidden.rows.values.first().text)!!
        assertTrue("m=A+" in a.body && "m=A+" in b.body)
        assertEquals(a.body.length + 4, b.body.length) // only the d=1 flag differs
    }

    @Test fun switchedOffMeansItNeverLeavesThePhone() = runBlocking {
        val (me, sam) = paired()
        me.edit().putString("med.blood", "O-").putBoolean("medShare", false).commit()
        val o = FakeOutbox().also { Sos.start(me, it, now, c) }
        val m = Messages.open(Pairing.load(sam)!!.recvKey, o.rows.values.first().text)!!
        assertFalse("m=" in m.body)
        assertNull(Medical.short(me))
        assertNull(Medical.body(me))
    }

    // ---- The emergency card ----

    private val full = MedCard("AB-", "Penicillin, nuts", "Asthma", "Inhaler (blue)", "Call Mum first: 9000000001", donor = true)

    @Test fun theCardSurvivesEncodingIncludingOtherLanguagesAndEmoji() {
        assertEquals(full, MedCard.decode(full.encode()))
        val odd = MedCard("O+", "Pénicilline, noix 🥜", "दमा", "吸入器", "نعم")
        assertEquals(odd, MedCard.decode(odd.encode()))
        assertNull(MedCard.decode("")) // an empty card is never sent (a sealed body can't be empty)
    }

    @Test fun freeTextIsCutToTheByteLimitWithoutSplittingACharacter() {
        assertEquals(30, Medical.cut("é".repeat(100)).length) // 2 bytes each
        assertEquals(15, Medical.cut("🥜".repeat(100)).codePointCount(0, Medical.cut("🥜".repeat(100)).length)) // 4 bytes each
        assertEquals("a b", Medical.cut("a\nb")) // no control characters survive
    }

    @Test fun theLargestPossibleCardStillFitsItsSealedMessageAndOpensOnlyAsACard() {
        val big = MedCard("AB-", "🥜".repeat(15), "🥜".repeat(15), "🥜".repeat(15), "🥜".repeat(15), donor = true)
        val (me, sam) = paired()
        val wire = Messages.seal(Pairing.load(me)!!.sendKey, 'I', big.encode(), nowS, plain = Medical.PLAIN)
        val m = Messages.open(Pairing.load(sam)!!.recvKey, wire, Medical.PLAIN)!!
        assertEquals(big, MedCard.decode(m.body))
        // A card can't be passed off as an SMS-sized message, nor a text as a card (the size is authenticated).
        assertNull(Messages.open(Pairing.load(sam)!!.recvKey, wire))
        assertNull(Messages.open(Pairing.load(sam)!!.recvKey, Messages.seal(Pairing.load(me)!!.sendKey, 'I', "g=O+", nowS), Medical.PLAIN))
        // And the database rule (one fixed payload length) holds: 512 + 28 sealed bytes = 720 characters.
        assertEquals(720, Relay.payload(wire).length)
    }

    @Test fun aMalformedCardIsRefusedWholeNotHalfShown() {
        assertNull(MedCard.decode("g=Z+"))
        assertNull(MedCard.decode("x=1"))
        assertNull(MedCard.decode("a=!!!"))
        assertNull(MedCard.decode("a=" + b64("x".repeat(61).toByteArray()))) // over the limit
        assertNull(MedCard.decode("n=" + b64("a\nb".toByteArray()))) // control character
        assertNull(MedCard.decode("g=O+ g=A+")) // a field twice
    }

    @Test fun onlyAGenuineCurrentCardIsAccepted() {
        assertNotNull(Medical.accept(msg('I', full.encode()), nowS))
        assertNull(Medical.accept(msg('C', full.encode()), nowS)) // wrong type
        assertNull(Medical.accept(msg('I', full.encode(), nowS - 8 * 24 * 3600), nowS)) // too old
        assertNull(Medical.accept(msg('I', "g=Q"), nowS))
        assertNull(Medical.accept(null, nowS))
    }

    // ---- Who gets the card, and when ----

    private fun pairWith(me: FakePrefs, circle: String, name: String, phone: String) {
        val them = FakePrefs()
        val theirs = Pairing.ownCode(them, phone, name)
        val p = People.add(me, circle)
        val mine = Pairing.ownCode(p, "9000000100", "Avery")
        assertNull(Pairing.complete(p, mine, theirs.encode()))
        assertNull(Pairing.complete(them, theirs, mine.encode()))
        Pairing.confirm(p)
    }

    private fun world(): FakePrefs {
        val (me, _) = paired()
        pairWith(me, "family", "Mum", "9000000001")
        pairWith(me, "friends", "Rita", "9000000002")
        me.edit().putString("med.allergies", "Penicillin").commit()
        return me
    }

    private fun names(me: FakePrefs) = Medical.recipients(me).map { People.name(it) }.sorted()

    @Test fun theCardIsOnlyInTheRoomsOfPeopleWhoGetTheSosAndOnlyDuringOne() {
        val me = world()
        assertEquals(emptyList<String>(), names(me)) // no SOS running
        me.edit().putString("mySos", "sosid001").commit()
        assertEquals(listOf("Mum", "Rita", "Sam"), names(me))
        // Take SOS away from Friends: Rita's room has no card.
        People.setShare(me, "friends", People.CHECKINS)
        assertEquals(2, Medical.recipients(me).size)
        assertFalse(names(me).contains("Rita"))
        // Ended: nobody.
        me.edit().remove("mySos").commit()
        assertEquals(0, Medical.recipients(me).size)
    }

    @Test fun aHiddenDuressSosStillSharesTheCardSoItMatchesWhatTheyAlreadySee() {
        val me = world()
        me.edit().putString("mySos", "sosid001").putBoolean("mySosDuress", true).commit()
        assertEquals(3, Medical.recipients(me).size)
    }

    @Test fun nothingIsSharedWhenSwitchedOffOrEmpty() {
        val me = world()
        me.edit().putString("mySos", "sosid001").putBoolean("medShare", false).commit()
        assertEquals(0, Medical.recipients(me).size)
        me.edit().putBoolean("medShare", true).putString("med.allergies", "  ").commit()
        assertEquals(0, Medical.recipients(me).size) // an empty card is no card
    }

    // ---- Call 112, Directions ----

    @Test fun callingDirectlyNeedsBothTheSwitchAndThePermission() {
        assertEquals(Emergency.Call.DIAL, Emergency.callAction(direct = false, granted = false))
        assertEquals(Emergency.Call.DIAL, Emergency.callAction(direct = false, granted = true))
        assertEquals(Emergency.Call.DIAL, Emergency.callAction(direct = true, granted = false)) // permission taken away later
        assertEquals(Emergency.Call.CALL, Emergency.callAction(direct = true, granted = true))
    }

    @Test fun directionsAreOneWebLinkToThePlace() {
        assertEquals(
            "https://www.google.com/maps/dir/?api=1&destination=28.61390,77.20900&travelmode=driving",
            Emergency.directions(28.6139, 77.209),
        )
        assertTrue("destination=-33.86880,-151.20930" in Emergency.directions(-33.8688, -151.2093))
    }

    // ---- In-call beep, fake call ----

    @Test fun theBeepIsOnlyForARingingSosDuringACallAndOnlyIfNotSwitchedOff() {
        assertTrue(InCall.beepNow(loud = true, inCall = true, on = true))
        assertFalse(InCall.beepNow(loud = false, inCall = true, on = true)) // a quiet re-post of a seen SOS
        assertFalse(InCall.beepNow(loud = true, inCall = false, on = true)) // no call: the alarm rings by itself
        assertFalse(InCall.beepNow(loud = true, inCall = true, on = false))
    }

    @Test fun theFakeCallNameAndDelayAlwaysHaveASaneValue() {
        assertEquals("", FakeCall.clean(null)) // the screen then shows "Mum" in the phone's language
        assertEquals("", FakeCall.clean("   "))
        assertEquals("Dad", FakeCall.clean("  Dad "))
        assertEquals(24, FakeCall.clean("x".repeat(80)).length)
        val p = FakePrefs()
        assertEquals(10, FakeCall.delayS(p))
        p.edit().putInt("fakeDelay", 77).commit()
        assertEquals(10, FakeCall.delayS(p)) // not one of the choices
        p.edit().putInt("fakeDelay", 300).commit()
        assertEquals(300, FakeCall.delayS(p))
        assertEquals(listOf("Now", "10 s", "1 min", "5 min"), FakeCall.DELAYS.map { FakeCall.label(it).en })
    }
}
