package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Internet relay (M8): addressing, the internet-first/SMS-fallback rules, delivery by pick-up, and live view. */
class RelayTest {
    private val now = 1_759_450_000_000L
    private val nowS = now / 1000
    private val min = 60_000L

    // ---- Addressing and wire ----

    @Test fun bothPhonesFindTheSameRoomAndEachOthersBoxes() {
        val (me, sam) = paired()
        val a = Pairing.load(me)!!
        val b = Pairing.load(sam)!!
        assertEquals(Relay.room(a), Relay.room(b))
        assertEquals(22, Relay.room(a).length) // the database rules check this
        assertEquals(Relay.dir(a.myPub), Relay.dir(b.partnerPub))
        assertEquals(Relay.dir(a.partnerPub), Relay.dir(b.myPub))
        assertNotEquals(Relay.dir(a.myPub), Relay.dir(a.partnerPub))
        assertEquals(11, Relay.dir(a.myPub).length)
    }

    @Test fun aNewPairingGetsANewRoom() {
        val first = Relay.room(Pairing.load(paired().first)!!)
        val second = Relay.room(Pairing.load(paired().first)!!)
        assertNotEquals(first, second)
    }

    @Test fun relayPayloadIsTheSealedTextWithoutItsPrefixAndExactly155Chars() {
        val (me, sam) = paired()
        val text = Messages.seal(Pairing.load(sam)!!.sendKey, 'C', "b=80")
        val payload = Relay.payload(text)
        assertEquals(155, payload.length) // the database rules allow exactly this
        assertEquals(text, Relay.text(payload))
        assertNotNull(Messages.open(Pairing.load(me)!!.recvKey, Relay.text(payload)))
    }

    @Test fun aRelayCopyAndAnSmsCopyAreOneMessage() = runBlocking {
        val (me, sam) = paired()
        val seen = FakeSeen()
        val events = FakeEntries()
        val text = Messages.seal(Pairing.load(sam)!!.sendKey, 'S', "s=abc b=40", nowS)
        assertEquals(Inbound.APPLIED, Inbox.process(me, seen, "relay", Relay.text(Relay.payload(text)), nowS, events) { a, b -> a == b })
        assertEquals(Inbound.DUPLICATE, Inbox.process(me, seen, "9000000200", text, nowS, events) { a, b -> a == b })
        assertEquals(1, events.rows.size)
    }

    @Test fun garbageFromTheRelayNeverRaisesTheCantVerifyWarning() = runBlocking {
        val (me, _) = paired()
        val forged = Messages.seal(ByteArray(32), 'C', "b=1", nowS) // not the partner's key
        assertEquals(Inbound.IGNORED, Inbox.process(me, FakeSeen(), "relay", forged, nowS) { a, b -> a == b })
        assertEquals(0L, me.getLong("partnerUnverified", 0))
    }

    @Test fun aLiveViewNudgeCountsAsHeardButIsNotAHistoryLine() = runBlocking {
        val (me, sam) = paired()
        val events = FakeEntries()
        val text = Messages.seal(Pairing.load(sam)!!.sendKey, 'W', "n=1", nowS)
        assertEquals(Inbound.APPLIED, Inbox.process(me, FakeSeen(), "9000000200", text, nowS, events) { a, b -> a == b })
        assertEquals(nowS, PartnerStatus.load(me).heard)
        assertTrue(events.rows.isEmpty())
    }

    // ---- Internet first, SMS fallback ----

    private fun flush(dao: FakeOutbox, at: Long, hold: Boolean) =
        mutableListOf<String>().also { out ->
            val p = FakePrefs().apply { edit().putLong("netOkAt", 1).commit() } // the partner uses the relay
            runBlocking { Outbox.flush(dao, at, p, connected = hold) { out += it.id } }
        }

