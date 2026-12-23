package app.safecircle

import android.app.TimePickerDialog
import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.cos
import kotlin.math.sin

/** A circle of [r] metres around [lat], [lon], as a polygon (good enough at these sizes). */
private fun circle(lat: Double, lon: Double, r: Int) = Polygon.fromLngLats(
    listOf(
        (0..48).map { i ->
            val a = Math.toRadians(i * 7.5)
            Point.fromLngLat(lon + r * sin(a) / (111_320.0 * cos(Math.toRadians(lat))), lat + r * cos(a) / 111_320.0)
        },
    ),
)

/**
 * Pick a spot: the map moves under a fixed dot in the middle, and [radius] metres is drawn around it. Starts at
 * [start], else this phone's last saved spot. [onMove] gets the centre whenever the map stops.
 */
@Composable
fun PickMap(start: Spot?, radius: Int, modifier: Modifier = Modifier, goTo: LatLng? = null, onMove: (Double, Double) -> Unit) {
    val context = LocalContext.current
    val state = rememberMap()
    val ink = MaterialTheme.colorScheme.onSurface
    var center by remember { mutableStateOf(start?.let { LatLng(it.lat, it.lon) }) }
    val own = rememberOwnFix()
    // No saved spot yet: start where the phone is NOW (a fresh fix, else the live one), and only then the newest saved
    // fix; never the empty map's 0,0 and never a saved 0,0 (both land in the sea).
    LaunchedEffect(Unit) {
        if (center == null) Locate.lastKnown(context)?.let { if (center == null) center = LatLng(it.latitude, it.longitude) }
        if (center == null) Locate.fresh(context, 5_000L)?.let { if (center == null) center = LatLng(it.latitude, it.longitude) }
        if (center == null) {
            val f = withContext(Dispatchers.IO) { Db.get(context).fixes().latest(1).firstOrNull() }
            if (center == null && f != null && (f.lat != 0.0 || f.lon != 0.0)) center = LatLng(f.lat, f.lon)
        }
    }
    LaunchedEffect(own) { if (center == null && own != null) center = LatLng(own.latitude, own.longitude) }
    var placed by remember { mutableStateOf(false) }
    val map = state.map
    val style = state.style
    DisposableEffect(map) {
        val m = map ?: return@DisposableEffect onDispose { }
        val l = MapLibreMap.OnCameraIdleListener { if (placed) m.cameraPosition.target?.let { center = it; onMove(it.latitude, it.longitude) } }
        m.addOnCameraIdleListener(l)
        onDispose { m.removeOnCameraIdleListener(l) }
    }
    LaunchedEffect(map, center) {
        val m = map ?: return@LaunchedEffect
        val c = center ?: return@LaunchedEffect
        if (!placed) {
            m.moveCamera(CameraUpdateFactory.newLatLngZoom(c, 16.0))
            placed = true
            onMove(c.latitude, c.longitude)
        }
    }
    // A searched place: the map zips there.
    LaunchedEffect(map, goTo) {
        val m = map ?: return@LaunchedEffect
        val g = goTo ?: return@LaunchedEffect
        center = g
        if (placed) m.animateCamera(CameraUpdateFactory.newLatLngZoom(g, 16.0))
    }
    LaunchedEffect(style, center, radius) {
        val s = style ?: return@LaunchedEffect
        val c = center ?: return@LaunchedEffect
        val shape = circle(c.latitude, c.longitude, radius)
        val src = s.getSourceAs<GeoJsonSource>("pick")
        if (src != null) src.setGeoJson(shape) else {
            s.addSource(GeoJsonSource("pick", shape))
            s.addLayer(FillLayer("pick-fill", "pick").withProperties(PropertyFactory.fillColor(ink.toArgb()), PropertyFactory.fillOpacity(0.12f)))
            s.addLayer(LineLayer("pick-line", "pick").withProperties(PropertyFactory.lineColor(ink.toArgb()), PropertyFactory.lineWidth(2f)))
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        AndroidView({ state.view }, Modifier.fillMaxSize())
        Box(Modifier.size(18.dp).background(ink, CircleShape).border(3.dp, Color.White, CircleShape))
        // Until we know where the phone is, hide the empty map (it shows the sea at 0,0).
        if (center == null) Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.places_finding), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A full-screen [PickMap] with one button. */
@Composable
private fun PickPage(title: String, start: Spot?, radius: Int, close: () -> Unit, onPick: (Double, Double) -> Unit) {
    var at by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    BackHandler(onBack = close)
    Page(title, close) {
        Text(stringResource(R.string.pick_hint), Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        PickMap(start, radius, Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp)) { lat, lon -> at = lat to lon }
        MainButton(stringResource(R.string.pick_use), { at?.let { onPick(it.first, it.second) } }, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), enabled = at != null)
    }
}

/** "15 min", "2 h". */
private fun byLabel(minutes: Int) = if (minutes < 60) txt(R.string.minutes_short, minutes) else txt(R.string.hours_short, minutes / 60)

/**
 * Start a journey: where to (optional) and when to be there by. Says exactly what will happen. Starting tells
 * nobody (like Apple's Check In), only a problem does.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun JourneyScreen(prefs: SharedPreferences, close: () -> Unit) {
    val context = LocalContext.current
    var intro by remember { mutableStateOf(Intro.due(prefs, Intro.Feature.JOURNEY)) }
    if (intro) return IntroScreen(
        LineIcons.route, stringResource(R.string.journeys), stringResource(R.string.journeys_lead),
        Intro.steps(Intro.Feature.JOURNEY, People.who(prefs, "R")), stringResource(R.string.journeys_go),
        onGo = { Intro.seen(prefs, Intro.Feature.JOURNEY); intro = false },
        onClose = { Intro.seen(prefs, Intro.Feature.JOURNEY); close() },
    )
    val places = remember { Places.load(prefs) }
    var dest by remember { mutableStateOf<Spot?>(null) }
    var picking by remember { mutableStateOf(false) }
    var minutes by remember { mutableIntStateOf(30) }
    var at by remember { mutableLongStateOf(0L) } // a picked clock time instead of [minutes]
    var reason by remember { mutableIntStateOf(0) } // a JourneyReason code, 0 = none (optional)
    BackHandler { if (picking) picking = false else close() }
    if (picking) {
        PickPage(stringResource(R.string.pick_on_map), dest, Places.DEFAULT_R, { picking = false }) { lat, lon ->
            dest = Spot(lat, lon, Places.DEFAULT_R, "")
            picking = false
        }
        return
    }
    val who = People.who(prefs, "R")
    Page(stringResource(R.string.journey_start_title), close) {
        Column(
            Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PageIntro(stringResource(R.string.journey_intro), how = listOf(stringResource(R.string.journeys_lead)) + Intro.steps(Intro.Feature.JOURNEY, who).map { it.str() })
            JourneySection(LineIcons.pin, stringResource(R.string.journey_where)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    places.forEach { p -> JourneyChip(dest == p.spot, p.spot.name) { dest = p.spot } }
                    JourneyChip(dest != null && places.none { it.spot == dest }, stringResource(if (dest != null && places.none { it.spot == dest }) R.string.journey_on_map else R.string.pick_on_map)) { picking = true }
                    JourneyChip(dest == null, stringResource(R.string.journey_no_dest)) { dest = null }
                }
                if (places.isEmpty()) {
                    Text(stringResource(R.string.journey_save_places), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            JourneySection(LineIcons.clock, stringResource(R.string.journey_by)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(15, 30, 60, 120, 240).forEach { m ->
                        JourneyChip(at == 0L && minutes == m, byLabel(m).str()) {
                            minutes = m
                            at = 0
                        }
                    }
                    JourneyChip(at > 0, if (at > 0) clockDay(at) else stringResource(R.string.journey_pick_time)) {
                        val t = LocalTime.now().plusHours(1) // on the current minute, OK would mean this time tomorrow
                        TimePickerDialog(context, { _, h, m ->
                            // The next time the clock shows h:m.
                            at = NightWindow.nextHour(h, System.currentTimeMillis() - m * 60_000L, ZoneId.systemDefault()) + m * 60_000L
                        }, t.hour, t.minute, true).show()
                    }
                }
            }
            JourneySection(LineIcons.target, stringResource(R.string.journey_what_for), stringResource(R.string.optional)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    JourneyReason.CHIPS.forEachIndexed { i, name -> JourneyChip(reason == i + 1, stringResource(name)) { reason = if (reason == i + 1) 0 else i + 1 } }
                }
            }
            MainButton(stringResource(R.string.start), {
                val t = System.currentTimeMillis() // "30 min" counts from the tap, not from when the page last drew
                Journey.start(prefs, t, (if (at > 0) at - t else minutes * 60_000L).coerceAtLeast(60_000), dest, reason)
                Watch.schedule(context)
                SyncService.start(context, fromBackground = false) // a fix every 30 s while it runs
                close()
            }, Modifier.fillMaxWidth().padding(top = 8.dp))
        }
    }
}

/** One question of Start a journey: an accent icon on the left, a title (and a small note), then its chips. */
@Composable
private fun JourneySection(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, note: String = "", content: @Composable ColumnScope.() -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        IconCircle(icon, 40)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.dp)) {
            Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            content()
        }
    }
}

