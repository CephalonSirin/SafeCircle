package app.safecircle

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Thin line icons the core icon set doesn't have, drawn from 24 x 24 paths. */
internal object LineIcons {
    private fun line(name: String, d: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).addPath(
        PathParser().parsePathString(d).toNodes(), stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    ).build()

    val cloud by lazy { line("cloud", "M17.5 19H9a7 7 0 1 1 6.7-9h1.8a4.5 4.5 0 1 1 0 9z") }
    val bubble by lazy { line("bubble", "M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z") }
    val directions by lazy { line("directions", "M3 11l19-9-9 19-2-8-8-2z") }
    val live by lazy { line("live", "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6zM5.6 5.6a9 9 0 0 0 0 12.8M18.4 5.6a9 9 0 0 1 0 12.8") }
    val home by lazy { line("home", "M3 10.5L12 3l9 7.5V20a1 1 0 0 1-1 1h-5v-6H9v6H4a1 1 0 0 1-1-1z") }

    // Settings rows and sharing (M17)
    val people by lazy { line("people", "M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2M9 11a4 4 0 1 0 0-8a4 4 0 1 0 0 8zM22 21v-2a4 4 0 0 0-3-3.9M16 3.1a4 4 0 0 1 0 7.8") }
    val eye by lazy { line("eye", "M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12zM12 15a3 3 0 1 0 0-6a3 3 0 1 0 0 6z") }
    val pin by lazy { line("pin", "M12 22s7-6.2 7-12a7 7 0 0 0-14 0c0 5.8 7 12 7 12zM12 12.5a2.5 2.5 0 1 0 0-5a2.5 2.5 0 1 0 0 5z") }
    val heart by lazy { line("heart", "M19 14c1.5-1.5 3-3.2 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.8 0-3 .5-4.5 2-1.5-1.5-2.7-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4 3 5.5l7 7zM12 9v6M9 12h6") }
    val sos by lazy { line("sos", "M10.3 3.9L1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0zM12 9v4M12 17h.01") }
    val moon by lazy { line("moon", "M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8z") }
    val hourglass by lazy { line("hourglass", "M6 2h12M6 22h12M7 2v4a5 5 0 0 0 10 0V2M7 22v-4a5 5 0 0 1 10 0v4") }
    val phone by lazy { line("phone", "M22 16.9v3a2 2 0 0 1-2.2 2 19.8 19.8 0 0 1-8.6-3.1 19.5 19.5 0 0 1-6-6A19.8 19.8 0 0 1 2.1 4.2 2 2 0 0 1 4.1 2h3a2 2 0 0 1 2 1.7c.1.9.4 1.8.7 2.7a2 2 0 0 1-.5 2.1L8 9.8a16 16 0 0 0 6 6l1.3-1.3a2 2 0 0 1 2.1-.4c.9.3 1.8.6 2.7.7a2 2 0 0 1 1.7 2z") }
    val shield by lazy { line("shield", "M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10zM9 12l2 2 4-4") }
    val bell by lazy { line("bell", "M6 8a6 6 0 0 1 12 0c0 7 3 9 3 9H3s3-2 3-9M10.3 21a1.9 1.9 0 0 0 3.4 0") }
    val power by lazy { line("power", "M18.4 6.6a9 9 0 1 1-12.8 0M12 2v10") } // M23a: Protect your phone
    val zap by lazy { line("zap", "M13 2L3 14h9l-1 8 10-12h-9l1-8z") }
    val locate by lazy { line("locate", "M12 8.5a3.5 3.5 0 1 0 0 7a3.5 3.5 0 1 0 0-7zM12 2v3M12 19v3M2 12h3M19 12h3M12 4.5a7.5 7.5 0 1 0 0 15a7.5 7.5 0 1 0 0-15z") }
    val health by lazy { line("health", "M22 12h-4l-3 9L9 3l-3 9H2") }
    val look by lazy { line("look", "M12 21a9 9 0 1 1 0-18a9 9 0 1 1 0 18zM12 3v18M12 8h7M12 13h9M12 18h6") }
    val book by lazy { line("book", "M4 4a2 2 0 0 1 2-2h14v20H6a2 2 0 0 1-2-2zM4 18a2 2 0 0 1 2-2h14M9 7h6") }
    val data by lazy { line("data", "M12 8c4.4 0 8-1.3 8-3s-3.6-3-8-3-8 1.3-8 3 3.6 3 8 3zM4 5v14c0 1.7 3.6 3 8 3s8-1.3 8-3V5M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3") }
    val flask by lazy { line("flask", "M9 2h6M10 2v6L4 19a2 2 0 0 0 1.7 3h12.6a2 2 0 0 0 1.7-3L14 8V2") }
    val clock by lazy { line("clock", "M12 22a10 10 0 1 0 0-20a10 10 0 1 0 0 20zM12 6v6l4 2") }
    val route by lazy { line("route", "M3 17l6-6 4 4 8-8M14 7h7v7") }
    val check by lazy { line("check", "M20 6L9 17l-5-5") }
    val user by lazy { line("user", "M12 13a4 4 0 1 0 0-8a4 4 0 1 0 0 8zM4 21a8 8 0 0 1 16 0") }
    val target by lazy { line("target", "M12 22a10 10 0 1 0 0-20a10 10 0 1 0 0 20zM12 16a4 4 0 1 0 0-8a4 4 0 1 0 0 8z") }
    val pause by lazy { line("pause", "M9 5v14M15 5v14") }
    val sliders by lazy { line("sliders", "M4 7h10M18 7h2M4 17h2M10 17h10M16 4.5a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5zM8 14.5a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5z") }
    val calendar by lazy { line("calendar", "M5 4h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2zM16 2v4M8 2v4M3 10h18") }
    // Safety pages (design pass)
    val info by lazy { line("info", "M12 22a10 10 0 1 0 0-20a10 10 0 1 0 0 20zM12 16v-4M12 8h.01") }
    val vibrate by lazy { line("vibrate", "M9 4h6a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1H9a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1zM3 8v8M6 6v12M21 8v8M18 6v12") }
    val grid by lazy { line("grid", "M3 3h7v7H3zM14 3h7v7h-7zM14 14h7v7h-7zM3 14h7v7H3z") }
    val share by lazy { line("share", "M12 3v12M8 7l4-4 4 4M5 12v7a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-7") }
    val lock by lazy { line("lock", "M5 11h14a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1v-8a1 1 0 0 1 1-1zM8 11V7a4 4 0 0 1 8 0v4") }
    val battery by lazy { line("battery", "M2 8h15a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1H2a1 1 0 0 1-1-1V9a1 1 0 0 1 1-1zM22 11v2M7 12h4") }
    val pinOff by lazy { line("pinOff", "M12 22s7-6.2 7-12a7 7 0 0 0-14 0c0 5.8 7 12 7 12zM12 12.5a2.5 2.5 0 1 0 0-5a2.5 2.5 0 1 0 0 5zM3 3l18 18") }
    val doc by lazy { line("doc", "M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8zM14 2v6h6M8 13h8M8 17h8") }
    val pill by lazy { line("pill", "M10.5 20.5l10-10a4.95 4.95 0 1 0-7-7l-10 10a4.95 4.95 0 1 0 7 7zM8.5 8.5l7 7") }
    val leaf by lazy { line("leaf", "M11 20A7 7 0 0 1 9.8 6.1C15.5 5 17 4.5 19 2c1 2 2 4.2 2 8 0 5.5-4.8 10-10 10zM2 21c0-3 1.9-5.3 5-6") }

