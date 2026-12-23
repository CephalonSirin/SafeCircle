package app.safecircle

import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.border
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/*
 * Shutdown protection (M23a). Message type X, body "x=0|1 <check-in>": switching off (0) or back on (1), "w=1"
 * after it = it went off without warning (forced, battery died), then battery and the exact spot like any alert.
 * Switching off: Android's ACTION_SHUTDOWN reaches only a receiver registered by a running app (SyncService holds it)
 * and waits up to 10 s for it, so this phone marks a clean switch-off first, then sends by relay and SMS at once.
 * Back on: after the first unlock (keys are locked before that), the boot count says whether that mark was there.
 * Duress (m23a-duress): a switch turned "off" with the duress PIN only looks off ([looksOn]) and X keeps going; the
 * next hourly check-in to each person who gets alerts is "X d=1 <check-in>" instead, row "H" (a hidden update's look).
 */
object Shutdown {
    const val TYPE = 'X'
    const val BUDGET_MS = 8_000L // of Android's 10 s for every shutdown receiver together
    const val OFF_KEY = "powerOffAlert"
    const val ON_KEY = "powerOnAlert"
    const val NOTE_KEY = "powerDuressNote" // a duress "off" the alert circle hasn't been told about yet
    private const val NOTE_ID = 41

    enum class Off { CLEAN, FORCED, UNKNOWN }

    data class Power(val on: Boolean, val forced: Boolean, val checkIn: CheckIn)

    fun body(on: Boolean, forced: Boolean, c: CheckIn) = "x=${if (on) 1 else 0} " + (if (forced) "w=1 " else "") + c.encode()

    fun parse(body: String): Power? {
        val f = fields(body) ?: return null
        val on = when (f["x"]) {
            "0" -> false
            "1" -> true
            else -> return null
        }
        return Power(on, f["w"] == "1", CheckIn.parse(body) ?: return null)
    }

    /** Who hears about it: everyone whose circle gets alerts, by the same rule as a low battery alert ("X" isn't in [People.kind]). */
    fun to(prefs: SharedPreferences, now: Long) = People.confirmed(prefs).filter { People.gets(it, "B", now) }

    /** Queues X for [to] if the switch for it is on. Always the exact spot (alerts are never fuzzed). */
    suspend fun queue(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, on: Boolean, forced: Boolean = false): Boolean {
        if (!People.main(prefs).getBoolean(if (on) ON_KEY else OFF_KEY, true)) return false
        val b = body(on, forced, c)
        // A switch the duress PIN only made look off leaves no trace here: a real "off" sends nothing.
        val row = if (looksOn(People.main(prefs), if (on) ON_KEY else OFF_KEY)) TYPE.toString() else "J"
        return to(prefs, now).map { queueText(it, outbox, TYPE, b, now, row = row) }.any { it }
    }

    /** A switch as the screens show it: the duress PIN only made it look off ([set]), it still sends. */
    fun looksOn(prefs: SharedPreferences, key: String) = Covert.looksOn(prefs, key, true)

    /** On needs no PIN. Off is behind the PIN: the real one turns it off; the duress one only hides it and tells the alert circle ([checkIn]). */
    fun set(prefs: SharedPreferences, key: String, on: Boolean, duress: Boolean = false) = Covert.set(prefs, key, on, duress, NOTE_KEY)

    /**
     * The hourly check-in while a duress "off" is untold: people who get alerts get "X d=1 <check-in>" in its place as
     * row "H" (same length, rhythm and History line as a check-in), everyone else their check-in. False = not this time.
     * Nobody gets both: the alert circle is told straight away (row "J"), the notice is done and the check-in goes on as
     * usual (false, so [Covert.checkIn] still gets its turn).
     */
    suspend fun checkIn(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn): Boolean {
        if (!prefs.getBoolean(NOTE_KEY, false)) return false
        val alerts = to(prefs, now).map { it.id }.toSet()
        val gets = People.confirmed(prefs).filter { People.gets(it, "C", now) }
        if (gets.none { it.id in alerts }) {
            val told = to(prefs, now).map { queueText(it, outbox, TYPE, "d=1 " + c.encode(), now, row = "J") }.any { it }
            if (told) prefs.edit(commit = true) { remove(NOTE_KEY) } // nobody could be told: it waits for the next check-in
            return false
        }
        var told = false
        var queued = false
        for (p in gets) {
            val x = p.id in alerts && queueText(p, outbox, TYPE, "d=1 " + c.encode(), now, row = "H")
            told = told || x
            queued = (x || queueText(p, outbox, 'C', c.encode(), now)) || queued
        }
        if (told) prefs.edit(commit = true) { remove(NOTE_KEY) }
        return queued
    }

    /** "X d=1": the duress PIN turned their shutdown alerts "off"; they still come. */
    fun duress(m: Message) = m.type == TYPE && fields(m.body)?.get("d") == "1"

