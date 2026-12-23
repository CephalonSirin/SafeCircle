package app.safecircle

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.max
import kotlin.math.sqrt

// ---- Rules (Android-free, unit-tested) ----

/*
 * SOS texts, all sealed like check-ins (same length, so nobody can tell them apart):
 *   S  SOS update     "s=<sosId> [d=1] <check-in>"   d=1: sent after a duress cancel
 *   E  "I'm safe"     "s=<sosId> [d=1] <check-in>"   names the SOS it ends; d=1 means the duress PIN was used
 *   T  practice alert "<check-in>"
 *   O  opened         "s=<sosId>"   the helper opened that SOS on their phone (M14; internet only, never a text)
 */
object SosBody {
    private const val HEADER = 22 // "S <id> <time> ": the time is 10 digits until 2286

    /** [blood] ("m=O+", from the Emergency info page) only if it still fits the 88 bytes: it must never make an SOS unsendable. */
    fun encode(sosId: String, duress: Boolean, c: CheckIn, blood: String? = null): String {
        val base = "s=$sosId " + (if (duress) "d=1 " else "") + c.encode()
        val with = if (blood != null && Medical.validBlood(blood)) "$base m=$blood" else base
        return if (HEADER + with.length <= Messages.PLAIN) with else base
    }
}

/**
 * What the countdown says will happen (M14), from real settings: who gets the SOS and a short checklist. It never
 * reads the SOS state, so it looks the same whether or not a hidden duress SOS is running.
 */
class SosPreview(val people: List<PersonPrefs>, val lines: List<Txt>) {
    companion object {
        val REPEATS = txt(R.string.sos_preview_repeats)

        fun of(prefs: SharedPreferences): SosPreview {
            val m = People.main(prefs)
            // As this phone shows it: a pause or a stopped share under the duress PIN reads like the real one (M17).
            val to = Covert.shown(m).filter { People.gets(it, "S", cover = true) } // duress-R: as shown
            val net = Covert.looksOn(m, "relay", true)
            val live = if (net && Covert.looksOn(m, "liveShare", true)) to.filter { People.share(it, cover = true) and People.LIVE != 0 } else emptyList()
            val who: Any = when (to.size) {
                0 -> txt(R.string.nobody)
                1 -> People.name(to[0])
                2 -> txt(R.string.sos_preview_both)
                else -> txt(R.string.sos_preview_all, to.size)
            }
            return SosPreview(
                to,
                listOfNotNull(
                    txt(if (net) R.string.sos_preview_text_net else R.string.sos_preview_text, who),
                    when {
                        live.isEmpty() -> null
                        live.size == to.size && to.size > 1 -> txt(R.string.sos_preview_live_all)
                        else -> txt(R.string.sos_preview_live, People.names(live))
                    },
                    txt(R.string.sos_preview_medical).takeIf { Covert.looksOn(m, "medShare", true) && Medical.body(m) != null },
                    REPEATS,
                ),
            )
        }
    }
}

/** One person's part in your running SOS, unix ms, 0 = not yet. */
data class Delivery(val text: Long = 0, val net: Long = 0, val receipt: Long = 0, val online: Long = 0, val opened: Long = 0)

/**
 * Your running SOS, person by person (M14): when it left by text and by internet, when it reached their phone (a
 * hidden text's delivery receipt, or picked up from the relay) and when they opened it. The first time wins.
 * Prefs "mySosTrail" = "<sosId>;<person>,<text>,<net>,<receipt>,<online>,<opened>;...". Only a visible SOS records
 * anything: a hidden duress one has no screen, so it keeps no trail either.
 */
object SosTrail {
    enum class Event { TEXT, NET, RECEIPT, ONLINE, OPENED }
    enum class State(val word: Int) { WAITING(R.string.sos_state_waiting), SENT(R.string.sos_state_sent), REACHED(R.string.sos_state_reached), OPENED(R.string.sos_state_opened) }
    class Line(val time: Long, val text: Txt, val strong: Boolean = false) // time 0: no time to show
    class Row(val person: String, val name: String, val state: State, val lines: List<Line>)

    fun decode(s: String?, sosId: String): Map<String, Delivery> {
        val parts = s?.split(';') ?: return emptyMap()
        if (parts.first() != sosId) return emptyMap()
        return parts.drop(1).mapNotNull { e ->
            val f = e.split(',')
            if (f.size != 6) null else f[0] to f.drop(1).map { it.toLongOrNull()?.coerceAtLeast(0) ?: 0 }.let { Delivery(it[0], it[1], it[2], it[3], it[4]) }
        }.toMap()
    }

    fun encode(sosId: String, all: Map<String, Delivery>) =
        (listOf(sosId) + all.map { (p, d) -> "$p,${d.text},${d.net},${d.receipt},${d.online},${d.opened}" }).joinToString(";")

    fun load(prefs: SharedPreferences) = prefs.getString("mySos", null)?.let { decode(prefs.getString("mySosTrail", null), it) }.orEmpty()

