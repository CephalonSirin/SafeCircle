package app.safecircle

import android.content.SharedPreferences
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.core.content.edit
import java.util.Locale

// ---- Rules (Android-free, unit-tested) ----

/** The one-time screen that says what a feature will do, the first time someone uses it. */
object Intro {
    enum class Feature { NIGHT, JOURNEY, PLACES, LIVE }

    private fun key(f: Feature) = "intro." + f.name.lowercase(Locale.ROOT)
    fun due(prefs: SharedPreferences, f: Feature) = !prefs.getBoolean(key(f), false)
    fun seen(prefs: SharedPreferences, f: Feature) = prefs.edit { putBoolean(key(f), true) }
    fun reset(prefs: SharedPreferences) = prefs.edit { Feature.entries.forEach { remove(key(it)) } }

    /**
     * The numbered "what happens" lines, from real state: [who] = the names that get this feature's messages
     * (People.names, "nobody" if none), [start]/[end] = the night window's hours (night watch only), [them] = the person (live view).
     */
    fun steps(f: Feature, who: Txt = txt(R.string.nobody), start: Int = 23, end: Int = 6, them: String = ""): List<Txt> {
        val nobody = People.nobody(who)
        val one = who.id == R.string.names_one
        return when (f) {
            Feature.NIGHT -> listOf(
                txt(R.string.intro_night_1, String.format(Locale.ROOT, "%02d:00", start), String.format(Locale.ROOT, "%02d:00", end)),
                if (nobody) txt(R.string.intro_night_2_nobody, NightWatch.MOVE_M.toInt()) else txt(R.string.intro_night_2, NightWatch.MOVE_M.toInt(), who),
            ) + listOfNotNull(txt(R.string.intro_night_3, (NightWatch.ASK_MS / 60_000).toInt()).takeIf { !nobody })
            Feature.JOURNEY -> listOf(
                txt(R.string.intro_journey_1),
                txt(R.string.intro_journey_2, (Journey.STOP_MS / 60_000).toInt()),
                if (nobody) txt(R.string.intro_journey_3_nobody)
                else txt(if (one) R.string.intro_journey_3_one else R.string.intro_journey_3_many, (Trip.GRACE_MS / 60_000).toInt(), who),
            )
            Feature.PLACES -> listOf(
                txt(R.string.intro_places_1),
                if (nobody) txt(R.string.intro_places_2_nobody) else txt(if (one) R.string.intro_places_2_one else R.string.intro_places_2_many, who),
                txt(R.string.intro_places_3),
            )
            Feature.LIVE -> listOf(txt(R.string.intro_live_1, them), txt(R.string.intro_live_2))
        }
    }
}

// ---- Screens ----

/** A line icon inside a dashed ring: the small drawing on intros and empty states. */
@Composable
internal fun Drawing(icon: ImageVector, size: Dp = 112.dp) {
    val c = MaterialTheme.colorScheme.onSurface
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            drawCircle(c.copy(alpha = 0.45f), radius = this.size.minDimension / 2 - 2.dp.toPx(), center = Offset(this.size.width / 2, this.size.height / 2),
                style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 6.dp.toPx()))))
        }
        Icon(icon, null, Modifier.size(size * 0.42f), tint = c)
    }
}

/** The first-time screen: drawing, title, one line, numbered steps, one main action and "Not now". */
@Composable
fun IntroScreen(icon: ImageVector, title: String, lead: String, steps: List<Txt>, go: String, onGo: () -> Unit, onClose: () -> Unit, skip: (() -> Unit)? = null) {
    androidx.activity.compose.BackHandler(onBack = onClose)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton(onClose) { Icon(Icons.Filled.Close, stringResource(R.string.close)) }
            }
            Column(Modifier.weight(1f).scrollWithBar()) {
                Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) { Drawing(icon) }
                Spacer(Modifier.height(16.dp))
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge)
                Text(lead, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(Modifier.padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    steps.forEachIndexed { i, s ->
                        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Surface(Modifier.size(28.dp), shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                                Box(contentAlignment = Alignment.Center) { Text("${i + 1}", style = MaterialTheme.typography.labelLarge) }
                            }
                            Text(s.str(), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
            MainButton(go, onGo, Modifier.fillMaxWidth().padding(top = 16.dp))
            if (skip != null) TextButton(skip, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.not_now)) }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** Nothing to show yet: a small drawing, one line and, when there's something to do, one action. */
@Composable
fun EmptyState(icon: ImageVector, title: String, line: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
    Column(modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Drawing(icon, 80.dp)
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(line, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (action != null) MainButton(action, onAction, Modifier.padding(top = 6.dp))
    }
}
