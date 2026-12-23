package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hidden texts (data SMS) first, with a normal text as the fallback whenever delivery isn't confirmed. */
class HiddenTextTest {
    private val now = 1_759_450_000_000L
    private val sec = 1000L
    private val min = 60_000L
    private val prefs = FakePrefs()
    private val dao = FakeOutbox()

    private fun row(id: String, type: String = "C") = runBlocking { dao.add(Outgoing(id, "9000000200", "SC2 x", now, type = type)) }

    /** What went out at [at]: id to DATA/TEXT. */
    private fun flush(at: Long) = mutableListOf<Pair<String, Int>>().also { out -> runBlocking { Outbox.flush(dao, at, prefs) { out += it.id to it.via } } }
    private fun handedOver(id: String, at: Long) = runBlocking { Outbox.onResult(dao, id, ok = true, now = at, data = true) }
    private fun receipt(id: String, status: Int, at: Long) = runBlocking { Outbox.onDelivered(dao, prefs, id, status, at) }
    private fun proveHiddenWorks() { prefs.edit().putLong("dataOkAt", now - 3600_000).commit() }

    @Test fun hiddenByDefaultAndDoneOnlyWhenDelivered() {
        row("c")
        assertEquals(listOf("c" to Outbox.DATA), flush(now))
        handedOver("c", now + sec)
        assertEquals(1, dao.rows.size) // handed over is not delivered
        assertEquals(listOf<Pair<String, Int>>(), flush(now + 30 * sec)) // waiting for the receipt, not re-sent
        assertTrue(receipt("c", 0, now + 40 * sec))
        assertEquals(0, dao.rows.size)
        assertEquals(now + 40 * sec, prefs.getLong("dataOkAt", 0))
    }

    @Test fun switchedOffMeansNormalTexts() {
        prefs.edit().putBoolean("hideTexts", false).commit()
        row("c")
        assertEquals(listOf("c" to Outbox.TEXT), flush(now))
        runBlocking { Outbox.onResult(dao, "c", ok = true, now = now + sec) } // a normal text is done once sent
        assertEquals(0, dao.rows.size)
        assertEquals(listOf("x" to Outbox.TEXT), mutableListOf<Pair<String, Int>>().also { out ->
            runBlocking { dao.add(Outgoing("x", "1", "SC2 x", now)); Outbox.flush(dao, now) { out += it.id to it.via } } // no prefs: text
        })
    }

    @Test fun beforeHiddenTextsEverGotThroughTwoMinutesWithoutReceiptMeansAText() {
        row("c")
        flush(now)
        handedOver("c", now)
        assertEquals(listOf<Pair<String, Int>>(), flush(now + 2 * min - 1))
        assertEquals(listOf("c" to Outbox.TEXT), flush(now + 2 * min))
        assertEquals(1, prefs.getInt("dataMisses", 0))
    }

    @Test fun threeMissesInARowAndItGivesUp() {
        repeat(3) { i ->
            row("c$i")
            flush(now + i * 10 * min)
            handedOver("c$i", now + i * 10 * min)
            flush(now + i * 10 * min + 3 * min) // falls back to a text
            runBlocking { Outbox.onResult(dao, "c$i", ok = true, now = now + i * 10 * min + 3 * min) }
        }
        assertFalse(Outbox.hidden(prefs))
        row("next")
        assertEquals(listOf("next" to Outbox.TEXT), flush(now + 40 * min))
        prefs.edit().remove("dataMisses").commit() // what the Settings switch does
        assertTrue(Outbox.hidden(prefs))
    }

    @Test fun oneDeliveryClearsTheMisses() {
        prefs.edit().putInt("dataMisses", 2).commit()
        row("c")
        flush(now)
        handedOver("c", now)
        receipt("c", 0, now + sec)
        assertEquals(0, prefs.getInt("dataMisses", 0))
    }

