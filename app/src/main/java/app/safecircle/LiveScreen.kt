package app.safecircle

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import java.util.Locale
import org.maplibre.android.style.layers.TransitionOptions
import org.maplibre.geojson.FeatureCollection
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.geometry.LatLngBounds
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdate
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.Point
import org.maplibre.geojson.LineString
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import android.location.Location
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect

// OpenFreeMap: free, no account or key. Its server sees which map area is loaded (and the IP), nothing else.
private const val STYLE_LIGHT = "https://tiles.openfreemap.org/styles/liberty"
private const val STYLE_DARK = "https://tiles.openfreemap.org/styles/dark"

/** Inside every person's circle on the map: near-black, so the white initial and the status ring read on light and dark maps. */
private val PinFill = Color(0xFF1A1918)

/**
 * One person on the map: their picture (or initial) in a circle ringed in their status colour, with a name under it.
 * [own] = this phone: a dot in the status colour with a white edge and a soft halo instead, so it never looks like
 * anyone else. [photo] = a round picture from [Photos.pin], [key] names it on the map.
 * [area]: the spot is only an area of about 2 km (M17): drawn as a soft circle, never as a point. [accuracy]: metres
 * (-1 unknown); a rough real spot (worse than [Locate.GOOD_M]) gets a soft circle that size around its point.
 */
data class Pin(
    val initial: String, val name: String, val lat: Double, val lon: Double, val ring: Color,
    val own: Boolean = false, val photo: android.graphics.Bitmap? = null, val key: String = name, val area: Boolean = false,
    val accuracy: Int = -1,
)

/** Each area pin as a circle of [Fuzzy.AREA_M] across, each rough pin as its accuracy circle (48 points), coloured by its ring. */
private fun areas(pins: List<Pin>): FeatureCollection = FeatureCollection.fromFeatures(
    pins.mapNotNull { p ->
        val r = if (p.area) Fuzzy.AREA_M / 2.0 else p.accuracy.takeIf { it > Locate.GOOD_M }?.toDouble() ?: return@mapNotNull null
        val dLat = r / 111_320.0
        val dLon = r / (111_320.0 * kotlin.math.cos(Math.toRadians(p.lat)).coerceAtLeast(0.01))
        val ring = (0..48).map { i ->
            val a = 2 * Math.PI * i / 48
            Point.fromLngLat(p.lon + dLon * kotlin.math.sin(a), p.lat + dLat * kotlin.math.cos(a))
        }
        Feature.fromGeometry(org.maplibre.geojson.Polygon.fromLngLats(listOf(ring))).apply {
            addStringProperty("ring", String.format(Locale.ROOT, "#%06X", 0xFFFFFF and p.ring.toArgb()))
        }
    },
)

/** How big a picture is inside a pin's ring (the ring is 16 + 4 across the radius). */
const val PIN_PHOTO_DP = 28

/**
 * The map with everyone on it. It fits them all in view when it opens (and when someone appears), then leaves the
 * camera to the user. [follow] = index of a pin the camera keeps following (Live view). [trail] = lines drawn under
 * the pins (from [Trail.segments]), in [trailColor]; [fitTrail] fits the whole trail in view whenever it changes.
 * Each time [recenter] goes up the camera glides to show you and everyone on the map (north-up) and keeps them in view
 * until the user moves the map ([onFollowing] says which). [recenterPins] = what that view shows instead of every pin
 * (Live view: the person and the newest part of their route); without it, the whole trail when [fitTrail], else every pin.
 * EVERY map shows the round "recentre" button itself ([recenterButton]); only a screen that places its own (Home's rides on
 * its sheet, Live view's sits above a journey panel) passes false and drives [recenter] instead. A small map ([logo] false)
 * gets a smaller button and its credits tucked into the corner.
 * A route ([trail], ready-made lines: [RouteDay]): [trailOn] = the one trip to show, with arrows, the others dimmed;
 * [stops] = its dots, small from far away and bigger closer by. A tap on a dot asks for [openStop] (-1 = none) and shows
 * [stopInfo] in a card over it; a tap on someone shows [pinInfo] (several people under one pin come together).
 * [lift] = how much of the bottom something else covers: the map credits move up by that.
 */