@Composable
private fun JourneyChip(selected: Boolean, label: String, onClick: () -> Unit) =
    FilterChip(selected, onClick, { Text(label) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = pillColor(), selectedLabelColor = Color.White))


/** The running journey on Home: where to, how far, by when, and its buttons. [here] = this phone's position, if known. */
@Composable
fun JourneyCard(prefs: SharedPreferences, now: Long, here: Pair<Double, Double>?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dest = Journey.dest(prefs)
    val due = Trip.due(prefs)
    val stage = Trip.stage(prefs)
    val name = dest?.name?.ifEmpty { null } ?: stringResource(R.string.journey_your_spot)
    val left = if (dest != null && here != null) metres(here.first, here.second, dest.lat, dest.lon) else null
    val ask = rememberPinGate(prefs) // duress-R: ending it before anyone was told needs the PIN
    // [duress] null: they were told, the PIN comes on the check screen. Checked again under the lock (it may have changed).
    val end: suspend (Boolean?) -> Unit = { duress ->
        val told = Sos.step(context) { p, o, n, c ->
            Trip.told(p).also { if (!it) Trip.back(p, o, n, c, duress == true) }
        }
        if (told) context.startActivity(SosActivity.checkIntent(context)) // they were told: the PIN
        Notes.trip(context)
        Watch.schedule(context)
    }
    Panel {
        Text(if (dest != null) stringResource(R.string.journey_to, name) else stringResource(R.string.journey), style = MaterialTheme.typography.titleMedium)
        Text(
            when (stage) {
                Trip.TOLD -> stringResource(R.string.journey_card_told, People.who(prefs, "R").str(), stringResource(if (dest != null) R.string.check_im_here else R.string.check_im_back))
                Trip.REMINDED -> stringResource(R.string.journey_card_reminded, People.who(prefs, "R").str())
                else -> listOfNotNull(
                    left?.let { if (it < 1000) stringResource(R.string.journey_left_m, it.toInt()) else stringResource(R.string.journey_left_km, String.format(java.util.Locale.ROOT, "%.1f", it / 1000)) },
                    stringResource(R.string.journey_be_there_by, clock(due)),
                ).joinToString(" · ")
                    .replaceFirstChar { it.uppercase() }
            },
            style = MaterialTheme.typography.bodyMedium, color = if (stage == Trip.RUNNING) MaterialTheme.colorScheme.onSurfaceVariant else StatusWarn,
        )
        MainButton(stringResource(if (dest != null) R.string.check_im_here else R.string.check_im_back), {
            if (stage == Trip.TOLD) scope.launch(Dispatchers.IO) { end(null) }
            else ask { duress -> withContext(NonCancellable + Dispatchers.IO) { end(duress) } }
        }, Modifier.fillMaxWidth().padding(top = 8.dp))
        if (stage != Trip.TOLD) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Under the lock, so a tap can't race the alarm that tells people (and undo "told").
                // Not cancellable: "I'm OK" still counts when Home is left at once, or people would be told for nothing.
                val tap = { f: (SharedPreferences, Long) -> Unit ->
                    scope.launch(NonCancellable + Dispatchers.IO) {
                        Sos.step(context) { p, _, n, _ -> f(p, n) }
                        Notes.trip(context)
                        Watch.schedule(context)
                    }
                }
                if (stage == Trip.REMINDED) SecondaryButton(stringResource(R.string.check_im_ok), { tap(Journey::ok) }, Modifier.weight(1f))
                SecondaryButton(stringResource(R.string.journey_add_15), { tap(Journey::addTime) }, Modifier.weight(1f))
            }
        }
    }
}

