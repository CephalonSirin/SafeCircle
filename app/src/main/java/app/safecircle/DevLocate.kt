package app.safecircle

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

/** DEV ONLY (Settings > Testing > Check-ins): how exact and fresh this phone's fixes are. Never shows coordinates. */
@Composable
fun DevLocate(run: (suspend () -> String) -> Any) {
    val context = LocalContext.current
    SecondaryButton("Get a precise fix now (only this phone)", { run { DevFixes.preciseFix(context) } }, Modifier.fillMaxWidth()) // lang-ok: dev-only Testing page
    SecondaryButton("Last 10 saved fixes: accuracy and age", { run { DevFixes.lastFixes(context) } }, Modifier.fillMaxWidth()) // lang-ok: dev-only Testing page
}

object DevFixes {
    suspend fun preciseFix(context: Context): String {
        val start = SystemClock.elapsedRealtime()
        val loc = Locate.fresh(context) ?: return "No fix within ${Locate.WAIT_MS / 1000} s (location off, no permission, or no sky)." // lang-ok: dev-only Testing page
        val took = (SystemClock.elapsedRealtime() - start) / 100 / 10.0
        val acc = if (loc.hasAccuracy()) "${loc.accuracy.toInt()} m" else "accuracy unknown" // lang-ok: dev-only Testing page
        val via = if (Locate.play(context)) "Play services" else "Android" // lang-ok: dev-only Testing page
        val age = (System.currentTimeMillis() - loc.time) / 1000
        return "Precise fix: $acc, provider ${loc.provider} ($via), ${age} s old, took $took s. Not saved, not sent." + // lang-ok: dev-only Testing page
            "\nWhat a check-in would carry now: ${Locate.best(context)?.let { line(it, System.currentTimeMillis()) } ?: "no saved fix"}." // lang-ok: dev-only Testing page
    }

    suspend fun lastFixes(context: Context): String {
        val now = System.currentTimeMillis()
        val fixes = Db.get(context).fixes().latest(10)
        if (fixes.isEmpty()) return "No saved fixes yet." // lang-ok: dev-only Testing page
        val pick = Locate.pick(Db.get(context).fixes().latest(Locate.CANDIDATES))
        return "Newest first (* = what a check-in would carry):\n" + fixes.joinToString("\n") { (if (it.id == pick?.id) "* " else "  ") + line(it, now) } // lang-ok: dev-only Testing page
    }

    private fun line(f: Fix, now: Long) =
        "${clock(f.time)} · ${if (f.accuracy < 0) "accuracy unknown" else "${f.accuracy.toInt()} m"} · ${(now - f.time) / 1000} s ago" + // lang-ok: dev-only Testing page
            if (Locate.good(f.accuracy)) "" else " (rough)"
}