    // The pretend call's buttons (One UI look)
    val record by lazy { line("record", "M12 19a7 7 0 1 0 0-14a7 7 0 1 0 0 14zM12 14.5a2.5 2.5 0 1 0 0-5a2.5 2.5 0 1 0 0 5z") }
    val video by lazy { line("video", "M16 10l5-3v10l-5-3zM3 6h13v12H3z") }
    val expand by lazy { line("expand", "M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5") } // M23b: video full screen
    val flip by lazy { line("flip", "M3 12a9 9 0 0 1 15-6.7L21 8M21 3v5h-5M21 12a9 9 0 0 1-15 6.7L3 16M3 21v-5h5") } // M23b: switch camera
    val bluetooth by lazy { line("bluetooth", "M7 7l10 10-5 5V2l5 5L7 17") }
    val globe by lazy { line("globe", "M12 22a10 10 0 1 0 0-20a10 10 0 1 0 0 20zM2 12h20M12 2a15 15 0 0 1 0 20M12 2a15 15 0 0 0 0 20") }
    val speakerOff by lazy { line("speakerOff", "M11 5L6 9H2v6h4l5 4zM22 9l-6 6M16 9l6 6") }
    val speaker by lazy { line("speaker", "M11 5L6 9H2v6h4l5 4zM15.5 8.5a5 5 0 0 1 0 7M19 5a10 10 0 0 1 0 14") }
    val mute by lazy { line("mute", "M12 2a3 3 0 0 0-3 3v7a3 3 0 0 0 6 0V5a3 3 0 0 0-3-3zM19 10v2a7 7 0 0 1-14 0v-2M12 19v3") }
    val keypad by lazy { line("keypad", "M6 5h.01M12 5h.01M18 5h.01M6 11h.01M12 11h.01M18 11h.01M6 17h.01M12 17h.01M18 17h.01M12 22h.01") }
    val plus by lazy { line("plus", "M12 5v14M5 12h14") }
    val trash by lazy { line("trash", "M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6M10 11v6M14 11v6") }
}