/** Settings > Places: the saved places, on this phone only. Its own screen, so the map can take the room. */
@Composable
fun PlacesScreen(prefs: SharedPreferences, close: () -> Unit) {
    var editing by remember { mutableStateOf<String?>(null) } // a place id, or "" for a new one
    var intro by remember { mutableStateOf(Intro.due(prefs, Intro.Feature.PLACES)) }
    if (intro) return IntroScreen(
        LineIcons.pin, stringResource(R.string.places), stringResource(R.string.places_lead),
        Intro.steps(Intro.Feature.PLACES, People.who(prefs, "A")), stringResource(R.string.add_place),
        onGo = { Intro.seen(prefs, Intro.Feature.PLACES); intro = false; editing = "" },
        onClose = { Intro.seen(prefs, Intro.Feature.PLACES); intro = false },
    )
    var tick by remember { mutableIntStateOf(0) }
    val places = remember(tick) { Places.load(prefs) }
    BackHandler { if (editing != null) editing = null else close() }
    editing?.let { id ->
        PlaceEditor(prefs, places.firstOrNull { it.id == id }) {
            editing = null
            tick++
        }
        return
    }
    val told = People.circles(prefs, cover = true).filter { it.share and People.PLACES != 0 }
    Page(stringResource(R.string.places), close) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (places.isEmpty()) {
                EmptyState(LineIcons.pin, stringResource(R.string.places_empty), stringResource(R.string.places_empty_text), Modifier.padding(top = 24.dp), stringResource(R.string.add_place)) { editing = "" }
            } else {
                Text(stringResource(R.string.places_saved), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                places.forEach { p ->
                    Block { BlockRow(LineIcons.pin, p.spot.name, stringResource(R.string.places_around, p.spot.radius), onClick = { editing = p.id }, trailing = { Chevron() }) }
                }
                Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(LineIcons.info, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        if (told.isEmpty()) stringResource(R.string.places_nobody)
                        else pluralStringResource(R.plurals.places_told, told.size, People.join(told.map { it.name.str() }).str()),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (places.isNotEmpty() && places.size < Places.MAX) MainButton(stringResource(R.string.add_place), { editing = "" }, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp))
    }
}

/** One place: name, where (map), how big. Places can't overlap. */
@Composable
private fun PlaceEditor(prefs: SharedPreferences, place: Places.Place?, close: () -> Unit) {
    var name by remember { mutableStateOf(place?.spot?.name ?: "") }
    var radius by remember { mutableIntStateOf(place?.spot?.radius ?: Places.DEFAULT_R) }
    var at by remember { mutableStateOf(place?.spot?.let { it.lat to it.lon }) }
    var error by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<android.location.Address>>(emptyList()) }
    var noneFound by remember { mutableStateOf(false) }
    var goTo by remember { mutableStateOf<LatLng?>(null) }
    var picked by remember { mutableStateOf("") }
    var asking by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val overlap = stringResource(R.string.places_overlap)
    // Suggestions as you type: wait for a short pause, look near the map first, then anywhere.
    LaunchedEffect(query) {
        val q = query.trim()
        if (q == picked) return@LaunchedEffect
        if (q.length < 2) { results = emptyList(); noneFound = false; return@LaunchedEffect }
        kotlinx.coroutines.delay(350)
        val near = at
        val found = withContext(Dispatchers.IO) {
            runCatching {
                val g = android.location.Geocoder(context)
                (if (near != null) g.getFromLocationName(q, 6, near.first - 0.5, near.second - 0.5, near.first + 0.5, near.second + 0.5).orEmpty() else emptyList())
                    .ifEmpty { g.getFromLocationName(q, 6).orEmpty() }
            }.getOrNull().orEmpty()
        }
        results = found
        noneFound = found.isEmpty()
    }
    BackHandler(onBack = close)
    Page(if (place == null) stringResource(R.string.places_new) else place.spot.name, close) {
            OutlinedTextField(
                query, { query = it.filterNot { c -> c.isISOControl() } }, Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                singleLine = true, label = { Text(stringResource(R.string.places_search)) },
                leadingIcon = { Icon(androidx.compose.material.icons.Icons.Filled.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) androidx.compose.material3.IconButton({ query = "" }) { Icon(androidx.compose.material.icons.Icons.Filled.Close, stringResource(R.string.cancel)) } },
                shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
            )
            if (noneFound && query.trim().length >= 2) Text(stringResource(R.string.places_search_none), Modifier.padding(horizontal = 24.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (results.isNotEmpty()) androidx.compose.material3.Surface(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp), shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column {
                    results.forEach { r ->
                        val line = r.getAddressLine(0).orEmpty()
                        val title = (r.featureName ?: line).takeIf { it.isNotBlank() } ?: query
                        val rest = line.removePrefix(title).trimStart(',', ' ')
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                goTo = LatLng(r.latitude, r.longitude)
                                results = emptyList()
                                picked = title
                                query = title
                            }.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(androidx.compose.material.icons.Icons.Filled.LocationOn, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Column {
                                Text(title, maxLines = 1, style = MaterialTheme.typography.bodyLarge)
                                if (rest.isNotBlank()) Text(rest, maxLines = 1, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            PickMap(place?.spot, radius, Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp), goTo) { lat, lon -> at = lat to lon }
            Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.places_size, radius), style = MaterialTheme.typography.bodyMedium)
                Slider(
                    radius.toFloat(), { radius = (it / 50).toInt() * 50 }, valueRange = Places.MIN_R.toFloat()..Places.MAX_R.toFloat(), steps = 7, colors = accentSliderColors(),
                )
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                MainButton(stringResource(R.string.save), { asking = true }, Modifier.fillMaxWidth(), enabled = at != null)
                if (place != null) TextButton({
                    Places.delete(prefs, place.id)
                    close()
                }, Modifier.fillMaxWidth().padding(bottom = 8.dp)) { Text(stringResource(R.string.places_delete)) }
            }
            if (asking) androidx.compose.material3.AlertDialog(
                onDismissRequest = { asking = false }, title = { Text(stringResource(R.string.places_name_title)) },
                text = {
                    OutlinedTextField(
                        name, { v -> name = v.filterNot { it.isISOControl() }.take(24) }, Modifier.fillMaxWidth(),
                        singleLine = true, label = { Text(stringResource(R.string.places_name)) },
                    )
                },
                confirmButton = {
                    TextButton({
                        val (lat, lon) = at ?: return@TextButton
                        asking = false
                        if (Places.put(prefs, place?.id, Spot(lat, lon, radius, name.trim()))) close() else error = overlap
                    }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) }
                },
                dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.cancel)) } },
            )
    }
}