    /** Records [e] for [person] at [at], if a visible SOS is running. */
    @Synchronized
    fun mark(prefs: SharedPreferences, person: String, e: Event, at: Long) {
        val m = People.main(prefs)
        if (!Sos.shown(m)) return
        val id = m.getString("mySos", null) ?: return
        val all = decode(m.getString("mySosTrail", null), id)
        val d = all[person] ?: Delivery()
        fun first(old: Long) = if (old == 0L) at else old
        val n = when (e) {
            Event.TEXT -> d.copy(text = first(d.text))
            Event.NET -> d.copy(net = first(d.net))
            Event.RECEIPT -> d.copy(receipt = first(d.receipt))
            Event.ONLINE -> d.copy(online = first(d.online))
            Event.OPENED -> d.copy(opened = first(d.opened))
        }
        if (n != d) m.edit { putString("mySosTrail", encode(id, all + (person to n))) } // apply: often on the main thread
    }

    /** Start and end of an SOS. Under the same monitor as [mark], so a mark already under way can't put it back. */
    @Synchronized
    fun clear(prefs: SharedPreferences) = People.main(prefs).edit(commit = true) {
        remove("mySosTrail")
        remove("mySosCount")
    }

    /**
     * An outbox row got somewhere. It counts only if the update inside it names the running SOS: read from the sealed
     * text itself (this phone sealed it), never from times, which a clock change can swap. A removed person has no key
     * any more, so their late receipts count for nothing.
     */
    fun note(prefs: SharedPreferences, row: Outgoing, e: Event, at: Long) {
        if (row.type != "S") return
        val m = People.main(prefs)
        val key = Pairing.load(People.get(m, row.person))?.sendKey ?: return
        val sos = Messages.open(key, row.text)?.let { fields(it.body)?.get("s") } ?: return
        if (sos == m.getString("mySos", null)) mark(m, row.person, e, at)
    }

    /** [person] opened the SOS this "O" names (relay only, from M14 apps). [at]: when it got here, by this phone's clock. */
    fun opened(prefs: SharedPreferences, person: String, m: Message, at: Long) {
        if (m.type == 'O' && fields(m.body)?.get("s") == People.main(prefs).getString("mySos", null)) mark(prefs, person, Event.OPENED, at)
    }

    /** What the SOS screen shows for each of [people]. */
    fun view(people: List<PersonPrefs>, trail: Map<String, Delivery>) = people.map { p ->
        val name = People.name(p)
        val d = trail[p.id] ?: Delivery()
        val lines = mutableListOf<Line>()
        val sent = listOf(d.text, d.net).filter { it > 0 }.minOrNull()
        if (sent != null) lines += Line(sent, txt(if (d.text > 0 && d.net > 0) R.string.sos_line_sent_both else if (d.text > 0) R.string.sos_line_sent_text else R.string.sos_line_sent_net))
        val reached = when {
            d.receipt > 0 && (d.online == 0L || d.receipt <= d.online) -> Line(d.receipt, txt(R.string.sos_line_receipt, name))
            d.online > 0 -> Line(d.online, txt(R.string.sos_line_online))
            else -> null
        }
        if (reached != null) lines += reached
        if (d.opened > 0) lines += Line(d.opened, txt(R.string.sos_line_opened), strong = true)
        if (reached == null && d.opened == 0L) {
            lines += Line(0, txt(if (sent == null) R.string.sos_line_waiting else R.string.sos_line_trying))
        }
        val state = when {
            d.opened > 0 -> State.OPENED
            reached != null -> State.REACHED
            sent != null -> State.SENT
            else -> State.WAITING
        }
        Row(p.id, name, state, lines)
    }
}

/**
 * The partner's newest SOS as this phone knows it. An "I'm safe" only ends the SOS it names, so a replayed old one
 * can't end a newer SOS. A duress "I'm safe" keeps it active. A real end is final for that SOS.
 */
data class PartnerSos(val id: String, val time: Long, val active: Boolean, val duress: Boolean, val blood: String = "") {
    fun encode() = "$id,$time,$active,$duress" + if (blood.isEmpty()) "" else ",$blood"

    companion object {
        private val ID = Regex("[A-Za-z0-9_-]{8}")

        fun decode(s: String): PartnerSos? {
            val p = s.split(',')
            if (p.size !in 4..5) return null
            return PartnerSos(p[0], p[1].toLongOrNull() ?: return null, p[2].toBoolean(), p[3].toBoolean(), p.getOrNull(4)?.takeIf(Medical::validBlood) ?: "")
        }

        /** The helper's phone tells the sender it opened this SOS. Never for a duress one: that has no screen to show it on. */
        fun sendsOpened(s: PartnerSos?) = s != null && s.active && !s.duress

        fun apply(cur: PartnerSos?, m: Message): PartnerSos? {
            if (m.type != 'S' && m.type != 'E') return cur
            val f = fields(m.body) ?: return cur
            val id = f["s"]?.takeIf { ID.matches(it) } ?: return cur
            val duress = f["d"] == "1"
            val blood = if (m.type == 'S') f["m"]?.takeIf(Medical::validBlood) else null // the SOS text's short medical line
            if (cur == null || cur.id != id) {
                if (cur != null && m.time <= cur.time) return cur // a late text from an older SOS
                // An "I'm safe" can overtake its SOS on the way; a duress one still means trouble.
                return PartnerSos(id, m.time, active = m.type == 'S' || duress, duress = duress, blood = blood ?: "")
            }
            if (!cur.active) return cur // really ended: nothing reopens it
            val t = max(cur.time, m.time)
            return if (m.type == 'E' && !duress) cur.copy(time = t, active = false) else cur.copy(time = t, duress = cur.duress || duress, blood = blood ?: cur.blood)
        }
    }
}

