package app.safecircle

import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.core.content.edit
import androidx.compose.ui.unit.dp

// The look of the redesigned Safety pages (design pass, 2026-12): grouped blocks of icon rows, small subtitles, round steppers.

/** The one line under a page title, optionally followed by the "How it works" link. */
@Composable
internal fun PageIntro(line: String, link: Boolean = true, how: List<String>? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (link) HowLink(how)
    }
}

/** "How it works" that opens the page's own explanation (a few plain paragraphs) in a small dialog; with no [how] it opens nothing yet. */
@Composable
internal fun HowLink(how: List<String>?, compact: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    InfoLink(if (how != null) ({ open = true }) else null, compact)
    if (open && how != null) androidx.compose.material3.AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.how_it_works)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) { how.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) } } },
        confirmButton = { androidx.compose.material3.TextButton({ open = false }) { Text(stringResource(R.string.got_it)) } },
    )
}

/** The info symbol and "How it works"; without [onClick] it opens nothing. */
@Composable
internal fun InfoLink(onClick: (() -> Unit)? = null, compact: Boolean = false) {
    val a = LocalAccent.current
    val c = if (LocalDark.current) a.fill else a.ink
    Row(
        Modifier.then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(LineIcons.info, null, Modifier.size(if (compact) 16.dp else 18.dp), tint = c)
        Text(stringResource(R.string.how_it_works), style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge, color = c, textDecoration = TextDecoration.Underline)
    }
}

@Composable
internal fun SectionTitle(text: String) = Text(text, Modifier.padding(start = 4.dp, top = 4.dp), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold), color = MaterialTheme.colorScheme.onSurface)

/** A section title with its own "How it works" on the same row, at the right edge: it reads as part of that section and costs no extra gap. */
@Composable
internal fun SectionHeader(text: String, how: List<String>) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold), color = MaterialTheme.colorScheme.onSurface)
        HowLink(how, compact = true)
    }
}

/** One rounded block holding rows. */
@Composable
internal fun Block(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = cardColor()) { Column(content = content) }
}

@Composable
internal fun BlockDivider() = HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.outlineVariant)

/**
 * An icon circle, a thin line, a bold title with a small line under it, then [trailing] (a switch, a chevron).
 * [below] goes under the text (a status pill). [onClick] makes the whole row tappable.
 */
@Composable
internal fun BlockRow(
    icon: ImageVector, title: String, line: String, onClick: (() -> Unit)? = null, lineColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    below: @Composable () -> Unit = {}, trailing: @Composable () -> Unit = {}, iconBg: Color? = null, iconTint: Color? = null,
) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        IconCircle(icon, 40, iconBg, iconTint)
        Box(Modifier.width(1.dp).height(32.dp).background(MaterialTheme.colorScheme.outlineVariant))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold))
            if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodySmall, color = lineColor)
            below()
        }
        CompositionLocalProvider(LocalRowName provides title, content = trailing)
    }
}

/** A [BlockRow] with a switch that saves straight to [key] (like [Setting]). */
@Composable
internal fun SettingBlockRow(prefs: SharedPreferences, key: String, default: Boolean, icon: ImageVector, title: String, line: String, onChange: () -> Unit = {}) {
    var on by remember(rememberPrefsTick(prefs, 0)) { mutableStateOf(prefs.getBoolean(key, default)) } // a quick-settings tile can change it too
    BlockRow(icon, title, line, trailing = {
        AccentSwitch(on, { on = it; prefs.edit(commit = true) { putBoolean(key, it) }; onChange() })
    })
}

/** [SettingBlockRow] for a switch whose "off" needs the PIN ([Covert.set], like [PinSetting]). */
@Composable
internal fun PinBlockRow(
    prefs: SharedPreferences, key: String, default: Boolean, icon: ImageVector, title: String, line: String,
    below: @Composable () -> Unit = {}, onChange: () -> Unit = {},
) {
    val ask = rememberPinGate(prefs)
    var on by remember { mutableStateOf(Covert.looksOn(prefs, key, default)) }
    BlockRow(icon, title, line, below = below, trailing = {
        AccentSwitch(on, { to ->
            if (to) {
                Covert.set(prefs, key, true)
                on = true
                onChange()
            } else {
                ask { duress ->
                    Covert.set(prefs, key, false, duress)
                    on = false
                    if (!duress) onChange()
                }
            }
        })
    })
}

