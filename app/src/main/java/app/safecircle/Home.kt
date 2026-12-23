package app.safecircle

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.heightIn
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.ZoneId

fun ago(thenMs: Long, nowMs: Long): Txt {
    val min = ((nowMs - thenMs) / 60_000).toInt()
    return when {
        min < 1 -> txt(R.string.ago_now)
        min < 60 -> txt(R.string.ago_min, min)
        min < 48 * 60 -> txt(R.string.ago_hours, min / 60)
        else -> plural(R.plurals.ago_days, min / 1440, min / 1440)
    }
}

/** How long since: "5 min", "3 h", "2 days" (for "nothing heard for ..."). */
fun span(thenMs: Long, nowMs: Long): Txt {
    val min = ((nowMs - thenMs) / 60_000).toInt().coerceAtLeast(1)
    return when {
        min < 60 -> txt(R.string.minutes_short, min)
        min < 48 * 60 -> txt(R.string.hours_short, min / 60)
        else -> plural(R.plurals.days, min / 1440, min / 1440)
    }
}

/**
 * What Home says about one person: how worried to be, and one line without their name. [reply]: their quick message
 * of the last hour (M15), [via]: how their newest message came ([Via]).
 */
class PersonLook(
    val p: PersonPrefs, val name: String, val status: PartnerStatus, val tone: Tone, val line: Txt, val pill: Int = R.string.pill_ok,
    val reply: Txt? = null, val via: Int = 0, val now: Long = 0,
) {
    val where = status.checkIn?.takeIf { it.lat != null && it.lon != null }
    val sos = status.sos?.takeIf { it.active } != null
    val live = status.shares < 0 || status.sharesAt(now / 1000) and People.LIVE != 0 // a share for a while counts (M17)

    companion object {
        fun of(p: PersonPrefs, now: Long, zone: ZoneId): PersonLook {
            val s = PartnerStatus.load(p)
            val sos = s.sos?.takeIf { it.active }
            // A duress pause stays on show, even late or resumed, until a newer text says more.
            val pause = s.pause?.takeIf { it.paused(now / 1000) || (it.duress && it.time >= s.checkInTime) }
            val alert = s.alert?.takeIf { it.on && it.time >= s.checkInTime } // until a newer check-in says more
            val checkIns = s.shares < 0 || s.shares and People.CHECKINS != 0
            val overdue = Missed.overdueNow(p, now, zone)
            val unverified = p.getLong("partnerUnverified", 0) > 0
            val line = when {
                sos != null -> txt(if (sos.duress) R.string.line_duress_see else R.string.line_sos)
                pause?.duress == true -> txt(R.string.line_paused_duress)
                alert?.type == 'K' -> txt(R.string.line_duress_location)
                alert != null -> when (alert.type) {
                    'N' -> txt(R.string.line_moved, clock(alert.time * 1000))
                    'R' -> {
                        val trip = txt(when (alert.why) {
                            Journey.STOPPED -> R.string.line_trip_stopped
                            Journey.AWAY -> R.string.line_trip_away
                            else -> R.string.line_trip_late
                        })
                        JourneyReason.words(alert.reason)?.let { txt(R.string.line_with_reason, trip, txt(it)) } ?: trip
                    }
                    'L' -> txt(R.string.line_location_off)
                    'Z' -> txt(R.string.line_still)
                    else -> txt(R.string.line_battery)
                }
                s.left > 0 -> txt(R.string.line_set_up_again)
                unverified -> txt(R.string.line_unverified)
                pause != null -> txt(R.string.line_paused_until, clock(pause.until * 1000)) // never duress here
                !checkIns -> if (s.heard > 0) txt(R.string.line_heard, ago(s.heard * 1000, now)) else txt(R.string.line_sos_only)
                s.checkIn == null -> txt(R.string.line_no_checkin)
                overdue -> txt(R.string.line_overdue, span(s.heard * 1000, now))
                else -> txt(R.string.line_checked_in, ago(s.checkInTime * 1000, now)) // the battery has its own icon on the row
            }
            val tone = when {
                sos != null || pause?.duress == true || alert?.type == 'K' -> Tone.ALARM
                unverified || s.left > 0 || pause != null || alert != null || (checkIns && (s.checkIn == null || overdue)) -> Tone.WARN
                else -> Tone.OK
            }
            val word = pill(
                sos != null, pause?.duress == true || alert?.type == 'K', alert?.type, alert?.why ?: 0, s.left > 0 || unverified,
                pause != null, checkIns && s.checkIn == null, checkIns && overdue,
            )
            return PersonLook(p, People.name(p), s, tone, line, word, QuickReply.shown(p, now / 1000), Via.of(p), now)
        }

        /** The pill's word: what's wrong, in a word or two (the line under their name says the rest). Same order as the line. */
        fun pill(sos: Boolean, duress: Boolean, alert: Char?, why: Int, repair: Boolean, paused: Boolean, waiting: Boolean, late: Boolean): Int = when {
            sos -> R.string.pill_sos
            duress -> R.string.pill_duress
            alert != null -> when (alert) {
                'N' -> R.string.pill_moved
                'R' -> when (why) {
                    Journey.STOPPED -> R.string.pill_stopped
                    Journey.AWAY -> R.string.pill_off_track
                    else -> R.string.pill_late
                }
                'L' -> R.string.pill_location_off
                'Z' -> R.string.pill_still
                else -> R.string.pill_low_battery
            }
            repair -> R.string.pill_pair_again
            paused -> R.string.pill_paused
            waiting -> R.string.pill_waiting
            late -> R.string.pill_late
            else -> R.string.pill_ok
        }
    }
}

