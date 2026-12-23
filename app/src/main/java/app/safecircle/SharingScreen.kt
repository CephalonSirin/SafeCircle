package app.safecircle

import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Button
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

// ---- Rules (Android-free, unit-tested in M17Test) ----

/** "Who sees what": every part of you, and who gets it right now, as this phone shows it (a duress PIN changes nothing here). */
object WhoSees {
    /** One part of you. [bit] = a [People] bit, or 0 for your picture (everyone gets it). */
    class Thing(val key: String, val title: Int, val bit: Int)

    val THINGS = listOf(
        Thing("live", R.string.thing_live, People.LIVE),
        Thing("route", R.string.thing_route, People.ROUTE),
        Thing("checkins", R.string.thing_checkins, People.CHECKINS),
        Thing("places", R.string.thing_places, People.PLACES),
        Thing("alerts", R.string.share_alerts, People.ALERTS),
        Thing("sos", R.string.thing_sos, People.SOS),
        Thing("picture", R.string.thing_picture, 0),
    )

    /** The things in a circle's [bits]. */
    fun of(bits: Int) = THINGS.filter { bits and it.bit != 0 }

    /** Who gets [t], each with a short note ("until 06:00", "area, ~2 km", "paused until 07:00") or null. */
    fun who(prefs: SharedPreferences, t: Thing, now: Long): List<Pair<PersonPrefs, Txt?>> = Covert.shown(prefs).mapNotNull { p ->
        if (t.bit != 0 && People.share(p, now, cover = true) and t.bit == 0) return@mapNotNull null
        val paused = Quiet.on(p, now) && !(t.bit == People.SOS && Quiet.sos(p))
        p to when {
            paused -> txt(R.string.note_paused_until, clock(Quiet.until(p)))
            t.bit and TempShare.BITS != 0 && People.circle(p, cover = true).share and t.bit == 0 -> until(p)
            t.bit == People.CHECKINS -> when (People.circle(p, cover = true).prec) {
                Fuzzy.AREA -> txt(R.string.note_area)
                Fuzzy.WRONG -> txt(R.string.note_no_spot)
                else -> null
            }
            else -> null
        }
    }

    /** A share for a while, as its end: "until 06:00" or "until you arrive". */
    fun until(p: SharedPreferences) = if (TempShare.trip(p)) txt(R.string.note_until_arrive) else txt(R.string.note_until, clock(TempShare.until(p)))

    /**
     * The line under "Who sees what" in Settings: a share for a while, if any. A pause for one person never shows on
     * this front page (anyone holding the phone reads it); only on their page and inside Who sees what (user, M17).
     */
    fun summary(prefs: SharedPreferences, now: Long): Txt {
        val sharing = Covert.shown(prefs).filter { TempShare.shown(it, now) }
        if (sharing.isEmpty()) return txt(R.string.who_sees_line)
        return plural(R.plurals.who_sees_route, sharing.size, People.names(sharing), until(sharing.first()))
    }

    /** What [p]'s circle gets from you, with check-ins' precision: "Check-ins (area only)", "SOS". A share for a while has its own line. */
    fun gets(p: SharedPreferences): List<Txt> = shareList(People.circle(p, cover = true).share).map { w ->
        txt(if (w == R.string.share_checkins) when (People.circle(p, cover = true).prec) {
            Fuzzy.AREA -> R.string.share_checkins_area
            Fuzzy.WRONG -> R.string.share_checkins_no_spot
            else -> w
        } else w)
    }
}

/** How long to share or pause, picked on a page: the label, a line under it, the end (ms), and why it can't be picked. */
class Until(val label: Txt, val sub: Txt, val at: Long, val trip: Boolean = false, val why: String? = null)

