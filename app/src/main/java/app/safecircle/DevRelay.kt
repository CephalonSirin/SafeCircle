package app.safecircle

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.time.ZoneId

/*
 * DEV ONLY: the whole Settings > Testing page and what its buttons do. Delete this file (and the one line that opens
 * TestingPage in SettingsScreen.kt) in the public clone. Nothing real depends on it.
 * "Pretend <name>" acts as that person: messages are sealed with their sending key, which this phone also holds (it's
 * the key it opens their messages with), so the real receive path runs end to end.
 */
object DevRelay {
    private const val TIMEOUT_MS = 15_000L
    private val SAMPLE_CARD = MedCard("O+", "Penicillin", "Asthma", "Inhaler in bag", "Call Mum first", donor = true)

    private fun ready(who: PersonPrefs) = RelayLink.ref(who.id, 'm') != null && RelayLink.connected

    private fun notReady() = RelayLink.error ?: "The relay isn't connected (internet off, or the switch in Settings > Internet and live view)."

    /** A stand-in person: paired with a key made right here, no phone number, so nothing is ever sent to them. */
    fun addPretend(context: Context, name: String = "Test person", circle: String = "family"): String {
        val prefs = context.prefs()
        if (!People.canAdd(prefs)) return "That's the most people for now."
        val p = People.add(prefs, circle)
        val mine = Pairing.ownCode(p, "0000000", prefs.getString("name", null)?.ifBlank { null } ?: "Me")
        val error = Pairing.complete(p, mine, PairCode(newKeyPair().public.encoded, "0000000", name).encode())
        if (error != null) {
            People.forget(p)
            return error.get(context)
        }
        p.edit(commit = true) {
            putString("partnerPhone", "")
            putBoolean("pretend", true) // the only ones "Silent previews" may mute
            putBoolean("pairConfirmed", true)
        }
        RelayLink.start(context)
        return "Added $name to Family. Nothing is ever sent to them. Act as them with the buttons below; remove them in Settings > Circles."
    }

    /** A made-up crowd for looking at long lists, long names and other circles: up to 5 stand-ins, each with a check-in. */
    suspend fun addCrowd(context: Context): String {
        val crowd = listOf(
            "Mum" to "family", "Papa" to "family", "Aarav" to "friends", "Grandma Lakshmibai Deshpande-Kulkarni" to "family", "Sam" to "friends",
        )
        var added = 0
        for ((i, c) in crowd.withIndex()) {
            if (!People.canAdd(context.prefs())) break
            val before = People.confirmed(context.prefs()).map { it.id }.toSet()
            addPretend(context, c.first, c.second)
            val who = People.confirmed(context.prefs()).firstOrNull { it.id !in before } ?: continue
            pretend(context, who, if (i == 0) 'A' else 'C', battery = if (i == 2) 12 else null)
            added++
        }
        return "Added $added made-up people (Family and Friends, one with a very long name, one with low battery). Look at Home, Sharing and Circles; remove them with the button below."
    }

    /** Takes every stand-in off again. */
    suspend fun removeStandIns(context: Context): String {
        val all = People.confirmed(context.prefs()).filter { stand(it) }
        all.forEach { removePerson(context, it, duress = false) }
        return "Removed ${all.size} made-up people."
    }

    /** True for a stand-in from [addPretend] (they have no number). */
    fun stand(p: SharedPreferences) = p.getString("partnerPhone", null).isNullOrEmpty()

    /** The test person: the first stand-in, added now if there is none. Null if nobody more can be added. */
    fun standIn(context: Context): PersonPrefs? {
        val prefs = context.prefs()
        People.confirmed(prefs).firstOrNull { stand(it) }?.let { return it }
        addPretend(context)
        return People.confirmed(prefs).firstOrNull { stand(it) }
    }

    /**
     * A message "from" [who], straight into this phone's receive path (no network): check-in, SOS, safe, shares SOS
     * only, quick message (G), late on a journey in a cab (R). [byText]: as if it came by SMS ("by text" on their row).
     * [battery]: the check-in's battery instead of their last one. [extra]: K fields (M17: "t=60 ", "q=1 "), which also
     * make the K share check-ins. [prec]: the spot as their circle's precision would send it ([Fuzzy]).
     */
    suspend fun pretend(
        context: Context, who: PersonPrefs, type: Char, byText: Boolean = false, battery: Int? = null, extra: String = "", prec: Int = Fuzzy.EXACT,
    ): String {
        val p = Pairing.load(who) ?: return "Not paired."
        val fix = Db.get(context).fixes().latest(1).firstOrNull()
        val battery = battery ?: PartnerStatus.load(who).checkIn?.battery?.takeIf { it >= 20 } ?: 64
        // About 400 m north of this phone, so their pin shows up next to yours.
        val c = if (fix == null) CheckIn(battery) else CheckIn(battery, fix.lat + 0.0036, fix.lon, 20, Messages.now())
        val sos = PartnerStatus.load(who).sos
        val body = when (type) {
            'A' -> "e=1 n=${Places.nameField("Home")} " + c.encode()
            'S' -> SosBody.encode(sos?.takeIf { it.active }?.id ?: Messages.newId(), false, c)
            'M' -> SosBody.encode(sos?.takeIf { it.active }?.id ?: Messages.newId(), false, c, "O+") // an SOS with the short medical line
            'E' -> SosBody.encode(sos?.takeIf { it.active }?.id ?: return "No SOS from them to end.", false, c)
            'K' -> "k=${if (extra.isEmpty()) People.SOS else People.CHECKINS or People.SOS} " + extra + c.encode()
            'G' -> QuickReply.body((1..QuickReply.TEXTS.size).random())
            'R' -> "o=1 y=2 " + c.encode()
            'O' -> "s=" + (context.prefs().getString("mySos", null)?.takeIf { Sos.shown(context.prefs()) }
                ?: return "Only during your own SOS (which really sends). \"SOS timeline preview\" shows it with made-up people.")
            else -> c.encode()
        }
        if (type == 'M') who.edit(commit = true) { putString("partnerMedical", SAMPLE_CARD.encode()) } // what the relay would have brought
        val sealed = Messages.seal(p.recvKey, if (type == 'M') 'S' else type, Fuzzy.apply(prec, type, body))
        val r = Inbox.handle(context, if (byText) "+10000000000" else "relay", sealed, who.id)
        if (type == 'O' && r == Inbound.APPLIED) return "Done. Your SOS screen shows ${People.name(who)} opened it."
        return if (r == Inbound.APPLIED) "Done. Home, History and notifications should show it." else "Not applied: $r"
    }