@Composable
fun PeopleMap(
    pins: List<Pin>, modifier: Modifier = Modifier, follow: Int = -1, top: Dp = 140.dp, bottom: Dp = 72.dp,
    trail: List<List<TrailPoint>> = emptyList(), trailColor: Color = Color.Unspecified, fitTrail: Boolean = false, logo: Boolean = true,
    recenter: Int = 0, onFollowing: (Boolean) -> Unit = {}, recenterPins: List<Pin>? = null,
    recenterButton: Boolean = true,
    trailOn: Int = -1, stops: List<RouteDay.Dot> = emptyList(), openStop: Int = -1, onOpenStop: (Int) -> Unit = {},
    stopInfo: (@Composable (RouteDay.Dot) -> Unit)? = null, pinInfo: (@Composable (List<Pin>) -> Unit)? = null, lift: Dp = 0.dp,
) {
    val ink = MaterialTheme.colorScheme.onSurface.toArgb()
    val paper = MaterialTheme.colorScheme.surface.toArgb()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val green = StatusOk.toArgb()
    val onGreen = if (LocalDark.current) PinFill.toArgb() else android.graphics.Color.WHITE
    val density = LocalDensity.current
    val pad = with(density) { intArrayOf(48.dp.roundToPx(), top.roundToPx(), 48.dp.roundToPx(), bottom.roundToPx()) }
    val state = rememberMap()
    val map = state.map
    val style = state.style
    var placed by remember { mutableIntStateOf(0) } // how many pins the camera was last fitted to
    // Until the user moves the map, a change in the clear area (Home's sheet measuring itself) fits everyone again.
    var touched by remember { mutableStateOf(false) }
    var refit by remember { mutableIntStateOf(0) }
    var followOwn by remember { mutableStateOf(false) }
    var ownTick by remember { mutableIntStateOf(0) } // taps on the built-in button
    var isFollowing by remember { mutableStateOf(false) }
    // The whole route, or the one trip that is picked.
    val routePins = remember(fitTrail, trail, trailOn, stops) {
        val one = trail.getOrNull(trailOn)
        if (!fitTrail) emptyList() else (one ?: trail.flatten()).map { Pin("", "", it.lat, it.lon, Color.Unspecified) } +
            (if (one == null) stops.map { Pin("", "", it.lat, it.lon, Color.Unspecified) } else emptyList())
    }
    val shownByButton = remember(recenterPins, routePins, pins) { recenterPins ?: (routePins + pins) }
    var glideUntil by remember { mutableLongStateOf(0L) } // the glide back to you is running: nothing else may move the camera
    val following by rememberUpdatedState(onFollowing)
    LaunchedEffect(map) {
        map?.addOnCameraMoveStartedListener {
            if (it == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                touched = true
                if (followOwn) { followOwn = false; isFollowing = false; following(false) }
            }
        }
    }
    // The "centre on me" button: back to your dot (in the clear part of the map), then it follows you.
    LaunchedEffect(recenter + ownTick) {
        val m = map
        if (recenter + ownTick > 0 && m != null && shownByButton.isNotEmpty()) {
            val update = fitUpdate(m, shownByButton, pad) ?: return@LaunchedEffect
            touched = true
            followOwn = true
            isFollowing = true
            following(true)
            glideUntil = android.os.SystemClock.uptimeMillis() + GLIDE_MS
            m.easeCamera(update, GLIDE_MS.toInt()) // one smooth move: position, zoom and north-up together
        }
    }
    LaunchedEffect(pins) { if (followOwn && android.os.SystemClock.uptimeMillis() > glideUntil) map?.let { m -> fitUpdate(m, shownByButton, pad)?.let { m.easeCamera(it, 800) } } }
    var moved by remember { mutableIntStateOf(0) } // the camera came to rest: pins regroup for the new zoom
    LaunchedEffect(map) { map?.addOnCameraIdleListener { moved++ } }
    val margins = remember(map) { map?.uiSettings?.let { it.logoMarginBottom to it.attributionMarginBottom } } // the map's own, before any lift
    LaunchedEffect(map, logo, lift) {
        map?.uiSettings?.isLogoEnabled = logo
        // A small map keeps only the (i) for the map credits, tucked into the corner (not where the logo would have been).
        if (!logo) map?.uiSettings?.apply {
            setAttributionMargins(with(density) { 8.dp.roundToPx() }, 0, 0, with(density) { (lift + 8.dp).roundToPx() })
            setAttributionTintColor(quiet)
        }
        else if (lift > 0.dp) map?.uiSettings?.apply {
            val up = with(density) { lift.roundToPx() }
            setLogoMargins(logoMarginLeft, logoMarginTop, logoMarginRight, margins!!.first + up)
            setAttributionMargins(attributionMarginLeft, attributionMarginTop, attributionMarginRight, margins.second + up)
        }
    }
    // Your dot breathes: a soft ring grows out of it and fades, every 2.4 s. Not when Android's animations are off, and
    // at most 20 redraws a second (each one makes the map draw again). Only on a map that has your dot.
    val hasOwn = pins.any { it.own }
    DisposableEffect(style, hasOwn) {
        val s = style
        if (s == null || !hasOwn || !android.animation.ValueAnimator.areAnimatorsEnabled()) return@DisposableEffect onDispose { }
        var last = 0L
        val pulse = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2400
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { a ->
                val t = android.os.SystemClock.uptimeMillis()
                if (t - last < 50 || !s.isFullyLoaded) return@addUpdateListener // a replaced style throws
                last = t
                val f = a.animatedValue as Float
                // No style transition on these two: with the default 300 ms one the ring slid back in at every restart.
                s.getLayerAs<CircleLayer>("own-halo")?.apply { circleRadiusTransition = NO_FADE; circleOpacityTransition = NO_FADE }?.setProperties(PropertyFactory.circleRadius(10f + 18f * f), PropertyFactory.circleOpacity(0.35f * (1f - f)))
            }
            start()
        }
        onDispose { pulse.cancel() }
    }
    val near = with(density) { PinGroups.NEAR_DP.dp.toPx() }
    val groupsOf = { m: MapLibreMap, others: List<Pin> -> PinGroups.of(others.map { p -> m.projection.toScreenLocation(LatLng(p.lat, p.lon)).let { it.x to it.y } }, near) }
    // Everyone else close together on screen is one pin: the first one's picture and ring, the names, and a count (M15).
    val features = { m: MapLibreMap ->
        val others = pins.filter { !it.own }
        val groups = groupsOf(m, others)
        // Someone right on top of you: their name steers around your dot and your "You" (see the name layers), so both stay readable.
        val shown = pins.filter { it.own }.map { it to "" } + groups.map { g ->
            val first = others[g[0]]
            val names = g.map { others[it].name }
            val name = if (names.size <= 2) names.joinToString(", ") else "${names[0]} + ${names.size - 1}"
            first.copy(lat = g.map { others[it].lat }.average(), lon = g.map { others[it].lon }.average(), name = name) to if (g.size > 1) "${g.size}" else ""
        }
        FeatureCollection.fromFeatures(
            shown.map { (p, count) ->
                Feature.fromGeometry(Point.fromLngLat(p.lon, p.lat)).apply {
                    addStringProperty("initial", if (p.photo == null) p.initial else "")
                    addStringProperty("img", if (p.photo == null) "" else "photo-${p.key}")
                    addStringProperty("name", p.name)
                    addBooleanProperty("own", p.own)
                    addStringProperty("ring", String.format(Locale.ROOT, "#%06X", 0xFFFFFF and p.ring.toArgb()))
                    addStringProperty("count", count)
                }
            },
        )
    }
    LaunchedEffect(moved) { map?.let { m -> style?.getSourceAs<GeoJsonSource>("people")?.setGeoJson(features(m)) } }
    // Taps: the nearest dot or person within a finger's reach opens its card, the same one again (or empty map) closes it.
    var tapped by remember { mutableStateOf(emptyList<String>()) } // keys of the people under the tapped pin
    val reach = with(density) { 28.dp.toPx() }
    val tap by rememberUpdatedState { m: MapLibreMap, at: android.graphics.PointF ->
        val far = { lat: Double, lon: Double -> m.projection.toScreenLocation(LatLng(lat, lon)).let { kotlin.math.hypot(it.x - at.x, it.y - at.y) } }
        val others = pins.filter { !it.own }
        val groups = if (pinInfo == null) emptyList() else groupsOf(m, others).map { g -> g.map { others[it] } }
        val own = if (pinInfo == null) emptyList() else pins.filter { it.own }
        val dots = if (stopInfo == null) emptyList() else stops
        // With you at the same spot, both come in one card: which of the two dots was meant can't be told.
        val who = (groups.minByOrNull { g -> far(g.map { it.lat }.average(), g.map { it.lon }.average()) }?.takeIf { g -> far(g.map { it.lat }.average(), g.map { it.lon }.average()) <= reach }.orEmpty() +
            own.filter { far(it.lat, it.lon) <= reach }).takeIf { it.isNotEmpty() }
        val dot = dots.indices.minByOrNull { far(dots[it].lat, dots[it].lon) }?.takeIf { far(dots[it].lat, dots[it].lon) <= reach }
        val keys = who?.map { it.key }.orEmpty()
        tapped = if (keys == tapped) emptyList() else keys
        onOpenStop(if (who != null || dot == null || dot == openStop) -1 else dot)
        who != null || dot != null
    }
    DisposableEffect(map) {
        val listener = MapLibreMap.OnMapClickListener { ll -> map?.let { tap(it, it.projection.toScreenLocation(ll)) } ?: false }
        map?.addOnMapClickListener(listener)
        onDispose { map?.removeOnMapClickListener(listener) }
    }
    // A group that came apart (zoomed in) has no card any more.
    LaunchedEffect(moved) {
        val m = map
        if (tapped.size > 1 && m != null) {
            val others = pins.filter { !it.own }
            val theirs = tapped - pins.filter { it.own }.map { it.key }.toSet()
            if (theirs.size > 1 && groupsOf(m, others).none { g -> g.map { others[it].key } == theirs }) tapped = emptyList()
        }
    }
    // A stop picked from the list while the map shows somewhere else: go there, or its card would open out of sight.
    LaunchedEffect(openStop) {
        val d = stops.getOrNull(openStop)
        val m = map
        if (d != null && m != null) {
            val at = m.projection.toScreenLocation(LatLng(d.lat, d.lon))
            if (at.x < pad[0] || at.x > state.view.width - pad[2] || at.y < 0 || at.y > state.view.height - with(density) { lift.toPx() }) m.easeCamera(CameraUpdateFactory.newLatLng(LatLng(d.lat, d.lon)), 500)
        }
    }
    val camera = remember { mutableIntStateOf(0) } // changes while the map moves: a card stays on its spot
    LaunchedEffect(map) { map?.addOnCameraMoveListener { camera.intValue++ } }
    LaunchedEffect(top, bottom) {
        if (!touched && (placed > 0 || fitTrail)) {
            placed = 0
            refit++
        }
    }
    val images = remember(style) { mutableMapOf<String, android.graphics.Bitmap>() } // pictures the map has now
    val drawn = remember(style) { Drawn() }
    LaunchedEffect(style, pins, trail, refit, trailOn, stops) {
        val s = style ?: return@LaunchedEffect
        val m = map ?: return@LaunchedEffect
        val lines = {
            FeatureCollection.fromFeatures(
                trail.mapIndexedNotNull { i, seg ->
                    if (seg.size < 2) null else Feature.fromGeometry(LineString.fromLngLats(seg.map { Point.fromLngLat(it.lon, it.lat) }))
                        .apply { addBooleanProperty("on", trailOn < 0 || i == trailOn); addBooleanProperty("arrows", i == trailOn) }
                },
            )
        }
        val dots = {
            val ends = trail.getOrNull(trailOn)?.let { listOf(it.first(), it.last()) }
            FeatureCollection.fromFeatures(
                stops.map { d ->
                    Feature.fromGeometry(Point.fromLngLat(d.lon, d.lat)).apply {
                        addStringProperty("number", if (d.number > 0) "${d.number}" else "")
                        addBooleanProperty("last", d.last)
                        addBooleanProperty("faint", d.faint)
                        addBooleanProperty("on", ends == null || ends.any { metres(it.lat, it.lon, d.lat, d.lon) < 2 * RouteDay.STILL_M })
                    }
                },
            )
        }
        val wanted = pins.mapNotNull { p -> p.photo?.let { "photo-${p.key}" to it } }.toMap()
        (images.keys - wanted.keys).forEach { s.removeImage(it); images.remove(it) }
        wanted.forEach { (k, b) -> if (images[k] !== b) { s.addImage(k, b); images[k] = b } }
        val source = s.getSourceAs<GeoJsonSource>("people")
        if (source != null) {
            source.setGeoJson(features(m))
            // A long trail is only sent to the map again when it changed, not every time your own dot moves.
            if (drawn.trail != trail || drawn.on != trailOn) s.getSourceAs<GeoJsonSource>("trail")?.setGeoJson(lines())
            if (drawn.stops != stops || drawn.on != trailOn) s.getSourceAs<GeoJsonSource>("stops")?.setGeoJson(dots())
            s.getSourceAs<GeoJsonSource>("areas")?.setGeoJson(areas(pins))
        } else {
            // Area spots (M17) under everything: a faint fill and a dashed edge in their ring's colour.
            s.addSource(GeoJsonSource("areas", areas(pins)))
            s.addLayer(FillLayer("areas-fill", "areas").withProperties(PropertyFactory.fillColor(Expression.toColor(Expression.get("ring"))), PropertyFactory.fillOpacity(0.10f)))
            s.addLayer(
                LineLayer("areas-edge", "areas").withProperties(
                    PropertyFactory.lineColor(Expression.toColor(Expression.get("ring"))), PropertyFactory.lineWidth(2f),
                    PropertyFactory.lineOpacity(0.6f), PropertyFactory.lineDasharray(arrayOf(2f, 2f)),
                ),
            )
            s.addSource(GeoJsonSource("trail", lines()))
            val on = Expression.eq(Expression.get("on"), true)
            val round = arrayOf(PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND))
            // The trips not picked, faint; then the route on a thin edge of the page's colour, so it reads on any map.
            s.addLayer(LineLayer("trail-off", "trail").withFilter(Expression.eq(Expression.get("on"), false)).withProperties(PropertyFactory.lineWidth(byZoom(2f, 3f, 4f)), PropertyFactory.lineOpacity(0.35f), *round))
            s.addLayer(LineLayer("trail-edge", "trail").withFilter(on).withProperties(PropertyFactory.lineWidth(byZoom(5f, 8f, 12f)), PropertyFactory.lineColor(paper), *round))
            s.addLayer(LineLayer("trail-line", "trail").withFilter(on).withProperties(PropertyFactory.lineWidth(byZoom(2.5f, 4.5f, 8f)), *round))
            s.addImage("trail-arrow", arrow(paper, with(density) { 9.dp.roundToPx() }))
            s.addLayer(
                SymbolLayer("trail-arrows", "trail").withFilter(Expression.eq(Expression.get("arrows"), true)).withProperties(
                    PropertyFactory.symbolPlacement(Property.SYMBOL_PLACEMENT_LINE), PropertyFactory.symbolSpacing(60f), PropertyFactory.iconImage("trail-arrow"),
                    PropertyFactory.iconSize(byZoom(0.6f, 0.75f, 1f)), PropertyFactory.iconAllowOverlap(true), PropertyFactory.iconIgnorePlacement(true),
                ),
            )
            // Stops: small dots that stay out of the way from far off; closer by they grow and show their number.
            s.addSource(GeoJsonSource("stops", dots()))
            val end = Expression.eq(Expression.get("last"), true) // where the day ends: green, like you on the other maps
            val seen = Expression.switchCase(on, Expression.literal(1f), Expression.literal(0.4f))
            // Points in no trip or stop: small and plain, without a ring or number, so they don't read as places.
            val faint = Expression.eq(Expression.get("faint"), true)
            s.addLayer(CircleLayer("stops-loose", "stops").withFilter(faint).withProperties(PropertyFactory.circleRadius(byZoom(2.5f, 3.5f, 5f)), PropertyFactory.circleColor(quiet), PropertyFactory.circleOpacity(0.75f)))
            s.addLayer(
                CircleLayer("stops-dot", "stops").withFilter(Expression.not(faint)).withProperties(
                    PropertyFactory.circleRadius(byZoom(3f, 5f, 11f)), PropertyFactory.circleColor(Expression.switchCase(end, Expression.color(green), Expression.color(paper))), PropertyFactory.circleOpacity(seen),
                    PropertyFactory.circleStrokeWidth(byZoom(1.5f, 2f, 2.5f)), PropertyFactory.circleStrokeOpacity(seen),
                ),
            )
            s.addLayer(
                SymbolLayer("stops-number", "stops").withProperties(
                    PropertyFactory.textField(Expression.get("number")), PropertyFactory.textFont(arrayOf("Noto Sans Regular")), // lang-ok: a font name
                    PropertyFactory.textSize(byZoom(8f, 9f, 13f)), PropertyFactory.textColor(Expression.switchCase(end, Expression.color(onGreen), Expression.color(ink))), PropertyFactory.textOpacity(seen),
                    PropertyFactory.textAllowOverlap(true), PropertyFactory.textIgnorePlacement(true),
                ).apply { minZoom = 14.5f },
            )
            s.addSource(GeoJsonSource("people", features(m)))
            val own = Expression.eq(Expression.get("own"), true)
            val others = Expression.eq(Expression.get("own"), false)
            val ring = Expression.toColor(Expression.get("ring"))
            // You: a dot with a soft halo, like a maps app's "you are here".
            s.addLayer(
                CircleLayer("own-halo", "people").withFilter(own).withProperties(
                    PropertyFactory.circleRadius(22f), PropertyFactory.circleColor(ring), PropertyFactory.circleOpacity(0.18f),
                ),
            )
            s.addLayer(
                CircleLayer("own-dot", "people").withFilter(own).withProperties(
                    PropertyFactory.circleRadius(8f), PropertyFactory.circleColor(ring),
                    PropertyFactory.circleStrokeWidth(3f), PropertyFactory.circleStrokeColor(android.graphics.Color.WHITE),
                ),
            )
            // Everyone else: picture or initial inside their status ring.
            s.addLayer(
                CircleLayer("people-ring", "people").withFilter(others).withProperties(
                    PropertyFactory.circleRadius(16f), PropertyFactory.circleColor(PinFill.toArgb()), PropertyFactory.circleStrokeWidth(4f),
                    PropertyFactory.circleStrokeColor(ring),
                ),
            )
            s.addLayer(
                SymbolLayer("people-photo", "people").withFilter(Expression.all(others, Expression.neq(Expression.get("img"), ""))).withProperties(
                    PropertyFactory.iconImage(Expression.get("img")),
                    PropertyFactory.iconAllowOverlap(true), PropertyFactory.iconIgnorePlacement(true),
                ),
            )
            val font = PropertyFactory.textFont(arrayOf("Noto Sans Regular")) // lang-ok: a font name
            s.addLayer(
                SymbolLayer("people-initial", "people").withFilter(others).withProperties(
                    PropertyFactory.textField(Expression.get("initial")), font, PropertyFactory.textSize(16f),
                    PropertyFactory.textColor(android.graphics.Color.WHITE),
                    PropertyFactory.textAllowOverlap(true), PropertyFactory.textIgnorePlacement(true),
                ),
            )
            // A group's count, in a small ink badge at the top right of its pin.
            val group = Expression.neq(Expression.get("count"), "")
            s.addLayer(
                CircleLayer("people-count-bg", "people").withFilter(group).withProperties(
                    PropertyFactory.circleRadius(10f), PropertyFactory.circleColor(ink), PropertyFactory.circleTranslate(arrayOf(15f, -15f)),
                    PropertyFactory.circleStrokeWidth(2f), PropertyFactory.circleStrokeColor(paper),
                ),
            )
            s.addLayer(
                SymbolLayer("people-count", "people").withFilter(group).withProperties(
                    PropertyFactory.textField(Expression.get("count")), font, PropertyFactory.textSize(12f), PropertyFactory.textColor(paper),
                    PropertyFactory.textTranslate(arrayOf(15f, -15f)), PropertyFactory.textAllowOverlap(true), PropertyFactory.textIgnorePlacement(true),
                ),
            )
            // Everyone else's name: under the pin, or above / beside it when your dot is in the way (never across "you").
            s.addLayer(
                SymbolLayer("people-name", "people").withFilter(others).withProperties(
                    PropertyFactory.textField(Expression.get("name")), font, PropertyFactory.textSize(12f),
                    PropertyFactory.textVariableAnchor(arrayOf(Property.TEXT_ANCHOR_TOP, Property.TEXT_ANCHOR_BOTTOM, Property.TEXT_ANCHOR_LEFT, Property.TEXT_ANCHOR_RIGHT)),
                    PropertyFactory.textRadialOffset(2.0f), PropertyFactory.textColor(ink),
                    PropertyFactory.textHaloColor(paper), PropertyFactory.textHaloWidth(1.5f),
                    PropertyFactory.textAllowOverlap(false), PropertyFactory.textIgnorePlacement(true),
                ),
            )
            // Your own name: always shown, under your dot.
            s.addLayer(
                SymbolLayer("people-name-own", "people").withFilter(own).withProperties(
                    PropertyFactory.textField(Expression.get("name")), font, PropertyFactory.textSize(12f),
                    PropertyFactory.textOffset(arrayOf(0f, 1.7f)), PropertyFactory.textColor(ink),
                    PropertyFactory.textHaloColor(paper), PropertyFactory.textHaloWidth(1.5f),
                    PropertyFactory.textAllowOverlap(true), PropertyFactory.textIgnorePlacement(false),
                ),
            )
            // Invisible, above the names so it is placed first: names steer around your dot and its halo.
            s.addLayer(
                SymbolLayer("own-keepclear", "people").withFilter(own).withProperties(
                    PropertyFactory.textField("MM"), font, PropertyFactory.textSize(24f), PropertyFactory.textOpacity(0f),
                    PropertyFactory.textAllowOverlap(false), PropertyFactory.textIgnorePlacement(false),
                ),
            )
        }
        if (trailColor != Color.Unspecified) {
            listOf("trail-line", "trail-off").forEach { s.getLayerAs<LineLayer>(it)?.setProperties(PropertyFactory.lineColor(trailColor.toArgb())) }
            s.getLayerAs<CircleLayer>("stops-dot")?.setProperties(PropertyFactory.circleStrokeColor(trailColor.toArgb()))
        }
        val f = pins.getOrNull(follow)
        val at = f?.let { it.lat to it.lon }
        when {
            // A trip was picked, or put back: glide to it, wherever the map is now.
            fitTrail && routePins.isNotEmpty() && drawn.trail == trail && drawn.on != trailOn -> fitUpdate(m, routePins, pad)?.let { m.easeCamera(it, 600) }
            fitTrail && trail.isNotEmpty() -> if (drawn.refit != refit || MapMoves.refitTrail(drawn.trail, trail, touched)) fit(m, routePins + pins, pad)
            fitTrail && stops.isNotEmpty() -> if (drawn.refit != refit || drawn.stops != stops) fit(m, routePins + pins, pad) // a day in one place
            // Not once the user has moved the map: the button brings it back (and the follow with it).
            f != null && placed > 0 -> if (!touched && !followOwn && MapMoves.follow(drawn.followed, at!!)) m.animateCamera(CameraUpdateFactory.newLatLng(LatLng(f.lat, f.lon)))
            f != null -> m.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(f.lat, f.lon), 15.0))
            pins.size > placed -> fit(m, pins, pad)
        }
        drawn.trail = trail
        drawn.on = trailOn
        drawn.stops = stops
        drawn.followed = at
        drawn.refit = refit
        placed = maxOf(placed, pins.size)
    }
    Box(modifier) {
        AndroidView({ state.view }, Modifier.fillMaxSize())
        val dot = stops.getOrNull(openStop)
        val who = pins.filter { it.key in tapped }
        val card = when {
            dot != null && stopInfo != null -> BubbleAt("stop-$openStop", dot.lat, dot.lon, 12.dp) { stopInfo(dot) }
            who.isNotEmpty() && pinInfo != null -> BubbleAt(tapped.joinToString(), who.map { it.lat }.average(), who.map { it.lon }.average(), if (who[0].own) 14.dp else 22.dp) { pinInfo(who) }
            else -> null
        }
        map?.let { MapBubble(it, camera, card, if (logo) minOf(top, 76.dp) else 0.dp) }
        if (recenterButton) {
            val small = !logo
            Box(Modifier.align(Alignment.BottomEnd).padding(if (small) 8.dp else 12.dp)) {
                MapButton({ ownTick++ }, if (small) 40.dp else 48.dp) {
                    Icon(
                        LineIcons.locate, stringResource(R.string.map_recentre), Modifier.size(if (small) 20.dp else 24.dp),
                        tint = if (isFollowing) (if (LocalDark.current) LocalAccent.current.fill else LocalAccent.current.ink) else LocalContentColor.current,
                    )
                }
            }
        }
    }
}