/** 1 hour, until you arrive (only on a journey), until morning. */
fun shareTimes(prefs: SharedPreferences, now: Long, zone: ZoneId): List<Until> {
    val morning = NightWindow.nextHour(NightWindow.load(prefs).end, now, zone)
    val due = Trip.due(prefs)
    return listOf(
        Until(plural(R.plurals.hours, 1, 1), txt(R.string.until_time, clock(now + 3600_000L)), now + 3600_000L),
        if (due > 0) Until(txt(R.string.until_arrive), txt(R.string.until_arrive_text), TempShare.tripEnd(prefs, now), trip = true)
        else Until(txt(R.string.until_arrive), txt(R.string.until_arrive_none), 0, why = "journey"),
        Until(txt(R.string.until_morning), txt(R.string.until_time, clock(morning)), morning),
    )
}

// ---- Screens ----

/** A numbered "what happens" list: what an action will do, before it does it. */
@Composable
internal fun Steps(lines: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        lines.forEachIndexed { i, t ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(24.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape), contentAlignment = Alignment.Center) {
                    Text("${i + 1}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                }
                Text(t, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

/** Settings > Who sees what: by thing, so "who can see where I am?" has one clear answer. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WhoSeesScreen(prefs: SharedPreferences, close: () -> Unit) {
    val context = LocalContext.current
    var page by remember { mutableStateOf<String?>(null) } // "share", "stop:<id>", "people", "pick" or "quiet:<id>"
    var returned by remember { mutableIntStateOf(0) }
    val tick = rememberPrefsTick(prefs) + returned // a share or pause changing (from any screen or a text) shows at once
    val back: () -> Unit = {
        page = null
        returned++
    }
    BackHandler { if (page != null) back() else close() }
    when {
        page == "share" -> return ShareScreen(prefs, null, back)
        page == "people" -> return PeopleScreen(prefs, onBack = back)
        page?.startsWith("person:") == true -> return PeopleScreen(prefs, start = page!!, onBack = back)
        page?.startsWith("quiet:") == true -> return QuietScreen(People.get(prefs, page!!.removePrefix("quiet:")), back)
        page == "pick" -> return Page(stringResource(R.string.quiet_pick), back) {
            Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                PageIntro(stringResource(R.string.quiet_pick_text), link = false)
                Block {
                    Covert.shown(prefs).filter { !Quiet.on(it, System.currentTimeMillis()) }.forEachIndexed { i, p ->
                        if (i > 0) BlockDivider()
                        PersonBlockRow(p, stringResource(R.string.in_circle, People.circle(p, cover = true).name.str()), { page = "quiet:${p.id}" }) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
                        }
                    }
                }
            }
        }
        page?.startsWith("stop:") == true -> {
            val p = People.get(prefs, page!!.removePrefix("stop:"))
            return PinEntry(prefs, onBack = back, title = stringResource(R.string.pin_stop_sharing, People.name(p)), red = false) { duress ->
                stopShare(context, p, duress)
                back()
            }
        }
    }
    val now = remember(tick) { System.currentTimeMillis() }
    val people = remember(tick) { Covert.shown(prefs) }
    Page(stringResource(R.string.who_sees), close) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.sharing_lead), Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // ChatGPT's block (Sharing mockup, 2026-12) with the user's swap: Pause on top as the filled pill, Share for a while below as the outlined one.
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = Color.Transparent, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { page = "pick" }, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = people.any { !Quiet.on(it, now) },
                        colors = ButtonDefaults.buttonColors(pillColor(), Color.White), // the accent's own pill colour (black and white in the default theme)
                    ) { Text(stringResource(R.string.quiet_someone), style = MaterialTheme.typography.titleSmall) }
                    OutlinedButton(
                        onClick = { page = "share" }, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = people.isNotEmpty(),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    ) { Text(stringResource(R.string.share_for_a_while), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleSmall) }
                }
            }
            Text(stringResource(R.string.sharing_people), Modifier.padding(start = 8.dp, top = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            people.filter { TempShare.shown(it, now) }.forEach { p ->
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = LocalStatus.current.warnBg) {
                    Row(Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            stringResource(R.string.sees_your_route, People.name(p)) + " · " + stringResource(R.string.for_a_while, WhoSees.until(p).str()),
                            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { page = "stop:${p.id}" }) { Text(stringResource(R.string.stop)) }
                    }
                }
            }
            if (people.isEmpty()) Text(stringResource(R.string.sec_people_none), Modifier.padding(horizontal = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            people.forEach { p ->
                // Only what is switched on shows: one small icon per thing this person gets right now.
                val gets = WhoSees.THINGS.filter { t -> (t.bit != 0 || hasPhoto(context, prefs)) && WhoSees.who(prefs, t, now).any { it.first.id == p.id } }
                val paused = Quiet.on(p, now)
                Surface(onClick = { page = "person:${p.id}" }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = cardColor()) {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SmallAvatar(p, 40)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(People.name(p), style = MaterialTheme.typography.titleSmall)
                            if (paused) Text(stringResource(R.string.quiet_paused_for, People.name(p), clock(Quiet.until(p))), style = MaterialTheme.typography.bodySmall, color = StatusWarn)
                            else Text(stringResource(R.string.in_circle, People.circle(p, cover = true).name.str()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (gets.isEmpty()) Text(stringResource(R.string.sharing_nothing), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else ShareIcons(gets, Modifier.padding(top = 6.dp))
                        }
                        Chevron()
                    }
                }
            }
            Text(stringResource(R.string.sharing_live), Modifier.padding(start = 8.dp, top = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = cardColor()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { LiveViewSettings(prefs) }
            }
            ActionRow(LineIcons.people, stringResource(R.string.sharing_circles), stringResource(R.string.sharing_circles_sub)) { page = "people" }
        }
    }
}

/** A tappable rounded row with an icon, a title and one line under it. */
@Composable
private fun ActionRow(icon: ImageVector, title: String, sub: String, onClick: () -> Unit) {
    Surface(onClick = onClick, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = cardColor()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            IconCircle(icon, 36)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Chevron()
        }
    }
}

private fun hasPhoto(context: android.content.Context, prefs: SharedPreferences) = prefs.getLong("photoAt", 0) > 0 && Photos.mine(context).exists()

private fun thingIcon(key: String): ImageVector = when (key) {
    "live" -> LineIcons.target
    "route" -> LineIcons.route
    "checkins" -> LineIcons.check
    "places" -> LineIcons.home
    "alerts" -> LineIcons.bell
    "sos" -> LineIcons.sos
    else -> LineIcons.user
}

/** A person's small picture (or initial). */
@Composable
internal fun SmallAvatar(p: PersonPrefs, size: Int) {
    val photo = rememberPhoto(Photos.of(LocalContext.current, p.id), p.getLong("partnerPhoto", 0))
    Avatar(People.name(p), MaterialTheme.colorScheme.outlineVariant, size.dp, photo)
}

/** Stops a share for a while behind the PIN (the duress PIN looks the same; see [TempShare.stop]). */
internal suspend fun stopShare(context: android.content.Context, p: PersonPrefs, duress: Boolean) = withContext(NonCancellable + Dispatchers.IO) {
    Sos.step(context) { m, o, n, c ->
        TempShare.stop(p, o, n, duress, c)
        if (duress) Sos.startHidden(m, o, n, c, row = null)
    }
    Watch.afterChange(context)
    SyncService.start(context, fromBackground = false) // the route rhythm follows
}

/**
 * Share for a while: who (pictures to tap), how long, what it will do. No PIN: it gives people more (only stopping needs it).
 * [preselect]: the person whose page it was opened from.
 */
@Composable
fun ShareScreen(prefs: SharedPreferences, preselect: String?, close: () -> Unit) {
    val context = LocalContext.current
    val now = remember { System.currentTimeMillis() }
    val zone = ZoneId.systemDefault()
    // Again when prefs change: a journey ending meanwhile takes "until you arrive" away.
    val times = remember(rememberPrefsTick(prefs)) { shareTimes(prefs, System.currentTimeMillis(), zone) }
    // People who always see your route and live map already have nothing to gain.
    // (Nor does anyone sharing is paused with: they'd be told about a share their map can't show.)
    val people = remember { Covert.shown(prefs).filter { People.circle(it, cover = true).share and TempShare.BITS != TempShare.BITS && !Quiet.on(it, now) } }
    var picked by remember { mutableStateOf(setOfNotNull(preselect?.takeIf { id -> people.any { it.id == id } })) }
    var time by remember { mutableIntStateOf(times.indexOfFirst { it.trip && it.why == null }.takeIf { it >= 0 } ?: 0) }
    BackHandler(onBack = close)
    val scope = rememberCoroutineScope()
    val start: suspend () -> Unit = {
        // Worked out now, not when the page opened: "1 hour" is an hour from now.
        val t = shareTimes(prefs, System.currentTimeMillis(), zone)[time]
        withContext(NonCancellable + Dispatchers.IO) {
            Sos.step(context) { main, o, n, c ->
                picked.forEach { id -> TempShare.start(People.get(main, id), o, n, if (t.trip) TempShare.tripEnd(main, n) else t.at, t.trip, c) }
            }
            Watch.afterChange(context)
            SyncService.start(context, fromBackground = false) // route every 30 s while it lasts
        }
        val names = People.names(people.filter { it.id in picked })
        Toast.makeText(context, (if (t.trip) txt(R.string.share_toast_trip, names) else txt(R.string.share_toast_until, names, clock(t.at))).get(context), Toast.LENGTH_SHORT).show()
        close()
    }
    Page(stringResource(R.string.share_for_a_while), close) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            PageIntro(stringResource(R.string.share_text), link = false)
            if (people.isEmpty()) {
                Block { BlockRow(LineIcons.live, stringResource(R.string.share_already_title), stringResource(R.string.share_everyone_already)) }
                return@Column
            }
            SectionTitle(stringResource(R.string.share_with))
            Block {
                people.forEachIndexed { i, p ->
                    if (i > 0) BlockDivider()
                    val on = p.id in picked
                    PersonBlockRow(p, stringResource(R.string.in_circle, People.circle(p, cover = true).name.str()), { picked = if (on) picked - p.id else picked + p.id }) { AccentCheck(on) }
                }
            }
            SectionTitle(stringResource(R.string.share_how_long))
            Block {
                var first = true
                times.forEachIndexed { i, t ->
                    if (t.why == null) {
                        if (!first) BlockDivider()
                        first = false
                        RadioBlockRow(if (t.trip) LineIcons.directions else LineIcons.clock, t.label.str(), t.sub.str(), time == i) { time = i }
                    }
                }
            }
            times.forEach { t ->
                if (t.why != null) Text(stringResource(R.string.share_cant, t.label.str(), t.sub.str()), Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val t = times[time]
            if (picked.isNotEmpty() && t.why == null) {
                val names = People.names(people.filter { it.id in picked }).str()
                Panel {
                    Text(
                        if (t.trip) pluralStringResource(R.plurals.share_what_trip, picked.size, names) else pluralStringResource(R.plurals.share_what_until, picked.size, names, clock(t.at)),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
            MainButton(stringResource(R.string.share_start), { scope.launch { start() } }, Modifier.fillMaxWidth(), enabled = picked.isNotEmpty() && t.why == null)
            TextButton(onClick = close, Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel)) }
        }
    }
}

/**
 * Pause sharing with one person (the quiet stop): how long, what happens, whether they still get your SOS, then the
 * PIN. It looks like any pause on their phone.
 */
@Composable
fun QuietScreen(p: PersonPrefs, close: () -> Unit) {
    val context = LocalContext.current
    val main = People.main(p)
    val name = People.name(p)
    val now = remember { System.currentTimeMillis() }
    val ends = { at: Long -> listOf(at + 3600_000L, at + 4 * 3600_000L, NightWindow.nextHour(NightWindow.load(main).end, at, ZoneId.systemDefault())) }
    val times = listOf(pluralStringResource(R.plurals.hours, 1, 1), pluralStringResource(R.plurals.hours, 4, 4), stringResource(R.string.until_morning)).zip(ends(now))
    // Who still gets your SOS while it lasts: if nobody, the switch must say so, never promise help that isn't there.
    val othersSos = remember { Covert.shown(main).filter { it.id != p.id && People.gets(it, "S", now, cover = true) } }
    var time by remember { mutableIntStateOf(2) }
    var sos by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf(false) }
    BackHandler { if (pin) pin = false else close() }
    if (pin) {
        PinEntry(main, onBack = { pin = false }, title = stringResource(R.string.pin_quiet, name), red = false) { duress ->
            withContext(NonCancellable + Dispatchers.IO) {
                Sos.step(context) { m, o, n, c ->
                    Quiet.start(p, o, n, ends(n)[time], sos, duress, c)
                    if (duress) Sos.startHidden(m, o, n, c, row = null) // and a hidden SOS to everyone, as after any duress PIN
                }
                Watch.afterChange(context)
                SyncService.start(context, fromBackground = false)
            }
            Toast.makeText(context, txt(R.string.quiet_toast, name, clock(ends(System.currentTimeMillis())[time])).get(context), Toast.LENGTH_SHORT).show()
            close()
        }
        return
    }
    val until = clock(times[time].second)
    Page(stringResource(R.string.quiet_title, name), close) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Block {
                times.forEachIndexed { i, (label, _) ->
                    if (i > 0) BlockDivider()
                    RadioBlockRow(if (i == 2) LineIcons.moon else LineIcons.clock, label, stringResource(R.string.until_time, clock(times[i].second)), time == i) { time = i }
                }
            }
            var open by remember { mutableStateOf(false) }
            Block {
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { open = !open }.padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(LineIcons.info, null, Modifier.size(22.dp), tint = if (LocalDark.current) LocalAccent.current.fill else LocalAccent.current.ink)
                    Text(stringResource(R.string.pause_what_happens), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold))
                    Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, null, tint = MaterialTheme.colorScheme.outline)
                }
                if (open) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) {
                    Steps(
                        listOf(
                            stringResource(R.string.quiet_1, name, until),
                            stringResource(if (sos) R.string.quiet_2_sos else R.string.quiet_2, name),
                            stringResource(if (sos || othersSos.isNotEmpty()) R.string.quiet_3 else R.string.quiet_3_nobody),
                        ),
                    )
                }
            }
            Block {
                BlockRow(
                    LineIcons.sos, stringResource(R.string.quiet_sos, name),
                    when {
                        sos -> stringResource(R.string.quiet_sos_on, name)
                        othersSos.isEmpty() -> stringResource(R.string.quiet_sos_nobody)
                        else -> stringResource(R.string.quiet_sos_off, People.names(othersSos).str())
                    },
                    trailing = { AccentSwitch(sos, { sos = it }) },
                )
                if (!sos && othersSos.isEmpty()) {
                    Row(Modifier.fillMaxWidth().background(LocalStatus.current.warnBg).padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(LineIcons.sos, null, Modifier.size(18.dp), tint = StatusWarn)
                        Text(stringResource(R.string.quiet_add_someone), style = MaterialTheme.typography.bodyMedium, color = StatusWarn)
                    }
                }
            }
            MainButton(stringResource(R.string.quiet_button), { pin = true }, Modifier.fillMaxWidth())
            Text(stringResource(R.string.pin_next), Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal suspend fun resumeQuiet(context: android.content.Context, p: PersonPrefs, duress: Boolean) = withContext(NonCancellable + Dispatchers.IO) {
    Sos.step(context) { m, o, n, c ->
        Quiet.resume(p, o, n, duress, c)
        if (duress) Sos.startHidden(m, o, n, c, row = null)
    }
    Watch.afterChange(context)
    SyncService.start(context, fromBackground = false)
}

/** One small round icon per thing. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShareIcons(things: List<WhoSees.Thing>, modifier: Modifier = Modifier) {
    val a = LocalAccent.current
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        things.forEach { t ->
            val title = stringResource(t.title)
            Box(Modifier.size(28.dp).background(a.bg, CircleShape).semantics { contentDescription = title }, contentAlignment = Alignment.Center) {
                Icon(thingIcon(t.key), null, Modifier.size(15.dp), tint = if (LocalDark.current) a.fill else a.ink)
            }
        }
    }
}

/**
 * The person screen's sharing block: what they share with you, and what you share with them (a share for a while with
 * Stop behind the PIN, or a way to start one, the quiet pause with Resume behind the PIN). The second row opens their
 * settings ([onSettings]); [go] opens "share", "quiet", "stop" or "resume".
 */
@Composable
internal fun SharingBlock(p: PersonPrefs, l: PersonLook, onSettings: () -> Unit, go: (String) -> Unit) {
    val name = People.name(p)
    val now = l.now
    val nowS = now / 1000
    val always = People.circle(p, cover = true).share and TempShare.BITS == TempShare.BITS
    var askResume by remember { mutableStateOf(false) }
    if (askResume) {
        AlertDialog(
            onDismissRequest = { askResume = false },
            title = { Text(stringResource(R.string.resume_ask, name)) },
            text = { Steps(listOf(stringResource(R.string.resume_1, name), stringResource(R.string.resume_2, name), stringResource(R.string.pin_next))) },
            confirmButton = {
                TextButton(onClick = {
                    askResume = false
                    go("resume") // behind the PIN: here, sharing more can be the harm
                }) { Text(stringResource(R.string.resume)) }
            },
            dismissButton = { TextButton(onClick = { askResume = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    SectionTitle(stringResource(R.string.person_sharing))
    Block {
        // What they share with you.
        BlockRow(
            LineIcons.people, stringResource(R.string.person_shares_with_you, name), "",
            below = {
                val gets = WhoSees.of(l.status.sharesAt(nowS))
                when {
                    l.status.shares < 0 -> Text(stringResource(R.string.person_shares_old), style = MaterialTheme.typography.bodySmall, color = quiet)
                    gets.isEmpty() -> Text(stringResource(R.string.nothing_yet), style = MaterialTheme.typography.bodySmall, color = quiet)
                    else -> ShareIcons(gets)
                }
                if (l.status.tempUntil > nowS) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(LineIcons.clock, null, Modifier.size(14.dp), tint = quiet)
                        Text(
                            if (l.status.tempTrip) stringResource(R.string.person_temp_trip) else stringResource(R.string.person_temp_until, clock(l.status.tempUntil * 1000)),
                            style = MaterialTheme.typography.bodySmall, color = quiet,
                        )
                    }
                }
                when (l.status.prec) {
                    Fuzzy.AREA -> stringResource(R.string.person_prec_area)
                    Fuzzy.WRONG -> stringResource(R.string.person_prec_wrong)
                    else -> null
                }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = quiet) }
            },
        )
        BlockDivider()
        // What you share with them.
        BlockRow(
            LineIcons.user, stringResource(R.string.you_share_with, name), "", onClick = onSettings, trailing = { Chevron() },
            below = {
                val gets = WhoSees.of(People.circle(p, cover = true).share)
                if (gets.isEmpty()) Text(stringResource(R.string.nothing_yet), style = MaterialTheme.typography.bodySmall, color = quiet) else ShareIcons(gets)
                if (TempShare.shown(p, now)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(LineIcons.clock, null, Modifier.size(16.dp))
                        Text(stringResource(R.string.sees_route_live, WhoSees.until(p).str()), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        SecondaryButton(stringResource(R.string.stop), { go("stop") })
                    }
                } else if (!always && !Quiet.on(p, now)) {
                    SecondaryButton(stringResource(R.string.share_for_a_while), { go("share") }, Modifier.fillMaxWidth())
                }
                if (Quiet.on(p, now)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(LineIcons.clock, null, Modifier.size(16.dp))
                        Text(stringResource(R.string.quiet_paused_for, name, clock(Quiet.until(p))), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        SecondaryButton(stringResource(R.string.resume), { askResume = true })
                    }
                } else {
                    Text(
                        stringResource(R.string.quiet_title, name), Modifier.clickable(role = Role.Button) { go("quiet") }.padding(vertical = 4.dp),
                        style = MaterialTheme.typography.labelLarge, color = if (LocalDark.current) LocalAccent.current.fill else LocalAccent.current.ink,
                    )
                }
            },
        )
    }
}