/**
 * Hard, fast shaking for about 2 s: [peaks] upward crossings of [thresholdG] within [windowMs] (one shake back and
 * forth gives two). Running (~3 steps/s) and road bumps give too few, too slow peaks.
 * ponytail: 3 g / 10 in 2.5 s replaced 2.7 g / 6 in 2 s (set off by bumpy rides); tune here if it's still too easy or too hard.
 */
class ShakeDetector(
    private val thresholdG: Float = 3f,
    private val peaks: Int = 10,
    private val windowMs: Long = 2500,
    private val onShake: () -> Unit,
) {
    private val times = ArrayDeque<Long>()
    private var above = false

    fun sample(x: Float, y: Float, z: Float, timeMs: Long) {
        val now = sqrt(x * x + y * y + z * z) >= thresholdG * 9.81f
        val crossed = now && !above
        above = now
        if (!crossed) return
        times.addLast(timeMs)
        while (timeMs - times.first() > windowMs) times.removeFirst()
        if (times.size >= peaks) {
            times.clear()
            onShake()
        }
    }
}

/**
 * Sending side. State in prefs (unix ms): mySos (id), mySosStart, mySosLast (0 = first text not queued yet),
 * mySosDuress, sosArmed (countdown start). Settings: sosCountdown (s), duressFast, shake, alarmLoud.
 */
object Sos {
    private const val FAST_MS = 2 * 60_000L
    private const val FAST_FOR_MS = 10 * 60_000L
    private const val SLOW_MS = 10 * 60_000L
    private const val SLOW_FOR_MS = 3 * 3600_000L
    private const val LONG_MS = 30 * 60_000L

    /**
     * Repeat slots counted from the start, so a late send never pushes the rest back: every 2 min for 10 min, every
     * 10 min until 3 h, then every 30 min. About 65 texts in a whole day, under the 100/day many prepaid plans allow.
     */
    fun nextAt(start: Long, last: Long): Long {
        val t = (last - start).coerceAtLeast(0)
        val step = if (t < FAST_FOR_MS) FAST_MS else if (t < SLOW_FOR_MS) SLOW_MS else LONG_MS
        return start + (t / step + 1) * step
    }

    /** Not sent yet, a slot has passed, or the clock moved back. One text per call, so waking up late never sends a burst. */
    fun due(start: Long, last: Long, now: Long) = last < start || last > now || now >= nextAt(start, last)

    fun countdownMs(prefs: SharedPreferences) = prefs.getInt("sosCountdown", 5).coerceIn(5, 10) * 1000L
    fun active(prefs: SharedPreferences) = prefs.getString("mySos", null) != null
    private fun duress(prefs: SharedPreferences) = prefs.getBoolean("mySosDuress", false)

    /** What someone holding the phone can see: an SOS cancelled with the duress PIN looks ended. */
    fun shown(prefs: SharedPreferences) = active(prefs) && !duress(prefs)

    /** Duress-cancelled, and its updates go out in place of the hourly check-in (the default). */
    fun hiddenHourly(prefs: SharedPreferences) = active(prefs) && duress(prefs) && !prefs.getBoolean("duressFast", false)
    fun repeating(prefs: SharedPreferences) = active(prefs) && !hiddenHourly(prefs)
    fun armedAt(prefs: SharedPreferences) = prefs.getLong("sosArmed", 0)

    /** A countdown or repeats are running (backstop alarm). */
    fun busy(prefs: SharedPreferences) = armedAt(prefs) > 0 || repeating(prefs)

    /** The first 10 minutes of repeats (2-minute slots), plus a little slack for the 10-minute one. */
    fun fastPhase(prefs: SharedPreferences, now: Long) = repeating(prefs) && now - prefs.getLong("mySosStart", 0) <= FAST_FOR_MS + 30_000

    /**
     * The service stays awake (wake lock, 1-15 s loop) only for the countdown and the fast phase. After that the
     * 10-minute slots come from the alarm, which Android allows while idle about every 9 minutes: enough, and kind to the battery.
     */
    fun needsLoop(prefs: SharedPreferences, now: Long) = armedAt(prefs) > 0 || fastPhase(prefs, now)

    /** Starts the countdown, unless one is already running or an SOS is already visible. */
    fun arm(prefs: SharedPreferences, now: Long) {
        if (armedAt(prefs) == 0L && !shown(prefs)) prefs.edit(commit = true) { putLong("sosArmed", now) }
    }

    fun disarm(prefs: SharedPreferences) = prefs.edit(commit = true) { remove("sosArmed") }

    /**
     * A countdown armed before this phone last started (switched off or flat mid-countdown), or one "in the future" (the
     * clock was reset): it starts again from [now], so there is a cancel chance, and it still sends if nobody cancels.
     * Never cancelled by itself. [up] = time since the phone started (SystemClock.elapsedRealtime), so now - up is when.
     * True if it restarted (show the countdown).
     */
    fun rearmAfterRestart(prefs: SharedPreferences, now: Long, up: Long): Boolean {
        val armed = armedAt(prefs)
        if (armed == 0L || armed in (now - up)..now) return false
        prefs.edit(commit = true) { putLong("sosArmed", now) }
        return true
    }

