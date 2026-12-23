package app.safecircle

import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.mutableIntStateOf
import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.LocaleList
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.RowScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** A full page: a back arrow, then a large title. Shared by Settings and History. */
@Composable
internal fun Page(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        IconButton(onClick = onBack, Modifier.padding(start = 4.dp, top = 4.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
        Text(title, Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp), style = MaterialTheme.typography.headlineLarge)
        content()
    }
}

/**
 * [key] names the page (it never shows); [subtitle] 0 = filled in below from the current state; [words] = extra search
 * words (a comma list in strings.xml as `search_kw_<key>`; Hindi ones also carry the English words).
 */
private class Section(val key: String, val title: Int, val subtitle: Int, val group: Int, val words: Int, val icon: () -> ImageVector)

/** Settings search: every typed word must appear in the entry's title, line or search words; case, accents and extra spaces don't count. */
object SettingsSearch {
    private fun norm(s: String) =
        java.text.Normalizer.normalize(s.lowercase(java.util.Locale.ROOT), java.text.Normalizer.Form.NFD).replace(Regex("\\p{InCombiningDiacriticalMarks}"), "")

    /** Only digits: maybe a PIN, so it is masked, never kept, and Search tries it ([Covert.unlocks]). */
    fun digits(query: String) = query.isNotEmpty() && query.all { it in '0'..'9' }

    fun matches(query: String, vararg texts: String): Boolean {
        val all = norm(texts.joinToString(" "))
        return norm(query).split(Regex("\\s+")).filter { it.isNotEmpty() }.all { it in all }
    }
}

/** The pages reached from the Safety hub (M21) instead of the Settings list: Back from one goes back to the hub. */
private val HUB = setOf("sos", "medical", "fake", "night", "inactivity", "auto", "protect", "duress")

/** The hidden page: only a PIN typed into the search finds it ([Covert.unlocks]). */
private const val HIDDEN = "duress"

// Safety first, then people, then the app itself (reorganised 2026-12). This list is also the search index (hub pages included).
private val SECTIONS = listOf(
    Section("safety", R.string.hub_title, R.string.sub_safety, 0, R.string.search_kw_safety) { LineIcons.shield },
    Section("sos", R.string.sec_my_sos, R.string.sec_my_sos_text, 0, R.string.search_kw_sos) { LineIcons.sos },
    Section("medical", R.string.med_title, R.string.sec_medical, 0, R.string.search_kw_medical) { LineIcons.heart },
    Section("fake", R.string.fake_call, R.string.sec_fake, 0, R.string.search_kw_fake) { LineIcons.phone },
    Section("night", R.string.night_watch, R.string.sub_night, 0, R.string.search_kw_night) { LineIcons.moon },
    Section("inactivity", R.string.sec_inactivity, R.string.sub_inactivity, 0, R.string.search_kw_inactivity) { LineIcons.hourglass },
    Section("auto", R.string.sec_auto, R.string.sec_auto_text, 0, R.string.search_kw_auto) { LineIcons.zap },
    Section("protect", R.string.sec_protect, R.string.sec_protect_text, 0, R.string.search_kw_protect) { LineIcons.shield },
    Section("duress", R.string.duress_pin, R.string.sec_duress, 0, R.string.search_kw_duress) { LineIcons.shield },
    Section("people", R.string.people, R.string.sub_people, 0, R.string.search_kw_people) { LineIcons.people },
    Section("who", R.string.who_sees, R.string.sub_who, 0, R.string.search_kw_who) { LineIcons.eye },
    Section("places", R.string.places, R.string.sec_places, 0, R.string.search_kw_places) { LineIcons.pin },
    Section("alarms", R.string.sec_alarms, R.string.sub_alarms, 0, R.string.search_kw_alarms) { LineIcons.bell },
    Section("internet", R.string.sec_internet, R.string.sub_internet, R.string.group_system, R.string.search_kw_internet) { LineIcons.cloud },
    Section("health", R.string.sec_health, R.string.sub_health, R.string.group_system, R.string.search_kw_health) { LineIcons.health },
    Section("language", R.string.language, R.string.sub_language, R.string.group_prefs, R.string.search_kw_language) { LineIcons.bubble },
    Section("appearance", R.string.sec_appearance, R.string.sub_appearance, R.string.group_prefs, R.string.search_kw_appearance) { LineIcons.look },
    Section("data", R.string.sec_data, R.string.sub_data, R.string.group_prefs, R.string.search_kw_data) { LineIcons.data },
    Section("testing", R.string.sec_testing, R.string.sec_testing_text, R.string.group_dev, R.string.search_kw_testing) { LineIcons.flask },
)

