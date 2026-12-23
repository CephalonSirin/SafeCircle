package app.safecircle

import androidx.compose.ui.draw.alpha
import android.content.Context
import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Pick how long, then the PIN (a quiet, normal-coloured prompt). The duress PIN looks exactly the same here. */
@Composable
fun PauseScreen(prefs: SharedPreferences, close: () -> Unit) {
    val context = LocalContext.current
    val morning = remember { NightWindow.nextHour(NightWindow.load(prefs).end, System.currentTimeMillis(), ZoneId.systemDefault()) }
    var picked by remember { mutableIntStateOf(1) } // 4 hours, like the mock
    var asking by remember { mutableStateOf(false) }
    BackHandler { if (asking) asking = false else close() }
    if (asking) {
        PinEntry(prefs, onBack = { asking = false }, title = stringResource(R.string.pin_pause), red = false) { duress ->
            withContext(NonCancellable + Dispatchers.IO) {
                Sos.step(context) { p, o, n, c -> Pause.start(p, o, n, if (picked == 2) morning else n + (if (picked == 0) 1 else 4) * 3600_000L, duress, c) } // the hours count from the PIN
                Watch.afterChange(context)
            }
            Notes.ask(context, false) // pausing answers it
            close()
        }
        return
    }
    val who = People.who(prefs, "P")
    Page(stringResource(R.string.pause), close) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            PageIntro(stringResource(R.string.pause_intro), how = listOf(stringResource(R.string.pause_text, who.str())))
            Block {
                listOf(pluralStringResource(R.plurals.hours, 1, 1), pluralStringResource(R.plurals.hours, 4, 4), stringResource(R.string.pause_until_morning, clock(morning))).forEachIndexed { i, label ->
                    if (i > 0) BlockDivider()
                    Row(
                        Modifier.fillMaxWidth().selectable(picked == i, role = Role.RadioButton, onClick = { picked = i }).padding(horizontal = 14.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        AccentRadio(picked == i)
                        Text(label, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold))
                    }
                }
            }
            Block {
                if (!People.nobody(who)) {
                    BlockRow(LineIcons.people, stringResource(R.string.pause_told_title, who.str()), stringResource(R.string.pause_told_line))
                    BlockDivider()
                }
                BlockRow(LineIcons.shield, stringResource(R.string.pause_sos_always), "")
            }
            MainButton(
                if (picked == 2) stringResource(R.string.pause_until_time, clock(morning)) else pluralStringResource(R.plurals.pause_for_hours, if (picked == 0) 1 else 4, if (picked == 0) 1 else 4),
                { asking = true }, Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            TextButton(onClick = close, Modifier.fillMaxWidth().height(48.dp)) { Text(stringResource(R.string.cancel)) }
        }
    }
}