    /**
     * Countdown over, or "Send now" ([force]): start the SOS. If the clock moved back a little, the countdown just
     * runs a little longer; a start more than 15 min "in the future" means a real clock reset, so don't stall.
     */
    suspend fun fireIfDue(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, force: Boolean = false): Boolean {
        val armed = armedAt(prefs)
        if (armed == 0L) return false
        if (!force && (now - armed in 0 until countdownMs(prefs) || armed - now in 1..15 * 60_000L)) return false
        start(prefs, outbox, now, c)
        return true
    }

    /** A new SOS, replacing any earlier one (a hidden duress one too). State is saved first, so a crash means "send on restart". */
    suspend fun start(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn) {
        prefs.edit(commit = true) {
            putString("mySos", Messages.newId())
            putLong("mySosStart", now)
            putLong("mySosLast", 0)
            remove("mySosDuress")
            remove("mySosRows")
            remove("sosArmed")
            NightWatch.clear(this) // an SOS answers any "Are you OK?"; night watch starts afresh afterwards
        }
        SosTrail.clear(prefs)
        update(prefs, outbox, now, c)
    }

    /**
     * A duress PIN where the real PIN would send [row] ("I'm fine", "I'm back", removing someone, Reset): an SOS that
     * is hidden from the start (as after a duress cancel). Its first text takes the slot the real text would use: the
     * same [row] (so the same people) and the same [via], so both leave the same trace. [row] null: the real PIN
     * sends nothing here, so the first hidden update waits for the next hourly check-in.
     * An SOS already running (shown or hidden) is never replaced: a duress PIN must not make a visible SOS vanish.
     * [prefs]' people then just get one duress update of it under [row].
     */
    suspend fun startHidden(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, row: String?, via: Int = Outbox.DATA): Boolean {
        prefs.getString("mySos", null)?.let { running ->
            return row != null && queueText(prefs, outbox, 'S', SosBody.encode(running, true, c, Medical.short(prefs)), now, row, via)
        }
        val id = Messages.newId()
        prefs.edit(commit = true) {
            putString("mySos", id)
            putLong("mySosStart", now)
            putLong("mySosLast", now)
            putBoolean("mySosDuress", true)
            remove("mySosRows")
            remove("sosArmed")
            remove("nightAsk")
        }
        return row == null || queueText(prefs, outbox, 'S', SosBody.encode(id, true, c, Medical.short(prefs)), now, row, via)
    }

    /**
     * Queues the next SOS update if one is due. A hidden duress SOS only sends when [checkIn] says the hourly
     * check-in alarm is asking, so it keeps exactly the check-in rhythm.
     */
    suspend fun update(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, checkIn: Boolean = false): Boolean {
        val id = prefs.getString("mySos", null) ?: return false
        val hidden = hiddenHourly(prefs)
        val due = if (hidden) checkIn else due(prefs.getLong("mySosStart", 0), prefs.getLong("mySosLast", 0), now)
        if (!due) return false
        // Hidden updates are queued as "H": not urgent, so they retry with the check-in back-off, exactly as the
        // check-ins after a real cancel would.
        // Nobody's circle gets check-ins: the people who get the SOS are told instead (row "J", never shown), as in [Covert.checkIn].
        val instead = if (hidden && People.confirmed(prefs).none { People.gets(it, "H", now) }) People.confirmed(prefs).filter { People.gets(it, "S", now) } else emptyList()
        val row = if (!hidden) "S" else if (instead.isEmpty()) "H" else "J"
        // A repeat may wait 2 min for the internet (saves the day's texts with several people), except for anyone whose
        // first update never got out: this one may be their first.
        val repeat = prefs.getLong("mySosLast", 0) >= prefs.getLong("mySosStart", 0)
        // "H" also carries the K/X duress notices (Covert, Shutdown): a hidden update replaces only its own older rows.
        val mine = prefs.getString("mySosRows", "")!!.split(',').toSet()
        val old = outbox.all().filter { if (hidden) it.id in mine else it.type == row }
        val firstWaiting = old.filter { !it.relayFirst }.map { it.person }.toSet()
        old.forEach { outbox.sent(it.id) } // the newest update says everything an unsent older one would
        val before = outbox.all().map { it.id }.toSet()
        val body = SosBody.encode(id, duress(prefs), c, Medical.short(prefs))
        val queued = instead.ifEmpty { listOf(prefs) }.map { queueText(it, outbox, 'S', body, now, row, relayFirst = repeat, firstFor = firstWaiting) }.any { it }
        if (!queued) return false
        val added = outbox.all().filter { it.id !in before }.joinToString(",") { it.id }
        prefs.edit(commit = true) {
            if (hidden) putString("mySosRows", added)
            putLong("mySosLast", now)
            // The clock was set back: count from now, or every call would be due (a text each few seconds) until it caught up.
            if (prefs.getLong("mySosStart", 0) > now) putLong("mySosStart", now)
            if (shown(prefs)) putInt("mySosCount", prefs.getInt("mySosCount", 0) + 1) // "3 updates sent so far"; never after a duress PIN
        }
        return true
    }

    /**
     * "I'm safe" after the PIN. Both PINs queue the same-looking text; the real one ends the SOS, the duress one
     * keeps it going, hidden. Queued updates are left alone either way, so the Messages app looks the same.
     */
    suspend fun end(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn, duress: Boolean) {
        val id = prefs.getString("mySos", null) ?: return
        queueText(prefs, outbox, 'E', SosBody.encode(id, duress, c), now)
        prefs.edit(commit = true) {
            if (duress) {
                putBoolean("mySosDuress", true)
            } else {
                remove("mySos")
                remove("mySosStart")
                remove("mySosLast")
                remove("mySosDuress")
                remove("mySosRows")
            }
        }
        SosTrail.clear(prefs) // the timeline goes with either PIN
        if (!duress) LiveAudio.settle(prefs, outbox, now) // m23a: a live audio switch the duress PIN only hid is really off now, and they're told
    }