/** Settings: a list of sections, each opening its own page. [onTrip] and [onReset] leave this screen, so the caller handles them. */
@Composable
fun SettingsScreen(prefs: SharedPreferences, start: String? = null, onTrip: () -> Unit, onReset: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(start) } // Home's health line opens Health straight away
    var introTick by remember { mutableIntStateOf(0) } // bumped when a first-time intro is closed
    var query by rememberSaveable(stateSaver = androidx.compose.runtime.saveable.Saver<String, String>({ if (SettingsSearch.digits(it)) "" else it }, { it })) { mutableStateOf("") }
    var hidden by remember { mutableStateOf(false) } // a PIN was typed into the search: the hidden settings show until you leave
    val scope = rememberCoroutineScope()
    val up = { open = if (open in HUB && open != HIDDEN) "safety" else null } // one level back: a hub page goes back to the hub
    BackHandler { if (open != null && open != start) up() else if (open == null && query.isNotEmpty()) query = "" else onBack() } // opened straight on a page: Back goes home
    Swap(open, { if (it == null) 0 else if (it in HUB) 2 else 1 }) { shown ->
        val section = SECTIONS.firstOrNull { it.key == shown }
        if (section?.key == "people") {
            PeopleScreen(prefs) { open = null }
        } else if (section?.key == "places") {
            PlacesScreen(prefs) { open = null }
        } else if (section?.key == "who") {
            WhoSeesScreen(prefs) { open = null }
        } else if (section?.key == "protect") {
            ProtectSettings(prefs, up) // its own page: turning a switch off asks for the PIN (m23a-duress)
        } else if (section == null) {
            var tick by remember { mutableIntStateOf(0) }
            LifecycleResumeEffect(Unit) {
                tick++ // back from a system page the attention card sent them to
                onPauseOrDispose {
                    hidden = false
                    if (SettingsSearch.digits(query)) query = ""
                }
            }
            // Calls into Android: off the main thread, starting from what Home last found.
            val state by produceState<HealthState?>(null, tick) { value = withContext(Dispatchers.IO) { Health.read(context) } }
            val problems = state?.let { Health.check(it).also { found -> lastProblems = found } } ?: lastProblems
            Page(stringResource(R.string.settings), onBack) {
                val debuggable = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
                val lineOf: @Composable (Section) -> String = { s ->
                    when (s.key) {
                        "people" -> if (Covert.shown(prefs).isEmpty()) stringResource(R.string.sec_people_none) else stringResource(s.subtitle)
                        "health" -> if (problems.isEmpty()) stringResource(s.subtitle) else pluralStringResource(R.plurals.sec_health_line, problems.size, problems.size)
                        "night" -> NightWindow.load(prefs).let { w ->
                            if (Covert.looksOn(prefs, "nightWatch", true)) stringResource(R.string.sec_night_on, String.format(java.util.Locale.ROOT, "%02d:00", w.start), String.format(java.util.Locale.ROOT, "%02d:00", w.end))
                            else stringResource(s.subtitle)
                        }
                        "inactivity" -> if (Covert.looksOn(prefs, "inactive", false)) pluralStringResource(R.plurals.sec_inactivity_on, Inactive.hours(prefs), Inactive.hours(prefs)) else stringResource(s.subtitle)
                        // Anything unusual replaces the description, so it is seen without opening the page.
                        "alarms" -> WorkMode.until(prefs).let { if (!WorkMode.on(prefs)) stringResource(s.subtitle) else if (it > 0) stringResource(R.string.sec_alarms_work_until, clock(it)) else stringResource(R.string.sec_alarms_work) }
                        "internet" -> stringResource(if (!Covert.looksOn(prefs, "relay", true)) R.string.sec_internet_off else if (!RelayLink.connected) R.string.sec_internet_not else s.subtitle)
                        else -> stringResource(s.subtitle)
                    }
                }
                SettingsSearchField(query, {
                    val typed = query
                    if (SettingsSearch.digits(typed)) scope.launch {
                        val ok = withContext(Dispatchers.Default) { Covert.unlocks(prefs, typed, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime()) }
                        if (ok && query == typed) hidden = true
                    }
                }) { query = it; hidden = false }
                val entry: @Composable (Section) -> SettingsEntry = { s ->
                    val warn = when (s.key) {
                        "health" -> problems.isNotEmpty()
                        "alarms" -> WorkMode.on(prefs)
                        "internet" -> Covert.looksOn(prefs, "relay", true) && !RelayLink.connected
                        else -> false
                    }
                    SettingsEntry(s.key, stringResource(s.title), lineOf(s), s.icon(), warn)
                }
                Column(
                    Modifier.scrollWithBar().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val go: (String) -> Unit = { open = it }
                    if (query.isNotBlank()) {
                        // Search: every entry, hub pages too, in list order.
                        val hits = SECTIONS.filter { if (it.key == HIDDEN) hidden else debuggable || it.key != "testing" }
                            .map { it to entry(it) }
                            .filter { (s, e) -> s.key == HIDDEN || SettingsSearch.matches(query, e.title, e.line, stringResource(s.words)) }
                            .map { it.second }
                        if (hits.isEmpty()) Text(stringResource(R.string.settings_search_none), Modifier.padding(horizontal = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else SettingsGroup(null, hits, open = go)
                    } else {
                        problems.firstOrNull()?.let { p ->
                            AttentionCard(p.title.str(), p.text.str(), p.button.str(), {
                                if (p.fix == FixAction.PEOPLE) open = "people" else Health.open(context, p.fix)
                                if (p.fix == FixAction.RESTART) tick++
                            }) { open = "health" }
                        }
                        val safety = SECTIONS.first { it.key == "safety" }
                        SafetyCard(
                            stringResource(safety.title), safety.icon(), state?.let { sosBlocker(it) }, state != null,
                            Covert.looksOn(prefs, "nightWatch", true), Covert.looksOn(prefs, "inactive", false),
                        ) { open = "safety" }
                        val top = SECTIONS.filter { it.key !in HUB && it.key != "safety" && (debuggable || it.key != "testing") }
                        SettingsTiles(top.filter { it.group == 0 }.map { entry(it) }, go)
                        top.filter { it.group != 0 }.groupBy { it.group }.forEach { (group, list) ->
                            SettingsGroup(
                                stringResource(group), list.map { entry(it) },
                                if (group == R.string.group_dev) StatusWarn else MaterialTheme.colorScheme.onSurfaceVariant, go,
                            )
                        }
                    }
                }
            }
        } else if (section.key == "night" && remember(introTick) { Intro.due(prefs, Intro.Feature.NIGHT) }) {
            val on = Covert.looksOn(prefs, "nightWatch", true)
            val w = NightWindow.load(prefs)
            val done = { Intro.seen(prefs, Intro.Feature.NIGHT); introTick++; Unit }
            IntroScreen(
                LineIcons.moon, stringResource(R.string.night_watch), stringResource(R.string.night_lead),
                Intro.steps(Intro.Feature.NIGHT, People.who(prefs, "N"), w.start, w.end), stringResource(if (on) R.string.got_it else R.string.night_turn_on),
                onGo = {
                    if (!on) {
                        Covert.set(prefs, "nightWatch", true)
                        SyncService.start(context, fromBackground = false)
                    }
                    done()
                },
                onClose = done,
                skip = if (on) null else done,
            )
        } else {
            Page(stringResource(section.title), up) {
                Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    when (section.key) {
                        "safety" -> SafetyHub(prefs) { open = it }
                        "health" -> HealthTab { open = "people" }
                        "language" -> LanguageSettings()
                        "appearance" -> AppearanceSettings(prefs)
                        "sos" -> SosSettings(prefs)
                        "medical" -> MedicalSettings(prefs)
                        "fake" -> FakeCallSettings(prefs)
                        "night" -> NightSettings(prefs)
                        "inactivity" -> InactivitySettings(prefs)
                        "auto" -> AutoTextSettings(prefs)
                        HIDDEN -> {
                            LifecycleResumeEffect(Unit) { onPauseOrDispose { if (open == HIDDEN) open = null } } // never left open for whoever picks the phone up next
                            DuressSettings(prefs)
                        }
                        "alarms" -> AlarmSettings(prefs)
                        "internet" -> {
                            InternetSettings(prefs)
                            TextsSettings(prefs)
                        }
                        "data" -> PrivacySettings(prefs, onReset)
                        else -> TestingPage(prefs, onTrip) // DEV ONLY (DevRelay.kt): delete in the public clone
                    }
                }
            }
        }
    }
}