    @Test fun aCheckInWaitsTwoMinutesForTheInternetThenGoesBySms() = runBlocking {
        val dao = FakeOutbox()
        dao.add(Outgoing("c", "1", "SC2 x", now, type = "C"))
        assertEquals(listOf<String>(), flush(dao, now, hold = true))
        assertEquals(listOf<String>(), flush(dao, now + 2 * min - 1, hold = true))
        assertEquals(listOf("c"), flush(dao, now + 2 * min, hold = true))
    }

    @Test fun withoutAProvenConnectedRelayACheckInGoesBySmsAtOnce() {
        val dao = FakeOutbox()
        runBlocking { dao.add(Outgoing("c", "1", "SC2 x", now, type = "C")) }
        assertEquals(listOf("c"), flush(dao, now, hold = false))
    }

    @Test fun sosAndEveryAlertGoBySmsAtOnceEvenWhenTheRelayIsUp() {
        val dao = FakeOutbox()
        val urgent = listOf("S", "E", "P", "N", "R", "L", "B", "U")
        runBlocking { urgent.forEach { dao.add(Outgoing(it, "1", "SC2 x", now, type = it)) } }
        assertEquals(urgent.toSet(), flush(dao, now, hold = true).toSet())
    }

    @Test fun hiddenDuressUpdatesAndPracticeWaitLikeACheckIn() {
        val dao = FakeOutbox()
        runBlocking { listOf("H", "T").forEach { dao.add(Outgoing(it, "1", "SC2 x", now, type = it)) } }
        assertEquals(listOf<String>(), flush(dao, now + min, hold = true))
    }

    @Test fun aClockMovedBackNeverHoldsATextForever() {
        val dao = FakeOutbox()
        runBlocking { dao.add(Outgoing("c", "1", "SC2 x", now, type = "C")) }
        assertEquals(listOf("c"), flush(dao, now - 10 * min, hold = true))
    }

    @Test fun aRowAlreadyTriedBySmsIsNotHeldBack() {
        val dao = FakeOutbox()
        runBlocking {
            dao.add(Outgoing("c", "1", "SC2 x", now, type = "C"))
            dao.tried("c", now - 30 * min) // an earlier try (no signal), long enough ago to be due again
        }
        assertEquals(listOf("c"), flush(dao, now + 10_000, hold = true))
    }

    @Test fun holdingNeedsTheSwitchAConnectionAndAPartnerWhoUsesTheRelay() {
        val p = FakePrefs()
        assertFalse(Relay.holdSms(p, connected = true)) // never picked up by the partner yet (older app?)
        p.edit().putLong("netOkAt", now).commit()
        assertTrue(Relay.holdSms(p, connected = true))
        assertFalse(Relay.holdSms(p, connected = false))
        p.edit().putBoolean("relay", false).commit()
        assertFalse(Relay.holdSms(p, connected = true))
    }

    // ---- Delivery = the partner picked it up ----

    @Test fun aPickUpFinishesTheRowOnEveryChannelAndProvesTheRelay() = runBlocking {
        val dao = FakeOutbox()
        val p = FakePrefs()
        dao.add(Outgoing("c", "1", "SC2 x", now, type = "C"))
        dao.add(Outgoing("s", "1", "SC2 x", now, type = "S"))
        assertEquals("c", Relay.onAck(dao, p, "c", now, ours = true)?.id)
        assertEquals(listOf("s"), dao.rows.keys.toList())
        assertEquals(now, p.getLong("netOkAt", 0))
    }

    @Test fun aPickUpNeverEndsTheSmsCopyOfAnSosOrAlert() = runBlocking {
        // Audit M8 #1: a rejected write is undone locally (looks like a pick-up), and anyone with the room id can
        // delete a node. SOS and alerts always go by SMS too, so the relay can't silence them.
        val dao = FakeOutbox()
        val p = FakePrefs()
        listOf("S", "E", "P", "N", "R", "L", "B", "U").forEach { dao.add(Outgoing(it, "1", "SC2 x", now, type = it)) }
        listOf("S", "E", "P", "N", "R", "L", "B", "U").forEach { assertEquals(it, Relay.onAck(dao, p, it, now, ours = true)?.id) }
        assertEquals(8, dao.rows.size)
    }