/**
 * What "show them" fits in Live view: their spot at the centre, and their route going back from now as long as it
 * stays within [radiusM] of them (the first older point beyond that, and everything before it, is ignored). Each
 * route point also comes with its mirror image through their spot, so the fitted view is centred on them.
 */
fun recentView(lat: Double, lon: Double, trail: List<TrailPoint>, radiusM: Double = RECENTRE_RADIUS_M): List<Pair<Double, Double>> {
    val out = mutableListOf(lat to lon)
    val mPerLon = 111_320.0 * kotlin.math.cos(Math.toRadians(lat)).coerceAtLeast(0.01)
    for (p in trail.sortedByDescending { it.time }) {
        val dy = (p.lat - lat) * 111_320.0
        val dx = (p.lon - lon) * mPerLon
        if (kotlin.math.hypot(dx, dy) > radiusM) break
        out += p.lat to p.lon
        out += (2 * lat - p.lat) to (2 * lon - p.lon)
    }
    return out
}

/** How far back along the route "show them" reaches, in metres from their spot. */
const val RECENTRE_RADIUS_M = 1000.0

/** How long the "centre on me" glide takes. */
private const val GLIDE_MS = 1800L

/** A size that grows as the map comes closer: over a city, over a neighbourhood, in a street. */
private fun byZoom(city: Float, area: Float, street: Float) =
    Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(10f, city), Expression.stop(14f, area), Expression.stop(17f, street))

