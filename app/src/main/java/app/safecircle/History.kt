package app.safecircle

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---- Rules (Android-free, unit-tested) ----

/**
 * What the History screen is built from. Keyed by the message id, so the same text seen twice is one line.
 * [type] is the outbox row label for sent texts (so a duress cancel reads exactly like a real one) and the message
 * type for received ones. Never holds coordinates.
 */
object History {
    /** The kinds the Show sheet can hide, in its order. */
    enum class Tab(val chip: Int) {
        ALERTS(R.string.history_tab_alerts), SOS(R.string.history_tab_sos), JOURNEYS(R.string.history_tab_journeys),
        PLACES(R.string.history_tab_places), CHECKINS(R.string.history_tab_checkins), PAUSES(R.string.history_tab_pauses),
    }

    /** How many days the screen pages through: everything older is gone ([Retention]). */
    const val DAYS = 30

    /** The "You" chip. Not a name anyone can pair with. */
    const val YOU = "\u0001you"

    fun tab(type: String) = when (type) {
        "C", "H", "K", "G" -> Tab.CHECKINS
        "S", "E", "T", "LA", "LV", "D" -> Tab.SOS // LV: live SOS video (M23b, local only); LA: live SOS audio started/ended (M23a, local only); D: someone's live audio switch
        "P" -> Tab.PAUSES
        "R" -> Tab.JOURNEYS
        "A" -> Tab.PLACES
        else -> Tab.ALERTS // N, L, B, U and the local "M" (missed check-in)
    }

    /** Small, coordinate-free facts from a received body, for [describe]. */
    fun detail(type: Char, body: String): String {
        val f = fields(body) ?: return ""
        return when (type) {
            'S', 'E' -> if (f["d"] == "1") "duress" else ""
            'P' -> f["u"]?.toLongOrNull()?.let { if (f["d"] == "1") "$it duress" else "$it" } ?: ""
            'N' -> f["m"] ?: ""
            'R' -> (f["o"] ?: "") + (f["w"]?.let { ":$it" } ?: "") + (if (f["a"] == "1") ":a" else "")
            'A' -> (f["e"] ?: "") + ":" + Places.nameOf(f["n"])
            'K' -> if (f["d"] == "1") "duress" else f["k"] ?: ""
            'G' -> f["q"] ?: ""
            // m23a-duress: d=1 = the duress PIN turned it "off"; it still runs (o=v: the video switch, M23b). "1v" audio and video on, "1a" audio only
            'D' -> if (f["d"] == "1") (if (f["o"] == "v") "duressv" else "duress")
            else (f["on"] ?: "") + (if (f["on"] == "1") mapOf("1" to "v", "0" to "a")[f["v"]] ?: "" else "")
            'X' -> if (f["d"] == "1") "duress" else (f["x"] ?: "") + (if (f["w"] == "1") "w" else "") + ":" + (f["b"] ?: "") // M23a: "0:41" off, "1:41" on, "1w:41" on after a forced off
            else -> f["b"] ?: "" // battery
        }
    }

    /**
     * Adds a line (once per id) and drops lines older than the 30 days locations are kept for. A failure here is
     * swallowed on purpose: the log must never stop an alarm from ringing or a text from being marked sent.
     */
    suspend fun log(dao: EntryDao, e: Entry, now: Long) {
        runCatching {
            dao.add(e)
            dao.prune(Retention.cutoff(now))
        }
    }

    /**
     * Whether a sent row goes in History. Not the hidden SOS updates of a duress SOS ([hiddenSos]: an SOS is running and
     * nothing shows it): with fast duress updates on they are labelled "S", and "SOS sent" lines after an "I'm safe"
     * would show anyone holding the phone that the PIN was the duress one. A real cancel leaves no such lines.
     */
    fun logs(type: String, hiddenSos: Boolean) = !(hiddenSos && type == "S")

    /** A text of ours that Android (or the relay) accepted, to the person called [who]. */
    suspend fun sent(dao: EntryDao, row: Outgoing, who: String, now: Long) = log(dao, Entry(row.id, row.created, true, row.type, who = who), now)

    /** [fallback]: the name for lines from before circles, which didn't record one. [who]: the names of a grouped line. */
    fun describe(e: Entry, fallback: String, who: Txt? = null): Txt {
        val d = e.detail
        val partner: Any = who ?: e.who.ifEmpty { fallback }
        fun t(id: Int, vararg more: Any) = txt(id, partner, *more)
        if (e.outgoing) return when (e.type) {
            "C", "H" -> t(R.string.history_sent_checkin)
            "S" -> t(R.string.history_sent_sos)
            "E" -> t(R.string.history_sent_safe)
            "T" -> t(R.string.history_sent_practice)
            "P" -> t(R.string.history_sent_pause)
            "N" -> t(R.string.history_sent_night)
            "R" -> t(R.string.history_sent_journey)
            "A" -> t(R.string.history_sent_place)
            "L" -> t(R.string.history_sent_location_off)
            "B" -> t(R.string.history_sent_battery)
            "Z" -> t(R.string.history_sent_still)
            "U" -> t(R.string.history_sent_unpair)
            "K" -> t(R.string.history_sent_shares)
            "G" -> t(R.string.history_sent_quick)
            "D" -> t(R.string.history_sent_audio)
            "LA" -> t(if (d == "1") R.string.history_audio_mine_started else R.string.history_audio_mine_ended)
            "LV" -> t(if (d == "1") R.string.history_video_mine_started else R.string.history_video_mine_ended)
            "X" -> t(R.string.history_sent_power)
            else -> t(R.string.history_sent_other)
        }
        return when (e.type) {
            "C" -> d.toIntOrNull()?.let { t(R.string.history_checkin_battery, it) } ?: t(R.string.history_checkin)
            "S" -> t(if (d == "duress") R.string.history_duress else R.string.history_sos)
            "E" -> t(if (d == "duress") R.string.history_duress else R.string.history_safe)
            "T" -> t(R.string.history_practice)
            "P" -> {
                val until = d.substringBefore(' ').toLongOrNull() ?: 0
                when {
                    until == 0L -> t(R.string.history_resumed)
                    d.endsWith("duress") -> t(R.string.history_paused_duress)
                    else -> t(R.string.history_paused_until, clock(until * 1000))
                }
            }
            "N" -> t(if (d == "1") R.string.history_night_moved else R.string.history_night_fine)
            "R" -> when {
                d == "1:1" -> t(R.string.history_trip_stopped)
                d == "1:2" -> t(R.string.history_trip_away)
                d.startsWith("1") -> t(R.string.history_trip_late)
                d.endsWith(":a") -> t(R.string.history_trip_arrived)
                else -> t(R.string.history_trip_ok)
            }
            "A" -> {
                val place: Any = d.substringAfter(':').ifEmpty { null } ?: txt(R.string.where_saved_place)
                t(if (d.startsWith("1")) R.string.history_place_arrived else R.string.history_place_left, place)
            }
            "L" -> t(R.string.history_location_off)
            "Z" -> t(R.string.history_still)
            "B" -> d.toIntOrNull()?.let { t(R.string.history_battery_level, it) } ?: t(R.string.history_battery)
            "U" -> t(R.string.history_unpaired)
            "K" -> t(if (d == "duress") R.string.history_duress else R.string.history_shares)
            "M" -> t(R.string.history_missed)
            "X" -> when {
                d == "duress" -> t(R.string.history_power_duress)
                d.startsWith("1w") -> t(R.string.history_power_forced)
                d.startsWith("1") -> t(R.string.history_power_on)
                else -> t(R.string.history_power_off, d.substringAfter(':').toIntOrNull() ?: 0)
            }
            "G" -> d.toIntOrNull()?.let(QuickReply::text)?.let { t(R.string.history_quick, txt(it)) } ?: t(R.string.history_quick_unknown)
            "D" -> t(
                when (d) {
                    "duress" -> R.string.history_audio_duress
                    "duressv" -> R.string.history_video_duress
                    "1v" -> R.string.video_they_on
                    "1a" -> R.string.video_they_audio_only
                    "1" -> R.string.history_audio_they_on
                    else -> R.string.history_audio_they_off
                },
            )
            "LA" -> t(if (d == "1") R.string.history_audio_started else R.string.history_audio_ended)
            "LV" -> t(if (d == "1") R.string.history_video_started else R.string.history_video_ended)
            else -> t(R.string.history_other)
        }
    }

