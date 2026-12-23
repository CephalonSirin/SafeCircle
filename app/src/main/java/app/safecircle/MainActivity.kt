package app.safecircle

import android.os.Build
import android.content.SharedPreferences
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        DevTimings.opened()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false) // the Recents thumbnail would show people's spots
        val prefs = getSharedPreferences("safecircle", MODE_PRIVATE)
        setContent { SafeCircleTheme { App(prefs) } }
    }
}

/**
 * Wipes every pairing, PINs and location history behind the PIN. Everyone is told first (best effort: with no
 * signal it's lost along with everything else): the real PIN sends an "unpaired" notice, the duress PIN looks the
 * same on this phone but sends a hidden duress alert instead, to the same people.
 */
@Composable
private fun ResetScreen(prefs: SharedPreferences, close: () -> Unit, wiped: () -> Unit) {
    val context = LocalContext.current
    var sure by remember { mutableStateOf(false) }
    val partner = Covert.shown(prefs).takeIf { it.isNotEmpty() }?.let { People.names(it) }
    BackHandler(onBack = close)
    if (sure) {
        PinEntry(prefs, onBack = close, title = stringResource(R.string.reset_pin), red = false) { duress ->
            // Not cancellable: leaving this screen halfway must not leave a half-wiped app.
            withContext(NonCancellable + Dispatchers.IO) {
                // Both go to everyone (row "U" is for all), so the duress one leaves the same trace.
                runCatching { Sos.step(context) { p, o, n, c -> if (duress) Sos.startHidden(p, o, n, c, "U", Outbox.TEXT) else queueText(p, o, 'U', c.encode(), n, via = Outbox.TEXT) } }
                runCatching { Photos.setMine(context, null) } // out of everyone's room while still connected (best effort)
                SyncService.stop(context)
                Db.get(context).clearAllTables() // location history, history lines and anything still waiting to send
                NotificationManagerCompat.from(context).cancelAll() // "Are you OK?", trip, partner alerts: nothing to open any more
                Siren.stopAll()
                val disguised = Discreet.on(prefs)
                prefs.edit(commit = true) { clear() }
                Photos.wipe(context)
                if (disguised) runCatching { Discreet.apply(context, false) } // the switch is off now, so the icon must be too
                runCatching { com.google.firebase.auth.FirebaseAuth.getInstance().signOut() } // the next pairing gets a new anonymous id
            }
            clearMapCache(context)
            wiped()
        }
        return
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.reset_title), style = MaterialTheme.typography.headlineMedium)
        Text(
            if (partner != null) stringResource(R.string.reset_text_paired, partner.str()) else stringResource(R.string.reset_text),
            style = MaterialTheme.typography.bodyLarge,
        )
        MainButton(stringResource(R.string.continue_), { sure = true }, Modifier.fillMaxWidth())
        SecondaryButton(stringResource(R.string.cancel), close, Modifier.fillMaxWidth())
    }
}

@Composable
private fun App(prefs: SharedPreferences) {
    var onboarded by remember { mutableStateOf(prefs.getBoolean("onboarded", false)) }
    var name by remember { mutableStateOf(prefs.getString("name", "") ?: "") }
    var screen by rememberSaveable { mutableStateOf("home") }
    var liveId by rememberSaveable { mutableStateOf("") } // whose live map is open
    var personId by rememberSaveable { mutableStateOf("") } // whose page is open
    var liveBack by rememberSaveable { mutableStateOf("home") } // where Live view's back arrow goes
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // Every time the app is opened (and when onboarding finishes): brings back a service Samsung or Task Manager killed.
    LifecycleResumeEffect(onboarded) {
        SyncService.start(context, fromBackground = false)
        LiveAudio.sync(context) // m23a-W: an SOS still running (after a restart, say) gets its live audio back
        onPauseOrDispose { }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        // Deeper screens slide in from the right; back slides the other way.
        Swap(if (onboarded) screen else "onboarding", { when (it) { "home", "onboarding" -> 0; "reset", "personSettings", "live" -> 2; else -> 1 } }) { shown ->
            when {
                shown == "onboarding" -> Onboarding(prefs) { n, pin, duress ->
                    scope.launch {
                        val pins = withContext(Dispatchers.Default) { Pins.create(pin, duress) }
                        prefs.edit {
                            putString("pins", pins.encode())
                            putString("name", n)
                            putBoolean("onboarded", true)
                        }
                        name = n
                        onboarded = true
                        // Tell the first person what their circle gets, so their phone only expects that.
                        launch(Dispatchers.IO) { Sos.step(context) { _, o, t, c -> People.confirmed(prefs).forEach { People.announce(it, o, t, c) } } }
                    }
                }
                shown == "home" -> Home(
                    prefs, name,
                    onHistory = { screen = "history" }, onSettings = { screen = "settings" }, onHealth = { screen = "health" }, onPause = { screen = "pause" },
                    onPeople = { screen = "people" },
                    onJourney = { screen = "journey" },
                    onPerson = {
                        personId = it
                        screen = "person"
                    },
                )
                shown == "person" -> PersonScreen(
                    remember(personId) { People.get(prefs, personId) },
                    onLive = {
                        liveId = personId
                        liveBack = "person"
                        screen = "live"
                    },
                    onSettings = { screen = "personSettings" },
                ) { screen = "home" }
                shown == "personSettings" -> PeopleScreen(prefs, start = "person:$personId") { screen = "person" }
                shown == "journey" -> JourneyScreen(prefs) { screen = "home" }
                shown == "live" -> LiveScreen(People.get(prefs, liveId)) { screen = liveBack }
                shown == "people" -> PeopleScreen(prefs) { screen = "home" }
                shown == "pause" -> PauseScreen(prefs) { screen = "home" }
                shown == "reset" -> ResetScreen(prefs, close = { screen = "settings" }) {
                    name = ""
                    onboarded = false
                    screen = "home"
                }
                shown == "history" -> HistoryScreen(prefs) { screen = "home" }
                shown == "health" -> SettingsScreen(prefs, start = "health", onTrip = { screen = "home" }, onReset = { screen = "reset" }) { screen = "home" }
                else -> SettingsScreen(prefs, onTrip = { screen = "home" }, onReset = { screen = "reset" }) { screen = "home" }
            }
        }
    }
}
