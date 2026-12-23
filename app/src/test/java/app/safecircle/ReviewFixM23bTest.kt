package app.safecircle

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** The M23b security audit and code review fixes (2026-12-10). */
class ReviewFixM23bTest {
    private val zone: ZoneId = ZoneId.of("Asia/Kolkata")
    private fun at(h: Int, m: Int = 0) = ZonedDateTime.of(2026, 12, 10, h, m, 0, 0, zone).toInstant().toEpochMilli()
    private val same = { a: String, b: String -> a.takeLast(10) == b.takeLast(10) }
    private fun c(t: Long) = CheckIn(80, 28.61394, 77.20902, 12, t / 1000 - 30)
    private fun sam(me: FakePrefs) = People.confirmed(me).single()

    /** Every row [Outbox.flush] hands over now, as (row label, via). */
    private fun flush(o: FakeOutbox, me: FakePrefs, t: Long) =
        mutableListOf<Pair<String, Int>>().also { out -> runBlocking { Outbox.flush(o, t, me) { out += it.type to it.via } } }

    /** Sam's phone sends [type] to mine; returns my History rows. */
    private fun fromSam(me: FakePrefs, samPhone: FakePrefs, type: Char, body: String, t: Long): FakeEntries {
        val events = FakeEntries()
        val text = Messages.seal(Pairing.load(People.confirmed(samPhone).single())!!.sendKey, type, body, t / 1000)
        assertEquals(Inbound.APPLIED, runBlocking { Inbox.process(me, FakeSeen(), "+919000000200", text, t / 1000, events, same) })
        return events
    }

    // 1. Screens that say who gets the SOS read the circle as it is shown.
    @Test fun aCircleWhoseSosLooksTakenAwayShowsNobodyGetsIt() {
        val (me, _) = paired()
        People.setShare(me, "partner", People.CHECKINS or People.ALERTS or People.LIVE, keep = true) // the duress PIN
        assertTrue(People.gets(sam(me), "S")) // really still gets it
        assertFalse(People.gets(sam(me), "S", cover = true))
        assertFalse(People.anySos(me))
        assertEquals(txt(R.string.nobody), People.who(me, "S"))
    }

    // 2. Missed check-in alerts that only look off never alert on this phone.
    @Test fun missedAlertsThatLookOffNeverAlert() {
        val t = at(10)
        for (duress in listOf(false, true)) {
            val (me, samPhone) = paired()
            fromSam(me, samPhone, 'C', c(t).encode(), t)
            if (duress) Covert.set(me, "missedAlerts", false, duress = true)
            val missed = mutableListOf<PersonPrefs>()
            runBlocking { Watch.due(me, FakeOutbox(), t + 5 * 3600_000L, c(t), zone, missed) }
            assertEquals(!duress, missed.isNotEmpty())
        }
    }

    // 3 + 5. A secret alert: its own row "J", urgent, never in History, never a visible text.
    @Test fun aSecretAlertIsUrgentUnloggedAndNeverAVisibleText() {
        val (me, _) = paired()
        val o = FakeOutbox()
        val t = at(12)
        assertTrue(runBlocking { Covert.secretly(me, o, 'N', "m=1 " + c(t).encode(), t) })
        assertEquals(listOf("J"), runBlocking { o.all().map { it.type } })
        assertTrue(Outbox.urgent("J"))
        assertEquals(People.kind("H"), People.kind("J"))
        assertFalse(Covert.logs(me, sam(me), "J", t))
        // Hidden texts off for Sam: nothing goes by SMS (the internet copy only).
        sam(me).edit().putBoolean("hideTexts", false).commit()
        assertTrue(flush(o, me, t).isEmpty())
        // Hidden texts on: a hidden data text, and once handed over it is never retried as a normal text.
        sam(me).edit().putBoolean("hideTexts", true).commit()
        assertEquals(listOf("J" to Outbox.DATA), flush(o, me, t))
        val id = runBlocking { o.all().single().id }
        runBlocking { Outbox.onResult(o, id, true, t, data = true) }
        assertTrue(flush(o, me, t + 10 * 60_000L).isEmpty())
        assertEquals(Outbox.DATA, runBlocking { o.all().single().via })
    }

    @Test fun nothingToAHiddenPersonGoesAsAVisibleTextExceptTheRemovalText() {
        val (me, _) = paired()
        val t = at(13)
        val o = FakeOutbox()
        sam(me).edit().putBoolean(Covert.GONE_KEY, true).putBoolean("hideTexts", false).commit()
        runBlocking { queueText(sam(me), o, 'C', c(t).encode(), t) }
        assertTrue(flush(o, me, t + 3 * 60_000L).isEmpty())
        // The duress removal's own text looks like a real removal's: a normal text.
        val u = FakeOutbox()
        runBlocking { Sos.startHidden(sam(me), u, t, c(t), "U", Outbox.TEXT) }
        assertEquals(listOf("U" to Outbox.TEXT), flush(u, me, t))
    }