    /** One line of the timeline: [tone] is the old icon colour (green for good news); [mark] is what it weighs in the day's verdict. */
    data class Line(val id: String, val time: Long, val tab: Tab, val type: String, val text: Txt, val tone: Tone?, val mark: Tone?, val outgoing: Boolean = true, val who: String = "")

    /**
     * Everything in one list, newest first as [entries] come, keeping only the kinds in [shown]. The same
     * text sent to several people in one go (rows of one send share its time) is one line ("Check-in sent to Mum and Alex"). A hidden duress
     * update (row "H") groups exactly like a check-in, so a duress SOS never shows as a different line.
     */
    fun timeline(entries: List<Entry>, fallback: String, shown: Set<Tab> = Tab.entries.toSet()): List<Line> {
        val out = mutableListOf<Line>()
        var i = 0
        val list = entries.filter { tab(it.type) in shown }
        while (i < list.size) {
            val e = list[i]
            var j = i + 1
            if (e.outgoing) {
                val key = sentKey(e)
                while (j < list.size && list[j].outgoing && sentKey(list[j]) == key && list[j].time == e.time) j++
            }
            val names = list.subList(i, j).map { it.who.ifEmpty { fallback } }.distinct()
            out += Line(e.id, e.time, tab(e.type), e.type, describe(e, fallback, People.join(names)), tone(e), mark(e), e.outgoing, names[0])
            i = j
        }
        return out
    }

    private fun sentKey(e: Entry) = if (e.type == "H") "C" else e.type

    /** Red only for someone's SOS, amber for things that went wrong, green for a check-in that arrived. */
    fun tone(e: Entry): Tone? = when {
        e.outgoing -> null
        e.type == "S" || (e.type in setOf("E", "K", "D", "X") && e.detail.startsWith("duress")) -> Tone.ALARM
        e.type == "C" -> Tone.OK
        e.type == "E" || (e.type == "N" && e.detail != "1") || (e.type == "R" && !e.detail.startsWith("1")) -> Tone.OK // safe, fine, arrived
        e.type == "R" && e.detail.startsWith("1") -> Tone.WARN
        e.type == "N" && e.detail == "1" -> Tone.WARN
        e.type in setOf("L", "B", "Z", "M") -> Tone.WARN
        e.type == "X" && (e.detail.startsWith("0") || e.detail.startsWith("1w")) -> Tone.WARN
        else -> null
    }

    /**
     * What a line weighs: red for any SOS (yours too, even one you cancelled), amber for something that needed
     * attention (yours: the alerts your phone sent), null for routine. Sent rows only carry their label, so a duress
     * cancel ("I'm safe" label) weighs exactly what a real one does.
     */
    fun mark(e: Entry): Tone? = when {
        e.outgoing && e.type == "S" -> Tone.ALARM
        e.outgoing && e.type in setOf("L", "B", "Z") -> Tone.WARN
        else -> tone(e).takeIf { it != Tone.OK }
    }

    /** Only [who]'s lines: null = everyone, [YOU] = what this phone sent, else what that person sent (by their name then). */
    fun of(entries: List<Entry>, who: String?, fallback: String) = when (who) {
        null -> entries
        YOU -> entries.filter { it.outgoing }
        else -> entries.filter { !it.outgoing && it.who.ifEmpty { fallback } == who }
    }

    fun onDay(entries: List<Entry>, day: LocalDate, zone: ZoneId) = entries.filter { Instant.ofEpochMilli(it.time).atZone(zone).toLocalDate() == day }

    /** The day's pill: [tone] OK = a quiet day, WARN/ALARM = [count] things needed attention (ALARM when one was an SOS). */
    data class Verdict(val count: Int, val tone: Tone)

    /** Null when nothing was recorded: an empty day is never called quiet, it may just be a phone that was off. */
    fun verdict(lines: List<Line>): Verdict? {
        if (lines.isEmpty()) return null
        val marked = lines.filter { it.mark != null }
        return Verdict(marked.size, if (marked.any { it.mark == Tone.ALARM }) Tone.ALARM else if (marked.isEmpty()) Tone.OK else Tone.WARN)
    }

    sealed interface Row { val id: String }
    data class One(val line: Line) : Row { override val id get() = line.id }
    data class Fold(val lines: List<Line>) : Row { override val id get() = "fold" }

    fun isCheckIn(l: Line) = l.type == "C" || l.type == "H"

    /**
     * The day's rows: plain check-ins fold into one line where the newest one was, unless [every] (or there's only
     * one). Nothing else ever folds, so a missed check-in ("M") or anything amber or red always shows on its own.
     */
    fun rows(lines: List<Line>, every: Boolean): List<Row> {
        val checks = lines.filter(::isCheckIn)
        if (every || checks.size < 2) return lines.map(::One)
        val out: MutableList<Row> = lines.filterNot(::isCheckIn).map(::One).toMutableList()
        out.add(lines.indexOf(checks.first()), Fold(checks))
        return out
    }

    /** The fold opened: the toggle stays where it was, and every check-in goes back to its place in time. */
    fun unfold(rows: List<Row>): List<Row> {
        val i = rows.indexOfFirst { it is Fold }
        if (i < 0) return rows
        val f = rows[i] as Fold
        val all = rows.flatMap { if (it is Fold) it.lines.map(::One) else listOf(it) }.sortedByDescending { (it as One).line.time }
        return all.toMutableList<Row>().apply { add(indexOf(One(f.lines.first())), f) }
    }

