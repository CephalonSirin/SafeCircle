package app.safecircle

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.edit

/*
 * The general duress rule (duress-R, user 2026-12-10): the real PIN turns a thing off; the duress PIN only makes it
 * look off on this phone, it keeps running, and the circle is told.
 * - Switches: "<key>Hidden" = looks off, the real key stays on ([looksOn], [set]; Shutdown.kt's pattern).
 * - The notice: the next hourly check-in to each person who gets check-ins is "K d=1 <check-in>" instead, row "H"
 *   (a check-in's look, length and rhythm). Without "k=" their phone changes nothing it expects; it rings as a duress alarm.
 * - A feature that runs while it looks off never asks "Are you OK?" on this phone (that would show it): it tells the
 *   circle straight away ([secretly]), as row "J": urgent like an alert, never a History line, never a visible text.
 * - A person removed with the duress PIN stays paired and gets everything; this phone just never shows them ([gone]).
 * - A journey ended with the duress PIN looks ended; at the time the circle would have been told, they are ([trip]).
 */
object Covert {
    const val NOTE_KEY = "duressNote" // something was turned "off" with the duress PIN and the circle hasn't been told yet
    const val GONE_KEY = "goneHidden" // per person: removed with the duress PIN
    const val TRIP_KEY = "tripSecretAt" // when a journey ended with the duress PIN would have told people (ms)

    /** A switch as the screens show it. */
    fun looksOn(prefs: SharedPreferences, key: String, def: Boolean) = prefs.getBoolean(key, def) && !hidden(prefs, key)

    /** Looks off, still runs. */
    fun hidden(prefs: SharedPreferences, key: String) = prefs.getBoolean(key + "Hidden", false)

    /** On needs no PIN. Off is behind the PIN: the real one turns it off; the duress one only hides it and tells the circle. */
    fun set(prefs: SharedPreferences, key: String, on: Boolean, duress: Boolean = false, note: String = NOTE_KEY) = prefs.edit(commit = true) {
        if (on || !duress) {
            putBoolean(key, on)
            remove(key + "Hidden")
        } else {
            putBoolean(key + "Hidden", true)
            putBoolean(note, true)
        }
    }

    /**
     * The hourly check-in while a notice is untold: "K d=1" in its place for everyone who gets check-ins. Nobody gets
     * check-ins: the people who get the SOS are told straight away instead (row "J"), and no check-in is replaced.
     * False = not this time.
     */
    suspend fun checkIn(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn): Boolean {
        if (!prefs.getBoolean(NOTE_KEY, false)) return false
        val gets = People.confirmed(prefs).filter { People.gets(it, "C", now) }
        val row = if (gets.isEmpty()) "J" else "H"
        val told = gets.ifEmpty { People.confirmed(prefs).filter { People.gets(it, "S", now) } }
            .map { queueText(it, outbox, 'K', "d=1 " + c.encode(), now, row = row) }.any { it }
        if (told) prefs.edit(commit = true) { remove(NOTE_KEY) } // nobody could be told: it waits for the next check-in
        return told && row == "H"
    }

    /** [type] to everyone who gets it, each as row "J": what a feature that looks off says instead of asking on screen. */
    suspend fun secretly(prefs: SharedPreferences, outbox: OutboxDao, type: Char, body: String, now: Long) =
        People.confirmed(prefs).filter { People.gets(it, type.toString(), now) }.map { queueText(it, outbox, type, body, now, row = "J") }.any { it }

    /** An alert this phone sends by itself: an ordinary one, or [secretly] while its switch ([key]) only looks off. */
    suspend fun alert(prefs: SharedPreferences, outbox: OutboxDao, key: String, type: Char, body: String, now: Long) =
        if (hidden(prefs, key)) secretly(prefs, outbox, type, body, now) else queueText(prefs, outbox, type, body, now)

    /**
     * The hidden settings: a PIN typed into Settings search. True = show them. The duress PIN shows the same and tells the
     * circle with the next check-in; a wrong one looks like a search that found nothing (and counts, [PinLock]). Slow.
     */
    fun unlocks(prefs: SharedPreferences, typed: String, now: Long, up: Long): Boolean {
        if (!Pins.isValid(typed)) return false
        val r = PinLock.check(prefs, typed, now, up)
        if (r == PinResult.DURESS) prefs.edit(commit = true) { putBoolean(NOTE_KEY, true) }
        return r == PinResult.NORMAL || r == PinResult.DURESS
    }

