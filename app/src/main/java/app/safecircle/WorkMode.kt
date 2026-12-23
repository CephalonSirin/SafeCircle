package app.safecircle

import android.app.TimePickerDialog
import android.content.SharedPreferences
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.Composable
import kotlinx.coroutines.launch
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import java.time.Instant
import java.time.ZoneId

/**
 * Work mode: someone's SOS only buzzes ([Siren]). On until switched off, or until a set time. The time is checked
 * on every read, so an SOS after it rings out loud even if the alarm that clears the switch ([Watch]) comes late.
 */
object WorkMode {
    fun on(prefs: SharedPreferences, now: Long = System.currentTimeMillis()) =
        prefs.getBoolean("workMode", false) && until(prefs).let { it == 0L || it - now in 1..Pause.MAX_MS } // further off: the clock moved back, so it rings

    /** When it ends by itself; 0 = when it's switched off. */
    fun until(prefs: SharedPreferences) = prefs.getLong("workUntil", 0)

    fun start(prefs: SharedPreferences, until: Long) = prefs.edit(commit = true) { putBoolean("workMode", true).putLong("workUntil", until) }

    fun stop(prefs: SharedPreferences) = prefs.edit(commit = true) { putBoolean("workMode", false).remove("workUntil") }

    /** It's over, and an SOS still buzzing since then goes on buzzing: the owner chose not to have it ring out. */
    fun staysQuiet(prefs: SharedPreferences, now: Long = System.currentTimeMillis()) = !on(prefs, now) && !prefs.getBoolean("workEndRing", true)

    fun nextAt(prefs: SharedPreferences) = until(prefs).takeIf { it > 0 && prefs.getBoolean("workMode", false) }

    fun expire(prefs: SharedPreferences, now: Long) {
        if (nextAt(prefs) != null && !on(prefs, now)) stop(prefs)
    }

    /** The next time the clock shows [h]:[m]. */
    fun nextTime(h: Int, m: Int, now: Long, zone: ZoneId) = NightWindow.nextHour(h, now - m * 60_000L, zone) + m * 60_000L
}

/**
 * Asks how long Work mode stays on, in a sheet from below: three big answers with the time each one ends, then a picked
 * time or no end. A tap on an answer switches it on; while it's on, the sheet can also end it. [close] runs once it's gone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkSheet(prefs: SharedPreferences, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val opened = remember { System.currentTimeMillis() }
    val on = remember { WorkMode.on(prefs) }
    val until = remember { WorkMode.until(prefs) }
    val leave: () -> Unit = { scope.launch { sheet.hide() }.invokeOnCompletion { close() } }
    val start = { until: Long ->
        WorkMode.start(prefs, until)
        Watch.schedule(context) // the alarm that ends it
        leave()
    }
    ModalBottomSheet(close, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.scrollWithBar().padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconCircle(LineIcons.speakerOff, 44)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.work_ask), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
                    Text(
                        when {
                            !on -> stringResource(R.string.work_sheet_line)
                            until > 0 -> stringResource(R.string.work_now_until, clock(until))
                            else -> stringResource(R.string.work_now)
                        },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(1, 4, 8).forEach { h -> // counts from the tap
                    HoursTile(h, clock(opened + h * 3600_000L), Modifier.weight(1f).fillMaxHeight()) { start(System.currentTimeMillis() + h * 3600_000L) }
                }
            }
            Block {
                BlockRow(LineIcons.clock, stringResource(R.string.journey_pick_time), "", onClick = {
                    val zone = ZoneId.systemDefault()
                    // Starts an hour from now: OK without changing it would otherwise mean this time tomorrow.
                    val t = Instant.ofEpochMilli(System.currentTimeMillis() + 3600_000L).atZone(zone)
                    TimePickerDialog(context, { _, h, m -> start(WorkMode.nextTime(h, m, System.currentTimeMillis(), zone)) }, t.hour, t.minute, true).show()
                }, trailing = { Chevron() })
                BlockDivider()
                BlockRow(LineIcons.speakerOff, stringResource(R.string.work_forever), "", onClick = { start(0) })
                if (on) {
                    BlockDivider()
                    BlockRow(LineIcons.speaker, stringResource(R.string.work_end), stringResource(R.string.work_end_line), onClick = { WorkMode.stop(prefs); leave() })
                }
            }
        }
    }
}

/** "4 / hours / until 22:15": one of the big answers. */
@Composable
private fun HoursTile(h: Int, until: String, modifier: Modifier, onClick: () -> Unit) {
    val a = LocalAccent.current
    Surface(onClick, modifier, shape = MaterialTheme.shapes.extraLarge, color = a.bg, contentColor = a.ink) {
        Column(Modifier.padding(horizontal = 6.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("$h", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.ExtraBold)
            Text(pluralStringResource(R.plurals.work_hours, h), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.until_time, until), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
    }
}

/** The Work mode row in Settings: switching it on asks for how long; while it's on, a tap on the row changes that. */
@Composable
fun WorkModeRow(prefs: SharedPreferences) {
    var on by remember { mutableStateOf(WorkMode.on(prefs)) }
    var until by remember { mutableLongStateOf(WorkMode.until(prefs)) }
    var asking by remember { mutableStateOf(false) }
    DisposableEffect(prefs) { // the tile or the timer can change it while this page is open
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, _ ->
            on = WorkMode.on(p)
            until = WorkMode.until(p)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val line = when {
        !on -> stringResource(R.string.alarms_work_text)
        until > 0 -> stringResource(R.string.work_on_until, clock(until))
        else -> stringResource(R.string.work_on_forever)
    }
    BlockRow(LineIcons.speakerOff, stringResource(R.string.tile_work), line, onClick = if (on) ({ asking = true }) else null, trailing = {
        AccentSwitch(on, { if (it) asking = true else WorkMode.stop(prefs) })
    })
    if (asking) WorkSheet(prefs) { asking = false }
}

/** Only the question, over whatever is on screen: opened by the quick-settings tile. */
class WorkActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { SafeCircleTheme { WorkSheet(prefs(), ::finish) } }
    }
}