/** A small filled accent pill ("Fix"). */
@Composable
internal fun FixPill(text: String, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = CircleShape, color = pillColor()) {
        Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold), color = Color.White)
    }
}

/** A round minus, the value in a pill, a round plus. */
@Composable
internal fun RoundStepper(value: String, lessDescription: String, moreDescription: String, onLess: () -> Unit, onMore: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StepButton("−", lessDescription, onLess)
        Text(
            value, Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape).padding(horizontal = 16.dp, vertical = 9.dp),
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold), maxLines = 1,
        )
        StepButton("+", moreDescription, onMore)
    }
}

@Composable
private fun StepButton(symbol: String, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(CircleShape).border(BorderStroke(1.dp, MaterialTheme.colorScheme.outline), CircleShape)
            .clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { Text(symbol, style = MaterialTheme.typography.titleMedium) }
}

/** The wide accent-tinted button inside a block ("Add to Quick Settings"): a grid icon, a bold title, a small line. */
@Composable
internal fun TonalTileButton(title: String, line: String, onClick: () -> Unit) {
    val a = LocalAccent.current
    Surface(onClick = onClick, Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp), shape = MaterialTheme.shapes.large, color = a.bg) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(LineIcons.grid, null, Modifier.size(22.dp), tint = a.ink)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold), color = a.ink)
                Text(line, style = MaterialTheme.typography.bodySmall, color = a.ink)
            }
        }
    }
}

// ---- The accent only colours controls (user rule, 2026-12-12): pills, switches, radios, sliders and icons. Pages and blocks stay light or dark.

/** The accent of filled pills and "on" switches: the accent's fill darkened a little in dark, its deep ink in light; white on it passes 4.5:1. */
@Composable
internal fun pillColor(): Color = if (LocalDark.current) androidx.compose.ui.graphics.lerp(LocalAccent.current.fill, Color.Black, 0.3f) else LocalAccent.current.ink

/** The title of the row a switch sits in, so TalkBack can say which switch it is. */
internal val LocalRowName = compositionLocalOf<String?> { null }

@Composable
internal fun AccentSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val c = pillColor()
    val name = LocalRowName.current?.takeIf { onCheckedChange != null } // without its own tap, the row around it speaks
    Switch(checked, onCheckedChange, if (name == null) modifier else modifier.semantics { contentDescription = name }, enabled = enabled, colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = c, checkedThumbColor = Color.White, checkedBorderColor = c))
}

@Composable
internal fun AccentRadio(selected: Boolean) {
    androidx.compose.material3.RadioButton(selected, onClick = null, colors = androidx.compose.material3.RadioButtonDefaults.colors(selectedColor = if (LocalDark.current) LocalAccent.current.fill else LocalAccent.current.ink))
}

@Composable
internal fun accentSliderColors() = androidx.compose.material3.SliderDefaults.colors(thumbColor = pillColor(), activeTrackColor = pillColor())

/** A [BlockRow] you pick with a radio on the right (whole row selectable). */
@Composable
internal fun RadioBlockRow(icon: ImageVector, title: String, line: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.selectable(selected, role = Role.RadioButton, onClick = onClick)) {
        Box(Modifier.weight(1f)) { BlockRow(icon, title, line, trailing = { AccentRadio(selected) }) }
    }
}

/** A person row for a pick list: picture, name, a small line, then [trailing] (a checkbox or a chevron). */
@Composable
internal fun PersonBlockRow(p: PersonPrefs, line: String, onClick: () -> Unit, trailing: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SmallAvatar(p, 40)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(People.name(p), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold))
            Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing()
    }
}

@Composable
internal fun AccentCheck(checked: Boolean) {
    androidx.compose.material3.Checkbox(checked, null, colors = androidx.compose.material3.CheckboxDefaults.colors(checkedColor = pillColor(), checkmarkColor = Color.White))
}