    /** Where a ruler tap scrolls: the line itself, or the fold that holds it. -1 = not on screen. */
    fun indexOf(rows: List<Row>, id: String) = rows.indexOfFirst { it is One && it.id == id }.takeIf { it >= 0 }
        ?: rows.indexOfFirst { it is Fold && it.lines.any { l -> l.id == id } }

    /** One hour of the day's ruler: how many lines, the weightiest mark, and the line a tap scrolls to. */
    data class Hour(val count: Int, val mark: Tone?, val id: String?)

    fun hours(lines: List<Line>, zone: ZoneId): List<Hour> {
        val byHour = lines.groupBy { Instant.ofEpochMilli(it.time).atZone(zone).hour }
        return List(24) { h ->
            val l = byHour[h].orEmpty()
            val top = l.maxByOrNull { weight(it.mark) } // the first of the weightiest = the newest
            Hour(l.size, top?.mark, top?.id)
        }
    }

    private fun weight(t: Tone?) = when (t) { Tone.ALARM -> 2; Tone.WARN -> 1; else -> 0 }
}

// ---- Screen ----

/**
 * A route one day at a time ([RouteDay]): the map with its trips and stops, and under it the same day as a list. This
 * phone's own saved locations ([person] null; last 30 days, nothing leaves the phone) or the route [person] shares with
 * you, as this phone keeps it. [start]: days before today. [at] (unix s): a moment that day to point out, or 0.
 */
@Composable
private fun RouteHistory(prefs: SharedPreferences, start: Int, person: PersonPrefs?, at: Long, close: () -> Unit) {
    val context = LocalContext.current
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    var back by rememberSaveable { mutableIntStateOf(start) } // days before today
    val day = today.minusDays(back.toLong())
    val moment = at.takeIf { it > 0 && back == start }
    var loaded by remember(day) { mutableStateOf<RouteView?>(null) } // never the day before's route under a new day
    var picked by rememberSaveable(day) { mutableIntStateOf(if (moment != null) MOMENT else NONE) } // a part of the day, by its place in the list
    LaunchedEffect(day) {
        val first = RouteView.load(context, prefs, person?.id, day, zone, moment)
        loaded = first
        // Then along the streets, once they're here (nothing changes without internet): the same parts in the same order.
        val onRoads = RoadTiles.snap(context, first.parts)
        if (onRoads != first.parts) loaded = first.with(onRoads)
    }
    val view = loaded ?: RouteView()
    var recorded by rememberSaveable { mutableStateOf(false) } // the points as the phone saved them, instead of along the streets
    val name = person?.let { People.name(it) }
    // "Home" on someone else's route is your saved place, not theirs: say so.
    val dotName = @Composable { d: RouteDay.Dot -> if (d.name == null) stringResource(R.string.route_stop_number, d.number) else if (person == null) d.name else stringResource(R.string.route_yours, d.name) }
    var showAll by remember { mutableIntStateOf(0) } // taps on the recentre button
    var following by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val trips = view.parts.count { it is RouteDay.Trip }
    val stops = view.dots.size - (if (view.parts.firstOrNull() is RouteDay.Stop) 1 else 0) // where the day began isn't a stop on the way
    Page(if (name == null) stringResource(R.string.history_your_route) else stringResource(R.string.history_their_route, name), close) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ back++ }, enabled = back < History.DAYS - 1) { Text(stringResource(R.string.history_earlier)) }
            Text(dayLabel(day, today).str(), Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
            TextButton({ back-- }, enabled = back > 0) { Text(stringResource(R.string.history_later)) }
        }
        Text(
            when {
                loaded == null -> " "
                view.parts.isEmpty() -> stringResource(R.string.history_route_empty)
                trips == 0 && view.dots.size == 1 -> stringResource(R.string.route_one_place)
                else -> listOfNotNull(
                    stringResource(R.string.route_km, String.format(Locale.ROOT, "%.1f", RouteDay.km(view.parts))),
                    pluralStringResource(R.plurals.route_trips, trips, trips), pluralStringResource(R.plurals.route_stops, stops, stops).takeIf { stops > 0 },
                ).joinToString(" · ")
            },
            Modifier.padding(horizontal = 24.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp).clipToBounds()) {
            // The day's stops and trips are a sheet over the map that pulls up like Home's; lowered it shows the first two.
            var bodyPx by remember { mutableIntStateOf(0) }
            val body = if (loaded != null && view.parts.isEmpty()) 0 else bodyPx
            val handlePx = with(density) { 48.dp.roundToPx() }
            val sheetPx = if (body == 0) 0 else (handlePx + body).coerceAtMost(constraints.maxHeight - with(density) { 64.dp.roundToPx() }).coerceAtLeast(0)
            val mini = (handlePx + with(density) { 116.dp.roundToPx() }).coerceAtMost(sheetPx)
            val sheet = rememberPullSheet((sheetPx - mini).toFloat())
            val peekDp = with(density) { mini.toDp() }
            BackHandler(!sheet.peeking && sheet.range > 0f) { sheet.lower() } // on a day with nothing to lower, Back leaves the page
            val extras = if (recorded) view.extras + view.loose else view.extras
            val marks = remember(view, recorded) { view.dots + extras.map { it.first } }
            val part = view.parts.getOrNull(picked)
            val pickedRow = remember { BringIntoViewRequester() }
            var fromMap by remember { mutableIntStateOf(0) } // taps on a stop's dot: its row scrolls into view, the sheet stays where it is
            LaunchedEffect(fromMap) { if (fromMap > 0) pickedRow.bringIntoView() }
            // The map is made with the page, not when the day's spots arrive: a map view added later never got its
            // first frame on the S24 and stayed blank until something changed.
            PeopleMap(
                emptyList(), Modifier.fillMaxSize(), top = 48.dp, bottom = peekDp + 32.dp, logo = false,
                trail = remember(view, recorded) { if (recorded) RouteDay.recorded(view.parts) else RouteDay.lines(view.parts) }, trailColor = MaterialTheme.colorScheme.onSurface, fitTrail = true,
                recenter = showAll, onFollowing = { following = it }, recenterButton = false, lift = peekDp,
                trailOn = if (part is RouteDay.Trip) view.parts.take(picked).count { it is RouteDay.Trip } else -1,
                stops = marks,
                openStop = when {
                    part is RouteDay.Stop -> view.dots.indexOfFirst { part in it.stops }
                    picked == MOMENT && view.moment >= 0 -> view.dots.size + view.moment
                    picked <= END -> view.dots.size + (END - picked)
                    else -> -1
                },
                onOpenStop = { i ->
                    val stop = view.dots.getOrNull(i)?.stops?.last()
                    picked = if (stop != null) view.parts.indexOf(stop) else if (i >= 0) END - (i - view.dots.size) else NONE
                    if (stop != null) fromMap++
                },
                stopInfo = { d -> StopCard(d, if (d.stops.isEmpty()) null else dotName(d), extras.firstOrNull { it.first == d }?.second, view.now) },
            )
            if (trips > 0 || view.loose.isNotEmpty()) FilterChip(
                recorded, { recorded = !recorded; if (picked <= END) picked = NONE }, { Text(stringResource(R.string.route_recorded), style = MaterialTheme.typography.labelMedium) },
                Modifier.align(Alignment.TopStart).padding(start = 12.dp),
                shape = CircleShape,
                colors = FilterChipDefaults.filterChipColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest, selectedContainerColor = pillColor(), selectedLabelColor = Color.White),
            )
            // On the sheet's top edge, like Home's; the open sheet covers it.
            Box(Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = peekDp + 12.dp).graphicsLayer {
                val lift = sheet.range - sheet.offset
                translationY = -lift
                alpha = 1f - ((lift - 140.dp.toPx()) / 60.dp.toPx()).coerceIn(0f, 1f)
            }) {
                MapButton({ picked = NONE; showAll++ }) {
                    Icon(LineIcons.locate, stringResource(R.string.map_recentre), tint = if (following) (if (LocalDark.current) LocalAccent.current.fill else LocalAccent.current.ink) else LocalContentColor.current)
                }
            }
            Surface(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(with(density) { sheetPx.toDp() }).graphicsLayer { translationY = sheet.offset },
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), shadowElevation = 12.dp, color = MaterialTheme.colorScheme.surface,
            ) {
                Column(Modifier.pulls(sheet)) {
                    Handle(sheet, stringResource(R.string.route_show_day), stringResource(R.string.show_less))
                    // Not while a day loads: the open sheet keeps its height instead of dropping and coming back.
                    Column(Modifier.weight(1f, fill = false).scrollWithBar { sheet.offset <= 1f }.onSizeChanged { if (loaded != null) bodyPx = it.height }.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
                        view.parts.forEachIndexed { i, p ->
                            Box(if (i == picked) Modifier.bringIntoViewRequester(pickedRow) else Modifier) {
                                PartRow(
                                    p, view.dots.firstOrNull { p in it.stops }, dotName, i == picked, first = i == 0, last = i == view.parts.lastIndex,
                                    now = i == view.parts.lastIndex && view.now,
                                ) {
                                    picked = if (picked == i) NONE else i
                                    if (picked == i) sheet.lower() // to the map, where it now lights up
                                }
                            }
                        }
                        if (view.loose.isNotEmpty()) JumpsRow(view.loose.size, view.furthest) {
                            recorded = true
                            picked = NONE
                            showAll++
                            sheet.lower()
                        }
                    }
                }
            }
        }
    }
}