// ---- Home rules (Android-free, unit-tested in M13Test and OverhaulUiTest) ----

/** The circle tabs above the people list. [ALL] = everyone. */
object Tabs {
    const val ALL = ""

    /** The circles people are in, in Settings order. None at all unless that's two or more: one circle has nothing to filter. */
    fun of(circles: List<Circle>, used: Collection<String>): List<Circle> = circles.filter { it.id in used }.takeIf { it.size > 1 }.orEmpty()

    /** A tab that went away (its last person moved or left) falls back to everyone. */
    fun current(tab: String, tabs: List<Circle>) = if (tabs.any { it.id == tab }) tab else ALL

    fun shows(tab: String, circle: String) = tab == ALL || tab == circle
}

/** The people sheet. [y] = how far below fully open, in px: 0 = open, [range] = lowered to just your own card. */
object Sheet {
    const val FLING = 1000f // px/s: a flick faster than this goes where it was flicked

    /** Where the sheet comes to rest after a drag: the way it was flicked, else the nearer end. */
    fun settle(y: Float, velocity: Float, range: Float): Float = when {
        range <= 0f -> 0f
        velocity > FLING -> range
        velocity < -FLING -> 0f
        y > range / 2 -> range
        else -> 0f
    }
}

/** The chip over the map only appears when someone needs a look; when all is fine each row already says so. */
fun chipShown(worst: Tone?) = worst == Tone.WARN || worst == Tone.ALARM

/** Their best known spot: their newest route point or their last check-in's spot, whichever is likely closer ([Whereabouts.best]). */
internal fun newestSpot(l: PersonLook, trail: TrailPoint?): Whereabouts.Spot? = Whereabouts.best(
    trail?.let { Whereabouts.Spot(it.lat, it.lon, -1, it.time) },
    l.where?.let { Whereabouts.Spot(it.lat!!, it.lon!!, it.accuracy, it.fixTime) },
)

/**
 * "At Home · 10 min", else "2.1 km from you" when both spots are known (worked out here, never by a geocoder), else
 * null. An area spot (M17) says so instead of a distance it doesn't know, and so does someone who shares no spot.
 */
internal fun whereLine(l: PersonLook, newest: Whereabouts.Spot?, own: Pair<Double, Double>?): Txt? =
    Whereabouts.place(l.p, l.status, newest)?.let { Whereabouts.line(it, l.now) }
        ?: if (newest != null && Fuzzy.isArea(newest.accuracy)) txt(R.string.where_area)
        else if (newest == null && l.status.prec == Fuzzy.WRONG) txt(R.string.where_only_if_wrong)
        else newest?.let { Whereabouts.far(it, own) } // a rough real spot says how rough: "2.1 km from you · within 1.2 km"

@Composable
internal fun toneColor(t: Tone) = when (t) {
    Tone.OK -> StatusOk
    Tone.WARN -> StatusWarn
    Tone.ALARM -> StatusAlarm
}

/** What Health last found, so Home opens with it instead of an empty line that then pops in. */
@Volatile internal var lastProblems = emptyList<Problem>()

/** A picture file as an image, decoded off the main thread and redrawn when [rev] (its time in prefs) changes. Null when there is none. */
@Composable
fun rememberPhoto(f: File, rev: Long): ImageBitmap? {
    val first = remember(f.path, rev) { Photos.cached(f, rev) }
    val bitmap by produceState(first, f.path, rev) { value = withContext(Dispatchers.IO) { Photos.load(f, rev) } }
    return remember(bitmap) { bitmap?.asImageBitmap() }
}

/**
 * Home: the map with everyone on it, a sheet of people that peeks and drags open, and a bar along the bottom that
 * is always there (Pause / Journey and SOS), so nothing ever hides under the SOS.
 */
