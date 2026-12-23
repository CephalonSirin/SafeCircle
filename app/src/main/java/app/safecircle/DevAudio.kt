package app.safecircle

import android.Manifest
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

// DEV ONLY (M23a, live SOS audio): Settings > Testing > My SOS. Nothing here opens the microphone or sends audio: the
// only way to a real stream is a real SOS (LiveAudio.targets). Removed in the public clone.

@Composable
fun DevAudio(prefs: SharedPreferences) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var out by remember { mutableStateOf("") }
    var preview by remember { mutableIntStateOf(0) } // 1-2 sender card, 3-6 listener card
    val states = {
        val now = System.currentTimeMillis()
        val targets = LiveAudio.targets(prefs, now).map { it.id }.toSet()
        val lines = People.confirmed(prefs).map { p ->
            "${People.name(p)}${if (DevRelay.stand(p)) " (test)" else ""}: mine ${if (LiveAudio.mine(p)) "on" else "off"}, theirs ${if (LiveAudio.theirs(p)) "on" else "off"}" + // lang-ok
                (if (p.id in targets) " · may hear you now" else "") // lang-ok
        }
        (lines.ifEmpty { listOf("Nobody paired.") } + listOf( // lang-ok
            "Microphone allowed: ${SyncService.has(context, Manifest.permission.RECORD_AUDIO)}", // lang-ok
            "Your SOS running: ${Sos.active(prefs)} · mic service: ${AudioService.running}", // lang-ok
            "Listening: ${Listen.phase.value}", // lang-ok
            "TURN relay in this build: ${if (LiveAudio.urls(BuildConfig.TURN_URLS, "turn", "turns").isEmpty()) "no (STUN only)" else "yes"}", // lang-ok
        )).joinToString("\n")
    }
    SecondaryButton("Live audio: show everyone's switches", { out = states() }, Modifier.fillMaxWidth()) // lang-ok
    SecondaryButton("Test person turns live audio on / off", { // lang-ok
        scope.launch(Dispatchers.IO) {
            val p = DevRelay.standIn(context) ?: return@launch run { out = "Couldn't add the test person." } // lang-ok
            val on = !LiveAudio.theirs(p)
            p.edit(commit = true) { putBoolean("audioTheirs", on).putLong("audioTheirsAt", Messages.now()) } // as if their D arrived
            out = "Test person's switch is now ${if (on) "on" else "off"} (nothing sent).\n" + states() // lang-ok
        }
    }, Modifier.fillMaxWidth())
    SecondaryButton("My switch for the test person on / off", { // lang-ok
        scope.launch(Dispatchers.IO) {
            val p = DevRelay.standIn(context) ?: return@launch run { out = "Couldn't add the test person." } // lang-ok
            Sos.step(context) { _, o, n, _ -> LiveAudio.set(p, o, !LiveAudio.mine(p), n) } // the test person has no number: nothing leaves
            out = "Your switch for the test person is now ${if (LiveAudio.mine(p)) "on" else "off"}.\n" + states() // lang-ok
        }
    }, Modifier.fillMaxWidth())
    SecondaryButton("Preview: your SOS card, waiting / 2 listening", { preview = if (preview == 1) 2 else 1 }, Modifier.fillMaxWidth()) // lang-ok
    SecondaryButton("Preview: listening card (connecting, live, failed, stopped)", { preview = 3 }, Modifier.fillMaxWidth()) // lang-ok
    SecondaryButton("Signalling check (no network)", { out = signallingCheck() }, Modifier.fillMaxWidth()) // lang-ok
    Text(
        "No practice button streams sound: a practice alert isn't a running SOS, and live audio only ever starts with a real one. " + // lang-ok
            "To hear it for real, both phones turn it on for each other, then one starts an SOS and the other opens it.", // lang-ok
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (out.isNotEmpty()) Text(out, style = MaterialTheme.typography.bodyMedium)
    if (preview != 0) Dialog({ preview = 0 }) {
        Surface(color = StatusAlarm, contentColor = Color.White, shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Preview · tap outside to close", style = MaterialTheme.typography.labelLarge) // lang-ok
                if (preview <= 2) SenderCard(if (preview == 2) 2 else 0, 0.4f)
                else {
                    var on by remember { mutableStateOf(true) }
                    Listen.Phase.entries.filter { it != Listen.Phase.OFF }.forEach { ListenerCard("Test person", it, 0.5f, on, { on = it }, {}, {}) } // lang-ok
                    ListenerCard("Test person", Listen.Phase.OFF, 0f, on, { on = it }, {}, {}) // lang-ok
                }
            }
        }
    }
}

/** Seals a made-up SDP the way a real offer goes, and checks size, fingerprint and that a tampered one is refused. */
private fun signallingCheck(): String {
    val key = randomBytes(32)
    val fp = (1..32).joinToString(":") { String.format(java.util.Locale.ROOT, "%02X", it) }
    val sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=fingerprint:sha-256 $fp\r\na=recvonly\r\n" // lang-ok
    val wire = Messages.seal(key, 'F', LiveAudio.body("abcdEFGH", 'o', sdp), plain = LiveAudio.PLAIN)
    val back = LiveAudio.parse(Messages.open(key, wire, LiveAudio.PLAIN), Messages.now())
    val other = Messages.open(randomBytes(32), wire, LiveAudio.PLAIN)
    return listOf( // lang-ok
        "Relay length: ${Relay.payload(wire).length} (rules want 4134)", // lang-ok
        "Opens with the pair key: ${back != null} · fingerprint kept: ${back?.sdp?.let(LiveAudio::fingerprint) == fp}", // lang-ok
        "Opens with another key: ${other != null} (must be false)", // lang-ok
    ).joinToString("\n")
}