/** "Check-ins", "SOS", ... (string ids) for what a circle shares. */
fun shareList(share: Int) = listOfNotNull(
    R.string.share_checkins.takeIf { share and People.CHECKINS != 0 }, R.string.share_sos.takeIf { share and People.SOS != 0 },
    R.string.share_alerts.takeIf { share and People.ALERTS != 0 }, R.string.live_view.takeIf { share and People.LIVE != 0 },
    R.string.share_route.takeIf { share and People.ROUTE != 0 }, R.string.share_places.takeIf { share and People.PLACES != 0 },
)

/** Removed meanwhile, with the real PIN or the duress one (duress-R: still paired, but gone the same way). */
internal fun removed(p: SharedPreferences) = !Pairing.isConfirmed(p) || Covert.gone(p)

/**
 * One person (M15): their picture and ring, how they are, where they are, a small map of their last spot, Call,
 * Directions and Live view, quick messages, what each of you shares, and their circle. [onSettings] opens their
 * settings (circle, text backup, remove, all behind the PIN). Their SOS opens the SOS screen instead (Home does that).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PersonScreen(p: PersonPrefs, onLive: () -> Unit, onSettings: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val density = LocalDensity.current
    BackHandler(onBack = close)
    var returned by remember { mutableIntStateOf(0) } // back from a page of its own
    val tick = rememberPrefsTick(p) + returned
    if (removed(p)) {
        LaunchedEffect(Unit) { close() }
        return
    }
    // Sharing (M17): a share for a while, the quiet pause, or stopping a share (behind the PIN).
    var page by remember { mutableStateOf<String?>(null) }
    val back: () -> Unit = {
        page = null
        returned++
    }
    when (page) {
        "share" -> return ShareScreen(People.main(p), p.id, back)
        "quiet" -> return QuietScreen(p, back)
        "audio" -> return LiveAudioPage(p, back) // m23a-W
        "stop" -> {
            BackHandler(onBack = back)
            return PinEntry(People.main(p), onBack = back, title = stringResource(R.string.pin_stop_sharing, People.name(p)), red = false) { duress ->
                stopShare(context, p, duress)
                back()
            }
        }
        "resume" -> {
            BackHandler(onBack = back)
            return PinEntry(People.main(p), onBack = back, title = stringResource(R.string.pin_resume_sharing, People.name(p)), red = false) { duress ->
                resumeQuiet(context, p, duress)
                back()
            }
        }
    }
    val zone = ZoneId.systemDefault()
    val l = remember(tick) { PersonLook.of(p, System.currentTimeMillis(), zone) }
    val ring = toneColor(l.tone)
    // The last day of the route they shared with us (their circle for us has route or live view); History has the week.
    val route by remember(p.id) { Db.get(context).trail().observeRecent(p.id) }.collectAsStateWithLifecycle(emptyList())
    val lines by produceState(emptyList<List<TrailPoint>>(), p.id) {
        // One at a time, then the newest, like Live view: starting over for every new point may never finish.
        snapshotFlow { route }.collect { points ->
            val parts = withContext(Dispatchers.Default) { RouteDay.of(points) }
            if (value.isEmpty()) value = RouteDay.lines(RoadTiles.known(parts)) // later on the line stays until the new one is ready: no flicker
            value = RouteDay.lines(RoadTiles.snap(context, parts))
        }
    }
    val trail = route.maxByOrNull { it.time }
    val own = rememberOwnFix()?.let { it.latitude to it.longitude }
    val newest = newestSpot(l, trail)
    val place = Whereabouts.place(p, l.status, newest)
    // An area spot (their circle for us is set to Area) gets no distance: it would claim more than it knows.
    val area = newest != null && Fuzzy.isArea(newest.accuracy)
    val far = if (area) txt(R.string.where_area) else if (newest == null && l.status.prec == Fuzzy.WRONG) txt(R.string.where_only_if_wrong)
        else newest?.let { Whereabouts.far(it, own) } // a rough real spot says how rough
    val photo = rememberPhoto(Photos.of(context, p.id), p.getLong("partnerPhoto", 0))
    val pinPx = with(density) { PIN_PHOTO_DP.dp.roundToPx() }
    val rev = p.getLong("partnerPhoto", 0)
    val pinPhoto by produceState<Bitmap?>(null, rev, pinPx) { value = withContext(Dispatchers.IO) { Photos.pin(Photos.of(context, p.id), rev, pinPx) } }
    val phone = p.getString("partnerPhone", null)?.takeIf { it.isNotEmpty() }
    val main = People.main(p)

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        IconButton(onClick = close, Modifier.padding(start = 4.dp, top = 4.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
        Column(
            Modifier.weight(1f).scrollWithBar().padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Their SOS started while this page was open: the way to it comes first, in the only red here.
            if (l.sos) {
                Surface(
                    onClick = { context.startActivity(SosActivity.partnerIntent(context, p.id)) }, Modifier.fillMaxWidth().height(64.dp),
                    shape = RoundedCornerShape(20.dp), color = StatusAlarm, contentColor = Color.White,
                ) {
                    Box(contentAlignment = Alignment.Center) { Text(stringResource(R.string.person_open_sos, l.name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold) }
                }
            }
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Avatar(l.name, ring, 84.dp, photo)
                Text(l.name, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                StatusPill(stringResource(l.pill), l.tone)
                Text(l.line.str().replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                l.reply?.let { Text(it.str(), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center) }
            }

            // Call first, as on the SOS screen. Each only when it can work. When something's wrong they come before the map.
            val open = { uri: String ->
                runCatching { context.startActivity(Intent(if (uri.startsWith("tel:")) Intent.ACTION_DIAL else Intent.ACTION_VIEW, Uri.parse(uri))) }
                    .onFailure { Toast.makeText(context, txt(R.string.no_app_opens).get(context), Toast.LENGTH_SHORT).show() }
                Unit
            }
            val actions = listOfNotNull(
                phone?.let { n -> Triple(stringResource(R.string.call), Icons.Filled.Call) { open("tel:$n") } },
                newest?.let { w -> Triple(stringResource(R.string.directions), LineIcons.directions) { open("geo:${w.lat},${w.lon}?q=${w.lat},${w.lon}") } },
                Triple(stringResource(R.string.live_view), LineIcons.live, onLive).takeIf { l.live && Covert.looksOn(main, "relay", true) },
            )
            if (l.tone != Tone.OK) Actions(actions, solidFirst = phone != null)

            // Their last spot. Composed with the page, never later (a map view added afterwards stays blank on the S24).
            val mapLabel = stringResource(R.string.person_map_label, l.name)
            val areaWord = stringResource(R.string.pin_area)
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                Column {
                    Box(
                        Modifier.fillMaxWidth().height(if (route.size > 1) 190.dp else 130.dp).clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                            .semantics { contentDescription = mapLabel },
                    ) {
                        PeopleMap(
                            listOfNotNull(newest?.let { Pin(l.name.initial(), if (area) "${l.name} · $areaWord" else l.name, it.lat, it.lon, ring, photo = pinPhoto, key = "p${p.id}", area = area) }),
                            Modifier.fillMaxSize(), top = 24.dp, bottom = 40.dp, logo = false,
                            trail = lines, trailColor = ring, fitTrail = route.size > 1,
                            // The button: their spot in the middle and the newest part of their route (as in Live view).
                            recenterPins = remember(newest, route) { newest?.let { n -> recentView(n.lat, n.lon, route).map { Pin("", "", it.first, it.second, Color.Unspecified) } } },
                        )
                        if (newest == null) Text(stringResource(R.string.person_no_location, l.name), Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        place?.let {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(if (it.name.equals("Home", ignoreCase = true)) LineIcons.home else Icons.Filled.LocationOn, null, Modifier.size(18.dp))
                                Text(Whereabouts.line(it, l.now).str(), style = MaterialTheme.typography.titleMedium)
                            }
                        }
                        // One compact footer: route since, distance, battery, how it came and when.
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (route.size > 1) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Icon(LineIcons.route, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(stringResource(R.string.person_route_since, clockDay(route.minOf { it.time } * 1000)), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            far?.let {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Icon(LineIcons.directions, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(it.str(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            MetaLine(l, showAgo = true)
                        }
                    }
                }
            }

            if (l.tone == Tone.OK) Actions(actions, solidFirst = phone != null)
            if (l.live && !Covert.looksOn(main, "relay", true)) {
                Text(stringResource(R.string.person_live_needs_net), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            QuickMessages(p, l.name) { code ->
                val limited = QuickReply.limited(p, System.currentTimeMillis())
                // Not cancellable: leaving the page halfway must not lose a message.
                withContext(NonCancellable + Dispatchers.IO) { Sos.step(context) { _, o, n, _ -> QuickReply.send(p, o, code, n) } }.also {
                    if (!it) Toast.makeText(context, txt(if (limited) R.string.quick_limited else R.string.quick_failed).get(context), Toast.LENGTH_SHORT).show()
                }
            }

            SharingBlock(p, l, onSettings) { page = it }
            Block {
                LiveAudioRow(p) { page = "audio" } // m23a-W
                BlockDivider()
                BlockRow(
                    LineIcons.people, stringResource(R.string.person_circle, People.circle(p, cover = true).name.str()),
                    stringResource(R.string.person_settings_line, l.name), onClick = onSettings, trailing = { Chevron() },
                )
            }
        }
    }
}

/** Call, Directions, Live view: equal big buttons, Call (first) solid. */
@Composable
private fun Actions(actions: List<Triple<String, ImageVector, () -> Unit>>, solidFirst: Boolean) {
    if (actions.isEmpty()) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        actions.forEachIndexed { i, (label, icon, go) ->
            val first = i == 0 && solidFirst
            Surface(
                onClick = go, Modifier.weight(1f).height(72.dp), shape = RoundedCornerShape(18.dp),
                color = if (first) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
                contentColor = if (first) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
                    Icon(icon, null, Modifier.size(22.dp))
                    Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/** The five quick messages as chips; one just sent shows "sent" for a few seconds. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickMessages(p: PersonPrefs, name: String, send: suspend (Int) -> Boolean) {
    val scope = rememberCoroutineScope()
    var sent by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(sent) {
        if (sent == 0) return@LaunchedEffect
        delay(3_000)
        sent = 0
    }
    val can = QuickReply.reachable(p)
    Block {
      Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(LineIcons.bubble, null, Modifier.size(18.dp), tint = if (LocalDark.current) LocalAccent.current.fill else LocalAccent.current.ink)
            Text(stringResource(R.string.quick_message), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            QuickReply.TEXTS.forEachIndexed { i, id ->
                val text = stringResource(id)
                val code = i + 1
                val done = sent == code
                val s = LocalStatus.current
                Surface(
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                if (send(code)) sent = code
                            } finally {
                                busy = false
                            }
                        }
                    },
                    Modifier.heightIn(min = 40.dp), enabled = can && sent == 0 && !busy, shape = CircleShape,
                    color = if (done) s.okBg else MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = if (done) s.ok else MaterialTheme.colorScheme.onSurface,
                    border = if (done) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    AnimatedContent(done, transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) }, label = "sent") { d ->
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (d) Icon(Icons.Filled.Check, null, Modifier.size(16.dp))
                            Text(if (d) stringResource(R.string.quick_sent, text) else text, style = MaterialTheme.typography.labelLarge, fontWeight = if (d) FontWeight.Bold else null)
                        }
                    }
                }
            }
        }
        if (!can) Text(stringResource(R.string.quick_unreachable, name), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        QuickReply.last(p)?.let { (code, t) ->
            Text(stringResource(R.string.quick_last, name, QuickReply.text(code)?.let { stringResource(it) } ?: "", ago(minOf(t * 1000, System.currentTimeMillis()), System.currentTimeMillis()).str()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
    }
}