/** Under the day: how often the phone said it was somewhere else for a moment. Always there, so it is never only behind the chip; a tap shows them. */
@Composable
private fun JumpsRow(n: Int, furthest: Int, tap: () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.padding(top = 4.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button, onClick = tap).semantics(mergeDescendants = true) {}
            .heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(8.dp).background(quiet, CircleShape)) } // the same dot as on the map
        Column(Modifier.weight(1f)) {
            Text(pluralStringResource(R.plurals.route_jumps, n, n), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.route_jumps_text, furthest), color = quiet, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private const val NONE = -1
private const val MOMENT = -2 // the moment History pointed at
private const val END = -3 // and further down: the marks that are no stop, by their place in [RouteView.extras]

/**
 * One day of a route, ready to show. [extras]: marks on the map that are no stop (the moment History pointed at, at
 * index [moment]; the last spot of a day that ends on the way), with their words. [now]: the day's last stop is where
 * they still are. [loose]: marks for points in no trip or stop, only with "Recorded path"; [furthest] = how far off, metres.
 */
private class RouteView(
    val parts: List<RouteDay.Part> = emptyList(), val dots: List<RouteDay.Dot> = emptyList(),
    val extras: List<Pair<RouteDay.Dot, Txt>> = emptyList(), val moment: Int = -1, val now: Boolean = false,
    val loose: List<Pair<RouteDay.Dot, Txt>> = emptyList(), val furthest: Int = 0,
) {
    fun with(parts: List<RouteDay.Part>) = RouteView(parts, dots, extras, moment, now, loose, furthest)

    companion object {
        suspend fun load(context: android.content.Context, prefs: SharedPreferences, person: String?, day: LocalDate, zone: ZoneId, at: Long?): RouteView {
            val points = dayRoute(context, person, day, zone)
            return withContext(Dispatchers.Default) {
                val parts = RoadTiles.known(RouteDay.of(points))
                val extras = mutableListOf<Pair<RouteDay.Dot, Txt>>()
                val moment = at?.let { RouteDay.at(points, it) }
                if (moment != null) extras += RouteDay.Dot(moment.lat, moment.lon, emptyList(), null, 0) to txt(R.string.route_then, clock(at * 1000))
                if (parts.lastOrNull() is RouteDay.Trip) points.last().let { extras += RouteDay.Dot(it.lat, it.lon, emptyList(), null, 0, last = true) to txt(R.string.route_last_seen, clock(it.time * 1000)) }
                val loose = RouteDay.loose(points, parts)
                val fresh = day == LocalDate.now(zone) && points.isNotEmpty() && Messages.now() - points.last().time < Trail.GAP_S
                RouteView(parts, RouteDay.dots(parts, Places.load(prefs).map { it.spot }), extras, if (moment != null) 0 else -1, fresh && parts.lastOrNull() is RouteDay.Stop,
                    loose.map { RouteDay.Dot(it.lat, it.lon, emptyList(), null, 0, faint = true) to txt(R.string.route_loose, clock(it.time * 1000)) },
                    loose.maxOfOrNull { (RouteDay.off(it, parts) / 10).roundToInt() * 10 } ?: 0)
            }
        }
    }
}

/** The card over a dot: its name, and how long they stopped there. [words] = what a mark that is no stop says. */
@Composable
private fun StopCard(d: RouteDay.Dot, title: String?, words: Txt?, now: Boolean) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (title == null) {
            Text(words?.str().orEmpty(), style = MaterialTheme.typography.titleSmall)
            return@Column
        }
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold)
        val all = d.stops.sumOf { it.to - it.from }
        Text(
            when {
                now && d.last && d.stops.size == 1 -> stringResource(R.string.route_here_since, clock(d.stops[0].from * 1000))
                d.stops.size == 1 -> stringResource(R.string.route_stopped_for, RouteDay.length(all).str())
                else -> stringResource(R.string.route_stopped_times, d.stops.size, RouteDay.length(all).str())
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        d.stops.takeLast(4).forEach { Text(times(it), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")) }
    }
}

private fun times(p: RouteDay.Part) = "${clock(p.from * 1000)} – ${clock(p.to * 1000)}"

/** One part of the day: a stop (its dot, name and how long), a trip (distance and how long) or a time with nothing saved. */
@Composable
private fun PartRow(
    p: RouteDay.Part, dot: RouteDay.Dot?, dotName: @Composable (RouteDay.Dot) -> String, picked: Boolean, first: Boolean, last: Boolean, now: Boolean, tap: () -> Unit,
) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val ink = MaterialTheme.colorScheme.onSurface
    val rail = if (picked) ink else MaterialTheme.colorScheme.outlineVariant
    val page = MaterialTheme.colorScheme.surface
    val m = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (picked) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent)
        .then(if (p is RouteDay.Gap) Modifier else Modifier.clickable(role = Role.Button, onClick = tap)).semantics(mergeDescendants = true) { selected = picked }
    Row(
        m.drawBehind {
            // One line through the whole day; a time with nothing saved is a broken one.
            val x = 23.dp.toPx()
            drawLine(
                rail, Offset(x, if (first) size.height / 2 else 0f), Offset(x, if (last) size.height / 2 else size.height), (if (p is RouteDay.Trip) 3.dp else 2.dp).toPx(),
                pathEffect = if (p is RouteDay.Gap) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())) else null,
            )
        }.heightIn(min = 52.dp).padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
            if (dot != null) Box(Modifier.size(24.dp).background(if (last) StatusOk else page, CircleShape).border(2.dp, if (last) StatusOk else ink, CircleShape), contentAlignment = Alignment.Center) {
                val on = if (!last) ink else if (LocalDark.current) Color(0xFF1A1918) else Color.White
                if (dot.name == null) Text("${dot.number}", color = on, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.ExtraBold)
                else Icon(if (dot.name.equals("Home", ignoreCase = true)) LineIcons.home else LineIcons.pin, null, Modifier.size(12.dp), tint = on)
            }
        }
        Column(Modifier.weight(1f)) {
            when (p) {
                is RouteDay.Stop -> Text(dot?.let { dotName(it) }.orEmpty(), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                is RouteDay.Trip -> Text(stringResource(R.string.route_km, String.format(Locale.ROOT, "%.1f", p.metres / 1000)), style = MaterialTheme.typography.titleSmall)
                is RouteDay.Gap -> Text(stringResource(R.string.route_gap), color = quiet, style = MaterialTheme.typography.titleSmall)
            }
            Text(if (now) stringResource(R.string.route_here_since, clock(p.from * 1000)) else RouteDay.length(p.to - p.from).str(), color = quiet, style = MaterialTheme.typography.bodySmall)
        }
        Text(times(p), color = quiet, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
    }
}

