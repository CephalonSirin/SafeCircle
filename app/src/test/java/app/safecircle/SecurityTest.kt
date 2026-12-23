package app.safecircle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec

class PinTest {
    private val record = Pins.create("1234", "9876")

    @Test fun normalDuressAndWrong() {
        assertEquals(PinResult.NORMAL, record.check("1234"))
        assertEquals(PinResult.DURESS, record.check("9876"))
        assertEquals(PinResult.WRONG, record.check("0000"))
        assertEquals(PinResult.WRONG, record.check(""))
        assertEquals(PinResult.WRONG, record.check("12345"))
        assertEquals(PinResult.WRONG, record.check("12a4"))
    }

    @Test fun survivesStorageRoundTrip() {
        val back = PinRecord.decode(record.encode())
        assertEquals(PinResult.NORMAL, back.check("1234"))
        assertEquals(PinResult.DURESS, back.check("9876"))
        assertEquals(PinResult.WRONG, back.check("1111"))
    }

    @Test fun rejectsCorruptStorage() {
        listOf("", "a:b", "!!:!!:!!:!!", record.encode() + ":AAAA")
            .forEach { s -> assertThrows(IllegalArgumentException::class.java) { PinRecord.decode(s) } }
    }

    @Test fun storedFormHidesPinsAndIsSalted() {
        val stored = record.encode()
        assertFalse("1234" in stored || "9876" in stored)
        assertNotEquals(stored, Pins.create("1234", "9876").encode())
    }

    @Test fun rejectsBadPins() {
        assertThrows(IllegalArgumentException::class.java) { Pins.create("1234", "1234") }
        assertThrows(IllegalArgumentException::class.java) { Pins.create("123", "9876") }
        assertThrows(IllegalArgumentException::class.java) { Pins.create("123456789", "9876") }
        assertThrows(IllegalArgumentException::class.java) { Pins.create("12a4", "9876") }
    }
}

class PairingTest {
    private val a = newKeyPair()
    private val b = newKeyPair()
    private val pubA = a.public.encoded
    private val pubB = b.public.encoded

    // Each phone pairs using its own code and only what it scanned from the other's QR.
    private val codeA = PairCode(pubA, "+447700900123", "Alex | A")
    private val codeB = PairCode(pubB, "07700900456", "Sam")
    private val onA = pair(a.private, codeA, PairCode.parse(codeB.encode())!!)
    private val onB = pair(b.private, codeB, PairCode.parse(codeA.encode())!!)

    @Test fun qrCodeRoundTrips() {
        val back = PairCode.parse(codeA.encode())!!
        assertEquals("Alex | A", back.name)
        assertEquals("+447700900123", back.phone)
        assertTrue(back.publicKey.contentEquals(pubA))
    }

    @Test fun bothPhonesDeriveMatchingKeys() {
        assertTrue(onA.sendKey.contentEquals(onB.recvKey))
        assertTrue(onB.sendKey.contentEquals(onA.recvKey))
        assertEquals(onA.confirmCode, onB.confirmCode)
        assertTrue(Regex("[0-9]{3} [0-9]{3}").matches(onA.confirmCode))
    }

    @Test fun directionsUseDifferentKeys() {
        assertFalse(onA.sendKey.contentEquals(onA.recvKey))
    }

    @Test fun anotherPhoneGetsDifferentKeysAndCode() {
        val c = newKeyPair()
        val onC = pair(c.private, PairCode(c.public.encoded, "07700900789", "Kim"), codeA)
        assertFalse(onC.sendKey.contentEquals(onB.sendKey))
        assertFalse(onC.recvKey.contentEquals(onB.recvKey))
        assertNotEquals(onC.confirmCode, onB.confirmCode)
    }

    @Test fun swappedPhoneOrNameChangesTheCode() {
        // Someone shows B's real key with their own number: A's code must no longer match B's.
        val forgedNumber = pair(a.private, codeA, PairCode(pubB, "07700900999", "Sam"))
        assertNotEquals(onB.confirmCode, forgedNumber.confirmCode)
        assertFalse(forgedNumber.sendKey.contentEquals(onB.recvKey))
        val forgedName = pair(a.private, codeA, PairCode(pubB, "07700900456", "Sam2"))
        assertNotEquals(onB.confirmCode, forgedName.confirmCode)
    }

    @Test fun refusesOwnKey() {
        assertThrows(IllegalArgumentException::class.java) { pair(a.private, codeA, codeA) }
    }

    @Test fun rejectsBadCodes() {
        val key = b64(pubA)
        listOf(
            "", "hello", "https://example.com",
            "SCP2|$key|+447700900123|Alex",
            "SCP1|$key|+447700900123|",
            "SCP1|$key|12|Alex",
            "SCP1|$key|+44 7700 900123|Alex",
            "SCP1|$key|+447700900123|Al\nex",
            "SCP1|$key|+447700900123|" + "x".repeat(41),
            "SCP1|not*base64|+447700900123|Alex",
            "SCP1|${b64(ByteArray(91))}|+447700900123|Alex",
            "SCP1|${b64(pubA.copyOf(60))}|+447700900123|Alex",
        ).forEach { assertNull("should reject: $it", PairCode.parse(it)) }
    }