    /** Removed with the duress PIN: still paired, never shown. */
    fun gone(p: SharedPreferences) = p.getBoolean(GONE_KEY, false)

    /** The people this phone shows. */
    fun shown(prefs: SharedPreferences) = People.confirmed(prefs).filterNot(::gone)

    /**
     * Whether a sent row may show in History: never one to a hidden person, and during a duress pause none of what a
     * real pause stops (check-ins, hidden updates, places, battery, location off), so the pause looks real; never a
     * [secretly] row ("J"). These rows never go as a visible text either ([Outbox.flush]).
     */
    fun logs(prefs: SharedPreferences, to: SharedPreferences, type: String, now: Long) =
        type != "J" && !gone(to) && !(Pause.active(People.main(prefs), now) && Pause.duress(People.main(prefs)) && type in setOf("C", "H", "A", "B", "L"))

    /** A journey ended early with the duress PIN ends only on screen: the circle is told, and alerted on time ([trip]). */
    fun hideTrip(prefs: SharedPreferences) {
        Trip.nextAt(prefs)?.let { at -> prefs.edit(commit = true) { putLong(TRIP_KEY, at); putBoolean(NOTE_KEY, true) } }
    }

    /** The hidden journey's time came: "not back" to everyone who gets journey alerts. */
    suspend fun trip(prefs: SharedPreferences, outbox: OutboxDao, now: Long, c: CheckIn): Boolean {
        val at = prefs.getLong(TRIP_KEY, 0)
        if (at == 0L || now < at) return false
        prefs.edit(commit = true) { remove(TRIP_KEY) }
        return secretly(prefs, outbox, 'R', "o=1 " + c.encode(), now)
    }

    fun tripAt(prefs: SharedPreferences) = prefs.getLong(TRIP_KEY, 0).takeIf { it > 0 }

    /** The switches whose "off" needs the PIN ([set]). */
    val SWITCHES = listOf("nightWatch", "inactive", "missedAlerts", "relay", "duressFast", "liveShare", "medShare", "lowBattery", "locationOff")

    /**
     * After the real PIN only (Settings > Duress PIN): every pretend goes, so the screens show the real state again and
     * someone "removed" can then really be removed. Sends nothing; a hidden journey's time is forgotten.
     */
    fun reveal(prefs: SharedPreferences) {
        val m = People.main(prefs)
        m.edit(commit = true) {
            SWITCHES.forEach { remove(it + "Hidden") }
            People.circles(m).forEach { remove("circle.${it.id}.shownShare"); remove("circle.${it.id}.shownPrec") }
            remove(TRIP_KEY)
            remove(NOTE_KEY)
            remove("pauseHid") // what pauses left out of your route
        }
        People.confirmed(m).forEach { p -> p.edit(commit = true) { remove("circleShown"); remove(GONE_KEY) } }
    }
}

/**
 * The PIN for turning something off, over whatever screen asks (a calm prompt, as the real and duress PINs look the
 * same). Returns "ask": call it with what to do once the PIN is in (true = the duress PIN).
 */
@Composable
internal fun rememberPinGate(prefs: SharedPreferences): (suspend (Boolean) -> Unit) -> Unit {
    var pending by remember { mutableStateOf<(suspend (Boolean) -> Unit)?>(null) }
    pending?.let { ok ->
        Dialog({ pending = null }, DialogProperties(usePlatformDefaultWidth = false)) {
            PinEntry(People.main(prefs), onBack = { pending = null }, title = stringResource(R.string.protect_pin), red = false) { duress ->
                ok(duress)
                pending = null
            }
        }
    }
    return { pending = it }
}

/** [Setting] for a switch whose "off" needs the PIN ([Covert.set]). [onChange] runs when it really changes. */
@Composable
internal fun PinSetting(prefs: SharedPreferences, key: String, default: Boolean, title: String, text: String, onChange: () -> Unit = {}) {
    val ask = rememberPinGate(prefs)
    var on by remember { mutableStateOf(Covert.looksOn(prefs, key, default)) }
    SwitchRow(title, text, on) { to ->
        if (to) {
            Covert.set(prefs, key, true)
            on = true
            onChange()
        } else {
            ask { duress ->
                Covert.set(prefs, key, false, duress)
                on = false
                if (!duress) onChange()
            }
        }
    }
    Spacer(Modifier.height(4.dp))
}