/**
 * Settings > Safety (M21): everything that looks out for you, one card each, with whether it's on and one sentence.
 * The duress PIN isn't here: its page is hidden ([HIDDEN]).
 */
@Composable
private fun SafetyHub(prefs: SharedPreferences, go: (String) -> Unit) {
    val night = Covert.looksOn(prefs, "nightWatch", true)
    val still = Covert.looksOn(prefs, "inactive", false)
    val w = NightWindow.load(prefs)
    val hm = { h: Int -> String.format(java.util.Locale.ROOT, "%02d:00", h) }
    Hint(stringResource(R.string.hub_hint))
    Group(stringResource(R.string.hub_emergency))
    TileRow({ m ->
        FeatureTile(stringResource(R.string.sec_my_sos), stringResource(R.string.hub_tile_sos), LineIcons.sos, m, { StatusPill(stringResource(R.string.hub_always_on), Tone.OK) }, onOpen = { go("sos") })
    }, { m -> FeatureTile(stringResource(R.string.med_title), stringResource(R.string.hub_tile_medical), LineIcons.heart, m, onOpen = { go("medical") }) })
    TileRow({ m -> FeatureTile(stringResource(R.string.fake_call), stringResource(R.string.hub_tile_fake), LineIcons.phone, m, onOpen = { go("fake") }) })
    Group(stringResource(R.string.hub_checks))
    TileRow({ m ->
        FeatureTile(
            stringResource(R.string.night_watch), stringResource(R.string.hub_tile_night), LineIcons.moon, m,
            { if (night) StatusPill(stringResource(R.string.sec_night_on, hm(w.start), hm(w.end)), Tone.OK) else QuietPill(stringResource(R.string.off)) },
            onOpen = { go("night") },
        )
    }, { m ->
        FeatureTile(
            stringResource(R.string.sec_inactivity), stringResource(R.string.hub_tile_still), LineIcons.hourglass, m,
            { if (still) StatusPill(pluralStringResource(R.plurals.sec_inactivity_on, Inactive.hours(prefs), Inactive.hours(prefs)), Tone.OK) else QuietPill(stringResource(R.string.off)) },
            onOpen = { go("inactivity") },
        )
    })
    TileRow({ m -> FeatureTile(stringResource(R.string.sec_auto), stringResource(R.string.hub_tile_auto), LineIcons.zap, m, onOpen = { go("auto") }) })
    Group(stringResource(R.string.hub_phone))
    TileRow({ m ->
        FeatureTile(
            stringResource(R.string.sec_protect), stringResource(R.string.hub_tile_protect), LineIcons.power, m,
            { if (Shutdown.looksOn(prefs, Shutdown.OFF_KEY)) StatusPill(stringResource(R.string.on), Tone.OK) else QuietPill(stringResource(R.string.off)) },
            onOpen = { go("protect") },
        )
    })
}

