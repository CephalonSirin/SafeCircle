package app.safecircle

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** DEV ONLY (Settings > Testing > My SOS, M23b): which relay live audio would use now. Never shows credentials. */
@Composable
fun DevTurn(run: (suspend () -> String) -> Any) {
    SecondaryButton("Relay check", {
        run {
            val (ice, source) = Turn.ice()
            val name = when (source) {
                Turn.Source.CLOUDFLARE -> "Cloudflare"
                Turn.Source.METERED -> "Metered"
                Turn.Source.STUN_ONLY -> "STUN only"
            }
            val worker = if (BuildConfig.TURN_WORKER_URL.isBlank()) "no Worker in this build" else "Worker set"
            "Relay: $name, ${ice.size} server entries, ${ice.sumOf { it.urls.size }} addresses ($worker)."
        }
    }, Modifier.fillMaxWidth())
}