/** Which way a trip went: a small chevron pointing along the line. */
private fun arrow(color: Int, px: Int): android.graphics.Bitmap = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888).also { b ->
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = px * 0.2f
        strokeCap = android.graphics.Paint.Cap.ROUND
        strokeJoin = android.graphics.Paint.Join.ROUND
    }
    android.graphics.Canvas(b).drawPath(android.graphics.Path().apply { moveTo(px * 0.35f, px * 0.2f); lineTo(px * 0.65f, px * 0.5f); lineTo(px * 0.35f, px * 0.8f) }, paint)
}

/** What the map was last given, so a redraw only moves what changed. */
private class Drawn {
    var trail: List<List<TrailPoint>>? = null
    var on = -1
    var stops: List<RouteDay.Dot>? = null
    var followed: Pair<Double, Double>? = null
    var refit = -1
}

/** When the camera moves by itself (pure, tested in OverhaulUiTest). */
object MapMoves {
    /** Live view follows its person only when they moved: your own dot moving every 3 s must not pull the camera back. */
    fun follow(last: Pair<Double, Double>?, now: Pair<Double, Double>) = last != now

    /** A changed trail is fitted again, except when the user moved the map and the trail only grew (same start). */
    fun refitTrail(old: List<List<TrailPoint>>?, new: List<List<TrailPoint>>, touched: Boolean) =
        new.isNotEmpty() && old != new && (!touched || old?.firstOrNull()?.firstOrNull() != new.firstOrNull()?.firstOrNull())
}

