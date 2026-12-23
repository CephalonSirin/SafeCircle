package app.safecircle

import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** A slim search pill: Material's own text field is too tall for this page. */
@Composable
fun SettingsSearchField(query: String, onSearch: () -> Unit = {}, onChange: (String) -> Unit) {
    BasicTextField(
        query, onChange, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp), singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
        // Digits may be a PIN (the hidden settings): shown as dots, and never offered as a word by the keyboard.
        visualTransformation = if (SettingsSearch.digits(query)) PinMask else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        decorationBox = { field ->
            Row(
                Modifier.heightIn(min = 48.dp).border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape).padding(start = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Filled.Search, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text(stringResource(R.string.settings_search), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    field()
                }
                if (query.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(Icons.Filled.Close, stringResource(R.string.settings_search_clear), Modifier.size(18.dp)) }
            }
        },
    )
}

/* The look of the Settings front page: attention card, Safety card, four tiles, then rounded groups. */

/** One thing that can be opened from the front page or a search. [warn]: [line] says something needs attention. */
class SettingsEntry(val key: String, val title: String, val line: String, val icon: ImageVector, val warn: Boolean = false)

/** Why an SOS couldn't go out right now (the Safety pill says it), or null when it can. */
fun sosBlocker(s: HealthState): Int? = when {
    !s.paired -> R.string.sos_pill_people
    !s.sms -> R.string.sos_pill_sms
    !s.locationOn || !s.preciseLocation -> R.string.sos_pill_location
    else -> null
}

@Composable
internal fun cardColor(): Color = if (LocalDark.current) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainerLowest

@Composable
internal fun IconCircle(icon: ImageVector, size: Int = 32, bg: Color? = null, tint: Color? = null) {
    val a = LocalAccent.current
    Box(Modifier.size(size.dp).background(bg ?: a.bg, CircleShape), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size((size / 2 + 1).dp), tint = tint ?: if (LocalDark.current) a.fill else a.ink)
    }
}

@Composable
internal fun Chevron(size: Int = 20) = Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(size.dp), tint = MaterialTheme.colorScheme.outline)

/** The one most important problem, with its fix. Shown only while something is wrong. */
@Composable
fun AttentionCard(title: String, text: String, button: String, onFix: () -> Unit, onOpen: () -> Unit) {
    val s = LocalStatus.current
    Surface(onClick = onOpen, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = s.warnBg) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            IconCircle(LineIcons.health, bg = cardColor())
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = s.warn)
                Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Button(
                    onFix, Modifier.padding(top = 4.dp),
                    colors = ButtonDefaults.buttonColors(MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.surface),
                ) { Text(button) }
            }
        }
    }
}

/** Safety at a glance. The line and the pills are built from the same facts, so they can't disagree. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SafetyCard(title: String, icon: ImageVector, blocker: Int?, known: Boolean, night: Boolean, still: Boolean, onOpen: () -> Unit) {
    val a = LocalAccent.current
    Surface(onClick = onOpen, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = a.bg) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            IconCircle(icon, 40, cardColor())
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Chevron()
                }
                if (known) {
                    val line = if (blocker != null) R.string.safety_line_blocked else if (night) R.string.safety_line_both else R.string.safety_line_sos
                    Text(stringResource(line), style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (known) SmallPill(stringResource(blocker ?: R.string.sos_pill_ready), if (blocker == null) Tone.OK else Tone.WARN)
                    SmallPill(stringResource(if (night) R.string.pill_night_on else R.string.pill_night_off), Tone.OK.takeIf { night })
                    SmallPill(stringResource(if (still) R.string.pill_still_on else R.string.pill_still_off), Tone.OK.takeIf { still })
                }
            }
        }
    }
}

/** A tighter [StatusPill] so three fit on one line; [tone] null = off (grey). Words always say the state, not colour alone. */
@Composable
private fun SmallPill(text: String, tone: Tone?) {
    val st = LocalStatus.current
    val fg = when (tone) { Tone.OK -> st.ok; null -> MaterialTheme.colorScheme.onSurfaceVariant; else -> st.warn }
    val bg = when (tone) { Tone.OK -> st.okBg; null -> MaterialTheme.colorScheme.surfaceContainerHigh; else -> st.warnBg }
    Text(text, Modifier.background(bg, CircleShape).padding(horizontal = 8.dp, vertical = 3.dp), color = fg, style = MaterialTheme.typography.labelSmall, maxLines = 1)
}

/** Two by two: the four things people open most. */
@Composable
fun SettingsTiles(entries: List<SettingsEntry>, open: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        entries.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { e ->
                    Surface(onClick = { open(e.key) }, Modifier.weight(1f).fillMaxHeight(), shape = MaterialTheme.shapes.medium, color = cardColor()) {
                        Row(
                            Modifier.heightIn(min = 56.dp).padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            IconCircle(e.icon)
                            Column(Modifier.weight(1f)) {
                                Text(e.title, style = MaterialTheme.typography.titleSmall)
                                Text(e.line, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Normal, color = if (e.warn) StatusWarn else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Chevron(16)
                        }
                    }
                }
            }
        }
    }
}

/** Rows in one rounded block, no divider lines, under an optional heading. */
@Composable
fun SettingsGroup(heading: String?, entries: List<SettingsEntry>, headingColor: Color = MaterialTheme.colorScheme.onSurfaceVariant, open: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (heading != null) Text(heading, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.titleSmall, color = headingColor)
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = cardColor()) {
            Column(Modifier.padding(vertical = 4.dp)) {
                entries.forEach { e ->
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { open(e.key) }.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        IconCircle(e.icon)
                        Column(Modifier.weight(1f)) {
                            Text(e.title, style = MaterialTheme.typography.titleSmall)
                            Text(e.line, style = MaterialTheme.typography.bodySmall, color = if (e.warn) StatusWarn else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Chevron()
                    }
                }
            }
        }
    }
}

/** Safety hub tile (design pass): icon circle, bold title, one short line, optional state, chevron. Two per row. */
@Composable
internal fun FeatureTile(title: String, line: String, icon: ImageVector, modifier: Modifier = Modifier, state: @Composable () -> Unit = {}, onOpen: () -> Unit) {
    Surface(onClick = onOpen, modifier, shape = MaterialTheme.shapes.large, color = cardColor()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                IconCircle(icon, 40)
                Chevron()
            }
            Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold))
            Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            state()
        }
    }
}

/** Two tiles side by side, equal height; a lone tile keeps half width. */
@Composable
internal fun TileRow(first: @Composable (Modifier) -> Unit, second: (@Composable (Modifier) -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        first(Modifier.weight(1f).fillMaxHeight())
        if (second != null) second(Modifier.weight(1f).fillMaxHeight()) else androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
    }
}