/** "Are you OK?" (night watch) and "I'm back" (trip; before anyone was told straight to the PIN). Falls through to the SOS screen once escalated. */
@Composable
internal fun CheckScreen(prefs: SharedPreferences, now: Long, close: () -> Unit) {
    val context = LocalContext.current
    var done by remember { mutableStateOf<Txt?>(null) }
    var askPin by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) } // the answer clears the question in prefs before it has left: the PIN stays on screen until then
    val ask = NightWatch.askedAt(prefs)
    val still = ask == 0L && Inactive.askedAt(prefs) > 0
    val trip = Trip.told(prefs)
    val early = ask == 0L && !still && Trip.due(prefs) > 0 && Trip.stage(prefs) == Trip.REMINDED // from the reminder's button
    when {
        // The same screen for the real PIN and the duress PIN.
        done != null -> Centered(MaterialTheme.colorScheme.background) {
            Text(done!!.str(), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            LaunchedEffect(Unit) {
                delay(2000)
                close()
            }
        }
        sending || early || askPin && (ask > 0 || still || trip) -> PinEntry(prefs, onBack = { if (early) close() else askPin = false }, red = false) { duress ->
            sending = true
            val night = ask > 0
            val quiet = withContext(NonCancellable + Dispatchers.IO) {
                Sos.step(context) { p, o, n, c ->
                    val untold = early && !Trip.told(p) // nobody was told, so there's nothing to say afterwards
                    if (night) NightWatch.fine(p, o, n, c, duress) else if (still) Inactive.fine(p, o, n, c, duress) else Trip.back(p, o, n, c, duress)
                    untold
                }.also { Watch.afterChange(context) }
            }
            Notes.ask(context, false)
            Notes.inactive(context, false)
            Notes.trip(context)
            if (quiet) return@PinEntry close()
            sending = false
            if (night && Sos.shown(prefs)) askPin = false // the time ran out meanwhile: the SOS screen takes over, never "you're fine"
            else done = if (night) txt(R.string.check_done_night, People.who(prefs, "N")) else if (still) txt(R.string.check_done_still)
                else txt(R.string.check_done_trip, People.who(prefs, "R"))
        }
        ask > 0 -> Centered(LocalStatus.current.warnBg) {
            val left = (NightWatch.ASK_MS - (now - ask)).coerceIn(0, NightWatch.ASK_MS)
            Text(stringResource(R.string.check_title), style = MaterialTheme.typography.headlineLarge)
            CountdownRing(left, NightWatch.ASK_MS, LocalStatus.current.warn)
            Text(
                stringResource(R.string.check_night_screen, People.who(prefs, "S").str()),
                style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
            )
            Button(onClick = { askPin = true }, Modifier.fillMaxWidth().height(96.dp)) { Text(stringResource(R.string.check_im_fine), fontSize = 28.sp, maxLines = 1) }
        }
        still -> Centered(LocalStatus.current.warnBg) {
            val left = (Inactive.ASK_MS - (now - Inactive.askedAt(prefs))).coerceIn(0, Inactive.ASK_MS)
            Text(stringResource(R.string.check_title), style = MaterialTheme.typography.headlineLarge)
            CountdownRing(left, Inactive.ASK_MS, LocalStatus.current.warn)
            Text(
                stringResource(R.string.check_still_screen, Inactive.hours(prefs), People.who(prefs, "Z").str()),
                style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
            )
            Button(onClick = { askPin = true }, Modifier.fillMaxWidth().height(96.dp)) { Text(stringResource(R.string.check_im_fine), fontSize = 28.sp, maxLines = 1) }
        }
        trip -> Centered(MaterialTheme.colorScheme.background) {
            Text(stringResource(R.string.check_title), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.check_trip_screen, People.who(prefs, "R").str()), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            Button(onClick = { askPin = true }, Modifier.fillMaxWidth().height(96.dp)) { Text(stringResource(if (Journey.dest(prefs) != null) R.string.check_im_here else R.string.check_im_back), fontSize = 28.sp, maxLines = 1) }
            OutlinedButton(onClick = close, Modifier.fillMaxWidth().height(56.dp)) { Text(stringResource(R.string.check_not_yet)) }
        }
        else -> OwnSosScreen(prefs, now, close) // escalated to an SOS, or nothing left to answer
    }
}

/** The Texts tab in Settings. */
@Composable
fun TextsSettings(prefs: SharedPreferences) {
    val gaveUp = { Covert.shown(prefs).filter { prefs.getBoolean("hideTexts", true) && !Outbox.hidden(it) } }
    var failed by remember { mutableStateOf(gaveUp()) }
    val today = Outbox.textsToday(prefs, java.time.LocalDate.now().toEpochDay())
    SectionHeader(stringResource(R.string.sec_texts), listOf(stringResource(R.string.texts_hide_text), stringResource(R.string.texts_today_text, Outbox.QUIET_AT)))
    Block {
        SettingBlockRow(prefs, "hideTexts", true, LineIcons.bubble, stringResource(R.string.texts_hide), stringResource(R.string.conn_hide_line)) {
            People.of(prefs).forEach { it.edit(commit = true) { remove("dataMisses") } } // switching tries hidden texts afresh
            failed = gaveUp()
        }
        if (failed.isNotEmpty()) {
            Text(stringResource(R.string.texts_quiet_failed, People.names(failed).str()), Modifier.padding(horizontal = 14.dp).padding(bottom = 12.dp), style = MaterialTheme.typography.bodySmall, color = StatusWarn)
        }
        BlockDivider()
        BlockRow(
            LineIcons.bubble, stringResource(R.string.conn_texts_today), "",
            trailing = { Text(today.toString(), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold)) },
        )
    }
}

/** The Night watch tab. */
@Composable
fun NightSettings(prefs: SharedPreferences) {
    val context = LocalContext.current
    val changed = { SyncService.start(context, fromBackground = false) } // re-plans alarms and the service
    var start by remember { mutableIntStateOf(NightWindow.load(prefs).start) }
    var end by remember { mutableIntStateOf(NightWindow.load(prefs).end) }
    var on by remember { mutableStateOf(Covert.looksOn(prefs, "nightWatch", true)) }
    val ask = rememberPinGate(prefs) // duress-R: off needs the PIN
    val hm = { h: Int -> String.format(java.util.Locale.ROOT, "%02d:00", h) }
    PageIntro(stringResource(R.string.night_intro), how = listOf(stringResource(R.string.night_lead), stringResource(R.string.night_watch_text, People.who(prefs, "N").str())))
    Block {
        BlockRow(
            LineIcons.moon, stringResource(R.string.night_switch), stringResource(R.string.night_line),
            below = { if (on) StatusPill(stringResource(R.string.sec_night_on, hm(start), hm(end)), Tone.OK) else QuietPill(stringResource(R.string.off)) },
            trailing = { AccentSwitch(on, { to -> nightSwitch(context, prefs, to, ask) { on = to } }) },
        )
    }
    Block {
        BlockRow(LineIcons.clock, stringResource(R.string.night_window_title), stringResource(R.string.night_window_line))
        Column(Modifier.padding(horizontal = 14.dp).padding(bottom = 14.dp).alpha(if (on) 1f else 0.5f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            HourRow(stringResource(R.string.night_from), start) {
                start = it
                prefs.edit(commit = true) { putInt("nightStart", it) }
                changed()
            }
            HourRow(stringResource(R.string.night_until), end) {
                end = it
                prefs.edit(commit = true) { putInt("nightEnd", it) }
                changed()
            }
        }
    }
}

/** A label and a round stepper that goes round the clock one hour at a time. */
@Composable
private fun HourRow(label: String, hour: Int, onChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold))
        RoundStepper(
            String.format(java.util.Locale.ROOT, "%02d:00", hour), stringResource(R.string.hour_earlier, label), stringResource(R.string.hour_later, label),
            { onChange((hour + 23) % 24) }, { onChange((hour + 1) % 24) },
        )
    }
}