    /**
     * Switching off: remember it (with this boot's count) before anything else. False if already marked a moment ago in
     * this boot (a mark the restart used up doesn't count: a second switch-off a minute after the first is its own).
     */
    fun mark(prefs: SharedPreferences, boot: Int, now: Long): Boolean {
        if (prefs.contains("offBoot") && now - prefs.getLong("offAt", 0) in 0 until 60_000) return false
        prefs.edit(commit = true) {
            putInt("offBoot", boot)
            putLong("offAt", now)
        }
        return true
    }

    /**
     * How the last switch-off went, from the boot counts ([boot] now, [alive] = the boot this app last saw, [off] = the
     * boot marked at a clean switch-off, null = none). <= 0 = Android doesn't say; then only the mark counts.
     * UNKNOWN (this app wasn't running last time) never claims "without warning".
     */
    fun lastOff(boot: Int, alive: Int, off: Int?) = when {
        off != null && (boot <= 0 || off == boot - 1) -> Off.CLEAN
        boot > 0 && alive == boot - 1 -> Off.FORCED
        else -> Off.UNKNOWN
    }

    /** At boot: the verdict, once per boot (null = this boot was seen already), and the mark is used up. */
    fun afterBoot(prefs: SharedPreferences, boot: Int): Off? {
        val alive = prefs.getInt("aliveBoot", -1)
        if (boot > 0 && alive == boot) return null
        val off = if (prefs.contains("offBoot")) prefs.getInt("offBoot", 0) else null
        prefs.edit(commit = true) {
            putInt("aliveBoot", boot)
            remove("offBoot")
        }
        return lastOff(boot, alive, off)
    }

    /** The service runs for the first time without a boot (just installed): this boot counts as seen. */
    fun started(prefs: SharedPreferences, boot: Int) {
        if (!prefs.contains("aliveBoot")) prefs.edit(commit = true) { putInt("aliveBoot", boot) }
    }

    // ---- Android glue ----

    fun bootCount(context: Context) = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(0)

    /**
     * ACTION_SHUTDOWN: the mark, then X with the last saved fix (no time to wait for GPS) to everyone who gets alerts.
     * Not through [Sos.step] (its lock may be busy) or [Sms.flush] (one at a time): straight to the relay and SMS.
     */
    suspend fun off(context: Context) {
        val prefs = context.prefs()
        val now = System.currentTimeMillis()
        if (!mark(prefs, bootCount(context), now)) return
        val dao = Db.get(context).outbox()
        if (!queue(prefs, dao, now, context.checkInNow(), on = false)) return
        rush(context, dao.all().filter { (it.type == TYPE.toString() || it.type == "J") && it.created == now })
    }

    /**
     * [rows] by relay and SMS in parallel, for at most [BUDGET_MS]. Returns how many reached the server. What didn't get
     * out stays in the outbox and goes after the restart (the receiver then shows the time it happened).
     */
    suspend fun rush(context: Context, rows: List<Outgoing>): Int {
        val relayed = AtomicInteger()
        withTimeoutOrNull(BUDGET_MS) {
            coroutineScope {
                launch { runCatching { texts(context, rows.map { it.id }.toSet()) } }
                rows.forEach { o ->
                    if (!RelayLink.connected) return@forEach // offline: Firebase would only queue it, the 8 s go to SMS
                    val box = RelayLink.ref(o.person, 'm') ?: return@forEach
                    launch { runCatching { box.child(o.id).setValue(RelayLink.node(o.text)).await() }.onSuccess { relayed.incrementAndGet() } }
                }
            }
        }
        return relayed.get()
    }

    /** The SMS side: [Outbox.flush]'s rules and limits, for these rows only. */
    private suspend fun texts(context: Context, ids: Set<String>) {
        val dao = Db.get(context).outbox()
        val only = object : OutboxDao by dao {
            override suspend fun all() = dao.all().filter { it.id in ids }
        }
        val prefs = context.prefs()
        val day = java.time.LocalDate.now().toEpochDay()
        Outbox.flush(only, System.currentTimeMillis(), prefs, connected = false, textsToday = Outbox.textsToday(prefs, day)) { o ->
            Outbox.countText(prefs, day)
            Sms.hand(context, o)
        }
    }

    /** BOOT_COMPLETED (after the first unlock), with [afterBoot]'s verdict: X "back on", with a fresh fix if one comes quickly. */
    suspend fun backOn(context: Context, off: Off) {
        if (!context.prefs().getBoolean("onboarded", false)) return
        Locate.freshen(context)
        Sos.step(context) { p, o, n, c -> queue(p, o, n, c, on = true, forced = off == Off.FORCED) }
    }