@Composable
fun Home(
    prefs: SharedPreferences, name: String, onHistory: () -> Unit, onSettings: () -> Unit, onHealth: () -> Unit, onPause: () -> Unit,
    onPeople: () -> Unit, onJourney: () -> Unit, onPerson: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    // Refresh when a text arrives or is sent (prefs change), back from an Android settings page, and every 30 s for
    // the "min ago" labels. Saved spots, route points and the outbox come from the database the moment they change
    // (and stop being watched while Home is out of sight).
    var bump by remember { mutableIntStateOf(0) } // "Checked in" turning back into the button
    val tick = rememberPrefsTick(prefs) + bump
    // A dozen calls into Android (permissions, battery, the running service): never on the main thread.
    val problems by produceState(lastProblems, tick) { value = withContext(Dispatchers.IO) { Health.problems(context) }.also { lastProblems = it } }
    val db = remember { Db.get(context) }
    val rows by remember { db.outbox().observe() }.collectAsStateWithLifecycle(emptyList())
    val waiting = remember(rows, tick) { rows.count { Outbox.shows(prefs, People.get(prefs, it.person), it.type, System.currentTimeMillis()) } } // never a hint of what the duress PIN hides
    val now = remember(tick) { System.currentTimeMillis() }
    val zone = ZoneId.systemDefault()
    // Whoever needs a look first comes first.
    val people = remember(tick) { Covert.shown(prefs).map { PersonLook.of(it, now, zone) }.sortedByDescending { it.tone.ordinal } }
    val worst = people.firstOrNull()
    val lastSent = remember(tick) { prefs.getLong("lastSentOk", 0) }
    val ownSos = remember(tick) { Sos.shown(prefs) }
    val paused = remember(tick) { Pause.active(prefs, now) }
    val tripDue = remember(tick) { Trip.due(prefs) }
    val nightOn = remember(tick) { NightWatch.shown(prefs, now, zone) }
    val routeTo = remember(tick) { Covert.shown(prefs).filter { Route.shown(it, now) } }
    // The same colours your people see for you (a duress PIN shows exactly like the real one).
    val ownColor = when {
        ownSos -> StatusAlarm
        paused || (tripDue > 0 && Trip.stage(prefs) >= Trip.REMINDED) -> StatusWarn
        else -> StatusOk
    }

    var menuOpen by remember { mutableStateOf(false) } // the burger on your own card
    var centerTick by remember { mutableIntStateOf(0) } // the "centre on me" button on the map
    var followingMe by remember { mutableStateOf(false) }

    // Circle tabs: they filter the list and the map pins.
    var tab by rememberSaveable { mutableStateOf(Tabs.ALL) }
    val circleOf = remember(tick) { people.associate { it.p.id to People.circle(it.p, cover = true).id } }
    val tabs = remember(tick) { Tabs.of(People.circles(prefs, cover = true), circleOf.values) }
    val shownTab = Tabs.current(tab, tabs)
    val inTab = { l: PersonLook -> Tabs.shows(shownTab, circleOf[l.p.id] ?: "") }

    val mine by remember { db.fixes().observeLatest() }.collectAsStateWithLifecycle(null) // this phone's last saved spot
    // Each person's newest received point, the moment it's saved (no waiting for a refresh).
    val newest by remember { db.trail().observeNewest() }.collectAsStateWithLifecycle(emptyList())
    val trails = remember(newest) { newest.associateBy { it.person } }
    val pinPx = with(density) { PIN_PHOTO_DP.dp.roundToPx() }
    // Pictures only when one changes (they're cached, but this skips the disk check on every refresh).
    val photoRevs = people.map { it.p.id to it.p.getLong("partnerPhoto", 0) }
    val pinPhotos by produceState(emptyMap<String, Bitmap>(), photoRevs, pinPx) {
        value = withContext(Dispatchers.IO) { photoRevs.mapNotNull { (id, rev) -> Photos.pin(Photos.of(context, id), rev, pinPx)?.let { id to it } }.toMap() }
    }
    // DEV timings (Settings > Testing): Home's first frame, and how long new data takes to reach the screen.
    val changedAt = remember(tick, trails, mine) { android.os.SystemClock.uptimeMillis() }
    LaunchedEffect(changedAt) {
        withFrameNanos { }
        DevTimings.firstFrame()
        DevTimings.shown(changedAt)
    }
    val ownLive = rememberOwnFix() // follows you while Home is showing; the saved spot until the first fix
    val you = stringResource(R.string.you)
    val area = stringResource(R.string.pin_area)
    val ownPin = ownLive?.let { Pin(name.initial(), you, it.latitude, it.longitude, ownColor, own = true) }
        ?: mine?.let { Pin(name.initial(), you, it.lat, it.lon, ownColor, own = true) }
    val pins = listOfNotNull(ownPin) + people.filter(inTab).mapNotNull { l ->
        val ring = toneColor(l.tone)
        val photo = pinPhotos[l.p.id]
        val w = newestSpot(l, trails[l.p.id]) ?: return@mapNotNull null // their route point or check-in spot, whichever is better
        // M21: someone fine at one of their places says where and how long under their name ("At Home · 10 min").
        val at = Whereabouts.place(l.p, l.status, w)?.takeIf { l.tone == Tone.OK }?.let { "${l.name}\n${Whereabouts.line(it, l.now).str()}" }
        val isArea = Fuzzy.isArea(w.accuracy) // only an area: the name says so, so its middle isn't read as their spot
        Pin(l.name.initial(), if (isArea) "${l.name} · $area" else at ?: l.name, w.lat, w.lon, ring, photo = photo, key = "p${l.p.id}", area = isArea, accuracy = w.accuracy)
    }
    // Their number in the dialler (never a call by itself), or null when there's no number (a test person).
    val dial = { l: PersonLook ->
        l.p.getString("partnerPhone", null)?.takeIf { it.isNotEmpty() }?.let { n -> { runCatching { context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$n"))) }; Unit } }
    }
    // A person's row: their SOS screen while it runs, else their page (call, directions, live view, quick messages).
    val openPerson = { l: PersonLook -> if (l.sos) context.startActivity(SosActivity.partnerIntent(context, l.p.id)) else onPerson(l.p.id) }
    val ownSpot = ownLive?.let { it.latitude to it.longitude } ?: mine?.let { it.lat to it.lon }
    val needLook = people.count { it.tone != Tone.OK }
    val checkButton = remember(tick) {
        CheckInButton.state(!People.nobody(People.who(prefs, "C")), ownSos, paused, prefs.getLong("lastCheckIn", 0), System.currentTimeMillis())
    }
    val ownLine = if (paused) stringResource(R.string.home_paused_until, clock(Pause.until(prefs)))
        else (if (lastSent == 0L) stringResource(R.string.home_no_checkin_sent) else stringResource(R.string.home_checkin_sent, ago(lastSent, now).str())) +
            if (waiting > 0) pluralStringResource(R.plurals.home_waiting_signal, waiting, waiting) else ""
    var checking by remember { mutableStateOf(false) } // one tap, one check-in
    LaunchedEffect(checkButton) { if (checkButton == CheckInButton.State.JUST_SENT) { delay(CheckInButton.AGAIN_MS); bump++ } }
    val checkInNow = {
        if (!checking) {
            checking = true
            // Not cancellable: leaving Home halfway must not leave "checked in" saved with nothing sent.
            scope.launch(NonCancellable + Dispatchers.IO) {
                try {
                    CheckIns.send(context) // the hourly path: the same text, the same disguise after a duress cancel
                } finally {
                    CheckIns.schedule(context) // the next one is an hour from now
                    checking = false
                }
            }
            Toast.makeText(context, txt(R.string.checking_in_with, People.who(prefs, "C")).get(context), Toast.LENGTH_SHORT).show()
        }
    }

    val hairline = MaterialTheme.colorScheme.outlineVariant
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Sizes in px. The bar and the sheet's header measure themselves; the sheet fills what's left under the map buttons.
        var barPx by remember { mutableIntStateOf(0) }
        var contentPx by remember { mutableIntStateOf(Int.MAX_VALUE) } // everything in the sheet: it opens no taller than that
        var headerPx by remember { mutableIntStateOf(0) } // your own card (and any health line or journey above/under it): what stays showing when lowered
        val topPx = with(density) { (WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 76.dp).roundToPx() }
        val sheetPx = (constraints.maxHeight - topPx - barPx).coerceIn(0, contentPx)
        val handlePx = with(density) { 48.dp.roundToPx() }
        // Lowered, the sheet shows only the handle and your own card; pulled up it shows everyone (as tall as they need).
        val mini = (handlePx + headerPx).coerceAtMost(sheetPx)
        val range = (sheetPx - mini).toFloat()
        val sheet = rememberPullSheet(range)
        val barDp = with(density) { barPx.toDp() }
        val peekDp = with(density) { mini.toDp() }

        // Composed with the page, never later (a map view added afterwards stays blank on the S24).
        PeopleMap(pins, Modifier.fillMaxSize(), top = if (chipShown(worst?.tone)) 196.dp else 140.dp, bottom = peekDp + barDp + 56.dp, recenter = centerTick, onFollowing = { followingMe = it }, recenterButton = false, pinInfo = { here -> // + a pin's ring and name
            Column(Modifier.heightIn(max = 300.dp).scrollWithBar().padding(vertical = 4.dp)) {
                here.forEach { pin ->
                    val l = people.firstOrNull { "p${it.p.id}" == pin.key }
                    if (l != null) PersonCard(l, whereLine(l, newestSpot(l, trails[l.p.id]), ownSpot)) { openPerson(l) }
                    else MapCard(you, ownColor, ownLine)
                }
            }
        })
        if (pins.isEmpty()) {
            Surface(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 160.dp), shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                Text(stringResource(R.string.home_no_locations), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            MapButton(onHistory) { Icon(LineIcons.clock, stringResource(R.string.history)) }
            MapButton(onSettings) {
                BadgedBox(badge = { if (problems.isNotEmpty()) Badge(containerColor = StatusWarn) }) {
                    Icon(Icons.Default.Settings, stringResource(if (problems.isNotEmpty()) R.string.settings_attention else R.string.settings))
                }
            }
        }
        // Only when someone needs a look. It drops in from above and goes back the way it came.
        AnimatedVisibility(
            chipShown(worst?.tone), Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 70.dp, start = 16.dp, end = 16.dp),
            enter = slideInVertically(tween(260, easing = EaseOut)) { -it } + fadeIn(tween(200)),
            exit = slideOutVertically(tween(160, easing = EaseOut)) { -it } + fadeOut(tween(120)),
        ) {
            val w = worst ?: return@AnimatedVisibility
            AttentionChip(w, needLook - 1) { openPerson(w) }
        }

        // Back to you, like a maps app's "my location": sits on the sheet's top edge, rides up with it and fades out as it opens.
        // Before the sheet in this Box, so the open sheet covers it and takes the touches.
        if (ownPin != null) Box(
            Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = barDp + peekDp + 12.dp).graphicsLayer {
                // It rides on the sheet's top edge; it only fades once the sheet is lifted well clear (a sheet that cannot
                // go far, with few people, keeps it).
                val lift = sheet.range - sheet.offset
                translationY = -lift
                alpha = 1f - ((lift - 140.dp.toPx()) / 60.dp.toPx()).coerceIn(0f, 1f)
            },
        ) {
            MapButton({ centerTick++ }) {
                Icon(LineIcons.locate, stringResource(R.string.home_centre), tint = if (followingMe) (if (LocalDark.current) LocalAccent.current.fill else LocalAccent.current.ink) else LocalContentColor.current)
            }
        }
        // The sheet: everyone. It ends at the bar, so nothing ever sits under the SOS. Only the part that shows is laid
        // out, so its list scrolls within what you see.
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = barDp).fillMaxWidth().height(with(density) { sheetPx.toDp() }).clipToBounds()) {
        Surface(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight()
                // Slides as a whole (drawn lower), so a drag never re-measures the sheet or redraws its shadow.
                .graphicsLayer { translationY = sheet.offset },
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), shadowElevation = 12.dp,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(Modifier.pulls(sheet)) {
                Box {
                    Handle(sheet, stringResource(R.string.show_everyone), stringResource(R.string.show_less))
                    Box(Modifier.align(Alignment.CenterEnd).padding(end = 12.dp)) {
                            IconButton({ menuOpen = true }, Modifier.size(48.dp)) { Icon(Icons.Filled.Menu, stringResource(R.string.home_menu)) }
                            DropdownMenu(menuOpen, { menuOpen = false }) {
                                DropdownMenuItem({ Text(stringResource(if (paused) R.string.resume_checkins else R.string.pause_checkins)) }, {
                                    menuOpen = false
                                    if (!paused) onPause() else scope.launch(NonCancellable + Dispatchers.IO) { // leaving Home at once must not lose it
                                        Sos.step(context) { p, o, n, c -> Pause.resume(p, o, n, c) }
                                        Watch.afterChange(context)
                                    }
                                })
                                if (tripDue == 0L) DropdownMenuItem({ Text(stringResource(R.string.start_journey)) }, { menuOpen = false; onJourney() }) // while one runs, its card has the buttons
                                if (prefs.getBoolean("fakeOnHome", true)) FakeCall.DELAYS.forEach { s ->
                                    DropdownMenuItem({ Text(stringResource(if (s == 0) R.string.fake_now else R.string.fake_in, FakeCall.label(s).str())) }, {
                                        menuOpen = false
                                        FakeCallLink.start(context, s)
                                        if (s > 0) Toast.makeText(context, txt(R.string.fake_rings_in, FakeCall.label(s)).get(context), Toast.LENGTH_SHORT).show()
                                    })
                                }
                            }
                    }
                }
            Column(Modifier.scrollWithBar { sheet.offset <= 1f }.onSizeChanged { contentPx = it.height + handlePx }.padding(horizontal = 20.dp).padding(bottom = 4.dp)) {
                Column {
                  Column(Modifier.onSizeChanged { headerPx = it.height }) {
                    AnimatedVisibility(problems.isNotEmpty(), enter = fadeIn(tween(200)) + expandVertically(tween(250, easing = EaseOut)), exit = fadeOut(tween(120)) + shrinkVertically(tween(200, easing = EaseOut))) {
                        val first = problems.firstOrNull() ?: return@AnimatedVisibility
                        HealthLine(if (problems.size > 1) stringResource(R.string.home_problems_more, first.title.str(), problems.size - 1) else first.title.str(), onHealth)
                    }
                    OwnRow(
                        prefs, name, ownColor,
                        ownLine,
                        listOfNotNull(
                            stringResource(R.string.home_night_until, clock(NightWindow.nextHour(NightWindow.load(prefs).end, now, zone))).takeIf { nightOn },
                            stringResource(R.string.home_sharing_route, People.names(routeTo).str()).takeIf { routeTo.isNotEmpty() },
                        ),
                        // Not while paused or during your SOS (its updates take the check-ins' place); a hidden duress SOS looks normal.
                        next = if (checkButton == CheckInButton.State.READY || checkButton == CheckInButton.State.JUST_SENT) {
                            stringResource(R.string.home_next_checkin, clock(CheckIns.nextAt(prefs.getLong("lastCheckIn", 0), now)))
                        } else null,
                        check = checkButton, onCheckIn = checkInNow,
                    )
                    if (tripDue > 0) {
                        JourneyCard(prefs, now, ownSpot)
                        Box(Modifier.height(12.dp))
                    }
                    // Someone's SOS stays on show when the sheet is lowered, under your own card.
                    people.filter { it.sos }.forEach { l ->
                        key(l.p.id) {
                            PersonRow(l, toneColor(l.tone), whereLine(l, newestSpot(l, trails[l.p.id]), ownSpot), Modifier.padding(bottom = 10.dp), onCall = dial(l)) { openPerson(l) }
                        }
                    }
                  }
                    if (tabs.isNotEmpty()) {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            (listOf(Circle(Tabs.ALL, txt(R.string.all), 0)) + tabs).forEach { c ->
                                FilterChip(
                                    shownTab == c.id, { tab = c.id }, { Text(c.name.str()) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = pillColor(), selectedLabelColor = Color.White,
                                    ),
                                )
                            }
                        }
                    }
                }
                people.filter { !it.sos }.forEach { l ->
                    key(l.p.id) {
                        AnimatedVisibility(
                            inTab(l),
                            enter = fadeIn(tween(200, 60)) + expandVertically(tween(250, easing = EaseOut)),
                            exit = fadeOut(tween(120)) + shrinkVertically(tween(200, easing = EaseOut)),
                        ) {
                            PersonRow(
                                l, toneColor(l.tone), whereLine(l, newestSpot(l, trails[l.p.id]), ownSpot),
                                Modifier.padding(bottom = 10.dp),
                                onCall = if (l.tone == Tone.OK) null else dial(l), // a worried look wants a call, one tap away
                            ) { openPerson(l) }
                        }
                    }
                }
                if (people.isEmpty()) EmptyState(LineIcons.people, stringResource(R.string.home_empty), stringResource(R.string.home_empty_text), action = stringResource(R.string.add_person), onAction = onPeople)
            }
            }
        }
        }

        // Always there, never covered: SOS.
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { barPx = it.height }
                .pointerInput(Unit) {} // a touch between the buttons stops here, never reaching the sheet below
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .drawBehind { drawLine(hairline, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx()) }
                .navigationBarsPadding().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 12.dp),
        ) {
            SosBar(ownSos) { context.startActivity(SosActivity.intent(context, arm = true)) }
        }
    }
}