    @Test fun ourOwnCleanupOrSomeoneElsesDeleteIsNotADelivery() = runBlocking {
        val dao = FakeOutbox()
        val p = FakePrefs()
        dao.add(Outgoing("c", "1", "SC2 x", now, type = "C"))
        assertNull(Relay.onAck(dao, p, "c", now, ours = false))
        assertEquals(1, dao.rows.size)
        assertEquals(0L, p.getLong("netOkAt", 0))
    }

    @Test fun aPickUpAfterTheSmsAlreadyArrivedStillProvesTheRelay() = runBlocking {
        val p = FakePrefs()
        assertNull(Relay.onAck(FakeOutbox(), p, "gone", now, ours = true))
        assertEquals(now, p.getLong("netOkAt", 0))
    }

    // ---- Live view ----

    @Test fun aLiveRequestCountsFor90SecondsAndNeverFromTheFarFuture() {
        assertTrue(Live.current(nowS, nowS))
        assertTrue(Live.current(nowS - 90, nowS))
        assertFalse(Live.current(nowS - 91, nowS))
        assertTrue(Live.current(nowS + 60, nowS)) // small clock skew
        assertFalse(Live.current(nowS + 61, nowS))
        assertFalse(Live.current(0, nowS))
    }

    @Test fun onlyAGenuineCurrentRequestFromThePartnerStartsSharing() {
        val (me, sam) = paired()
        val recv = Pairing.load(me)!!.recvKey
        val samKey = Pairing.load(sam)!!.sendKey
        val open = { type: Char, t: Long, key: ByteArray -> Messages.open(recv, Messages.seal(key, type, "n=1", t)) }
        assertEquals(nowS, Live.want(open('W', nowS, samKey), nowS))
        assertEquals(0L, Live.want(open('W', nowS - 300, samKey), nowS)) // an old request replayed
        assertEquals(0L, Live.want(open('C', nowS, samKey), nowS)) // not a request
        assertEquals(0L, Live.want(open('W', nowS, Pairing.load(me)!!.sendKey), nowS)) // my own key: doesn't open
        assertEquals(0L, Live.want(null, nowS))
    }

    @Test fun whetherToShare() {
        val p = FakePrefs()
        assertEquals(Live.Share.YES, Live.share(p, now))
        p.edit().putBoolean("liveDeclined", true).commit()
        assertEquals(Live.Share.STOPPED, Live.share(p, now))
        p.edit().putLong("pauseUntil", now + 3600_000).commit()
        assertEquals(Live.Share.PAUSED, Live.share(p, now)) // a pause means no locations
        p.edit().putString("mySos", "x").putBoolean("mySosDuress", true).commit()
        assertEquals(Live.Share.SILENT, Live.share(p, now)) // hidden duress SOS: share, but no notification, despite pause or Stop
        p.edit().putBoolean("liveShare", false).commit()
        assertEquals(Live.Share.OFF, Live.share(p, now)) // the switch always wins
    }

    @Test fun theViewingNotificationLooksTheSameAfterARealOrADuressCancel() {
        // Audit M8 #2: the partner watches during a shown SOS; the cover (notification) must not change on a duress PIN.
        val real = FakePrefs()
        val duress = FakePrefs()
        listOf(real, duress).forEach { it.edit().putString("mySos", "x").commit() }
        assertEquals(Live.Share.YES, Live.share(real, now, cover = true))
        real.edit().remove("mySos").commit() // real PIN: SOS over
        duress.edit().putBoolean("mySosDuress", true).commit() // duress PIN: SOS hidden
        assertEquals(Live.share(real, now, cover = true), Live.share(duress, now, cover = true))
        assertEquals(Live.Share.YES, Live.share(real, now))
        assertEquals(Live.Share.SILENT, Live.share(duress, now)) // still sharing
        // Stop: the notification goes on both; the hidden SOS keeps sharing.
        listOf(real, duress).forEach { it.edit().putBoolean("liveDeclined", true).commit() }
        assertEquals(Live.share(real, now, cover = true), Live.share(duress, now, cover = true))
        assertEquals(Live.Share.STOPPED, Live.share(real, now))
        assertEquals(Live.Share.SILENT, Live.share(duress, now))
    }

