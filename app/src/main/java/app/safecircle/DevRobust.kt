package app.safecircle

import android.content.SharedPreferences
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit

// DEV ONLY (overhaul D, robustness): Settings > Testing > Check-ins. Only this phone; nothing is sent. Removed in the public clone.

/** Every Health check with its state, as the Health page would judge it right now. */
fun healthLines(s: HealthState) = listOf( // lang-ok: dev-only
    "Someone paired" to s.paired, "Location on" to s.locationOn, "Precise location" to s.preciseLocation, // lang-ok
    "Location all the time" to s.alwaysLocation, "Service running" to s.serviceRunning, "Texts allowed" to s.sms, // lang-ok
    "Texts going out" to (s.smsFail == null), "Exact alarms" to s.exactAlarms, "Battery unrestricted" to s.batteryFree, // lang-ok
    "Not background-restricted" to s.backgroundOk, "No check-in gap today" to (s.sleptFrom == 0L), "Permissions kept" to s.permsKept, // lang-ok
    "Notifications on" to s.notifications, "Alert channels on" to s.alertChannels, "Full-screen alerts" to s.fullScreen, // lang-ok
    "Clocks agree" to !s.partnerClockOff, "Hidden texts work" to !s.hiddenGaveUp, "Play services" to s.playServices, // lang-ok
    "Internet relay up" to !s.relayDown, // lang-ok
).joinToString("\n") { (name, ok) -> (if (ok) "OK   " else "FIX  ") + name } // lang-ok

@Composable
fun DevRobust(prefs: SharedPreferences) {
    val context = LocalContext.current
    var out by remember { mutableStateOf("") }
    SecondaryButton("Run Health now: every check", { out = healthLines(Health.read(context)) }, Modifier.fillMaxWidth()) // lang-ok
    SecondaryButton("What would stop sharing on this phone", { // lang-ok
        val p = runBlocking(Dispatchers.IO) { Health.problems(context) }.map { "• " + it.title.get(context) } // dev only: a tap, blocking is fine
        val now = System.currentTimeMillis()
        val extra = listOfNotNull(
            "• Paused until ${clock(Pause.until(prefs))}".takeIf { Pause.active(prefs, now) }, // lang-ok
            "• Relay switched off in Settings".takeIf { !Relay.enabled(prefs) }, // lang-ok
            "• Relay: ${RelayLink.error}".takeIf { RelayLink.error != null }, // lang-ok
        )
        out = (p + extra).ifEmpty { listOf("Nothing: sharing should keep running.") }.joinToString("\n") // lang-ok
    }, Modifier.fillMaxWidth())
    SecondaryButton("Show \"SafeCircle was stopped\" (3 h ago)", { // lang-ok
        val now = System.currentTimeMillis()
        prefs.edit(commit = true) { putLong("sleptFrom", now - 3 * 3600_000L).putLong("sleptSeen", now) }
        out = "Health now says SafeCircle was stopped from ${clock(now - 3 * 3600_000L)}. Its button clears it." // lang-ok
    }, Modifier.fillMaxWidth())
    if (out.isNotEmpty()) Text(out, style = MaterialTheme.typography.bodyMedium)
}