/** Only while something is broken: what, and a way to fix it. Amber, like every "check this". */
@Composable
private fun HealthLine(text: String, onFix: () -> Unit) {
    val s = LocalStatus.current
    Surface(onClick = onFix, Modifier.fillMaxWidth().padding(bottom = 12.dp), shape = MaterialTheme.shapes.medium, color = s.warnBg) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Filled.Warning, null, Modifier.size(18.dp), tint = s.warn)
            Text(text, Modifier.weight(1f), color = s.warn, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(stringResource(R.string.fix), color = s.warn, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        }
    }
}

/** You: your picture (tap to add, change or remove it), your name and what your phone is doing. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OwnRow(
    prefs: SharedPreferences, name: String, ring: Color, line: String, modes: List<String>, next: String? = null,
    check: CheckInButton.State = CheckInButton.State.HIDDEN, onCheckIn: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val photo = rememberPhoto(Photos.mine(context), prefs.getLong("photoAt", 0))
    var menu by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            val jpeg = Photos.make(context, uri)
            if (jpeg != null) Photos.setMine(context, jpeg)
            else withContext(Dispatchers.Main) { Toast.makeText(context, txt(R.string.photo_failed).get(context), Toast.LENGTH_LONG).show() }
        }
    }
    val choose = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    Column(Modifier.padding(bottom = 14.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box {
            Box(
                Modifier.clip(CircleShape).clickable(onClickLabel = stringResource(if (photo == null) R.string.photo_add else R.string.photo_change)) {
                    if (photo == null) choose() else menu = true
                },
            ) { Avatar(name, ring, 52.dp, photo) }
            if (photo == null) { // a small pencil: your picture is one tap away (and optional)
                Box(
                    Modifier.align(Alignment.BottomEnd).size(20.dp).background(MaterialTheme.colorScheme.primary, CircleShape)
                        .border(2.dp, MaterialTheme.colorScheme.surfaceContainerLow, CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Edit, null, Modifier.size(11.dp), tint = MaterialTheme.colorScheme.onPrimary) }
            }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text(stringResource(R.string.photo_choose_another)) }, {
                    menu = false
                    choose()
                })
                DropdownMenuItem({ Text(stringResource(R.string.photo_remove)) }, {
                    menu = false
                    scope.launch(Dispatchers.IO) { Photos.setMine(context, null) }
                })
            }
        }
        Column(Modifier.weight(1f).animateContentSize(tween(250, easing = EaseOut)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name.ifBlank { stringResource(R.string.you) }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            next?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (check != CheckInButton.State.HIDDEN) {
            val source = remember { MutableInteractionSource() }
            // Greyed while paused (the line above says until when) and for a minute after one went.
            Button(
                onCheckIn, Modifier.height(48.dp).pressScale(source), enabled = check == CheckInButton.State.READY,
                contentPadding = PaddingValues(horizontal = 14.dp), interactionSource = source, colors = ButtonDefaults.buttonColors(pillColor(), Color.White),
            ) {
                Text(stringResource(if (check == CheckInButton.State.JUST_SENT) R.string.checked_in else R.string.check_in_now), style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
    // What's switched on, as quiet tags under the text (the full width, so a name is never cut): there at a glance,
    // never louder than the people below.
    if (modes.isNotEmpty()) FlowRow(Modifier.padding(start = 64.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        modes.forEach {
            Text(
                it, Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    }
}

/**
 * The chip over the map: who needs a look first and why, plus how many more. Amber for "check on them"; for an SOS or
 * a duress sign it turns solid red with white text, the strongest thing on the screen.
 */