    /** The emergency card through the real database: write it in their room, read it back, open it, delete it (needs the new rules). */
    suspend fun medicalCheck(who: PersonPrefs): String {
        if (!ready(who)) return notReady()
        val p = Pairing.load(who) ?: return "Not paired."
        val box = RelayLink.ref(who.id, 'e') ?: return notReady()
        val start = System.currentTimeMillis()
        return runCatching {
            withTimeout(TIMEOUT_MS) {
                box.child("x").setValue(RelayLink.node(Messages.seal(p.sendKey, 'I', SAMPLE_CARD.encode(), plain = Medical.PLAIN))).await()
                val d = box.child("x").child("d").get().await().getValue(String::class.java) ?: error("nothing came back")
                val m = Messages.open(p.sendKey, Relay.text(d), Medical.PLAIN) ?: error("it came back but didn't decrypt")
                check(MedCard.decode(m.body) == SAMPLE_CARD) { "it came back different" }
                box.child("x").removeValue().await()
            }
            "Emergency info OK: written, read back, opened and deleted in ${System.currentTimeMillis() - start} ms. The database rules know the new box."
        }.getOrElse { "Emergency info check failed: ${it.message}. If it says permission denied, paste the newest database rules from SPEC.md." }
    }

    /** A made-up picture: a random calm colour with a pale head and shoulders, as a real 96 x 96 JPEG. */
    private fun samplePhoto(): ByteArray {
        val b = android.graphics.Bitmap.createBitmap(Photo.SIZE, Photo.SIZE, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        c.drawColor(android.graphics.Color.HSVToColor(floatArrayOf((0..359).random().toFloat(), 0.35f, 0.75f)))
        val pale = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(200, 255, 255, 255) }
        c.drawCircle(48f, 38f, 18f, pale)
        c.drawOval(14f, 62f, 82f, 120f, pale)
        return java.io.ByteArrayOutputStream().also { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    /**
     * A picture "from" [who]. Connected: put in their box on the server, sealed as their phone would, so it arrives
     * through the real listener and stays after a restart. Offline: the same open, check and decode steps, locally.
     * [remove] = they took it away.
     */
    suspend fun pretendPhoto(context: Context, who: PersonPrefs, remove: Boolean): String {
        val p0 = Pairing.load(who) ?: return "Not paired."
        val box = RelayLink.ref(who.id, 'p', partner = true)?.child("x")
        if (box != null && RelayLink.connected) {
            return runCatching {
                withTimeout(TIMEOUT_MS) {
                    if (remove) box.removeValue().await()
                    else box.setValue(RelayLink.node(Messages.seal(p0.recvKey, 'Q', Photo.body(samplePhoto()), plain = Photo.PLAIN))).await()
                }
                delay(1500) // the listener saves it
                if (remove) "${People.name(who)}'s picture is gone from the server: the ringed initial is back."
                else "Sent through the server. ${People.name(who)}'s row on Home and their map pin show the new picture."
            }.getOrElse { "Couldn't reach the server: ${it.message}" }
        }
        if (remove) {
            Photos.received(context, who.id, null, gone = true)
            return "${People.name(who)}'s picture is gone: the ringed initial is back."
        }
        val p = Pairing.load(who) ?: return "Not paired."
        val m = Messages.open(p.recvKey, Messages.seal(p.recvKey, 'Q', Photo.body(samplePhoto()), plain = Photo.PLAIN), Photo.PLAIN)
        Photos.received(context, who.id, m, gone = false)
        return if (Photos.of(context, who.id).exists()) "Done. ${People.name(who)}'s row on Home and their map pin show the new picture." else "Not applied."
    }

    /** A picture through the real database: write it in their room, read it back, open it, then put ours back (needs the new rules). */
    suspend fun photoCheck(context: Context, who: PersonPrefs): String {
        if (!ready(who)) return notReady()
        val p = Pairing.load(who) ?: return "Not paired."
        val box = RelayLink.ref(who.id, 'p') ?: return notReady()
        val jpeg = samplePhoto()
        val start = System.currentTimeMillis()
        return runCatching {
            withTimeout(TIMEOUT_MS) {
                // Time 0: no phone ever takes it as a newer picture, so it can't replace yours on theirs.
                box.child("x").setValue(RelayLink.node(Messages.seal(p.sendKey, 'Q', Photo.body(jpeg), time = 0, plain = Photo.PLAIN))).await()
                val d = box.child("x").child("d").get().await().getValue(String::class.java) ?: error("nothing came back")
                check(d.length == 8232) { "it came back ${d.length} characters long" }
                val m = Messages.open(p.sendKey, Relay.text(d), Photo.PLAIN) ?: error("it came back but didn't decrypt")
                check(Photo.accept(m, -1, Messages.now()).contentEquals(jpeg)) { "it came back different" }
            }
            "Profile picture OK: written, read back and opened in ${System.currentTimeMillis() - start} ms. The database rules know box p."
        }.getOrElse { "Profile picture check failed: ${it.message}. If it says permission denied, paste the newest database rules from SPEC.md." }
            .also { RelayLink.sendPhoto(context) } // your real picture (or none) goes back in
    }

    /** Makes [who] look silent for just under the missed check-in limit, so the alert comes about a minute later. */
    fun quiet(context: Context, who: PersonPrefs): String {
        val now = System.currentTimeMillis()
        val night = NightWindow.load(who).startOf(now, ZoneId.systemDefault()) != null
        val limit = if (night) Missed.NIGHT_MS else Missed.DAY_MS
        who.edit(commit = true) {
            putLong("partnerHeard", (now - limit + 60_000) / 1000)
            remove("missedFor")
        }
        Watch.schedule(context)
        return "In about a minute: \"No check-in from ${People.name(who)}\". Any message from them clears it."
    }

    /** Write, read back, decrypt, delete. */
    suspend fun roundTrip(who: PersonPrefs): String {
        if (!ready(who)) return notReady()
        val p = Pairing.load(who) ?: return "Not paired."
        val box = RelayLink.ref(who.id, 't') ?: return notReady()
        val id = Messages.newId()
        val start = System.currentTimeMillis()
        return runCatching {
            withTimeout(TIMEOUT_MS) {
                box.child(id).setValue(RelayLink.node(Messages.seal(p.sendKey, 'T', "n=1", id = id))).await()
                val d = box.child(id).child("d").get().await().getValue(String::class.java) ?: error("nothing came back")
                val m = Messages.open(p.sendKey, Relay.text(d)) ?: error("it came back but didn't decrypt")
                check(m.id == id) { "a different message came back" }
                box.child(id).removeValue().await()
            }
            "Relay OK: written, read back, decrypted and deleted in ${System.currentTimeMillis() - start} ms."
        }.getOrElse { "Relay round trip failed: ${it.message}" }
    }

    /** A check-in "from" [who] over the relay, keeping their last battery and location. */
    suspend fun fakeCheckIn(who: PersonPrefs): String {
        if (!ready(who)) return notReady()
        val p = Pairing.load(who) ?: return "Not paired."
        val battery = PartnerStatus.load(who).checkIn?.battery ?: 50
        val id = Messages.newId()
        val box = RelayLink.ref(who.id, 'm', partner = true) ?: return notReady()
        return runCatching {
            withTimeout(TIMEOUT_MS) { box.child(id).setValue(RelayLink.node(Messages.seal(p.recvKey, 'C', "b=$battery", id = id))).await() }
            "Sent. Home and History should show the check-in within a few seconds."
        }.getOrElse { "Couldn't write it: ${it.message}" }
    }

    /** [who] "opens the map": this phone starts sharing with them, and stops by itself 90 s later. */
    suspend fun fakeViewer(who: PersonPrefs): String {
        if (!ready(who)) return notReady()
        val p = Pairing.load(who) ?: return "Not paired."
        val box = RelayLink.ref(who.id, 'w', partner = true) ?: return notReady()
        return runCatching {
            withTimeout(TIMEOUT_MS) { box.child("x").setValue(RelayLink.node(Messages.seal(p.recvKey, 'W', "n=1"))).await() }
            "Sent. With \"Tell me when someone is viewing\" on, the notification appears; sharing ends by itself in about 90 s."
        }.getOrElse { "Couldn't write it: ${it.message}" }
    }

    /**
     * Two minutes of live fixes "from" [who], walking north from this phone's last saved spot, after a trail of
     * their "last 30 minutes" (a walk from the west). Their trail stays on this phone a day (Data > Delete clears it).
     */
    suspend fun fakeLive(context: Context, who: PersonPrefs): String {
        if (!ready(who)) return notReady()
        val p = Pairing.load(who) ?: return "Not paired."
        val fix = Db.get(context).fixes().latest(1).firstOrNull() ?: return "No saved location on this phone yet."
        val box = RelayLink.ref(who.id, 'v', partner = true) ?: return notReady()
        val now = Messages.now()
        val past = (0 until 30).map { i -> TrailPoint("", now - (30 - i) * 60, fix.lat, fix.lon - (30 - i) * 0.0002) }
        val journey = "j=${now + 20 * 60},${Trip.RUNNING},${Spot(fix.lat + 0.01, fix.lon, 150, "Test spot").encode()}" // on their way north
        RelayLink.ref(who.id, 'h', partner = true)?.child("x")
            ?.setValue(RelayLink.node(Messages.seal(p.recvKey, 'Y', Trail.body(past, journey), plain = Messages.TRAIL_PLAIN)))
        RelayLink.scope.launch {
            repeat(24) { i ->
                val c = CheckIn(77, fix.lat + i * 0.0003, fix.lon, 8, Messages.now())
                box.child("x").setValue(RelayLink.node(Messages.seal(p.recvKey, 'V', Live.body(c, Live.Share.YES))))
                delay(Live.FIX_EVERY_MS)
            }
            box.child("x").removeValue()
            RelayLink.ref(who.id, 'h', partner = true)?.child("x")?.removeValue()
        }
        return "Running for 2 minutes. Tap ${People.name(who)} on Home now: a line from the west (their last 30 min), live steps north, and a journey card."
    }
}

/** DEV ONLY: journeys and places without walking anywhere. Each goes through the real rules, with made-up fixes. */
object DevJourney {
    /**
     * Yesterday "from" [who], around this phone's last saved spot: home, a drive, a shop, 40 minutes with nothing saved,
     * a cafe, one wild point and home again, a point a minute with the usual wobble. For the route page.
     */
    suspend fun fakeDay(context: Context, who: PersonPrefs): String {
        val home = here(context) ?: return "No saved location on this phone yet."
        val r = kotlin.random.Random(1)
        val start = java.time.LocalDate.now().minusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond()
        val shop = 0.021 to 0.012
        val cafe = 0.009 to 0.030
        val out = mutableListOf<TrailPoint>()
        fun put(min: Int, y: Double, x: Double) { out += TrailPoint(who.id, start + min * 60, home.lat + y, home.lon + x) }
        fun stay(from: Int, to: Int, at: Pair<Double, Double>) {
            for (m in from until to) put(m, at.first + r.nextDouble(-0.0004, 0.0004), at.second + r.nextDouble(-0.0004, 0.0004))
        }
        // Streets: first along one, then along the other, so the line has corners.
        fun go(from: Int, to: Int, a: Pair<Double, Double>, b: Pair<Double, Double>) {
            for (m in from until to) {
                val f = (m - from + 1.0) / (to - from + 1)
                put(m, a.first + (b.first - a.first) * minOf(1.0, f * 2), a.second + (b.second - a.second) * maxOf(0.0, f * 2 - 1))
            }
        }
        val at = 0.0 to 0.0
        stay(0, 600, at); go(600, 618, at, shop); stay(618, 665, shop) // 10:00 out, 11:05 nothing more for 40 minutes
        go(705, 716, shop, cafe); stay(716, 800, cafe); go(800, 822, cafe, at); stay(822, 1440, at)
        out[300] = out[300].copy(lat = home.lat + 0.0025) // the wild one: must not show
        RelayLink.keepTrail(context, who.id, out)
        return "Added. History > ${People.name(who)} > yesterday: 3 trips, 2 stops, one time with nothing saved."
    }

    private suspend fun here(context: Context) = Db.get(context).fixes().latest(1).firstOrNull()

    /** A journey to a spot 2 km north, then "Are you OK?" as if you'd stood still for 10 minutes. */
    suspend fun stopped(context: Context): String {
        val fix = here(context) ?: return "No saved location on this phone yet."
        val prefs = context.prefs()
        val now = System.currentTimeMillis()
        Journey.start(prefs, now, 60 * 60_000L, Spot(fix.lat + 0.018, fix.lon, Places.DEFAULT_R, "Test spot"))
        prefs.edit(commit = true) {
            putInt("tripStage", Trip.REMINDED)
            putLong("tripReminded", now)
            putInt("tripWhy", Journey.STOPPED)
        }
        Notes.trip(context)
        Watch.schedule(context)
        SyncService.start(context, fromBackground = false)
        return "\"Are you OK?\" is up. Tap I'm OK to carry on, or wait 5 minutes: ${People.who(prefs, "R").get(context)} get a real \"stopped on their journey\" alert."
    }

    /** Two made-up fixes inside the running journey's destination, a minute apart: it ends as an arrival. */
    suspend fun arrived(context: Context): String {
        val d = Journey.dest(context.prefs()) ?: return "Start a journey with a destination first (Home > Journey, or the button above)."
        val now = System.currentTimeMillis()
        val e = Sos.step(context) { p, o, n, c ->
            Journey.onFix(p, o, Fix(time = now - 61_000, lat = d.lat, lon = d.lon, accuracy = 5f), n, c)
            Journey.onFix(p, o, Fix(time = now, lat = d.lat, lon = d.lon, accuracy = 5f), n, c)
        }
        if (e == Journey.Event.ARRIVED) Notes.arrived(context) else return "Not counted as arrived (is the journey still running?)."
        Watch.schedule(context)
        return "Arrived: the journey ended by itself. If people had been told something, they now get a quiet \"is OK\"."
    }

    /** Two made-up fixes that leave (or reach) the first saved place. Sends a real "A" text to circles with place arrivals. */
    suspend fun place(context: Context, arrive: Boolean): String {
        val prefs = context.prefs()
        val p = Places.load(prefs).firstOrNull() ?: return "Save a place first (Settings > Places)."
        prefs.edit(commit = true) { putString("place.${p.id}", if (arrive) "0,-1,0" else "1,-1,0") } // pretend you were on the other side
        val now = System.currentTimeMillis()
        val lat = if (arrive) p.spot.lat else p.spot.lat + (p.spot.radius + 400) / 111_320.0
        val changed = Sos.step(context) { pr, o, n, c ->
            Places.onFix(pr, o, Fix(time = now - 61_000, lat = lat, lon = p.spot.lon, accuracy = 5f), n, c) +
                Places.onFix(pr, o, Fix(time = now, lat = lat, lon = p.spot.lon, accuracy = 5f), n, c)
        }
        val who = People.who(prefs, "A").get(context)
        return if (changed.isEmpty()) "Nothing changed (is SafeCircle paused?)." else "${if (arrive) "Arrived at" else "Left"} ${p.spot.name}: $who told quietly."
    }
}

/** What a test button touches, shown as a pill on its card. */
private enum class Reach(val label: String, val tone: Tone) {
    HERE("Only this phone", Tone.OK),
    LOUD("Only this phone · rings", Tone.ALARM),
    REAL("Sends for real", Tone.WARN),
}

/** One test button: a pill saying what it touches, a title, and one line saying what it does and what to expect. */
@Composable
private fun TestCard(title: String, what: String, reach: Reach, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(
        onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLowest, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StatusPill(reach.label, reach.tone)
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(what, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The real countdown screen with sending switched off: its own timer, nothing armed, nothing queued. */
@Composable
private fun CountdownPreview(prefs: SharedPreferences, close: (String) -> Unit) {
    val total = Sos.countdownMs(prefs)
    val start = remember { System.currentTimeMillis() }
    var now by remember { mutableLongStateOf(start) }
    LaunchedEffect(Unit) {
        while (now - start < total) {
            delay(100)
            now = System.currentTimeMillis()
        }
        close("Preview over at 0 s. In a real SOS it would go out now. Nothing was sent.")
    }
    CountdownView(
        remember { SosPreview.of(prefs) }, total - (now - start), total,
        onCancel = { close("Cancelled. Nothing was sent.") },
        onSendNow = { close("\"Send now\" tapped. In a real SOS it would go out now. Nothing was sent.") },
        note = "Preview. Nothing will be sent.",
    )
}

/** The SOS screen with made-up people and times: every state a person can be in. */
private fun sampleTrail(): List<SosTrail.Row> {
    val t = System.currentTimeMillis() - 4 * 60_000
    return listOf(
        SosTrail.Row("dev1", "Mum", SosTrail.State.OPENED, listOf(
            SosTrail.Line(t, txt(R.string.sos_line_sent_both)), SosTrail.Line(t + 20_000, txt(R.string.sos_line_receipt, "Mum")),
            SosTrail.Line(t + 70_000, txt(R.string.sos_line_opened), strong = true),
        )),
        SosTrail.Row("dev2", "Alex", SosTrail.State.REACHED, listOf(SosTrail.Line(t, txt(R.string.sos_line_sent_net)), SosTrail.Line(t + 5_000, txt(R.string.sos_line_online)))),
        SosTrail.Row("dev3", "Sam", SosTrail.State.SENT, listOf(
            SosTrail.Line(t, txt(R.string.sos_line_sent_text)), SosTrail.Line(0, txt(R.string.sos_line_trying)),
        )),
        SosTrail.Row("dev4", "Kim", SosTrail.State.WAITING, listOf(SosTrail.Line(0, txt(R.string.sos_line_waiting)))),
    )
}

private val TABS = listOf("Someone's SOS", "My SOS", "Check-ins", "People", "Sharing", "Journeys", "History", "Fake call", "First run", "Look", "Internet")

/**
 * Three made-up days of History with [name]: hourly check-ins both ways, a place, an alert you sent today, a
 * cancelled SOS of yours yesterday, and a quiet day before. Only rows on this phone: nothing is sent.
 */
private suspend fun sampleHistory(context: android.content.Context, name: String): String {
    val zone = java.time.ZoneId.systemDefault()
    val today = java.time.LocalDate.now(zone)
    val now = System.currentTimeMillis()
    var n = 0
    val rows = mutableListOf<Entry>()
    fun at(back: Long, h: Int, m: Int) = today.minusDays(back).atTime(h, m).atZone(zone).toInstant().toEpochMilli()
    fun add(back: Long, h: Int, m: Int, out: Boolean, type: String, detail: String = "") { rows += Entry("dev-h-${n++}", at(back, h, m), out, type, detail, name) }
    for (back in 0L..2L) {
        for (h in 7..22) { add(back, h, 0, false, "C", "${90 - h * 2}"); add(back, h, 2, true, "C") }
        add(back, 9, 12, false, "A", "1:Work")
    }
    add(0, 13, 5, true, "Z")
    add(0, 8, 40, false, "R", "0:5:a")
    add(1, 21, 14, true, "S")
    add(1, 21, 14, true, "E")
    add(1, 18, 32, false, "A", "1:Home")
    val dao = Db.get(context).events()
    rows.filter { it.time <= now }.forEach { dao.add(it) }
    return "Added. Open History: today has an alert, yesterday a cancelled SOS, the day before is quiet."
}

/**
 * DEV ONLY: Settings > Testing. Every test button in the app lives here, in tabs by feature. Buttons that act as
 * someone else use the test person (added by itself on first use), never a real person. [onHome] goes to Home.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TestingPage(prefs: SharedPreferences, onHome: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var result by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    val testPerson = remember(tick) { People.confirmed(prefs).firstOrNull { DevRelay.stand(it) } }
    val t = testPerson?.let { People.name(it) } ?: "Test person"
    val run = { job: suspend () -> String ->
        result = "…"
        scope.launch(Dispatchers.IO) {
            result = job()
            tick++
        }
    }
    // As the test person: added the first time it's needed.
    val asTest = { job: suspend (PersonPrefs) -> String ->
        run { DevRelay.standIn(context)?.let { job(it) } ?: "Couldn't add the test person (is the people list full?)." }
    }
    val real = People.who(prefs, "S").get(context)
    var preview by remember { mutableIntStateOf(0) } // 1 countdown, 2 timeline
    if (preview != 0) Dialog({ preview = 0 }, DialogProperties(usePlatformDefaultWidth = false)) {
        if (preview == 1) CountdownPreview(prefs) { result = it; preview = 0 }
        else SosProgress("Started ${clock(System.currentTimeMillis() - 4 * 60_000)} · preview, nothing is sent", 3, sampleTrail(), { preview = 0 }, { preview = 0 }, { preview = 0 })
    }
    Text(
        "Every test button is here. Green pill: only this phone, nothing leaves it. Amber pill: really sends something. " +
            "Buttons that act as someone else use \"$t\", a pretend person added the first time you need one (never a real person). " +
            "While $t exists, your own SOS countdown lists them too; they get nothing.",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TABS.forEachIndexed { i, name ->
            FilterChip(tab == i, {
                tab = i
                result = ""
            }, { Text(name) })
        }
    }
    if (result.isNotEmpty()) Text(result, style = MaterialTheme.typography.bodyLarge)
    when (TABS[tab]) {
        "Someone's SOS" -> {
            var silent by remember { mutableStateOf(prefs.getBoolean("devSilent", false)) }
            TestCard("Silent previews: ${if (silent) "ON" else "off"}", "While on, alerts from made-up people (SOS, late, safe) change Home, the map and History but make no sound, buzz or banner. Real people always ring. Tap to switch.", Reach.HERE) {
                silent = !silent
                prefs.edit(commit = true) { putBoolean("devSilent", silent) }
                if (silent) Siren.stopAll()
                result = if (silent) "Silent previews on." else "Silent previews off."
            }
            TestCard("$t sends an SOS", "Your phone rings like a real SOS, even on Mute (with Work mode on it only buzzes). Opening it stops the sound; \"$t is safe\" ends it.", Reach.LOUD) {
                asTest { DevRelay.pretend(context, it, 'S') }
            }
            TestCard("$t sends an SOS with emergency info", "The same, and their SOS screen shows Directions and a made-up emergency card (O+, penicillin, asthma).", Reach.LOUD) {
                asTest { DevRelay.pretend(context, it, 'M') }
            }
            TestCard("$t is safe", "Ends $t's SOS: the alarm stops and a quiet \"marked themselves safe\" shows.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'E') }
            }
            TestCard("Ring my alarm for 3 seconds", "How someone's SOS will sound at your volume (Settings > Alarms and alerts), or buzz in Work mode.", Reach.LOUD) {
                Siren.preview(context)
                result = "Ringing for 3 seconds."
            }
            TestCard("Work mode for 2 minutes", "Switches Work mode on with a 2-minute timer (replaces the one you have). Then try the 3-second alarm: a buzz now, a ring after.", Reach.HERE) {
                WorkMode.start(prefs, System.currentTimeMillis() + 2 * 60_000)
                Watch.schedule(context)
                result = "Work mode until ${clock(WorkMode.until(prefs))}."
            }
            TestCard("In-call alert in 15 seconds", "Start a call (voicemail will do) and hold the phone to your ear: three beeps and a buzz, as if an SOS arrived during the call.", Reach.HERE) {
                run {
                    delay(15_000)
                    InCallAlert.play(context)
                    "Played the beep and buzz."
                }
            }
        }
        "My SOS" -> {
            TestCard("Preview the SOS countdown", "The real countdown screen with sending switched off: who gets it, what happens, Cancel and Send now. Nothing is armed or sent.", Reach.HERE) {
                preview = 1
            }
            TestCard("SOS timeline preview", "Your SOS screen with made-up people in every state: opened, reached, sent and waiting. Any button closes it.", Reach.HERE) {
                preview = 2
            }
            TestCard("$t opens your SOS", "Only while your own SOS runs: $t's row turns to \"Opened\". Nothing goes to anyone.", Reach.HERE, enabled = Sos.shown(prefs)) {
                asTest { DevRelay.pretend(context, it, 'O') }
            }
            TestCard("Practice SOS", "Sends a practice alert to $real. Their phone rings once and says it's only a test.", Reach.REAL) {
                run { if (Sos.step(context) { p, o, n, c -> Sos.practice(p, o, n, c) }) "Practice alert sent to $real." else "Nobody gets your SOS yet (Settings > Circles)." }
            }
            TestCard(
                "Night watch: pretend I moved",
                "\"Are you OK?\" opens and ${People.who(prefs, "N").get(context)} get a real \"moved from home\" text. Answer with your PIN within 2 minutes or a real SOS goes out.", Reach.REAL,
            ) {
                run {
                    // Skips the distance rule (unit-tested): asks "Are you OK?" and texts, as after a real move.
                    Sos.step(context) { p, o, n, c ->
                        p.edit(commit = true) { putLong("nightAsk", n) }
                        queueText(p, o, 'N', "m=1 " + c.encode(), n)
                    }
                    Notes.ask(context, true)
                    Watch.afterChange(context)
                    "Asked. Answer it now."
                }
            }
            TestCard(
                "Inactivity: pretend 6 hours without movement",
                "Switches Inactivity on and opens \"Are you OK?\" now. Answer with your PIN within 5 minutes or ${People.who(prefs, "Z").get(context)} get a real \"phone has been still\" text. Leaves Inactivity switched on.", Reach.REAL,
            ) {
                run {
                    val now = System.currentTimeMillis()
                    prefs.edit(commit = true) {
                        putBoolean("inactive", true)
                        putLong("inactiveSince", now - Inactive.hours(prefs) * 3600_000L)
                        putLong("inactiveAsk", now)
                    }
                    Notes.inactive(context, true)
                    Watch.afterChange(context)
                    "Asked. Answer it now."
                }
            }
            DevAudio(prefs) // m23a-W: live SOS audio
            DevVideo(prefs) // m23b-V: live SOS video
            DevTurn(run) // M23b: which relay
        }
        "Check-ins" -> {
            DevLocate(run)
            TestCard("Send my check-in now", "Sends a real check-in to ${People.who(prefs, "C").get(context)}. History > Check-ins shows it once it's out.", Reach.REAL) {
                run {
                    CheckIns.send(context)
                    "Check-in queued to ${People.who(prefs, "C").get(context)}."
                }
            }
            TestCard("$t checks in", "$t's row on Home and History update, as after a real check-in.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'C') }
            }
            TestCard("$t goes quiet", "In about a minute: \"No check-in from $t\". \"$t checks in\" clears it.", Reach.HERE) {
                asTest { DevRelay.quiet(context, it) }
            }
            TestCard("$t shares SOS only", "$t's phone \"says\" they only share SOS: no missed check-in alerts about them.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'K') }
            }
            TestCard("Pretend today's texts are used up", "Sets today's count to ${Outbox.QUIET_AT}. For the rest of today only SOS and alerts go by text; check-ins wait for the internet.", Reach.HERE) {
                prefs.edit(commit = true) {
                    putLong("smsDay", java.time.LocalDate.now().toEpochDay())
                    putInt("smsToday", Outbox.QUIET_AT)
                }
                result = "Today's texts set to ${Outbox.QUIET_AT}."
            }
            DevRobust(prefs)
        }
        "People" -> {
            TestCard("Add a made-up crowd", "Up to 5 stand-ins in Family and Friends (one with a very long name, one with 12% battery), to see long lists and other circles. Nothing is sent to anyone.", Reach.HERE) {
                run { DevRelay.addCrowd(context) }
            }
            TestCard("Remove every made-up person", "Takes all stand-ins off Home and Circles. Real people are never touched.", Reach.HERE) {
                run { DevRelay.removeStandIns(context) }
            }
            DevShutdown(t, asTest) // M23a: switching off and back on
            DevDuress(t, asTest) // duress-R: the general duress rule
            TestCard("$t's phone has been still", "A quiet notification \"$t's phone has been still for hours\", a \"Still\" pill on their row and a History line.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'Z') }
            }
            TestCard("$t sends a quick message", "One of the five, picked at random: a quiet notification with I'm OK / Call me, a bold line on $t's row for an hour, and History. Nothing changes their status.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'G') }
            }
            TestCard("$t checks in by text", "Their row says \"by text\" with a speech bubble, as if the internet were down on their side.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'C', byText = true) }
            }
            TestCard("$t checks in online", "Their row says \"online\" with a cloud.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'C') }
            }
            TestCard("$t's battery is at 15%", "A check-in with 15%: the battery icon on their row and page turns amber (no low battery alert, that comes at 10%).", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'C', battery = 15) }
            }
            TestCard("$t arrives at Home", "Their row, page and map pin say \"At Home · 1 min\", with a quiet notification. \"$t checks in\" keeps it; a spot far away ends it.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'A') }
            }
            TestCard("$t is late on a journey in a cab", "A journey alert with the new reason: \"late on their journey · in a cab\" on Home and \"They were in a cab\" in the notification (normal alert sound).", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'R') }
            }
            TestCard("Send $t \"Are you OK?\"", "Through the real quick message path to $t (a pretend person: it's queued and dropped, nothing leaves the phone). Tap twice within 10 s to see the limit.", Reach.HERE) {
                asTest { who ->
                    val limited = System.currentTimeMillis() - who.getLong("replyOutAt", 0) in 0 until QuickReply.EVERY_MS
                    Sos.step(context) { _, o, n, _ -> QuickReply.send(who, o, 1, n) }
                    if (limited) "Not sent: one message every 10 seconds." else "Went through the quick message path. $t has no number, so nothing was queued."
                }
            }
        }
        "Sharing" -> {
            TestCard("$t shares their route with you for 1 hour", "A quiet notification \"$t is sharing their route with you\", and their page says \"Route and live map until\" an hour from now. It ends by itself.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'K', extra = "t=60 ") }
            }
            TestCard("$t sets your circle to Area", "Then checks in with an area spot: a soft dashed circle on the map instead of a pin, \"Somewhere in this area\" on their row and page.", Reach.HERE) {
                asTest {
                    DevRelay.pretend(context, it, 'K', extra = "q=1 ")
                    DevRelay.pretend(context, it, 'C', prec = Fuzzy.AREA)
                }
            }
            TestCard("$t shares a spot only when something's wrong", "Then checks in with no spot: their pin goes and their row says \"Shares a spot only if something's wrong\".", Reach.HERE) {
                asTest {
                    DevRelay.pretend(context, it, 'K', extra = "q=2 ")
                    DevRelay.pretend(context, it, 'C', prec = Fuzzy.WRONG)
                }
            }
            TestCard("$t goes back to exact", "Their next check-in has an exact spot again.", Reach.HERE) {
                asTest {
                    DevRelay.pretend(context, it, 'K', extra = "q=0 ")
                    DevRelay.pretend(context, it, 'C')
                }
            }
            TestCard("Share with $t for 2 minutes", "Your side of a share for a while: Home (You share with), $t's page and Who sees what show it, then it ends by itself. $t is pretend, so nothing is sent.", Reach.HERE) {
                asTest { who ->
                    Sos.step(context) { _, o, n, c -> TempShare.start(who, o, n, n + 2 * 60_000, trip = false, c = c) }
                    Watch.schedule(context)
                    "Sharing with $t until ${clock(System.currentTimeMillis() + 2 * 60_000)}."
                }
            }
            TestCard("Pause sharing with $t for 2 minutes", "The quiet pause, your side: $t's page and Who sees what say \"Paused\", then it ends by itself. Real people would see an ordinary pause.", Reach.HERE) {
                asTest { who ->
                    Sos.step(context) { _, o, n, c -> Quiet.start(who, o, n, n + 2 * 60_000, sos = false, duress = false, c = c) }
                    Watch.schedule(context)
                    "Paused for $t until ${clock(System.currentTimeMillis() + 2 * 60_000)}."
                }
            }
        }
        "Journeys" -> {
            TestCard("Journey due in 1 minute", "Starts a journey with no destination and goes Home to show its card. Then \"Are you OK?\"; if you ignore it 5 minutes, ${People.who(prefs, "R").get(context)} get a real alert.", Reach.REAL) {
                Journey.start(prefs, System.currentTimeMillis(), 60_000, null)
                Watch.schedule(context)
                onHome()
            }
            TestCard("Journey: pretend I stopped", "A journey to a spot 2 km north, then \"Are you OK?\" as if you'd stood still 10 minutes. Ignore it 5 minutes and people are really told.", Reach.REAL) {
                run { DevJourney.stopped(context) }
            }
            TestCard("Journey: pretend I arrived", "Made-up fixes at the running journey's destination: it ends by itself with a quiet \"You've arrived\".", Reach.HERE) {
                run { DevJourney.arrived(context) }
            }
            val place = Places.load(prefs).firstOrNull()?.spot?.name
            TestCard("Pretend I left ${place ?: "a saved place"}", "Made-up fixes leaving your first saved place (Settings > Places). ${People.who(prefs, "A").get(context)} get a real quiet text.", Reach.REAL, enabled = place != null) {
                run { DevJourney.place(context, arrive = false) }
            }
            TestCard("Pretend I arrived at ${place ?: "a saved place"}", "The same, arriving.", Reach.REAL, enabled = place != null) {
                run { DevJourney.place(context, arrive = true) }
            }
            TestCard("$t's day with stops", "Yesterday as a route: home, a shop, 40 minutes with nothing saved, a cafe, home. See History > $t > yesterday > View route; tap a dot, a trip, and a line of the timeline.", Reach.HERE) {
                asTest { DevJourney.fakeDay(context, it) }
            }
            TestCard("$t arrives at Home", "A quiet \"$t arrived at Home\" notification and a History line.", Reach.HERE) {
                asTest { DevRelay.pretend(context, it, 'A') }
            }
        }
        "History" -> {
            TestCard("Fill History with a sample", "Three made-up days with $t: check-ins both ways (folded), a place, an inactivity alert you sent today, your cancelled SOS yesterday, a quiet day before. Nothing is sent.", Reach.HERE) {
                asTest { sampleHistory(context, People.name(it)) }
            }
            TestCard("Remove the sample", "Deletes only the made-up lines; real History stays.", Reach.HERE) {
                run {
                    Db.get(context).events().dropSample()
                    "Sample removed."
                }
            }
        }
        "First run" -> {
            TestCard("Show the feature intros again", "The one-time screens come back: open Settings > Night watch, Start a journey, Settings > Places or someone's live view to see them.", Reach.HERE) {
                Intro.reset(prefs)
                result = "Done. Each intro shows the next time you open that feature."
            }
        }
        "Look" -> {
            val darkNow = LocalDark.current
            TestCard("Switch light and dark", "Flips this app between light and dark (Settings > Appearance can set it back to \"Same as the phone\").", Reach.HERE) {
                val next = if (darkNow) "light" else "dark"
                prefs.edit { putString("mode", next) }
                result = "Now $next."
            }
            TestCard("Switch the accent colour", "Black and white, Indigo and Lotus cycle at once: the Safety hub, the tinted sentences and the pictures follow. Status colours never change.", Reach.HERE) {
                val next = ACCENTS[(ACCENTS.indexOfFirst { it.key == Look.load(prefs).accent.key } + 1) % ACCENTS.size].key
                prefs.edit { putString("accent", next) }
                result = "Warm colour is now $next."
            }
            TestCard("$t at Home, battery 15%", "Shows the M21 person card: an amber battery chip by $t's name, \"At Home · 1 min\" on the row and under their map pin.", Reach.HERE) {
                asTest {
                    DevRelay.pretend(context, it, 'A')
                    DevRelay.pretend(context, it, 'C', battery = 15)
                }
            }
        }
        "Fake call" -> {
            TestCard("Fake call in 10 seconds", "Lock the phone or open another app: it rings like a call from \"${FakeCall.name(context)}\". Answer shows a timer, Decline closes it.", Reach.LOUD) {
                FakeCallLink.start(context, 10)
                result = "Ringing in 10 seconds."
            }
        }
        else -> {
            DeliveryTests(prefs) { result = it }
            TestCard("Relay round trip", "Writes, reads back, decrypts and deletes one message in $t's room on the server. Says how long it took.", Reach.HERE) {
                asTest { DevRelay.roundTrip(it) }
            }
            TestCard("Emergency info round trip", "The same with a made-up emergency card. Also proves the database rules know that box.", Reach.HERE) {
                asTest { DevRelay.medicalCheck(it) }
            }
            TestCard("Profile picture round trip", "Puts a made-up picture in $t's room on the server, reads it back and opens it, then puts your own picture (or none) back. Proves the database rules know box p.", Reach.HERE) {
                asTest { DevRelay.photoCheck(context, it) }
            }
            TestCard("$t sends a profile picture", "A new made-up picture (a different colour each time) arrives from $t: their row on Home and their map pin show it.", Reach.HERE) {
                asTest { DevRelay.pretendPhoto(context, it, remove = false) }
            }
            TestCard("$t removes their picture", "Their picture goes; Home shows their ringed initial again.", Reach.HERE) {
                asTest { DevRelay.pretendPhoto(context, it, remove = true) }
            }
            TestCard("$t checks in over the internet", "A check-in from $t through the server instead of a text.", Reach.HERE) {
                asTest { DevRelay.fakeCheckIn(it) }
            }
            TestCard("$t opens your map", "Your phone shares live with $t for about 90 s, then stops by itself.", Reach.HERE) {
                asTest { DevRelay.fakeViewer(it) }
            }
            TestCard("$t is live for 2 minutes", "Their last 30 minutes as a line, then live steps north and a journey card. Tap $t on Home.", Reach.HERE) {
                asTest { DevRelay.fakeLive(context, it) }
            }
        }
    }
    if (TABS[tab] == "People") DevScreens(context) // overhaul-C: screen timings
    if (testPerson != null) {
        TestCard("Remove $t", "Takes $t off Home and People. Added again the next time a button needs them.", Reach.HERE) {
            run {
                removePerson(context, testPerson, duress = false)
                "$t removed."
            }
        }
    }
}