/**
 * A day's route: this phone's own fixes ([person] null; rough network fixes are left out, they are often a kilometre
 * off and draw spikes; and so is what a duress pause kept saving, [Pause.hidden]) or the points [person] shared with you.
 */
private suspend fun dayRoute(context: android.content.Context, person: String?, day: LocalDate, zone: ZoneId): List<TrailPoint> {
    val from = day.atStartOfDay(zone).toInstant().toEpochMilli()
    val to = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return withContext(Dispatchers.IO) {
        if (person != null) return@withContext Db.get(context).trail().between(person, from / 1000, to / 1000)
        val hidden = Pause.hidden(context.prefs(), System.currentTimeMillis())
        Db.get(context).fixes().between(from, to).filter { f -> f.accuracy <= 100f && hidden.none { f.time in it } }.map { TrailPoint("", it.time / 1000, it.lat, it.lon) }
    }
}

private fun dayLabel(day: LocalDate, today: LocalDate) = when (day) {
    today -> txt(R.string.today)
    today.minusDays(1) -> txt(R.string.yesterday)
    // "Tue 21 Oct" in English, the phone language's own order and words elsewhere.
    else -> txt(R.string.names_one, shortDate(day))
}

private fun shortDate(day: LocalDate) = day.format(DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEdMMM")))

/**
 * One day at a time (swipe or the arrows; the newest on the right), for everyone, for you or for one person, on a
 * vertical timeline. The Show sheet hides kinds, unfolds the check-ins and jumps to a day. Your route stays its own page.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(prefs: SharedPreferences, onBack: () -> Unit) {
    val context = LocalContext.current
    var route by rememberSaveable { mutableStateOf<Int?>(null) } // the route page, open at that many days back
    var routeOf by rememberSaveable { mutableStateOf<String?>(null) } // whose: a person id, null = this phone
    var routeAt by rememberSaveable { mutableStateOf(0L) } // the moment a tapped line points at (unix s), 0 = just the day
    var who by rememberSaveable { mutableStateOf<String?>(null) }
    var hidden by rememberSaveable { mutableStateOf("") } // Tab names, comma separated
    var every by rememberSaveable { mutableStateOf(false) }
    var sheet by rememberSaveable { mutableStateOf(false) }
    BackHandler { if (route != null) route = null else onBack() }
    val entries by remember { Db.get(context).events().observe() }.collectAsState(emptyList())
    val fallback = People.name(People.get(prefs, "")) // lines from before circles were all about the first person
    val pager = rememberPagerState { History.DAYS } // before the route page, so coming back keeps the day
    route?.let { r -> return RouteHistory(prefs, r, routeOf?.let { People.get(prefs, it) }, routeAt) { route = null } }
    val shown = History.Tab.entries.filter { it.name !in hidden.split(',') }.toSet()
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val scope = rememberCoroutineScope()
    // A picked person who was since renamed or removed has no chip any more: show everyone rather than an empty day.
    val names = remember { Covert.shown(prefs).map { People.name(it) } }
    if (who != null && who != History.YOU && who !in names) who = null
    val person = remember(who) { Covert.shown(prefs).firstOrNull { People.name(it) == who } }
    val mine = remember(entries, who, fallback) { History.of(entries, who, fallback) }
    val accent = LocalAccent.current
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        IconButton(onClick = onBack, Modifier.padding(start = 4.dp, top = 4.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.history), Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge)
            val changed = (History.Tab.entries.size - shown.size) + (if (every) 1 else 0)
            Box {
                val label = stringResource(R.string.history_show) + if (changed > 0) ", " + pluralStringResource(R.plurals.history_filters_changed, changed, changed) else ""
                IconButton({ sheet = true }, Modifier.size(52.dp).background(accent.bg, CircleShape)) {
                    Icon(LineIcons.sliders, label, tint = accent.ink)
                }
                if (changed > 0) Box(
                    Modifier.align(Alignment.TopEnd).offset(x = 2.dp, y = (-2).dp).size(20.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Text("$changed", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall) }
            }
        }
        WhoChips(prefs, who) { who = it }
        HorizontalPager(pager, Modifier.weight(1f), reverseLayout = true, beyondViewportPageCount = 0) { page ->
            DayPage(
                page, today.minusDays(page.toLong()), today, mine, fallback, shown, every, person,
                go = { scope.launch { pager.animateScrollToPage(it) } }, openRoute = { of, at -> routeOf = of; routeAt = at; route = page },
                empty = entries.isEmpty(),
            )
        }
    }
    if (sheet) ShowSheet(
        mine, fallback, shown, every, pager.currentPage, today, zone,
        close = { sheet = false },
    ) { s, e, page ->
        hidden = History.Tab.entries.filter { it !in s }.joinToString(",") { it.name }
        every = e
        sheet = false
        scope.launch { pager.scrollToPage(page) }
    }
}

/** Everyone, You, then one chip per person; the picked one is tinted with the warm colour. */
@Composable
private fun WhoChips(prefs: SharedPreferences, who: String?, pick: (String?) -> Unit) {
    val context = LocalContext.current
    val people = remember { Covert.shown(prefs) }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Chip(stringResource(R.string.history_everyone), who == null, { pick(null) }) {
            Box(Modifier.size(32.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape), contentAlignment = Alignment.Center) {
                Icon(LineIcons.people, null, Modifier.size(18.dp))
            }
        }
        val mineName = prefs.getString("name", null) ?: ""
        val myPhoto = rememberPhoto(Photos.mine(context), prefs.getLong("photoAt", 0))
        Chip(stringResource(R.string.you), who == History.YOU, { pick(History.YOU) }) { Avatar(mineName, Color.Transparent, 36.dp, myPhoto) }
        people.forEach { p ->
            val name = People.name(p)
            val photo = rememberPhoto(Photos.of(context, p.id), p.getLong("partnerPhoto", 0))
            Chip(name, who == name, { pick(name) }) { Avatar(name, Color.Transparent, 36.dp, photo) }
        }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit, lead: @Composable () -> Unit) {
    val accent = LocalAccent.current
    Surface(
        onClick = onClick, shape = CircleShape, color = if (selected) accent.bg else MaterialTheme.colorScheme.surface,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) accent.ink else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.heightIn(min = 48.dp).semantics { this.selected = selected },
    ) {
        Row(Modifier.padding(start = 6.dp, end = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            lead()
            Text(label, color = if (selected) accent.ink else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleSmall, maxLines = 1)
        }
    }
}

/** One day: a route (yours on everyone / you, theirs on a person), the day header with its verdict, the hour ruler, then the timeline. */
@Composable
private fun DayPage(
    page: Int, day: LocalDate, today: LocalDate, entries: List<Entry>, fallback: String,
    shown: Set<History.Tab>, every: Boolean, person: PersonPrefs?, go: (Int) -> Unit, openRoute: (String?, Long) -> Unit, empty: Boolean,
) {
    val context = LocalContext.current
    val zone = ZoneId.systemDefault()
    val all = remember(entries, day, fallback) { History.timeline(History.onDay(entries, day, zone), fallback) }
    val lines = remember(all, shown) { all.filter { it.tab in shown } }
    var unfolded by rememberSaveable(day) { mutableStateOf(false) }
    val rows = remember(lines, every) { History.rows(lines, every) }
    val flat = remember(rows, unfolded) { if (unfolded) History.unfold(rows) else rows }
    var route by remember(person) { mutableStateOf<List<RouteDay.Part>?>(null) } // never your route under their name
    LaunchedEffect(day, person) { route = dayRoute(context, person?.id, day, zone).let { withContext(Dispatchers.Default) { RoadTiles.known(RouteDay.of(it)) } } }
    // The lines that can be shown on the map: whose route (null = yours) was known at that moment.
    val places by produceState(emptyMap<String, String?>(), lines) { value = placed(context, day, zone, lines) }
    // A person's card only when they shared a route that day (yours always shows, it opens the other days too).
    val showRoute = person == null || !route.isNullOrEmpty()
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val live = lines.any { it.type == "LA" || it.type == "LV" }
    val top = (if (showRoute) 3 else 2) + (if (live) 1 else 0) // items before the first row
    val jump = { id: String -> History.indexOf(flat, id).takeIf { it >= 0 }?.let { scope.launch { list.animateScrollToItem(top + it) } }; Unit }
    LazyColumn(Modifier.fillMaxSize().lazyScrollBar(list), list) {
        // What happened comes first (day, verdict, ruler); the route is one step further down.
        item("head") { DayHeader(day, today, page, History.verdict(all), all.firstOrNull { it.mark == Tone.ALARM }, go, jump) }
        item("ruler") { Ruler(remember(lines) { History.hours(lines, zone) }, jump) }
        if (live) item("audio") { // the live audio log says what it is
            Text(stringResource(R.string.history_audio_note), Modifier.padding(horizontal = 24.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        if (showRoute) item("route") { RouteCard(person?.let { stringResource(R.string.history_their_route, People.name(it)) } ?: stringResource(R.string.history_your_route), day, today, route) { openRoute(person?.id, 0) } }
        if (flat.isEmpty()) item("empty") {
            if (empty && page == 0) EmptyState(LineIcons.clock, stringResource(R.string.history_empty), stringResource(R.string.history_empty_text), Modifier.padding(top = 24.dp))
            else Text(
                stringResource(if (all.isEmpty()) R.string.history_day_empty else R.string.history_day_hidden),
                Modifier.padding(horizontal = 24.dp, vertical = 20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(flat, key = { if (it is History.Fold) "fold" else "l-" + it.id }) { r ->
            when (r) {
                is History.Fold -> FoldRow(r, unfolded) { unfolded = !unfolded }
                is History.One -> TimelineRow(r.line, if (r.line.id in places) ({ openRoute(places[r.line.id], r.line.time / 1000) }) else null)
            }
        }
        item("end") { Spacer(Modifier.height(24.dp).navigationBarsPadding()) }
    }
}

/** For each of [lines] whose sender's route (yours for what you sent) has a point at that time: whose it is, null = yours. */
private suspend fun placed(context: android.content.Context, day: LocalDate, zone: ZoneId, lines: List<History.Line>): Map<String, String?> {
    val ids = Covert.shown(context.prefs()).groupBy { People.name(it) }.filterValues { it.size == 1 }.mapValues { it.value[0].id } // two of the same name: whose line it is isn't known
    val routes = mutableMapOf<String?, List<TrailPoint>>()
    return buildMap {
        lines.forEach { l ->
            val who = if (l.outgoing) null else ids[l.who] ?: return@forEach
            val points = routes.getOrPut(who) { dayRoute(context, who, day, zone) }
            if (withContext(Dispatchers.Default) { RouteDay.at(points, l.time / 1000) } != null) put(l.id, who)
        }
    }
}

/** A route that day: distance and a small drawing of the line, opening the route page. */
@Composable
private fun RouteCard(title: String, day: LocalDate, today: LocalDate, route: List<RouteDay.Part>?, open: () -> Unit) {
    val accent = LocalAccent.current
    val km = route?.let { RouteDay.km(it) }
    Surface(
        onClick = open, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    when {
                        route == null -> " "
                        route.isEmpty() -> stringResource(R.string.history_route_empty)
                        km != null && km < 0.1 -> stringResource(R.string.history_route_still, dayLabel(day, today).str())
                        else -> stringResource(R.string.history_route_km, dayLabel(day, today).str(), String.format(Locale.ROOT, "%.1f", km))
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                )
                Row(
                    Modifier.padding(top = 6.dp).background(accent.bg, CircleShape).padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.history_view_route), color = accent.ink, style = MaterialTheme.typography.labelLarge)
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), tint = accent.ink)
                }
            }
            val lines = remember(route) { route?.let(RouteDay::lines).orEmpty() }
            if (lines.isNotEmpty()) RouteThumb(lines, Modifier.size(width = 104.dp, height = 72.dp))
        }
    }
}

/** The day's line, scaled into a small tinted tile: no map tiles, nothing loaded, just the shape of the day. */
@Composable
private fun RouteThumb(lines: List<List<TrailPoint>>, modifier: Modifier) {
    val points = remember(lines) { lines.flatten() }
    val accent = LocalAccent.current
    val page = MaterialTheme.colorScheme.surfaceContainerLowest
    Canvas(modifier.background(accent.bg, RoundedCornerShape(16.dp))) {
        val pad = 14.dp.toPx()
        val minLat = points.minOf { it.lat }; val maxLat = points.maxOf { it.lat }
        val minLon = points.minOf { it.lon }; val maxLon = points.maxOf { it.lon }
        val span = maxOf(maxLat - minLat, (maxLon - minLon) * Math.cos(Math.toRadians(minLat)), 1e-6)
        val scale = minOf(size.width - 2 * pad, size.height - 2 * pad) / span.toFloat()
        val cx = size.width / 2; val cy = size.height / 2
        val midLat = (minLat + maxLat) / 2; val midLon = (minLon + maxLon) / 2
        fun at(p: TrailPoint) = Offset(cx + ((p.lon - midLon) * Math.cos(Math.toRadians(minLat)) * scale).toFloat(), cy - ((p.lat - midLat) * scale).toFloat())
        lines.forEach { s ->
            val path = Path().apply { s.forEachIndexed { i, p -> at(p).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } } }
            drawPath(path, accent.ink, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        val r = 4.dp.toPx()
        drawCircle(page, r, at(points.first())); drawCircle(accent.ink, r, at(points.first()), style = Stroke(2.dp.toPx()))
        drawCircle(accent.ink, r + 1.dp.toPx(), at(points.last()))
    }
}

/** "Today" (date under it), the arrows to the day before and after, and the day's verdict pill ("SOS at 21:14" when [sos]; a tap goes to it). */
@Composable
private fun DayHeader(day: LocalDate, today: LocalDate, page: Int, verdict: History.Verdict?, sos: History.Line?, go: (Int) -> Unit, jump: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(dayLabel(day, today).str(), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.ExtraBold)
                if (page <= 1) Text(shortDate(day), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            DayArrow(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.history_day_before), page < History.DAYS - 1) { go(page + 1) }
            DayArrow(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.history_day_after), page > 0) { go(page - 1) }
        }
        if (verdict != null) Box(if (sos != null) Modifier.clip(CircleShape).clickable(role = Role.Button) { jump(sos.id) } else Modifier) {
            StatusPill(
                when {
                    sos != null -> stringResource(R.string.history_sos_at, clock(sos.time))
                    verdict.tone == Tone.OK -> stringResource(R.string.history_quiet)
                    else -> pluralStringResource(R.plurals.history_attention, verdict.count, verdict.count)
                },
                verdict.tone,
            )
        }
    }
}