@Composable
private fun AttentionChip(l: PersonLook, more: Int, onClick: () -> Unit) {
    val s = LocalStatus.current
    val alarm = l.tone == Tone.ALARM
    val bg by animateColorAsState(if (alarm) s.alarm else s.warnBg, tween(300), label = "chipBg")
    val fg by animateColorAsState(if (alarm) Color.White else s.warn, tween(300), label = "chipFg")
    Surface(onClick = onClick, shape = CircleShape, shadowElevation = if (alarm) 6.dp else 3.dp, color = bg) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 10.dp).animateContentSize(tween(250, easing = EaseOut)),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Filled.Warning, null, Modifier.size(16.dp), tint = fg)
            // Name and reason read as one sentence (4 dp apart, like a space); a long name is cut, never the reason.
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(l.name, Modifier.widthIn(max = 120.dp), color = fg, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                AnimatedContent(if (more > 0) stringResource(R.string.chip_more, l.line.str(), more) else l.line.str(), transitionSpec = { fadeIn(tween(220, 60)) togetherWith fadeOut(tween(120)) }, label = "chip") {
                    Text(it, color = fg, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * One person (Home, Settings > People): picture or initial in their status ring, name, a pill (colour, icon and word),
 * and under the name what matters most first: what's wrong, else their quick message of the last hour, else where
 * they are ([where]); then a quiet line with battery, how their last message came, and when.
 */
@Composable
internal fun PersonRow(l: PersonLook, ring: Color, where: Txt?, modifier: Modifier = Modifier, onCall: (() -> Unit)? = null, onClick: () -> Unit) {
    val photo = rememberPhoto(Photos.of(LocalContext.current, l.p.id), l.p.getLong("partnerPhoto", 0))
    val ok = l.tone == Tone.OK
    val top = if (!ok) l.line else l.reply ?: where ?: l.line
    val second = if (!ok) l.reply else if (l.reply != null) where else null
    Surface(onClick = onClick, modifier, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLowest) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Avatar(l.name, ring, 46.dp, photo)
            Column(Modifier.weight(1f).animateContentSize(tween(250, easing = EaseOut)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(l.name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    l.status.checkIn?.battery?.let { BatteryChip(it) } // M21: next to the name, where it's read first
                }
                listOfNotNull(top, second).forEach { t ->
                    val said = t == l.reply // their own words read darker
                    Text(
                        t.str().replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium, fontWeight = if (said) FontWeight.SemiBold else null,
                        color = if (said) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                MetaLine(l, showAgo = top != l.line, battery = false)
            }
            if (onCall != null) IconButton(onCall) { Icon(Icons.Filled.Call, stringResource(R.string.call_person, l.name)) }
            StatusPill(stringResource(l.pill), l.tone)
        }
    }
}

/** Someone tapped on the map: what's wrong or where they are, then battery, how they were last heard and when. A tap opens their page. */
@Composable
private fun PersonCard(l: PersonLook, where: Txt?, open: () -> Unit) {
    val top = if (l.tone != Tone.OK) l.line else where ?: l.line
    MapCard(l.name, toneColor(l.tone), top.str().replaceFirstChar { it.uppercase() }, open) { MetaLine(l, showAgo = top != l.line) }
}

/** The words in a card over someone on the map ([MapBubble]). [open] null = nothing to open. */
@Composable
internal fun MapCard(name: String, ring: Color, line: String, open: (() -> Unit)? = null, more: @Composable () -> Unit = {}) {
    Row(
        (if (open != null) Modifier.clickable(role = Role.Button, onClick = open) else Modifier).padding(start = 16.dp, end = if (open != null) 10.dp else 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(ring, 8)
                Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            more()
        }
        if (open != null) Chevron()
    }
}

/** Battery (amber under 20%; [battery] false when a chip already shows it), how their newest message came, and when (unless the line above already says it). */
@Composable
internal fun MetaLine(l: PersonLook, showAgo: Boolean, battery: Boolean = true) {
    val battery = l.status.checkIn?.battery?.takeIf { battery }
    val via = Via.word(l.via)
    val heard = l.status.heard.takeIf { showAgo && it > 0 }
    if (battery == null && via == null && heard == null) return
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        battery?.let { b ->
            val tint = if (b < 20) StatusWarn else quiet
            val label = stringResource(R.string.battery_level, b)
            Row(Modifier.semantics(mergeDescendants = true) { contentDescription = label }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                BatteryIcon(b, tint)
                Text("$b%", style = MaterialTheme.typography.labelMedium, color = tint)
            }
        }
        via?.let { w ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Icon(if (l.via == Via.NET) LineIcons.cloud else LineIcons.bubble, null, Modifier.size(15.dp), tint = quiet)
                Text(stringResource(w), style = MaterialTheme.typography.labelMedium, color = quiet)
            }
        }
        heard?.let { Text(ago(it * 1000, l.now).str(), style = MaterialTheme.typography.labelMedium, color = quiet) }
    }
}

/** A small battery outline, filled to [level] percent. */
@Composable
internal fun BatteryIcon(level: Int, tint: Color) {
    androidx.compose.foundation.Canvas(Modifier.size(width = 20.dp, height = 12.dp)) {
        val s = 1.5.dp.toPx()
        val body = Size(size.width - 3.dp.toPx(), size.height)
        drawRoundRect(tint, Offset(s / 2, s / 2), Size(body.width - s, body.height - s), CornerRadius(2.dp.toPx()), style = androidx.compose.ui.graphics.drawscope.Stroke(s))
        drawRoundRect(tint, Offset(body.width, size.height * 0.3f), Size(2.dp.toPx(), size.height * 0.4f), CornerRadius(1.dp.toPx()))
        val inner = body.width - 4 * s
        drawRect(tint, Offset(2 * s, 2 * s), Size(inner * level.coerceIn(5, 100) / 100f, body.height - 4 * s))
    }
}

/**
 * The SOS bar: full width, always at the bottom. One tap opens the cancel countdown; nothing is sent straight away.
 * While your own SOS is on it opens that instead, with a slow ring going out from it (the only thing on Home that pulses).
 */
@Composable
private fun SosBar(active: Boolean, onClick: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    val red = StatusAlarm
    val what = stringResource(if (active) R.string.sos_bar_on else R.string.sos_bar_off)
    val wave = if (active) {
        rememberInfiniteTransition(label = "sos").animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = EaseOut), RepeatMode.Restart), label = "wave").value
    } else 0f
    Surface(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onClick()
        },
        modifier = Modifier.fillMaxWidth().height(64.dp)
            .drawBehind {
                if (!active) return@drawBehind
                val g = 10.dp.toPx() * wave
                drawRoundRect(
                    red.copy(alpha = 0.35f * (1f - wave)), Offset(-g, -g), Size(size.width + 2 * g, size.height + 2 * g),
                    CornerRadius(20.dp.toPx() + g),
                )
            }
            .pressScale(source, 0.97f)
            .semantics { contentDescription = what },
        shape = RoundedCornerShape(20.dp), color = red, shadowElevation = 4.dp, interactionSource = source,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Crossfade(active, animationSpec = tween(250), label = "sosLabel") { on ->
                Text(
                    stringResource(if (on) R.string.sos_bar_open else R.string.pill_sos), color = Color.White, style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.ExtraBold, letterSpacing = if (on) 0.sp else 2.sp,
                )
            }
        }
    }
}

/** A round button floating over the map, on its own background so it reads on any map. */
@Composable
internal fun MapButton(onClick: () -> Unit, size: Dp = 48.dp, content: @Composable () -> Unit) {
    Surface(
        onClick = onClick, modifier = Modifier.size(size), shape = CircleShape, shadowElevation = 3.dp,
        color = MaterialTheme.colorScheme.surfaceContainerLowest, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) { Box(contentAlignment = Alignment.Center) { content() } }
}

/** Picture (or initial) in a circle, ringed in the status colour. The ring is always there and changes colour smoothly. */
@Composable
fun Avatar(name: String, ring: Color, size: Dp, photo: ImageBitmap? = null) {
    val r by animateColorAsState(ring, tween(400), label = "ring")
    Box(
        Modifier.size(size).border(3.dp, r, CircleShape).padding(5.dp).clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Crossfade(photo, animationSpec = tween(250), label = "photo") { p ->
            if (p != null) Image(p, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    name.trim().take(1).uppercase().ifEmpty { "?" },
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    style = if (size >= 80.dp) MaterialTheme.typography.displaySmall else MaterialTheme.typography.titleMedium,
                )
            }
        }
    }
}