    /** The "SOS cancelled" line: the same after the real and the duress PIN. */
    fun cancelledLine(prefs: SharedPreferences) = txt(R.string.sos_cancelled_line, People.who(prefs, "S"))

    suspend fun practice(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn) = queueText(prefs, outbox, 'T', c.encode(), now)

    // ---- Android glue ----

    private val lock = Mutex() // service loop, alarm, screen and check-in never step on each other

    /** Stops the countdown, under the lock, so it can't cross with the countdown firing at 0 s. */
    suspend fun cancel(context: Context) {
        lock.withLock { disarm(context.prefs()) }
        Alerts.countdown(context, false)
        if (!shown(context.prefs())) AudioService.untap(context) // m23a
    }

    /** Runs one SOS step under the lock with fresh battery and location, then sends whatever it queued. */
    suspend fun <T> step(context: Context, block: suspend (SharedPreferences, OutboxDao, Long, CheckIn) -> T): T {
        val r = lock.withLock {
            val now = System.currentTimeMillis()
            // Every path that could fire a countdown comes through here (service, backstop alarm, screen), so a countdown
            // cut short by a restart shows again before anything can send it.
            if (rearmAfterRestart(context.prefs(), now, SystemClock.elapsedRealtime())) Alerts.countdown(context, true, R.string.sos_restart_text)
            val r = block(context.prefs(), Db.get(context).outbox(), now, context.checkInNow())
            if (armedAt(context.prefs()) == 0L) Alerts.countdown(context, false) // sent or cancelled: its notification goes
            // The emergency card goes with a running SOS and leaves with it. Under the lock, so "I'm safe" can't be overtaken
            // by an older step putting the card back; never in the SOS's way.
            runCatching { Medical.publish(context) }
            r
        }
        Sms.flush(context)
        if (!shown(context.prefs())) AudioService.untap(context) // m23a: ended, or hidden by the duress PIN: the same
        LiveAudio.sync(context) // m23a-W: an SOS that just started (or still runs) opens the microphone for whoever may listen
        return r
    }

    /** Backstop alarm for the next countdown end or repeat, in case Android kills the service. Cancelled when idle. */
    fun schedule(context: Context) {
        val prefs = context.prefs()
        val pi = PendingIntent.getBroadcast(
            context, 0, Intent(context, SosReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (!busy(prefs)) return context.getSystemService(android.app.AlarmManager::class.java).cancel(pi)
        val armed = armedAt(prefs)
        val at = max(if (armed > 0) armed + countdownMs(prefs) else nextAt(prefs.getLong("mySosStart", 0), prefs.getLong("mySosLast", 0)), System.currentTimeMillis() + 1000)
        // The countdown's end is seconds away and on screen anyway: an alarm clock, which no battery saver delays. The
        // repeats keep the quiet exact alarm, so a duress-cancelled SOS with fast updates shows no alarm icon either.
        if (armed > 0) context.alarmClockAt(at, pi) else context.alarmAt(at, pi)
    }

    /** After anything that may have started a countdown or SOS: backstop alarm plus the service (vibration, repeats). */
    fun keepAlive(context: Context) {
        schedule(context)
        SyncService.start(context, fromBackground = false)
    }
}

/** Backstop alarm, and the "Cancel" button on the shake countdown notification. */
class SosReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = runAsync {
        try {
            if (intent.action == ACTION_CANCEL) {
                Sos.cancel(context)
            } else {
                Sos.step(context) { p, o, n, c -> Sos.fireIfDue(p, o, n, c) || Sos.update(p, o, n, c) }
            }
        } finally {
            Sos.keepAlive(context)
        }
    }

    companion object {
        const val ACTION_CANCEL = "app.safecircle.CANCEL_SOS"
    }
}

/** Notifications for the partner's SOS (loud) and for the shake countdown on this phone. */
object Alerts {
    const val ALARM = "sos_alarm_v2" // silent channel: [Siren] plays the alarm itself, so it rings through Mute and Do Not Disturb
    const val NORMAL = "sos"
    private const val COUNTDOWN = "sos_countdown"
    const val PARTNER = "partner_alerts" // missed check-in, moved from home, trip, location off, battery: normal sound
    const val CHECKS = "checks" // "Are you OK?" and the trip reminder, on this phone
    private const val SOS_ID = 10
    private const val INFO_ID = 11
    private const val COUNTDOWN_ID = 12