    @Test fun ownCurveCheckRejectsPointOffTheCurve() {
        val pk = a.public as ECPublicKey
        val off = ECPoint(pk.w.affineX, pk.w.affineY + BigInteger.ONE)
        val bad = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(off, pk.params)).encoded
        assertThrows(IllegalArgumentException::class.java) { publicKeyFrom(bad) } // our require, not the provider
        assertNull(PairCode.parse("SCP1|${b64(bad)}|+447700900123|Alex"))
    }

    @Test fun fullFlowOnTwoPhones() {
        val prefsA = FakePrefs()
        val prefsB = FakePrefs()
        val mineA = Pairing.ownCode(prefsA, "+447700900123", "Alex")
        val mineB = Pairing.ownCode(prefsB, "07700900456", "Sam")
        assertTrue(Pairing.ownCode(prefsA, "+447700900123", "Alex").publicKey.contentEquals(mineA.publicKey)) // stable

        assertNotNull(Pairing.complete(prefsA, mineA, "not a code"))
        assertNotNull(Pairing.complete(prefsA, mineA, mineA.encode())) // own code
        assertNull(Pairing.complete(prefsA, mineA, mineB.encode()))
        assertNull(prefsA.getString("pairPriv", null)) // private key gone after scanning
        assertNotNull(Pairing.complete(prefsA, mineA, mineB.encode())) // can't pair twice without Start over
        assertNull(Pairing.complete(prefsB, mineB, mineA.encode()))

        val pa = Pairing.load(prefsA)!!
        val pb = Pairing.load(prefsB)!!
        assertEquals(pa.confirmCode, pb.confirmCode)
        assertTrue(pa.sendKey.contentEquals(pb.recvKey))
        assertEquals("Sam", prefsA.getString("partnerName", null))
        assertEquals("07700900456", prefsA.getString("partnerPhone", null))

        assertFalse(Pairing.isConfirmed(prefsA))
        Pairing.confirm(prefsA)
        assertTrue(Pairing.isConfirmed(prefsA))
    }
}

class MessageTest {
    private val a = newKeyPair()
    private val b = newKeyPair()
    private val codeA = PairCode(a.public.encoded, "+447700900123", "Alex")
    private val codeB = PairCode(b.public.encoded, "07700900456", "Sam")
    private val onA = pair(a.private, codeA, codeB)
    private val onB = pair(b.private, codeB, codeA)
    private val now = 1_759_450_000L
    private val body = "b=84 p=51.50735,-0.12776,15,1759449000"

    private fun fromA(body: String = this.body, time: Long = now, type: Char = 'C') = Messages.seal(onA.sendKey, type, body, time)

    @Test fun partnerOpensGenuineMessage() {
        val m = Messages.open(onB.recvKey, fromA())!!
        assertEquals('C', m.type)
        assertEquals(now, m.time)
        assertEquals(body, m.body)
    }

    @Test fun everyTextIsOneSmsOfTheSameLengthAndHidesItsContent() {
        val texts = listOf(fromA(body = "x"), fromA(), fromA(type = 'S', body = "duress"), fromA(body = "y".repeat(66)))
        assertEquals(1, texts.map { it.length }.toSet().size) // a duress cancel can't be told apart by length
        assertTrue(texts[0].length <= 160)
        assertTrue(texts.all { Regex("SC2 [A-Za-z0-9_-]+").matches(it) }) // GSM-7 safe
        assertFalse(texts.any { "b=84" in it || "51.5" in it || "duress" in it })
        assertNotEquals(fromA(), fromA()) // same content, different text every time
        assertThrows(IllegalArgumentException::class.java) { fromA(body = "y".repeat(67)) }
    }

    @Test fun idsAreUnique() {
        val ids = (1..200).map { Messages.open(onB.recvKey, fromA())!!.id }.toSet()
        assertEquals(200, ids.size)
    }

    @Test fun anyChangedCharacterIsRejected() {
        val wire = fromA()
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        for (i in Messages.PREFIX.length until wire.length) {
            val swapped = alphabet[(alphabet.indexOf(wire[i]) + 1) % alphabet.length]
            val bad = wire.substring(0, i) + swapped + wire.substring(i + 1)
            assertNull("changed char $i", Messages.open(onB.recvKey, bad))
        }
        assertNull(Messages.open(onB.recvKey, wire.dropLast(1)))
        assertNull(Messages.open(onB.recvKey, wire + "A"))
    }

    @Test fun rejectsStrangersAndReflection() {
        val stranger = newKeyPair()
        val onStranger = pair(stranger.private, PairCode(stranger.public.encoded, "07700900789", "Kim"), codeB)
        assertNull(Messages.open(onB.recvKey, Messages.seal(onStranger.sendKey, 'C', "b=84", now)))
        // A's own message bounced back to A must not pass as coming from B.
        assertNull(Messages.open(onA.recvKey, fromA()))
    }

    @Test fun timeWindow() {
        assertTrue(Messages.inWindow(now + 600, now))
        assertFalse(Messages.inWindow(now + 601, now))
        assertTrue(Messages.inWindow(now - 7 * 24 * 3600, now))
        assertFalse(Messages.inWindow(now - 7 * 24 * 3600 - 1, now))
        assertEquals(now - 3600, Messages.open(onB.recvKey, fromA(time = now - 3600))!!.time) // queued texts keep their time
    }

    @Test fun rejectsGarbage() {
        listOf("", "SC2", "SC2 ", "hello there", "SC2 !!!!", "SC2 " + "A".repeat(155), "SC1 C AAAAAAAA 1 ${"A".repeat(22)} x")
            .forEach { assertNull("should reject: $it", Messages.open(onB.recvKey, it)) }
    }

    @Test fun refusesBodiesSmsCouldAlter() {
        listOf("", " x", "x ", "a  b", "a\nb", "café", "a|b", "{x}").forEach { body ->
            assertThrows("should refuse: $body", IllegalArgumentException::class.java) { Messages.seal(onA.sendKey, 'C', body) }
        }
        assertThrows(IllegalArgumentException::class.java) { Messages.seal(onA.sendKey, 'c', "x") }
    }
}