@Composable
private fun DayArrow(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled) {
        Box(Modifier.size(36.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (enabled) 1f else 0.4f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(22.dp))
        }
    }
}

/**
 * The 24 hours as a fine ruler: a tick per hour (longer every 6), a grey dot for routine, an amber dot for
 * something that needed attention, a red diamond for an SOS (shape as well as colour). Tapping a mark scrolls to it.
 */
@Composable
private fun Ruler(hours: List<History.Hour>, jump: (String) -> Unit) {
    val s = LocalStatus.current
    val tick = MaterialTheme.colorScheme.outline
    val routine = MaterialTheme.colorScheme.outline
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) {
        Box(Modifier.fillMaxWidth().height(40.dp)) {
            Canvas(Modifier.matchParentSize()) {
                val w = size.width / 24
                for (h in 0..24) {
                    val len = if (h % 6 == 0) 12.dp.toPx() else 6.dp.toPx()
                    drawLine(tick, Offset(h * w, size.height - len), Offset(h * w, size.height), 1.dp.toPx())
                }
            }
            Row(Modifier.matchParentSize()) {
                hours.forEachIndexed { h, hour ->
                    val label = pluralStringResource(R.plurals.history_hour, hour.count, String.format(Locale.ROOT, "%02d:00", h), hour.count)
                    // An hour is a thin slice of the screen: a tap up to 2 hours from a mark goes to the nearest one.
                    val near = (0..2).flatMap { listOf(h - it, h + it) }.firstNotNullOfOrNull { hours.getOrNull(it)?.id }
                    Box(
                        Modifier.weight(1f).fillMaxHeight()
                            .then(if (near != null) Modifier.clickable(role = Role.Button, onClickLabel = label) { jump(near) } else Modifier)
                            .then(if (hour.id != null) Modifier.semantics { contentDescription = label } else Modifier),
                        contentAlignment = Alignment.Center,
                    ) {
                        when (hour.mark) {
                            Tone.ALARM -> Box(Modifier.offset(y = (-4).dp).size(10.dp).rotate(45f).background(s.alarm))
                            Tone.WARN -> Box(Modifier.offset(y = (-4).dp).size(if (hour.count > 1) 12.dp else 10.dp).background(s.warn, CircleShape))
                            else -> if (hour.count > 0) Box(Modifier.offset(y = (-4).dp).size(4.dp).background(routine, CircleShape)) // routine stays small
                        }
                    }
                }
            }
        }
        // 00:00 ... 24:00 under their ticks (the end ones kept inside the edges).
        Layout({ listOf(0, 6, 12, 18, 24).forEach { Text(String.format(Locale.ROOT, "%02d:00", it), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall) } }) { ms, c ->
            val ps = ms.map { it.measure(c.copy(minWidth = 0)) }
            layout(c.maxWidth, ps.maxOf { it.height }) {
                ps.forEachIndexed { i, p -> p.place((c.maxWidth * i / 4 - p.width / 2).coerceIn(0, c.maxWidth - p.width), 0) }
            }
        }
    }
}