/** A map view and, once loaded, its map and style. */
internal class MapState(val view: MapView) {
    var map by mutableStateOf<MapLibreMap?>(null)
    var style by mutableStateOf<Style?>(null)
}

/** A map tied to the screen's lifecycle, in the app's own light or dark (which can differ from the phone's). */
@Composable
internal fun rememberMap(): MapState {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dark = LocalDark.current
    val state = remember {
        MapLibre.getInstance(context)
        // Tile addresses say which area is on screen: keep them out of the phone's log, like coordinates.
        HttpRequestUtil.setLogEnabled(false)
        HttpRequestUtil.setPrintRequestUrlOnFailure(false)
        MapState(
            MapView(context).apply {
                onCreate(null)
                // A map inside a scrolling page keeps the drag: without this the page took some of them (or half of one).
                setOnTouchListener { v, e -> if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) v.parent?.requestDisallowInterceptTouchEvent(true); false }
            },
        )
    }
    val view = state.view
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> {}
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            view.onPause()
            view.onStop()
            view.onDestroy()
        }
    }
    LaunchedEffect(dark) {
        view.getMapAsync { m ->
            state.map = m
            state.style = null // the old one can't be used once another is loading
            m.setStyle(Style.Builder().fromUri(if (dark) STYLE_DARK else STYLE_LIGHT)) { state.style = it }
        }
    }
    return state
}