    @Test fun aDuressPausesCheckInsNeverGoAsVisibleTexts() {
        val (me, _) = paired()
        val t = at(14)
        runBlocking { Pause.start(me, FakeOutbox(), t, t + 3 * 3600_000L, true, c(t)) }
        val o = FakeOutbox()
        sam(me).edit().putBoolean("hideTexts", false).commit()
        assertTrue(runBlocking { CheckIns.queue(me, o, t + 60_000L, c(t)) })
        assertTrue(flush(o, me, t + 5 * 60_000L).isEmpty())
    }

    // 6. Someone removed with the duress PIN: their SOS still shows; their routine news doesn't.
    @Test fun aHiddenPersonsSosStillShowsInHistory() {
        val (me, samPhone) = paired()
        sam(me).edit().putBoolean(Covert.GONE_KEY, true).commit()
        val t = at(15)
        assertTrue(fromSam(me, samPhone, 'C', c(t).encode(), t).rows.isEmpty())
        val so = FakeOutbox()
        runBlocking { Sos.start(samPhone, so, t + 60_000L, c(t)) }
        val events = FakeEntries()
        runBlocking { so.all() }.forEach { row ->
            assertEquals(Inbound.APPLIED, runBlocking { Inbox.process(me, FakeSeen(), "+919000000200", row.text, (t + 60_000L) / 1000, events, same) })
        }
        assertEquals(listOf("S"), events.rows.values.map { it.type })
        assertTrue(PartnerStatus.load(sam(me)).sos!!.active)
    }

    // 7. The real PIN's "Show what the duress PIN hid".
    @Test fun revealTakesAwayEveryPretend() {
        val (me, _) = paired()
        for (k in Covert.SWITCHES) Covert.set(me, k, false, duress = true)
        People.setShare(me, "partner", People.SOS, keep = true)
        People.move(sam(me), "family", keep = true)
        sam(me).edit().putBoolean(Covert.GONE_KEY, true).commit()
        Covert.reveal(me)
        assertTrue(Covert.SWITCHES.all { !Covert.hidden(me, it) })
        assertEquals(1, Covert.shown(me).size)
        assertEquals(People.circle(sam(me)).share, People.circle(sam(me), cover = true).share)
        assertEquals("partner", People.circle(sam(me), cover = true).id)
        assertFalse(me.getBoolean(Covert.NOTE_KEY, false))
    }

    // 8. A notice with nobody getting check-ins is still told, and neither notice starves the other.
    @Test fun noticesReachPeopleWhoDontGetCheckIns() {
        val (me, _) = paired()
        People.setShare(me, "partner", People.SOS or People.ALERTS)
        Shutdown.set(me, Shutdown.OFF_KEY, false, duress = true)
        Covert.set(me, "relay", false, duress = true)
        val o = FakeOutbox()
        val t = at(16)
        runBlocking { CheckIns.queue(me, o, t, c(t)) }
        assertEquals(listOf("J", "J"), runBlocking { o.all().map { it.type } })
        assertFalse(me.getBoolean(Shutdown.NOTE_KEY, false))
        assertFalse(me.getBoolean(Covert.NOTE_KEY, false))
    }

    // 9. Video signals apply in the order they were sent.
    @Test fun anOlderVideoSignalIsIgnored() {
        assertTrue(LiveAudio.newer(null, 5, "a"))
        val last = 10L to "m"
        assertTrue(LiveAudio.newer(last, 11, "a"))
        assertTrue(LiveAudio.newer(last, 10, "n"))
        assertFalse(LiveAudio.newer(last, 10, "m"))
        assertFalse(LiveAudio.newer(last, 9, "z"))
    }

    // 12. The Worker: a time budget, a cancelled caller stays cancelled, Metered added as a second relay.
    @Test fun turnFetchHasABudgetAndNeverSwallowsCancellation() = runBlocking {
        val url = "https://example.workers.dev"
        val t = 20_000_000_000_000L
        val started = System.nanoTime()
        assertEquals(Turn.fallback().second, Turn.ice(t, url) { delay(20_000); null }.second)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 6_000)
        var asked = 0
        assertEquals(Turn.fallback().second, Turn.ice(t + 60_000L, url) { asked++; null }.second) // a failure is remembered
        assertEquals(0, asked)
        var after = false
        val job = launch { Turn.ice(30_000_000_000_000L, url) { delay(20_000); null }; after = true }
        delay(200)
        job.cancel()
        job.join()
        assertFalse(after)
        val good = """{"iceServers":[{"urls":["stun:x:3478","turn:x:3478"],"username":"u","credential":"c"}],"ttl":7200}"""
        val (ice, src) = Turn.ice(1_000_000_000_000L, url) { good } // before TurnTest's times: its cache check stays its own
        assertEquals(Turn.Source.CLOUDFLARE, src)
        val more = Turn.fallback()
        if (more.second == Turn.Source.METERED) assertEquals(more.first.map { it.urls }, ice.takeLast(more.first.size).map { it.urls })
    }
}