/** A row on the timeline: time on the left, the icon on the line, the card on the right. [onMap]: shows where it happened, null = not known. */
@Composable
private fun TimelineRow(l: History.Line, onMap: (() -> Unit)?) {
    val s = LocalStatus.current
    val (bg, fg) = when (l.mark) {
        Tone.WARN -> s.warnBg to s.warn
        Tone.ALARM -> s.alarmBg to s.alarmText
        else -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurface
    }
    val icon = when {
        l.type == "G" -> LineIcons.bubble
        l.type == "E" && l.mark == null -> LineIcons.shield
        l.tab == History.Tab.CHECKINS -> LineIcons.check
        l.tab == History.Tab.ALERTS -> LineIcons.bell
        l.tab == History.Tab.SOS -> LineIcons.sos
        l.tab == History.Tab.PAUSES -> LineIcons.pause
        l.tab == History.Tab.PLACES -> LineIcons.pin
        else -> LineIcons.route
    }
    Rail(clock(l.time), icon, bg, fg, onMap) {
        Row(Modifier.padding(start = 16.dp, end = if (onMap == null) 16.dp else 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(l.text.str(), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (onMap != null) Icon(LineIcons.pin, stringResource(R.string.history_on_map), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The check-ins of the day as one line; tap to show them one by one. */
@Composable
private fun FoldRow(f: History.Fold, open: Boolean, toggle: () -> Unit) {
    val state = stringResource(if (open) R.string.history_open else R.string.history_closed)
    Rail(clock(f.lines.first().time), LineIcons.check, MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.onSurface, toggle, Modifier.semantics { stateDescription = state }) {
        Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                pluralStringResource(R.plurals.history_checkins_folded, f.lines.size, f.lines.size, clock(f.lines.last().time), clock(f.lines.first().time)),
                Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            )
            Icon(Icons.Filled.KeyboardArrowDown, null, Modifier.rotate(if (open) 180f else 0f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The shared timeline layout: a thin line runs down through every row's icon, so the rows read as one day. */
@Composable
private fun Rail(time: String, icon: ImageVector, bg: Color, fg: Color, onClick: (() -> Unit)? = null, cardModifier: Modifier = Modifier, card: @Composable () -> Unit) {
    val line = MaterialTheme.colorScheme.outlineVariant
    // The thin line is drawn behind the whole row (no "match the tallest child" measuring per row, which made scrolling slow).
    Row(
        Modifier.fillMaxWidth().drawBehind { drawLine(line, Offset(88.dp.toPx(), 0f), Offset(88.dp.toPx(), size.height), 1.5.dp.toPx()) }.padding(start = 12.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Same-width digits, so the times line up down the list.
        Text(time, Modifier.width(48.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
        Box(Modifier.width(56.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(32.dp).background(bg, CircleShape), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(17.dp), tint = fg) }
        }
        val m = Modifier.weight(1f).padding(vertical = 3.dp).then(cardModifier)
        if (onClick != null) Surface(onClick, m, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) { card() }
        else Surface(m, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) { card() }
    }
}

/**
 * The Show sheet: kinds on and off, jump to a day, every check-in. Changes apply on the main button, which says
 * how many events the day will show. Deleting history is in Settings > Data, never here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShowSheet(
    entries: List<Entry>, fallback: String, shown: Set<History.Tab>, every: Boolean, page: Int, today: LocalDate, zone: ZoneId,
    close: () -> Unit, apply: (Set<History.Tab>, Boolean, Int) -> Unit,
) {
    var s by remember { mutableStateOf(shown) }
    var e by remember { mutableStateOf(every) }
    var p by remember { mutableIntStateOf(page) }
    var picking by remember { mutableStateOf(false) }
    val day = today.minusDays(p.toLong())
    val count = remember(entries, s, e, day) { History.rows(History.timeline(History.onDay(entries, day, zone), fallback, s), e).size } // what the day will show: a fold is one
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.history_show), style = MaterialTheme.typography.headlineMedium)
            Label(stringResource(R.string.history_event_types))
            History.Tab.entries.chunked(2).forEach { pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    pair.forEach { t ->
                        val on = t in s
                        Surface(
                            Modifier.weight(1f).heightIn(min = 48.dp).toggleable(on, role = Role.Switch) { s = if (it) s + t else s - t },
                            shape = MaterialTheme.shapes.large, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Row(Modifier.padding(start = 14.dp, end = 10.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(tabIcon(t), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
                                // One line that shrinks a little rather than breaking "Check-ins" in bold fonts or in Hindi.
                                BasicText(
                                    stringResource(t.chip), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                                    maxLines = 1, autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = MaterialTheme.typography.labelLarge.fontSize),
                                )
                                // A smaller switch, so the word gets the room.
                                Box(Modifier.size(40.dp, 24.dp), contentAlignment = Alignment.Center) { AccentSwitch(on, null, Modifier.wrapContentSize(unbounded = true).scale(0.75f)) }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Label(stringResource(R.string.history_jump))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    onClick = { picking = true }, modifier = Modifier.weight(1f).heightIn(min = 52.dp), shape = MaterialTheme.shapes.large,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(LineIcons.calendar, null, Modifier.size(20.dp))
                        Text(dayLabel(day, today).str(), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Icon(Icons.Filled.KeyboardArrowDown, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                SecondaryButton(stringResource(R.string.today), { p = 0 }, enabled = p != 0)
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().toggleable(e, role = Role.Switch) { e = it }, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.history_every_checkin), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.history_every_checkin_text), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
                AccentSwitch(e, null)
            }
            if (s.size < History.Tab.entries.size || e) TextButton({ s = History.Tab.entries.toSet(); e = false }) { Text(stringResource(R.string.history_reset_filters)) }
            MainButton(pluralStringResource(R.plurals.history_show_n, count, count), { apply(s, e, p) }, Modifier.fillMaxWidth())
        }
    }
    if (picking) {
        val utc = { d: LocalDate -> d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
        val first = today.minusDays(History.DAYS - 1L)
        val state = rememberDatePickerState(
            initialSelectedDateMillis = utc(day),
            yearRange = first.year..today.year,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate().let { !it.isBefore(first) && !it.isAfter(today) }
            },
        )
        DatePickerDialog(
            { picking = false },
            confirmButton = {
                TextButton({
                    state.selectedDateMillis?.let { p = (today.toEpochDay() - Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()).toInt() }
                    picking = false
                }) { Text(stringResource(R.string.history_pick_day)) }
            },
            dismissButton = { TextButton({ picking = false }) { Text(stringResource(R.string.cancel)) } },
        ) { DatePicker(state, showModeToggle = false) }
    }
}

@Composable
private fun Label(text: String) = Text(text, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

private fun tabIcon(t: History.Tab) = when (t) {
    History.Tab.ALERTS -> LineIcons.bell
    History.Tab.SOS -> LineIcons.sos
    History.Tab.JOURNEYS -> LineIcons.route
    History.Tab.PLACES -> LineIcons.pin
    History.Tab.CHECKINS -> LineIcons.check
    History.Tab.PAUSES -> LineIcons.pause
}