    private fun channels(context: Context) {
        val nm = NotificationManagerCompat.from(context)
        nm.deleteNotificationChannel("sos_alarm") // its alarm sound was dropped on Mute
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(ALARM, NotificationManagerCompat.IMPORTANCE_HIGH).setName(context.getString(R.string.channel_sos_alarm))
                .setSound(null, null).setVibrationEnabled(false).build(),
        )
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(NORMAL, NotificationManagerCompat.IMPORTANCE_HIGH).setName(context.getString(R.string.channel_sos)).build(),
        )
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(COUNTDOWN, NotificationManagerCompat.IMPORTANCE_HIGH).setName(context.getString(R.string.channel_countdown))
                .setSound(null, null).setVibrationEnabled(false).build(), // the service vibrates every second itself
        )
        nm.createNotificationChannel(NotificationChannelCompat.Builder(PARTNER, NotificationManagerCompat.IMPORTANCE_HIGH).setName(context.getString(R.string.channel_alerts)).build())
        nm.createNotificationChannel(NotificationChannelCompat.Builder(CHECKS, NotificationManagerCompat.IMPORTANCE_HIGH).setName(context.getString(R.string.channel_checks)).build())
    }

    /**
     * Settings > Testing "Silent previews" (dev only): no sound, buzz or banner for a made-up person's alerts. Never for
     * a real person's or this phone's own, even when the switch is left on (it once was: a real SOS would have been silent).
     */
    internal fun muted(prefs: SharedPreferences, id: Int) = prefs.getBoolean("devSilent", false) &&
        People.confirmed(prefs).any { it.getBoolean("pretend", false) && it.id.isNotEmpty() && id - People.note(it, 0) in 0..63 }

    // Without notification permission these silently don't show; Health warns about it.
    @SuppressLint("MissingPermission")
    internal fun post(context: Context, id: Int, n: Notification, ring: Boolean = n.channelId == ALARM) {
        channels(context)
        if (muted(context.prefs(), id)) return
        runCatching { NotificationManagerCompat.from(context).notify(id, n) }
        if (!ring) {
            Siren.stop(context, id)
            val after = ringAfterCall(context)
            if (id.toString() in after) context.prefs().edit { putStringSet("ringAfterCall", after - id.toString()) } // seen: stays quiet after a call
        } else if (!inCall(context)) {
            Siren.start(context, id, loop = n.flags and Notification.FLAG_INSISTENT != 0)
        } else {
            // Android mutes an app's alarm sound during a call: remember it, so it can ring once the call ends.
            context.prefs().edit { putStringSet("ringAfterCall", ringAfterCall(context) + id.toString()) }
            // The alarm sound and buzz are muted now, but the earpiece isn't: a beep tells them something is wrong.
            if (InCall.beepNow(n.flags and Notification.FLAG_INSISTENT != 0, true, context.prefs().getBoolean("callBeep", true))) InCallAlert.play(context)
        }
    }

    private fun inCall(context: Context) = context.getSystemService(android.media.AudioManager::class.java).mode.let {
        // Our own live listening (M23a) isn't a call: other people's alarms still ring through it.
        it == android.media.AudioManager.MODE_IN_CALL || (it == android.media.AudioManager.MODE_IN_COMMUNICATION && !ListenService.playing)
    }

    private fun ringAfterCall(context: Context) = context.prefs().getStringSet("ringAfterCall", null).orEmpty()

    /**
     * A call ended: alarms that arrived during it and are still showing ring now. One already opened was re-posted
     * silently (SOS screen seen), so re-posting it again stays silent.
     */
    fun callEnded(context: Context) {
        val ids = ringAfterCall(context).mapNotNull { it.toIntOrNull() }
        if (ids.isEmpty()) return
        context.prefs().edit { remove("ringAfterCall") }
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        for (sbn in nm.activeNotifications.filter { it.id in ids }) {
            nm.cancel(sbn.id)
            post(context, sbn.id, sbn.notification)
        }
    }

    /** Work mode also goes through [Siren], so an SOS only buzzes even when "rings through silent" is off. */
    fun sosChannel(prefs: SharedPreferences) = if (prefs.getBoolean("alarmLoud", true) || WorkMode.on(prefs)) ALARM else NORMAL

    /** A genuine message from [p] changed what we know about them. */
    fun onPartnerUpdate(context: Context, p: PersonPrefs, before: PartnerStatus, after: PartnerStatus) {
        val a = after.sos
        val b = before.sos
        if (a != null && a.active && (b?.id != a.id || !b.active || b.duress != a.duress)) {
            NotificationManagerCompat.from(context).cancel(People.note(p, SOS_ID)) // so a changed SOS rings again
            p.edit(commit = true) { remove("sosSeen") }
            if (LiveAudio.canListen(p)) Turn.warm() // m23a: their SOS screen's first offer won't wait for the relay list
            showSos(context, p, loud = true)
        } else if (a != null && !a.active && b?.id == a.id && b.active) {
            NotificationManagerCompat.from(context).cancel(People.note(p, SOS_ID))
            Siren.stop(context, People.note(p, SOS_ID))
            info(context, p, NORMAL, context.getString(R.string.sos_partner_safe, People.name(p)), context.getString(R.string.sos_partner_safe_text))
            p.edit { remove("partnerMedical") } // their card is not for the next SOS
        }
        if (after.practice > before.practice) {
            info(context, p, sosChannel(context.prefs()), context.getString(R.string.sos_practice_from, People.name(p)), context.getString(R.string.sos_practice_from_text))
        }
    }

    /** [p]'s SOS: loud and repeating until opened; [loud] = false re-posts it quietly once it has been seen. */
    fun showSos(context: Context, p: PersonPrefs, loud: Boolean) {
        val sos = PartnerStatus.load(p).sos?.takeIf { it.active } ?: return
        val name = People.name(p)
        val open = PendingIntent.getActivity(
            context, People.note(p, 1), SosActivity.partnerIntent(context, p.id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, sosChannel(context.prefs()))
            .setSmallIcon(R.drawable.ic_sos)
            .setContentTitle(context.getString(if (sos.duress) R.string.sos_partner_duress else R.string.sos_partner_sent, name))
            .setContentText(context.getString(if (sos.duress) R.string.sos_partner_duress_text else R.string.sos_partner_sent_text))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(open)
            .apply { if (loud) setFullScreenIntent(open, true) else setSilent(true) }
            .build()
        if (loud) n.flags = n.flags or Notification.FLAG_INSISTENT
        if (!loud) p.edit(commit = true) { putString("sosSeen", sos.id) }
        post(context, People.note(p, SOS_ID), n, ring = loud && n.channelId == ALARM)
    }

    /** After the app was stopped (crash, update, Android freeing memory): any SOS not opened yet rings again (from anyone: duress-R). */
    fun ringUnseen(context: Context) = People.confirmed(context.prefs().also(::splitSeen)).forEach { p ->
        val sos = PartnerStatus.load(p).sos
        if (sos != null && sos.active && p.getString("sosSeen", null) != sos.id) showSos(context, p, loud = true)
    }

    /**
     * Once: sosSeen used to be one key for everyone (it is person ""'s own key now, so it stays). Whoever else's
     * active SOS it names was already seen, so it must not ring again after the update.
     */
    fun splitSeen(m: SharedPreferences) {
        if (m.getBoolean("sosSeenSplit", false)) return
        m.getString("sosSeen", null)?.let { seen ->
            People.confirmed(m).filter { it.id.isNotEmpty() && PartnerStatus.load(it).sos?.id == seen }
                .forEach { it.edit(commit = true) { putString("sosSeen", seen) } }
        }
        m.edit(commit = true) { putBoolean("sosSeenSplit", true) }
    }

    private fun info(context: Context, p: PersonPrefs, channel: String, title: String, text: String) = post(
        context, People.note(p, INFO_ID),
        NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_sos).setContentTitle(title).setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_ALARM).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build(),
    )

    /**
     * Shake (or a restart, [text]) started a countdown from the background: Android only lets it show the screen
     * through a full-screen notification.
     */
    fun countdown(context: Context, show: Boolean, text: Int = R.string.sos_shake_text) {
        if (!show) return NotificationManagerCompat.from(context).cancel(COUNTDOWN_ID)
        val open = PendingIntent.getActivity(
            context, 2, SosActivity.intent(context, arm = false), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getBroadcast(
            context, 3, Intent(context, SosReceiver::class.java).setAction(SosReceiver.ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        post(
            context, COUNTDOWN_ID,
            NotificationCompat.Builder(context, COUNTDOWN).setSmallIcon(R.drawable.ic_sos)
                .setContentTitle(txt(R.string.sos_shake_title, People.who(context.prefs(), "S")).get(context))
                .setContentText(context.getString(text))
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setOngoing(true)
                .setContentIntent(open)
                .setFullScreenIntent(open, true)
                .addAction(0, context.getString(R.string.cancel), cancel)
                .build(),
        )
    }
}

/**
 * Which alert rings. An SOS (looping) always wins: a one-off can't take over while one rings, the newest SOS rings,
 * and when it ends the next SOS still going rings again. Pure, so it's tested.
 */
class RingOrder {
    private val loops = LinkedHashSet<Int>() // SOS ids still ringing or waiting, newest last
    var ringing = 0 // 0 = quiet
        private set

    fun looping() = ringing != 0 && ringing in loops

    /** True if [id] should start ringing now. */
    fun start(id: Int, loop: Boolean): Boolean {
        if (loop) {
            loops.remove(id)
            loops.add(id)
        } else if (loops.isNotEmpty()) {
            return false
        }
        ringing = id
        return true
    }

    /** [id] ended. What should ring now: 0 = nothing, another SOS id, or null = carry on as before. */
    fun stop(id: Int): Int? {
        loops.remove(id)
        if (id != ringing) return null
        ringing = loops.lastOrNull() ?: 0
        return ringing
    }

    fun clear() {
        loops.clear()
        ringing = 0
    }
}

/**
 * Rings alarm-channel alerts itself. Android drops every notification sound when the phone is on Mute (even an
 * alarm-sound channel), but the alarm stream isn't touched by Mute. Work mode: a hard buzz, no sound.
 * Which one rings is [RingOrder]'s call.
 */
object Siren {
    private const val ONCE_MS = 10_000L // one-off alerts (practice, duress pause) ring this long
    private const val PREVIEW = -1 // "id" of the volume preview in Settings
    const val VOLUME = 60 // default % of the phone's alarm volume
    private val USE by lazy { AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build() }
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val order = RingOrder()
    private var player: MediaPlayer? = null
    // Kept, because a Vibrator only cancels what it started itself (one from another Context left the buzz running).
    private var vib: Vibrator? = null

    /** Player gain for a volume of [percent]: squared, so the slider feels even to the ear (50% is clearly quieter). */
    fun gain(percent: Int) = (percent.coerceIn(10, 100) / 100f).let { it * it }

    /** A few seconds of the alarm at the chosen volume (or the Work mode buzz), from the volume slider. Not over an SOS. */
    fun preview(context: Context) = start(context, PREVIEW, loop = false, forMs = 3_000)

    @Synchronized
    fun start(context: Context, id: Int, loop: Boolean, forMs: Long = ONCE_MS) {
        if (order.start(id, loop)) play(context.applicationContext, id, loop, forMs)
    }

    /** Alert [id] was seen or ended: quiet, or the next SOS still going rings again. */
    @Synchronized
    fun stop(context: Context, id: Int) {
        when (val next = order.stop(id)) {
            null -> Unit
            0 -> silence()
            else -> play(context.applicationContext, next, loop = true, forMs = 0)
        }
    }

    /** Everything quiet (Reset). */
    @Synchronized
    fun stopAll() {
        order.clear()
        silence()
    }

    /** Work mode switched: a ringing SOS changes to the new way at once (when it ended: unless [WorkMode.staysQuiet]). */
    @Synchronized
    fun refresh(context: Context) {
        if (order.looping() && !WorkMode.staysQuiet(context.prefs())) play(context.applicationContext, order.ringing, loop = true, forMs = 0)
    }

    private fun play(context: Context, id: Int, loop: Boolean, forMs: Long) {
        silence()
        val work = WorkMode.on(context.prefs())
        val buzz = if (work) {
            VibrationEffect.createWaveform(longArrayOf(0, 1000, 200, 1000, 200, 1000, 600), intArrayOf(0, 255, 0, 255, 0, 255, 0), if (loop) 0 else -1)
        } else {
            VibrationEffect.createWaveform(longArrayOf(0, 800, 400, 800, 1200), if (loop) 0 else -1)
        }
        @Suppress("DEPRECATION")
        runCatching { vib = vibrator(context).also { it.vibrate(buzz, USE) } } // alarm usage: Mute doesn't stop it
        if (!work) {
            val g = gain(context.prefs().getInt("alarmVolume", VOLUME))
            // The phone's alarm tone, else its ringtone ("None" gives null), else our own beeps.
            val own = Uri.parse("android.resource://${context.packageName}/${R.raw.alarm_fallback}")
            val tones = listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE).mapNotNull { RingtoneManager.getActualDefaultRingtoneUri(context, it) } + own
            player = tones.firstNotNullOfOrNull { uri ->
                player(context, uri, g) { failed -> // broke while ringing: carry on with our own beeps
                    synchronized(this) {
                        if (player === failed) {
                            failed.release()
                            player = if (uri == own) null else player(context, own, g) {}
                        }
                    }
                }
            }
        }
        if (!loop) handler.postDelayed({ stop(context, id) }, forMs)
    }

    private fun player(context: Context, uri: Uri, g: Float, onError: (MediaPlayer) -> Unit) = runCatching {
        MediaPlayer().apply {
            setAudioAttributes(USE)
            setDataSource(context, uri)
            isLooping = true // short alarm tones would otherwise stop after a second
            setVolume(g, g)
            setOnErrorListener { mp, _, _ -> onError(mp); true }
            prepare()
            start()
        }
    }.getOrNull()

    private fun silence() {
        handler.removeCallbacksAndMessages(null)
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        vib?.let { runCatching { it.cancel() } }
        vib = null
    }
}

/**
 * Turn shake-to-SOS off for a bumpy ride, then on again; Android shows the tile lit when on. Switching it off (less
 * protection) from the lock screen asks to unlock first, so someone else holding the phone can't do it.
 */
class ShakeTile : TileService() {
    override fun onStartListening() = show()

    override fun onClick() {
        val p = prefs()
        val next = !p.getBoolean("shake", true)
        val flip = {
            p.edit(commit = true) { putBoolean("shake", next) } // SyncService hears it
            show()
        }
        if (!next && isLocked) unlockAndRun { flip() } else flip()
    }

    private fun show() {
        val t = qsTile ?: return
        t.state = if (prefs().getBoolean("shake", true)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.updateTile()
    }
}

/** At work: someone's SOS buzzes hard instead of ringing. Switching it on asks for how long ([WorkActivity]), after an unlock like [ShakeTile]. */
class WorkTile : TileService() {
    override fun onStartListening() = show()

    override fun onClick() {
        if (WorkMode.on(prefs())) {
            WorkMode.stop(prefs()) // SyncService hears it
            show()
        } else {
            val ask = { openAndCollapse(Intent(this, WorkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), 43) }
            if (isLocked) unlockAndRun { ask() } else ask()
        }
    }

    private fun show() {
        val t = qsTile ?: return
        val on = WorkMode.on(prefs())
        val until = WorkMode.until(prefs())
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = if (on && until > 0) getString(R.string.until_time, clock(until)) else null
        t.updateTile()
    }
}

/** Quick-settings tile: opens the same countdown. */
class SosTile : TileService() {
    override fun onClick() = openAndCollapse(SosActivity.intent(this, arm = true), 4)
}

/** Opens [i] from a quick-settings tile and closes the panel. [code]: the PendingIntent's own request code. */
@SuppressLint("StartActivityAndCollapseDeprecated")
internal fun TileService.openAndCollapse(i: Intent, code: Int) {
    if (Build.VERSION.SDK_INT >= 34) {
        startActivityAndCollapse(PendingIntent.getActivity(this, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    } else {
        @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
}

/** Home-screen widget: one button that opens the same countdown. */
class SosWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_sos)
        views.setOnClickPendingIntent(
            R.id.sos,
            PendingIntent.getActivity(context, 5, SosActivity.intent(context, arm = true), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
        )
        manager.updateAppWidget(ids, views)
    }
}