@Composable
private fun PrivacySettings(prefs: SharedPreferences, onReset: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ask by remember { mutableStateOf(false) }
    var deleted by remember { mutableStateOf(false) }
    val st = LocalStatus.current
    SectionHeader(stringResource(R.string.priv_discreet), listOf(stringResource(R.string.discreet_text), stringResource(R.string.discreet_hint)))
    Block {
        SettingBlockRow(prefs, "discreet", false, LineIcons.doc, stringResource(R.string.discreet_title), stringResource(R.string.priv_discreet_line)) {
            Discreet.apply(context, Discreet.on(prefs))
        }
    }
    SectionTitle(stringResource(R.string.priv_data))
    Block { BlockRow(LineIcons.data, stringResource(R.string.priv_history), stringResource(R.string.priv_history_line)) }
    SectionTitle(stringResource(R.string.priv_remove))
    Block {
        BlockRow(
            LineIcons.trash, stringResource(R.string.data_delete), stringResource(if (deleted) R.string.data_deleted else R.string.priv_delete_line),
            onClick = { ask = true }, iconBg = st.alarmBg, iconTint = st.alarmText, trailing = { Chevron() },
        )
        BlockDivider()
        BlockRow(
            LineIcons.flip, stringResource(R.string.reset_title), stringResource(R.string.priv_reset_line),
            onClick = onReset, iconBg = st.alarmBg, iconTint = st.alarmText, trailing = { Chevron() },
        )
    }
    if (ask) {
        AlertDialog(
            onDismissRequest = { ask = false },
            title = { Text(stringResource(R.string.data_delete_ask)) },
            text = {
                Steps(
                    listOf(
                        stringResource(R.string.data_delete_1),
                        stringResource(R.string.data_delete_2),
                        stringResource(R.string.data_delete_3),
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    ask = false
                    clearMapCache(context)
                    scope.launch(NonCancellable + Dispatchers.IO) { // leaving the page at once must not leave half of it
                        Db.get(context).fixes().clear()
                        Db.get(context).trail().clear()
                        deleted = true
                    }
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { ask = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** Settings > Appearance: theme, light or dark, font. Changes show at once (the theme listens to these prefs). */
@Composable
private fun AppearanceSettings(prefs: SharedPreferences) {
    var look by remember { mutableStateOf(Look.load(prefs)) }
    val set = { key: String, value: String ->
        prefs.edit { putString(key, value) }
        look = Look.load(prefs)
    }
    SectionTitle(stringResource(R.string.light_or_dark))
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        Look.MODES.forEachIndexed { i, (key, label) ->
            SegmentedButton(
                selected = look.mode == key, onClick = { set("mode", key) },
                shape = SegmentedButtonDefaults.itemShape(i, Look.MODES.size),
                icon = {}, // no tick: the filled segment already shows the pick, and the label keeps its room
            ) { Text(stringResource(label), maxLines = 1) }
        }
    }
    SectionTitle(stringResource(R.string.theme))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        PALETTES.forEach { p -> ThemeTile(p, look.palette == p) { set("theme", p.key) } }
    }
    SectionTitle(stringResource(R.string.accent))
    Hint(stringResource(R.string.appearance_accent_line))
    Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
        ACCENTS.forEach { a ->
            val tones = if (LocalDark.current) a.dark else a.light
            val picked = look.accent == a
            Column(
                Modifier.selectable(picked, role = Role.RadioButton) { set("accent", a.key) }, horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Each accent is a pair: black and its colour (white for the plain one), half and half.
                val partner = if (a.key == "mono") Color(0xFFF2F0EC) else tones.fill
                val line = MaterialTheme.colorScheme.outlineVariant
                Box(Modifier.size(52.dp).then(if (picked) Modifier.border(3.dp, pillColor(), CircleShape) else Modifier).padding(6.dp).drawBehind {
                    drawArc(Color(0xFF1A1918), 90f, 180f, true)
                    drawArc(partner, 270f, 180f, true)
                    drawCircle(line, style = Stroke(1.dp.toPx()))
                })
                Text(stringResource(a.title), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    SectionTitle(stringResource(R.string.font))
    Block {
        FONTS.forEachIndexed { i, f ->
            if (i > 0) BlockDivider()
            val assets = LocalContext.current.assets
            val shownIn = remember(f) { family(assets, f.file) }
            val picked = look.font == f
            Row(
                Modifier.fillMaxWidth().selectable(picked, role = Role.RadioButton) { set("font", f.key) }.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(f.title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold), fontFamily = shownIn)
                    Text(stringResource(f.text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = shownIn)
                }
                AccentRadio(picked)
            }
        }
    }
    Hint(stringResource(R.string.appearance_note2))
}

/** One theme as a small tile: its preview and name, outlined when picked. */
@Composable
private fun RowScope.ThemeTile(p: Palette, picked: Boolean, onClick: () -> Unit) {
    Surface(
        Modifier.weight(1f).selectable(picked, role = Role.RadioButton, onClick = onClick), shape = MaterialTheme.shapes.large, color = cardColor(),
        border = BorderStroke(if (picked) 2.dp else 1.dp, if (picked) pillColor() else MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 6.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Swatch(p)
            Text(stringResource(p.title), style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.ExtraBold), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

/**
 * The app's own language (Android 13+ per-app language; res/xml/locales_config.xml lists them). "" = the phone's
 * language. ponytail: before Android 13 the app just follows the phone's language; AppCompat's per-app locales could
 * add a picker there if older phones matter.
 */
object AppLanguage {
    val TAGS = listOf("", "en", "hi")

    fun current(c: Context): String =
        if (Build.VERSION.SDK_INT >= 33) c.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags().substringBefore('-').substringBefore(',') else ""

    fun set(c: Context, tag: String) {
        if (Build.VERSION.SDK_INT >= 33) c.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
    }

    /** Each language in its own words, so anyone can find theirs. */
    fun name(tag: String) = when (tag) {
        "en" -> "English" // lang-ok
        "hi" -> "हिन्दी"
        else -> null
    }
}

/** Settings > Language. Picking one redraws the app in it straight away. */
@Composable
private fun LanguageSettings() {
    val context = LocalContext.current
    if (Build.VERSION.SDK_INT < 33) return Hint(stringResource(R.string.language_old_android))
    val now = AppLanguage.current(context)
    val phoneLanguage = remember {
        val l = android.content.res.Resources.getSystem().configuration.locales[0]
        l.getDisplayLanguage(l).replaceFirstChar { it.uppercase() }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        IconCircle(LineIcons.globe, 40)
        Text(stringResource(R.string.language_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Block {
        AppLanguage.TAGS.forEachIndexed { i, tag ->
            if (i > 0) BlockDivider()
            val picked = now == tag
            Row(
                Modifier.fillMaxWidth().padding(4.dp).then(if (picked) Modifier.border(2.dp, pillColor(), MaterialTheme.shapes.medium) else Modifier)
                    .clip(MaterialTheme.shapes.medium).selectable(picked, role = Role.RadioButton) { AppLanguage.set(context, tag) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(AppLanguage.name(tag) ?: stringResource(R.string.language_phone), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold))
                    if (tag.isEmpty()) Text(stringResource(R.string.language_current, phoneLanguage), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                AccentRadio(picked)
            }
        }
    }
    Hint(stringResource(R.string.language_applies))
}

/** The same choice as chips, on the first setup page, before anything needs reading. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun LanguageChips() {
    val context = LocalContext.current
    if (Build.VERSION.SDK_INT < 33) return
    val now = AppLanguage.current(context)
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppLanguage.TAGS.forEach { tag ->
            androidx.compose.material3.FilterChip(now == tag, { AppLanguage.set(context, tag) }, { Text(AppLanguage.name(tag) ?: stringResource(R.string.language_phone)) })
        }
    }
}

/** A tiny picture of a theme in the current light/dark mode: its page, its button colour and the three status colours. */
@Composable
private fun Swatch(p: Palette) {
    val t = if (LocalDark.current) p.dark else p.light
    val s = LocalStatus.current
    Box(
        Modifier.size(48.dp).background(t.page, MaterialTheme.shapes.small).border(1.dp, t.line2, MaterialTheme.shapes.small).padding(8.dp),
    ) {
        Box(Modifier.size(width = 32.dp, height = 12.dp).background(t.accent, CircleShape))
        Row(Modifier.align(Alignment.BottomStart), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(s.ok, s.warn, s.alarm).forEach { Box(Modifier.size(8.dp).background(it, CircleShape)) }
        }
    }
}