    @Test fun onceProvenCheckInsWaitForTheirReceiptPhoneOffIsNotACarrierProblem() {
        proveHiddenWorks()
        row("c")
        flush(now)
        handedOver("c", now)
        assertEquals(listOf<Pair<String, Int>>(), flush(now + 6 * 3600_000)) // hours: still no text copy
        assertEquals(0, prefs.getInt("dataMisses", 0))
    }

    @Test fun sosAndAlertsFallBackAfterNinetySecondsEvenWhenProven() {
        proveHiddenWorks()
        row("s", type = "S")
        row("n", type = "N")
        flush(now)
        handedOver("s", now)
        handedOver("n", now)
        assertEquals(listOf<Pair<String, Int>>(), flush(now + 89 * sec))
        assertEquals(listOf("s" to Outbox.TEXT, "n" to Outbox.TEXT), flush(now + 90 * sec))
        assertEquals(0, prefs.getInt("dataMisses", 0)) // proven: a phone off, not a carrier that drops them
    }

    @Test fun aFailedReceiptSendsATextStraightAway() {
        proveHiddenWorks()
        row("c")
        flush(now)
        handedOver("c", now)
        assertFalse(receipt("c", 0x41, now + 5 * sec)) // permanent failure
        assertEquals(listOf("c" to Outbox.TEXT), flush(now + 6 * sec))
    }

    @Test fun stillTryingReceiptKeepsWaiting() {
        proveHiddenWorks()
        row("c")
        flush(now)
        handedOver("c", now)
        assertFalse(receipt("c", 0x20, now + 5 * sec))
        assertEquals(1, dao.rows.size)
        assertEquals(listOf<Pair<String, Int>>(), flush(now + 10 * min))
    }

    @Test fun aFailedHandOverRetriesHiddenWithTheBackOff() {
        row("c")
        flush(now)
        runBlocking { Outbox.onResult(dao, "c", ok = false, now = now + sec) } // no signal
        assertEquals(listOf<Pair<String, Int>>(), flush(now + min))
        assertEquals(listOf("c" to Outbox.DATA), flush(now + 2 * min))
    }

    @Test fun aLateReceiptAfterTheTextFallbackStillProvesHiddenTextsWork() {
        row("c")
        flush(now)
        handedOver("c", now)
        flush(now + 3 * min) // text copy
        runBlocking { Outbox.onResult(dao, "c", ok = true, now = now + 3 * min) }
        assertTrue(receipt("c", 0, now + 10 * min)) // the hidden one arrived after all (Sam dedupes by id)
        assertTrue(prefs.getLong("dataOkAt", 0) > 0)
    }

    @Test fun duressAndRealCancelTravelTheSameWay() {
        // Both are type "E" rows (see SosTest); their transport depends only on the row type.
        row("real", type = "E")
        row("fake", type = "E")
        assertEquals(listOf("real" to Outbox.DATA, "fake" to Outbox.DATA), flush(now))
    }
}

/** The receiving side: a data SMS payload becomes exactly the text the normal path decrypts. */
class HiddenTextReceiveTest {
    @Test fun aHiddenTextOpensLikeANormalOne() = runBlocking {
        val (me, sam) = paired()
        val t = 1_759_450_000L
        val text = Messages.seal(Pairing.load(me)!!.sendKey, 'C', "b=77", t)
        val payload = b64d(text.removePrefix(Messages.PREFIX)) // what Sms.flush hands to sendDataMessage
        assertEquals(Messages.SIZE, payload.size)
        val back = DataSmsReceiver.hiddenText(payload)!!
        assertEquals(text, back)
        val r = Inbox.process(sam, FakeSeen(), "+919000000100", back, t) { a, b -> a.takeLast(10) == b.takeLast(10) }
        assertEquals(Inbound.APPLIED, r)
        assertEquals(77, PartnerStatus.load(sam).checkIn!!.battery)
    }

    @Test fun anythingElseOnThePortIsIgnored() {
        assertNull(DataSmsReceiver.hiddenText(null))
        assertNull(DataSmsReceiver.hiddenText(ByteArray(115)))
        assertNull(DataSmsReceiver.hiddenText(ByteArray(117)))
    }
}