/** Everyone in view, no closer than street level. */
private fun fit(m: MapLibreMap, pins: List<Pin>, pad: IntArray) {
    fitUpdate(m, pins, pad)?.let { m.moveCamera(it) }
}

/** The camera that shows everyone (north-up), or null when there is nobody. */
private fun fitUpdate(m: MapLibreMap, pins: List<Pin>, pad: IntArray): CameraUpdate? {
    val last = pins.lastOrNull() ?: return null
    // Everyone within ~50 m (a day spent at home): a "fit" would be a zero-sized area, so treat it as one spot.
    val tiny = pins.maxOf { it.lat } - pins.minOf { it.lat } < 0.0005 && pins.maxOf { it.lon } - pins.minOf { it.lon } < 0.0005
    val cam = if (pins.size < 2 || tiny) null else runCatching {
        m.getCameraForLatLngBounds(LatLngBounds.Builder().apply { pins.forEach { include(LatLng(it.lat, it.lon)) } }.build(), pad)
    }.getOrNull()?.takeIf { c -> !c.zoom.isNaN() && c.target?.let { !it.latitude.isNaN() && !it.longitude.isNaN() } == true } // all in one spot: no valid fit
    // The returned camera carries the padding, so pins sit in the clear part of the map, not just its middle.
    return if (cam == null) CameraUpdateFactory.newLatLngZoom(LatLng(last.lat, last.lon), 15.0)
    else CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(cam).zoom(minOf(cam.zoom, 15.0)).bearing(0.0).tilt(0.0).build())
}

/**
 * Full-screen live map of one person ([prefs] is theirs). While open it keeps asking their phone to share (every
 * 30 s); closing it stops asking, and their phone stops within 90 s. After 15 s with nothing, one hidden text wakes it.
 */
