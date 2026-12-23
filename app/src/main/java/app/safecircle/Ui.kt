package app.safecircle

import android.content.SharedPreferences
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.delay

/*
 * Motion: quick and quiet. Things that respond to a tap start fast and settle (strong ease-out); exits are faster
 * than entrances; nothing bounces. Android's "Remove animations" setting scales all of these to zero.
 */
val EaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

/**
 * Swaps whole screens: going deeper slides in a little from the right, going back from the left, with a fade.
 * [depth] says how deep a state is, so the direction is right whichever way the user goes.
 */
@Composable
fun <T> Swap(state: T, depth: (T) -> Int, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    AnimatedContent(
        state, modifier,
        transitionSpec = {
            val d = if (depth(targetState) >= depth(initialState)) 1 else -1
            (slideInHorizontally(tween(320, easing = EaseOut)) { it * d / 6 } + fadeIn(tween(220, 40))) togetherWith
                (slideOutHorizontally(tween(200, easing = EaseOut)) { -it * d / 10 } + fadeOut(tween(140)))
        },
        label = "swap",
    ) { content(it) }
}

/** Shrinks a pressable thing a touch while the finger is down: the app heard you. */
@Composable
fun Modifier.pressScale(source: MutableInteractionSource, pressed: Float = 0.97f): Modifier {
    val down by source.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) pressed else 1f, tween(if (down) 100 else 200, easing = EaseOut), label = "press")
    return graphicsLayer { scaleX = s; scaleY = s }
}

/** The one main action on a screen. */
@Composable
fun MainButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val source = remember { MutableInteractionSource() }
    Button(onClick, modifier.heightIn(min = 56.dp).pressScale(source), enabled = enabled, interactionSource = source, colors = ButtonDefaults.buttonColors(pillColor(), Color.White)) {
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

/** Any other action: quiet, filled with a soft neutral. */
@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val source = remember { MutableInteractionSource() }
    FilledTonalButton(onClick, modifier.heightIn(min = 52.dp).pressScale(source), enabled = enabled, interactionSource = source) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** A raised block of related content: one level up from the page, a hairline edge, no shadow. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

enum class Tone { OK, WARN, ALARM }

/** Colour, icon and words together, so status never relies on colour alone. */
@Composable
fun StatusPill(text: String, tone: Tone, icon: ImageVector? = if (tone == Tone.OK) Icons.Filled.Check else Icons.Filled.Warning) {
    val s = LocalStatus.current
    val fg by animateColorAsState(when (tone) { Tone.OK -> s.ok; Tone.WARN -> s.warn; Tone.ALARM -> s.alarmText }, tween(300), label = "pill")
    val bg by animateColorAsState(when (tone) { Tone.OK -> s.okBg; Tone.WARN -> s.warnBg; Tone.ALARM -> s.alarmBg }, tween(300), label = "pillBg")
    Row(
        Modifier.background(bg, CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(14.dp), tint = fg)
        Text(text, color = fg, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

/** A small dot in a status colour that changes colour smoothly. */
@Composable
fun StatusDot(color: Color, size: Int = 10) {
    val c by animateColorAsState(color, tween(400), label = "dot")
    Box(Modifier.size(size.dp).background(c, CircleShape))
}

/**
 * A number that goes up whenever [prefs] change (a text arrived or went out: instantly), when the screen comes back
 * into view, and every [everyMs] for the "min ago" labels (0 = never). Read it as the key of whatever shows prefs.
 */
@Composable
fun rememberPrefsTick(prefs: SharedPreferences, everyMs: Long = 30_000): Int {
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> tick++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    if (everyMs > 0) LaunchedEffect(everyMs) {
        while (true) {
            delay(everyMs)
            tick++
        }
    }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }
    return tick
}

/**
 * Dots for a PIN. Not PasswordVisualTransformation and not KeyboardType.NumberPassword: those mark the field as a
 * password, and password managers (Bitwarden) offer to save it. A plain number field masked by hand is not one.
 */
internal val PinMask = androidx.compose.ui.text.input.VisualTransformation { t ->
    androidx.compose.ui.text.input.TransformedText(androidx.compose.ui.text.AnnotatedString("•".repeat(t.length)), androidx.compose.ui.text.input.OffsetMapping.Identity)
}
