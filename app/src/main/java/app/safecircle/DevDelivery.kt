package app.safecircle

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** DEV ONLY (Settings > Testing > Internet): delivery speed and the overhaul's delivery fixes. Nothing personal is shown. */
object DevDelivery {
    /** Time to the server and to [who]'s phone taking a sealed ping their app ignores. */
    suspend fun relayPing(who: PersonPrefs): String {
        val start = System.currentTimeMillis()
        val written = CompletableDeferred<Long>()
        val picked = CompletableDeferred<Long>()
        if (!RelayLink.ping(who.id, { written.complete(it) }, { picked.complete(it) })) return "Not connected to the internet relay yet. Try again in a few seconds."
        val w = withTimeoutOrNull(20_000) { written.await() } ?: return "The server didn't confirm within 20 s (this phone's connection may be down)."
        val p = withTimeoutOrNull(60_000) { picked.await() }
            ?: return "Server ${w - start} ms. ${People.name(who)}'s phone didn't take it within 60 s: its connection may be asleep or off."
        return "Server ${w - start} ms, ${People.name(who)}'s phone took it after ${p - start} ms."
    }

    /** Sends what's due now, then lists what still waits: types and ages only, never content or numbers. */
    suspend fun outbox(context: Context): String {
        Sms.flush(context)
        val now = System.currentTimeMillis()
        val rows = Db.get(context).outbox().all()
        if (rows.isEmpty()) return "Flushed. Nothing waiting."
        val lines = rows.joinToString("\n") { o ->
            val how = if (o.via == Outbox.DATA) "hidden" else "text"
            val got = if (o.sentAt > 0) ", waiting for its receipt" else ""
            "${o.type}${if (o.relayFirst) " (repeat)" else ""} · ${(now - o.created) / 1000} s old · tried ${o.tries}× · $how$got"
        }
        val wake = Sms.nextWake.takeIf { it > 0 }?.let { "Next try by itself at ${clock(it)} (+${(it - now) / 1000} s)." } ?: "Nothing waits on a timer (internet-only or over a limit)."
        return "Flushed. Still waiting:\n$lines\n$wake"
    }

    /** The restart rule on a scratch copy: an armed countdown, a pretend restart, the countdown again. Nothing is sent. */
    fun restart(context: Context): String {
        val p = context.getSharedPreferences("dev_delivery", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        p.edit(commit = true) { putLong("sosArmed", now - 3 * 60_000) } // armed 3 minutes ago, before the "restart"
        val restarted = Sos.rearmAfterRestart(p, now, 40_000) // the phone has been on for 40 s
        val left = Sos.countdownMs(context.prefs()) / 1000
        p.edit(commit = true) { clear() }
        return if (restarted) "Countdown armed before a pretend restart: it starts again now, with your $left s to cancel, then sends. (Before the fix it sent at once.) Nothing was sent."
        else "The rule didn't restart it: tell the developer."
    }

    /** The journey rule on a scratch copy: 30 minutes, the clock goes back an hour after 10. */
    fun journeyClock(context: Context): String {
        val p = context.getSharedPreferences("dev_delivery", Context.MODE_PRIVATE)
        val t0 = System.currentTimeMillis()
        val up = android.os.SystemClock.elapsedRealtime()
        Trip.start(p, t0, 30 * 60_000L)
        Trip.resync(p, t0, up, 1)
        Trip.resync(p, t0 + 10 * 60_000 - 3600_000, up + 10 * 60_000, 1)
        val inMin = (Trip.due(p) - (t0 + 10 * 60_000 - 3600_000)) / 60_000
        p.edit(commit = true) { clear() }
        return "Journey of 30 min, clock moved back an hour after 10: still due in $inMin min (it would have been 80). Nothing was started."
    }
}

/** The delivery test cards (agent B), shown in Settings > Testing > Internet. [show] puts the result on the page. */
@Composable
fun DeliveryTests(prefs: SharedPreferences, show: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val run = { job: suspend () -> String ->
        show("…")
        scope.launch(Dispatchers.IO) { show(job()) }
    }
    val real = People.confirmed(prefs).filter { !DevRelay.stand(it) }
    real.forEach { who ->
        val name = People.name(who)
        Card("Measure relay delivery to $name", "Sends $name's phone a sealed ping their app takes silently: how long to the server, and to their phone. Nothing shows on their phone, but it counts as a sign of life there (resets their missed check-in clock).", "Sends for real", Tone.WARN) {
            run { DevDelivery.relayPing(who) }
        }
    }
    Card("Flush the outbox and show what's waiting", "Sends anything due now, then lists what still waits (type, age, tries, how) and when it tries again by itself. No content.", "Only this phone", Tone.OK) {
        run { DevDelivery.outbox(context) }
    }
    Card("Simulate a restart during the SOS countdown", "Runs the restart rule on a scratch copy: the countdown comes back with a cancel chance instead of sending at once. No texts.", "Only this phone", Tone.OK) {
        show(DevDelivery.restart(context))
    }
    Card("Simulate a clock change during a journey", "Runs the journey timer on a scratch copy while the clock moves back an hour. Nothing is started.", "Only this phone", Tone.OK) {
        show(DevDelivery.journeyClock(context))
    }
    Card("Inactivity with nobody to tell", "Shows the notification you get when the phone was still, the check went unanswered, and no circle gets the alert.", "Only this phone", Tone.OK) {
        Notes.inactiveNobody(context)
        show("Shown.")
    }
}

@Composable
private fun Card(title: String, what: String, reach: String, tone: Tone, onClick: () -> Unit) {
    Surface(
        onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLowest, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StatusPill(reach, tone)
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(what, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
