package app.safecircle

import android.content.Context
import android.os.Process
import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * DEV ONLY (overhaul-C): how fast the screens are, in memory only (nothing logged, nothing saved). Home reports its
 * first frame and each update; the Testing buttons below read them. Removed with DevRelay.kt in the public clone
 * (Home's two calls then go too).
 */
object DevTimings {
    @Volatile var openedAt = 0L // uptime ms, MainActivity.onCreate
    @Volatile var openToFrameMs = -1L // MainActivity created -> Home's first frame
    @Volatile var processToFrameMs = -1L // process start -> Home's first frame (a true cold start only)
    @Volatile var lastUpdateMs = -1L // Home saw new data -> that frame on screen
    @Volatile var insertToHomeMs = -1L // a dev insert below -> Home showing it
    @Volatile private var insertedAt = 0L
    @Volatile private var framed = false

    fun opened() {
        openedAt = SystemClock.uptimeMillis()
        framed = false
    }

    fun firstFrame() {
        if (framed) return
        framed = true
        val now = SystemClock.uptimeMillis()
        if (openedAt > 0) openToFrameMs = now - openedAt
        // Only when the process was started for this opening (not kept alive by the location service).
        val start = Process.getStartUptimeMillis()
        if (openedAt - start in 0..5_000) processToFrameMs = now - start
    }

    fun inserted() {
        insertedAt = SystemClock.uptimeMillis()
    }

    /** Home drew a frame with data it saw change at [changedAt] (uptime ms). */
    fun shown(changedAt: Long) {
        val now = SystemClock.uptimeMillis()
        lastUpdateMs = now - changedAt
        if (insertedAt > 0) {
            insertToHomeMs = now - insertedAt
            insertedAt = 0
        }
    }

    fun report() = listOf( // lang-ok: dev only
        "App opened to first Home frame: ${ms(openToFrameMs)}", // lang-ok
        "Cold start (process) to first Home frame: ${ms(processToFrameMs)}", // lang-ok
        "Last Home update (new data to frame): ${ms(lastUpdateMs)}", // lang-ok
        "Test insert to Home showing it: ${ms(insertToHomeMs)}", // lang-ok
    ).joinToString("\n")

    private fun ms(v: Long) = if (v < 0) "not yet" else "$v ms" // lang-ok
}

/** DEV ONLY: the screen-speed buttons on Settings > Testing (People tab). */
@Composable
fun DevScreens(context: Context) {
    var said by remember { mutableStateOf("") }
    val later = { what: String, job: suspend (PersonPrefs) -> Unit ->
        said = "Go to Home now: in 5 seconds $what." // lang-ok
        RelayLink.scope.launch { // not this page's scope: going to Home as asked would cancel it
            delay(5_000)
            val who = DevRelay.standIn(context) ?: return@launch run { said = "Couldn't add the test person." } // lang-ok
            DevTimings.inserted()
            job(who)
            said = "Done. Come back and tap \"Show screen timings\"." // lang-ok
        }
    }
    Text("Screen speed", style = MaterialTheme.typography.titleMedium) // lang-ok
    SecondaryButton("Show screen timings", { said = DevTimings.report() }, Modifier.fillMaxWidth()) // lang-ok
    SecondaryButton("Insert a fake check-in from the test person in 5 s", { // lang-ok
        later("the test person checks in (their row and pin update at once)") { DevRelay.pretend(context, it, 'C') } // lang-ok
    }, Modifier.fillMaxWidth())
    SecondaryButton("Insert a fake route point from the test person in 5 s", { // lang-ok
        later("their pin moves about 600 m north-east of you") { who -> // lang-ok
            val fix = Db.get(context).fixes().latest(1).firstOrNull() ?: return@later
            RelayLink.keepTrail(context.applicationContext, who.id, listOf(TrailPoint(who.id, Messages.now(), fix.lat + 0.004, fix.lon + 0.004)))
        }
    }, Modifier.fillMaxWidth())
    if (said.isNotEmpty()) Text(said, style = MaterialTheme.typography.bodyMedium)
}