/** Settings > Inactivity: for people who live alone, or older family. Off until switched on. */
@Composable
fun InactivitySettings(prefs: SharedPreferences) {
    val context = LocalContext.current
    var hours by remember { mutableIntStateOf(Inactive.hours(prefs)) }
    var on by remember { mutableStateOf(Covert.looksOn(prefs, "inactive", false)) }
    val ask = rememberPinGate(prefs) // duress-R: off needs the PIN
    val setHours = { to: Int -> hours = to.coerceIn(3, 12); prefs.edit(commit = true) { putInt("inactiveHours", hours) } }
    PageIntro(stringResource(R.string.still_intro), how = listOf(stringResource(R.string.still_text, hours, People.who(prefs, "Z").str()), stringResource(R.string.still_hint)))
    Block {
        BlockRow(
            LineIcons.hourglass, stringResource(R.string.still_title), stringResource(R.string.still_line),
            below = { if (on) StatusPill(pluralStringResource(R.plurals.sec_inactivity_on, hours, hours), Tone.OK) else QuietPill(stringResource(R.string.off)) },
            trailing = { AccentSwitch(on, { to -> stillSwitch(context, prefs, to, ask) { on = to } }) },
        )
    }
    Block {
        BlockRow(LineIcons.clock, stringResource(R.string.still_after), stringResource(R.string.still_after_line))
        Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), horizontalArrangement = Arrangement.Center) {
            RoundStepper(
                pluralStringResource(R.plurals.hours, hours, hours), stringResource(R.string.still_shorter), stringResource(R.string.still_longer),
                { setHours(hours - 1) }, { setHours(hours + 1) },
            )
        }
    }
}

/** The night watch switch: on at once; off behind the PIN (the duress one only makes it look off, duress-R). */
internal fun nightSwitch(context: Context, prefs: SharedPreferences, to: Boolean, ask: (suspend (Boolean) -> Unit) -> Unit, shown: () -> Unit) {
    val done = { duress: Boolean ->
        Covert.set(prefs, "nightWatch", to, duress)
        shown()
        SyncService.start(context, fromBackground = false)
    }
    if (to) done(false) else ask { done(it) }
}

/** The inactivity switch, like [nightSwitch]. A question already asked goes either way, as it would for real. */
internal fun stillSwitch(context: Context, prefs: SharedPreferences, to: Boolean, ask: (suspend (Boolean) -> Unit) -> Unit, shown: () -> Unit) {
    val done = { duress: Boolean ->
        Covert.set(prefs, "inactive", to, duress)
        shown()
        if (duress) {
            prefs.edit(commit = true) { remove("inactiveAsk") }
            Notes.inactive(context, false)
        }
        inactivityChanged(context, prefs)
    }
    if (to) done(false) else ask { done(it) }
}

/** After the inactivity switch changes: switching on starts the count now; switching off drops a question already asked. */
internal fun inactivityChanged(context: Context, prefs: SharedPreferences) {
    if (Inactive.enabled(prefs)) Inactive.activity(prefs, System.currentTimeMillis())
    else {
        prefs.edit(commit = true) { remove("inactiveAsk") }
        Notes.inactive(context, false)
    }
    Watch.afterChange(context)
}

/** Settings > Automatic texts: what this phone sends by itself when something looks wrong. */
@Composable
fun AutoTextSettings(prefs: SharedPreferences) {
    PageIntro(stringResource(R.string.auto_intro), how = listOf(stringResource(R.string.auto_hint)))
    Block {
        PinBlockRow(prefs, "lowBattery", true, LineIcons.battery, stringResource(R.string.auto_battery), stringResource(R.string.auto_battery_line, LowBattery.AT))
        BlockDivider()
        PinBlockRow(prefs, "locationOff", true, LineIcons.pinOff, stringResource(R.string.auto_location), stringResource(R.string.auto_location_line))
    }
}