    @Test fun theViewingNoticeIsOffByDefaultAndIdenticalAfterADuressPin() {
        val p = FakePrefs()
        assertFalse(Live.notice(p, Live.share(p, now, cover = true))) // default: nobody holding the phone sees it
        p.edit().putBoolean("liveNotice", true).commit()
        assertTrue(Live.notice(p, Live.share(p, now, cover = true)))
        p.edit().putString("mySos", "x").putBoolean("mySosDuress", true).commit() // a hidden duress SOS
        assertTrue(Live.notice(p, Live.share(p, now, cover = true))) // still shown, exactly as without it
        p.edit().putBoolean("liveDeclined", true).commit()
        assertFalse(Live.notice(p, Live.share(p, now, cover = true)))
    }

    @Test fun aNotSharingMessageNeverShowsAPosition() {
        // Audit M8 #3: Stop, switch off or pause must not hand over a location.
        val (me, sam) = paired()
        val m = Messages.open(Pairing.load(me)!!.recvKey, Messages.seal(Pairing.load(sam)!!.sendKey, 'V', Live.body(CheckIn(50, 28.6, 77.2, 9, nowS), Live.Share.STOPPED), nowS))
        val f = Live.accept(m, 0, nowS)!!
        assertNull(f.checkIn.lat)
        assertEquals(50, f.checkIn.battery)
    }

    @Test fun aShownSosSharesWithTheNotification() {
        val p = FakePrefs()
        p.edit().putString("mySos", "x").commit()
        assertEquals(Live.Share.YES, Live.share(p, now))
    }

    @Test fun theViewerTakesOnlyGenuineNewerLiveFixes() {
        val (me, sam) = paired()
        val recv = Pairing.load(me)!!.recvKey
        val samKey = Pairing.load(sam)!!.sendKey
        val v = { t: Long, s: Live.Share -> Messages.open(recv, Messages.seal(samKey, 'V', Live.body(CheckIn(60, 28.6129, 77.2295, 8, t), s), t)) }
        val f = Live.accept(v(nowS, Live.Share.YES), 0, nowS)!!
        assertEquals(60, f.checkIn.battery)
        assertEquals(28.6129, f.checkIn.lat!!, 1e-6)
        assertEquals(0, f.stopped)
        assertTrue(Live.fresh(f, nowS + 120))
        assertFalse(Live.fresh(f, nowS + 121))
        assertNull(Live.accept(v(nowS, Live.Share.YES), nowS, nowS)) // not newer than the one shown (replay)
        assertNull(Live.accept(v(nowS + 61, Live.Share.YES), 0, nowS)) // from the future
        assertNull(Live.accept(Messages.open(recv, Messages.seal(samKey, 'C', "b=1", nowS)), 0, nowS)) // not a live fix
        val stopped = Live.accept(v(nowS + 5, Live.Share.PAUSED), nowS, nowS + 5)!!
        assertEquals(Live.Share.PAUSED.reason, stopped.stopped)
        assertFalse(Live.fresh(stopped, nowS + 5))
    }

    @Test fun aLiveFixFitsOneSealedMessageAtWorstCase() {
        val worst = Live.body(CheckIn(100, -89.12345, -179.12345, 99_999, 99_999_999_999), Live.Share.PAUSED)
        Messages.seal(ByteArray(32), 'V', worst, 99_999_999_999) // throws if too long
    }
}