@Composable
fun LiveScreen(prefs: PersonPrefs, onBack: () -> Unit) {
    val context = LocalContext.current
    val partner = People.name(prefs)
    val own = context.prefs()
    // First time ever: one line on what this does, never a screen in the way (live view is often opened in a worry).
    var note by remember { mutableStateOf(Intro.due(own, Intro.Feature.LIVE)) }
    BackHandler(onBack = onBack)
    var fix by remember { mutableStateOf<Live.Fix?>(null) }
    var now by remember { mutableLongStateOf(Messages.now()) }
    val opened = remember { Messages.now() }
    var saved by remember { mutableStateOf<Fix?>(null) }
    LaunchedEffect(Unit) { saved = withContext(Dispatchers.IO) { Locate.best(context) } }
    var centerTick by remember { mutableIntStateOf(0) } // the "show them and their route" button
    var followingThem by remember { mutableStateOf(false) }
    val ownLive = rememberOwnFix()
    val trail by remember { Db.get(context).trail().observeRecent(prefs.id) }.collectAsStateWithLifecycle(emptyList())
    val lines by produceState(emptyList<List<TrailPoint>>()) {
        // One at a time, then the newest: starting over for every live fix (each 2 s) would never finish when the streets load slowly.
        snapshotFlow { trail }.collect { points ->
            val parts = withContext(Dispatchers.Default) { RouteDay.of(points) }
            if (value.isEmpty()) value = RouteDay.lines(RoadTiles.known(parts)) // later on the line stays until the new one is ready: no flicker
            value = RouteDay.lines(RoadTiles.snap(context, parts))
        }
    }
    LaunchedEffect(Unit) {
        var stop: (() -> Unit)? = null
        try {
            while (stop == null) { // the relay may not be attached yet (the app was just opened)
                stop = RelayLink.watchLive(prefs.id) { f ->
                    fix = f
                    val c = f.checkIn
                    if (c.lat != null && c.lon != null && c.accuracy in 0..Locate.GOOD_M.toInt()) RelayLink.scope.launch { RelayLink.keepTrail(context.applicationContext, prefs.id, listOf(TrailPoint(prefs.id, f.time, c.lat, c.lon))) }
                }
                if (stop == null) delay(1000)
            }
            awaitCancellation()
        } finally {
            stop?.invoke()
        }
    }
    // Asks only while this page is on screen: in the background or with the screen off, their phone must stop sharing.
    val scope = rememberCoroutineScope()
    LifecycleStartEffect(Unit) {
        val asking = scope.launch {
            while (true) delay(if (RelayLink.wantLive(prefs.id)) Live.WANT_EVERY_MS else 1000)
        }
        onStopOrDispose {
            asking.cancel()
            RelayLink.stopWanting(prefs.id)
        }
    }
    LaunchedEffect(Unit) {
        delay(Live.NUDGE_AFTER_MS)
        if ((fix?.time ?: 0) < opened) launch(Dispatchers.IO) { Sms.nudge(context, prefs) }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = Messages.now()
        }
    }
    val px = with(LocalDensity.current) { PIN_PHOTO_DP.dp.roundToPx() }
    val rev = prefs.getLong("partnerPhoto", 0)
    val photo by produceState<android.graphics.Bitmap?>(null, rev) { value = withContext(Dispatchers.IO) { Photos.pin(Photos.of(context, prefs.id), rev, px) } }
    val f = fix
    val checkIn = PartnerStatus.load(prefs).checkIn
    // Wherever they were last: the live fix, the newest point of their trail, or the last check-in's spot.
    val newest = trail.lastOrNull()?.takeIf { it.time > (checkIn?.fixTime ?: 0) }
    val c = f?.checkIn?.takeIf { it.lat != null } ?: newest?.let { CheckIn(checkIn?.battery ?: 0, it.lat, it.lon, -1, it.time) } ?: checkIn
    val live = Live.fresh(f, now)
    val line = when {
        !Covert.looksOn(prefs, "relay", true) -> stringResource(R.string.live_relay_off)
        !RelayLink.connected -> RelayLink.error ?: stringResource(R.string.live_no_internet)
        f == null -> stringResource(R.string.live_waiting, partner)
        f.stopped == Live.Share.STOPPED.reason -> stringResource(R.string.live_stopped, partner)
        f.stopped == Live.Share.OFF.reason -> stringResource(R.string.live_off, partner)
        f.stopped == Live.Share.PAUSED.reason -> stringResource(R.string.live_paused, partner)
        live -> stringResource(R.string.live_now, (now - f.time).toInt(), f.checkIn.battery)
        else -> stringResource(R.string.live_last, ago(f.time * 1000, now * 1000).str())
    }
    Box(Modifier.fillMaxSize()) {
        if (c?.lat != null && c.lon != null) {
            val me = prefs.getString("name", null).initial()
            val you = stringResource(R.string.you)
            val own = ownLive?.let { Pin(me, you, it.latitude, it.longitude, StatusOk, own = true) } ?: saved?.let { Pin(me, you, it.lat, it.lon, StatusOk, own = true) }
            val ring = if (live) StatusOk else StatusWarn
            val them = Pin(partner.initial(), partner, c.lat, c.lon, ring, photo = photo, key = prefs.id, accuracy = c.accuracy)
            val focus = remember(trail, c.lat, c.lon) { recentView(c.lat, c.lon, trail).map { Pin("", "", it.first, it.second, Color.Unspecified) } }
            PeopleMap(
                listOfNotNull(own, them), Modifier.fillMaxSize(), follow = if (own == null) 0 else 1, bottom = 140.dp,
                trail = lines, trailColor = ring,
                recenter = centerTick, onFollowing = { followingThem = it }, recenterPins = focus, recenterButton = false,
                pinInfo = { here -> Column { here.forEach { MapCard(it.name, it.ring, if (it.own) stringResource(R.string.live_you) else line) } } },
            )
        } else {
            Text(stringResource(R.string.person_no_location, partner), Modifier.align(Alignment.Center))
        }
        // Their journey, from a trail no older than 15 minutes.
        val shared = prefs.getString("partnerJourney", null)?.split(';', limit = 2)
            ?.takeIf { now - (it[0].toLongOrNull() ?: 0) < 15 * 60 }?.let { Journey.parse(it.getOrNull(1)) }
        if (shared != null) {
            Panel(Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(12.dp)) {
                Text("$partner → " + (shared.dest?.name?.ifEmpty { null } ?: stringResource(if (shared.dest != null) R.string.live_a_spot else R.string.live_a_journey)), style = MaterialTheme.typography.titleMedium)
                Text(
                    when (shared.stage) {
                        Trip.TOLD -> stringResource(R.string.live_trip_told, clock(shared.due * 1000))
                        Trip.REMINDED -> stringResource(R.string.live_trip_asking)
                        else -> stringResource(if (now < shared.due) R.string.live_trip_on_time else R.string.live_trip_late, clock(shared.due * 1000))
                    },
                    style = MaterialTheme.typography.bodyMedium, color = if (shared.stage == Trip.RUNNING && now < shared.due) MaterialTheme.colorScheme.onSurfaceVariant else StatusWarn,
                )
                prefs.getString("partnerPhone", null)?.takeIf { it.isNotEmpty() }?.let { phone ->
                    SecondaryButton(stringResource(R.string.call_person, partner), { runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL, android.net.Uri.parse("tel:$phone"))) } }, Modifier.fillMaxWidth())
                }
            }
        }
        // Back to them: their spot in the middle and the newest part of their route, north-up. Bottom right, away from the
        // map credits on the left (and above their journey panel when it shows).
        if (c?.lat != null) Box(Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(end = 12.dp, bottom = if (shared != null) 220.dp else 16.dp)) {
            MapButton({ centerTick++ }) {
                Icon(LineIcons.locate, stringResource(R.string.live_recentre, partner), tint = if (followingThem) (if (LocalDark.current) LocalAccent.current.fill else LocalAccent.current.ink) else LocalContentColor.current)
            }
        }
        Column(Modifier.fillMaxWidth().safeDrawingPadding().padding(8.dp)) {
            Surface(
                shape = CircleShape, shadowElevation = 3.dp, color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    Modifier.padding(end = 18.dp).animateContentSize(tween(250, easing = EaseOut)),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
                    StatusDot(if (live) StatusOk else StatusWarn, 8)
                    Text(line, style = MaterialTheme.typography.labelLarge)
                }
            }
            if (note) Surface(
                Modifier.padding(top = 8.dp), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(Intro.steps(Intro.Feature.LIVE, them = partner).map { it.str() }.joinToString(" "), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    IconButton(onClick = { Intro.seen(own, Intro.Feature.LIVE); note = false }) { Icon(Icons.Filled.Close, stringResource(R.string.got_it_hide)) }
                }
            }
        }
    }
}