    /**
     * Receiver side: [p]'s phone is switching off (tap: directions to where it was) or back on. Same notification, so
     * "back on" replaces "switching off". A message older than the newest news from them (sent late after the restart)
     * only goes to History. During their SOS it rings like the SOS.
     */
    fun received(context: Context, p: PersonPrefs, m: Message, before: PartnerStatus) {
        val name = People.name(p)
        if (duress(m)) { // m23a-duress: rings like the other duress notices
            val text = context.getString(R.string.protect_duress_text)
            Alerts.post(
                context, People.note(p, NOTE_ID),
                NotificationCompat.Builder(context, Alerts.sosChannel(context.prefs())).setSmallIcon(R.drawable.ic_sos)
                    .setContentTitle(context.getString(R.string.protect_duress, name)).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE).setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
                    .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                    .build(),
            )
            return
        }
        val w = parse(m.body) ?: return
        if (m.time < before.heard) return
        val c = w.checkIn
        val title = context.getString(if (w.on) R.string.power_on_title else R.string.power_off_title, name)
        val text = when {
            w.on -> context.getString(if (w.forced) R.string.power_on_forced else R.string.power_on_text, c.battery)
            else -> context.getString(if (c.lat != null) R.string.power_off_text else R.string.power_off_text_nospot, c.battery, clock(m.time * 1000))
        }
        val prefs = context.prefs()
        val channel = when {
            PartnerStatus.load(p).sos?.active == true -> Alerts.sosChannel(prefs)
            w.on && !w.forced -> Alerts.NORMAL
            prefs.getBoolean("partnerLoud", false) -> Alerts.ALARM
            else -> Alerts.PARTNER
        }
        val id = People.note(p, NOTE_ID)
        val open = if (!w.on && c.lat != null && c.lon != null) {
            Intent(Intent.ACTION_VIEW, Uri.parse(Emergency.directions(c.lat, c.lon)))
        } else {
            Intent(context, MainActivity::class.java)
        }
        Alerts.post(
            context, id,
            NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_sos).setContentTitle(title)
                .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE).setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(context, id, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .build(),
        )
    }

    fun samsung() = Build.MANUFACTURER.equals("samsung", ignoreCase = true) // lang-ok: a maker name

    /** No public link to Samsung's page: the lock screen settings, else security, else Settings. Never crashes. */
    fun openSettings(context: Context) {
        listOf("android.settings.LOCK_SCREEN_SETTINGS", Settings.ACTION_SECURITY_SETTINGS, Settings.ACTION_SETTINGS) // lang-ok: intent actions
            .firstOrNull { runCatching { context.startActivity(Intent(it)) }.isSuccess }
    }
}

/** Settings > Safety > Protect your phone (M23a). Best effort, said as such. Turning a switch off needs the PIN (m23a-duress). */
@Composable
fun ProtectSettings(prefs: SharedPreferences, back: () -> Unit) {
    val context = LocalContext.current
    var off by remember { mutableStateOf(Shutdown.looksOn(prefs, Shutdown.OFF_KEY)) }
    var on by remember { mutableStateOf(Shutdown.looksOn(prefs, Shutdown.ON_KEY)) }
    var asking by remember { mutableStateOf<String?>(null) } // the switch the PIN prompt is for
    asking?.let { key ->
        BackHandler { asking = null }
        PinEntry(prefs, onBack = { asking = null }, title = stringResource(R.string.protect_pin), red = false) { duress ->
            Shutdown.set(prefs, key, false, duress)
            if (key == Shutdown.OFF_KEY) off = false else on = false
            asking = null
        }
        return
    }
    val flip = { key: String, to: Boolean ->
        if (to) {
            Shutdown.set(prefs, key, true)
            if (key == Shutdown.OFF_KEY) off = true else on = true
        } else {
            asking = key
        }
    }
    Page(stringResource(R.string.sec_protect), back) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ProtectBody(context, off, on, flip)
        }
    }
}

@Composable
private fun ProtectBody(context: Context, off: Boolean, on: Boolean, flip: (String, Boolean) -> Unit) {
    PageIntro(stringResource(R.string.protect_intro), how = listOf(stringResource(R.string.protect_off_text), stringResource(R.string.protect_on_text), stringResource(R.string.protect_limit)))
    Block {
        BlockRow(
            LineIcons.power, stringResource(R.string.protect_off_title), stringResource(R.string.protect_off_text),
            trailing = { AccentSwitch(off, { flip(Shutdown.OFF_KEY, it) }) },
        )
        BlockDivider()
        BlockRow(
            LineIcons.bell, stringResource(R.string.protect_on_title), stringResource(R.string.protect_on_text),
            trailing = { AccentSwitch(on, { flip(Shutdown.ON_KEY, it) }) },
        )
    }
    Hint(stringResource(R.string.protect_limit))
    if (!Shutdown.samsung()) return
    var steps by remember { mutableStateOf(false) }
    Block {
        BlockRow(LineIcons.lock, stringResource(R.string.protect_extra_title), stringResource(R.string.protect_samsung_title))
        Text(stringResource(R.string.protect_samsung_text), Modifier.padding(horizontal = 14.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            Modifier.fillMaxWidth().padding(14.dp).border(androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), CircleShape)
                .clip(CircleShape).clickable(role = Role.Button) { steps = !steps }.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(if (steps) R.string.protect_hide_steps else R.string.protect_show_steps), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Icon(if (steps) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, null)
        }
        if (steps) {
            Column(Modifier.padding(horizontal = 14.dp).padding(bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Steps(listOf(stringResource(R.string.protect_step_1), stringResource(R.string.protect_step_2), stringResource(R.string.protect_step_3)))
                Hint(stringResource(R.string.protect_samsung_limit))
            }
        }
        MainButton(stringResource(R.string.protect_open), { Shutdown.openSettings(context) }, Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp))
    }
}