internal fun String?.initial() = this?.trim()?.take(1)?.uppercase()?.ifEmpty { null } ?: "?"

/**
 * This phone's own position, live while the screen is showing: a high-accuracy fix every few seconds, on screen
 * only (never saved, never sent), stopped as soon as the screen goes away. Null until the first fix.
 */
@Composable
fun rememberOwnFix(): Location? {
    val context = LocalContext.current
    var loc by remember { mutableStateOf<Location?>(null) }
    LifecycleResumeEffect(Unit) {
        val stop = runCatching { Locate.updates(context, OWN_EVERY_MS) { loc = it } }.getOrNull()
        onPauseOrDispose { stop?.invoke() }
    }
    return loc
}

private const val OWN_EVERY_MS = 3_000L

/** Map pictures cached around the places shown (the partner's spots): wiped with the location history. Main thread. */
fun clearMapCache(context: android.content.Context) = runCatching {
    RoadTiles.clear(context)
    MapLibre.getInstance(context)
    OfflineManager.getInstance(context).clearAmbientCache(object : OfflineManager.FileSourceCallback {
        override fun onSuccess() {}
        override fun onError(message: String) {}
    })
}

/** The two live-view switches; they live on the Sharing page. */
@Composable
internal fun LiveViewSettings(prefs: SharedPreferences) {
    PinSetting( // off = giving less: behind the PIN, like the circles' own switches
        prefs, "liveShare", true, stringResource(R.string.net_live),
        stringResource(R.string.net_live_text),
    )
    Setting(
        prefs, "liveNotice", false, stringResource(R.string.net_notice),
        stringResource(R.string.net_notice_text),
    )
}

/** Settings > Connection (its internet half). */
@Composable
fun InternetSettings(prefs: SharedPreferences) {
    val context = LocalContext.current
    val people = Covert.shown(prefs)
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(2000)
            now = System.currentTimeMillis()
        }
    }
    SectionHeader(stringResource(R.string.conn_internet), listOf(stringResource(R.string.net_relay_text), stringResource(R.string.net_live_text)))
    Block {
        PinBlockRow( // duress-R: off needs the PIN
            prefs, "relay", true, LineIcons.cloud, stringResource(R.string.net_relay), stringResource(R.string.conn_relay_line),
        ) { if (Relay.enabled(prefs)) RelayLink.start(context) else RelayLink.stop() }
        BlockDivider()
        val status = when {
            !Covert.looksOn(prefs, "relay", true) -> stringResource(R.string.off)
            RelayLink.connected -> stringResource(R.string.net_connected)
            else -> RelayLink.error ?: stringResource(R.string.net_offline)
        }
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusPill(status, if (RelayLink.connected || !Covert.looksOn(prefs, "relay", true)) Tone.OK else Tone.WARN, icon = null)
            people.forEach { p ->
                val okAt = p.getLong("netOkAt", 0)
                Text(
                    if (okAt > 0) stringResource(R.string.conn_last, People.name(p), ago(okAt, now).str())
                    else stringResource(R.string.net_person_none, People.name(p)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private val NO_FADE = TransitionOptions(0, 0)
