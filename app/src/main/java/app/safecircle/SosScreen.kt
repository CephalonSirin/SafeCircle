package app.safecircle

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.ui.unit.em
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen SOS: this phone's countdown and "SOS active" screen, the partner's SOS, or the "Are you OK?" / "I'm back"
 * check. Shows over the lock screen, runs in its own task and stays out of Recents, so after a cancel (real or duress)
 * nothing of it is left to see.
 */
class SosActivity : ComponentActivity() {
    private var action by mutableStateOf<String?>(null)
    private var person by mutableStateOf("") // whose SOS (ACTION_PARTNER)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false) // the SOS screen can show someone's spot
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        handle(intent, fresh = savedInstanceState == null)
        val prefs = prefs()
        setContent { SafeCircleTheme { SosScreen(prefs, action, person, ::finish) } }
    }

    override fun onResume() {
        super.onResume()
        // m23a-W: a visible screen may open the microphone (Android 14+); this is how "Tap to start live sound" works.
        if (action != ACTION_PARTNER && action != ACTION_CHECK) LiveAudio.sync(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent) // what a rotation shows again
        handle(intent)
    }

    /** Not [fresh] (the phone was rotated): the same screen again, without quieting an alarm or starting a countdown a second time. */
    private fun handle(intent: Intent, fresh: Boolean = true) {
        action = intent.action
        person = intent.getStringExtra(EXTRA_PERSON) ?: ""
        if (!fresh) return
        if (action == ACTION_PARTNER) {
            Alerts.showSos(this, People.get(prefs(), person), loud = false) // seen: stop the alarm, keep the notification
        } else if (action != ACTION_CHECK && intent.getBooleanExtra(EXTRA_ARM, false) && People.anySos(prefs())) {
            Sos.arm(prefs(), System.currentTimeMillis())
            Sos.keepAlive(this)
        }
    }

    /** Opens Maps or the dialler, asking to unlock first if the phone is locked. */
    fun unlockThen(target: Intent) {
        val km = getSystemService(KeyguardManager::class.java)
        if (Build.VERSION.SDK_INT >= 27 && km.isKeyguardLocked) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { runCatching { startActivity(target) } }
            })
        } else {
            runCatching { startActivity(target) } // nothing to open it with must never crash an SOS
        }
    }

    companion object {
        private const val EXTRA_ARM = "arm"
        private const val EXTRA_PERSON = "person"
        const val ACTION_PARTNER = "app.safecircle.PARTNER_SOS"
        const val ACTION_CHECK = "app.safecircle.CHECK"

        /** This phone's SOS; [arm] starts the countdown (button, tile, widget). */
        fun intent(context: Context, arm: Boolean) = Intent(context, SosActivity::class.java)
            .putExtra(EXTRA_ARM, arm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** [person]'s SOS. */
        fun partnerIntent(context: Context, person: String) = Intent(context, SosActivity::class.java)
            .setAction(ACTION_PARTNER).putExtra(EXTRA_PERSON, person).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** "Are you OK?" (night watch) or "I'm back" after the partner was told (trip timer). */
        fun checkIntent(context: Context) = Intent(context, SosActivity::class.java)
            .setAction(ACTION_CHECK).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

@Composable
private fun SosScreen(prefs: SharedPreferences, action: String?, person: String, close: () -> Unit) {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(250)
            tick++
        }
    }
    val now = remember(tick) { System.currentTimeMillis() }
    when (action) {
        SosActivity.ACTION_PARTNER -> PartnerSosScreen(People.get(prefs, person), now, close)
        SosActivity.ACTION_CHECK -> CheckScreen(prefs, now, close)
        else -> OwnSosScreen(prefs, now, close)
    }
}

@Composable
internal fun OwnSosScreen(prefs: SharedPreferences, now: Long, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var done by remember { mutableStateOf(false) }
    var askPin by remember { mutableStateOf(false) }
    val armed = Sos.armedAt(prefs)
    val left = if (armed > 0) Sos.countdownMs(prefs) - (now - armed) else 0

    // Backup for the service's countdown (it may not be running): whichever gets there first starts the SOS.
    LaunchedEffect(armed > 0 && left <= 0) {
        // Not cancellable: starting the SOS ends this very effect (nothing is armed any more), before the texts have left.
        if (armed > 0 && left <= 0) withContext(NonCancellable + Dispatchers.IO) {
            Sos.step(context) { p, o, n, c -> Sos.fireIfDue(p, o, n, c) }
            Sos.keepAlive(context)
        }
    }

    when {
        // The same screen for the real PIN and the duress PIN.
        done -> Centered(MaterialTheme.colorScheme.background) {
            StatusPill(stringResource(R.string.sos_safe), Tone.OK)
            Text(stringResource(R.string.sos_cancelled), style = MaterialTheme.typography.headlineMedium)
            Text(Sos.cancelledLine(prefs).str(), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            LaunchedEffect(Unit) {
                delay(3000)
                close()
            }
        }
        !People.anySos(prefs) -> Centered(MaterialTheme.colorScheme.background) {
            Text(stringResource(R.string.sos_nobody), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            Text(
                stringResource(R.string.sos_nobody_text),
                style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            MainButton(stringResource(R.string.close), close, Modifier.fillMaxWidth())
        }
        armed > 0 -> CountdownView(
            remember { SosPreview.of(prefs) }, left, Sos.countdownMs(prefs),
            // No close() here: if the countdown won the race at 0 s, the screen turns into "SOS active".
            onCancel = { scope.launch { withContext(NonCancellable) { Sos.cancel(context) } } },
            onSendNow = {
                scope.launch {
                    withContext(NonCancellable + Dispatchers.IO) { // hiding the screen at once must not stop the texts
                        Sos.step(context) { p, o, n, c -> Sos.fireIfDue(p, o, n, c, force = true) }
                        Sos.keepAlive(context)
                    }
                }
            },
        )
        // Stays until the end was sent: the SOS is over in prefs before that, and leaving would cut it short.
        askPin -> PinEntry(prefs, onBack = { askPin = false }) { duress ->
            withContext(NonCancellable + Dispatchers.IO) {
                Sos.step(context) { p, o, n, c -> Sos.end(p, o, n, c, duress) }
                Sos.keepAlive(context)
            }
            done = true
        }
        Sos.shown(prefs) -> {
            val start = prefs.getLong("mySosStart", 0)
            val last = prefs.getLong("mySosLast", 0)
            val people = remember(now / 5000) { SosPreview.of(prefs).people }
            SosProgress(
                if (last > 0) stringResource(R.string.sos_started, clock(start), clock(Sos.nextAt(start, last))) else stringResource(R.string.sos_sending_now),
                prefs.getInt("mySosCount", 0), SosTrail.view(people, SosTrail.load(prefs)),
                onSafe = { askPin = true }, onCall = { (context as? SosActivity)?.let(::callEmergency) }, onHide = close,
            )
        }
        else -> LaunchedEffect(Unit) { close() } // cancelled from the notification, or nothing running
    }
}

/**
 * PIN for "I'm safe" (red), Pause, "I'm fine" and "I'm back" (calm, [red] = false). [onOk] gets whether it was the
 * duress PIN; the screen must not show the difference.
 */
@Composable
internal fun PinEntry(
    prefs: SharedPreferences, onBack: () -> Unit, title: String = stringResource(R.string.pin_enter), red: Boolean = true,
    onOk: suspend (duress: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val res = LocalResources.current
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val fg = if (red) Color.White else MaterialTheme.colorScheme.onBackground
    Centered(if (red) StatusAlarm else MaterialTheme.colorScheme.background) {
        Text(title, color = fg, style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(
            pin, { pin = it.filter(Char::isDigit).take(8) }, Modifier.fillMaxWidth(),
            singleLine = true, visualTransformation = PinMask,
            textStyle = MaterialTheme.typography.headlineSmall.copy(textAlign = TextAlign.Center, letterSpacing = 0.3.em),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            colors = if (!red) OutlinedTextFieldDefaults.colors() else OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = Color.White, unfocusedBorderColor = Color.White.copy(alpha = 0.7f), cursorColor = Color.White,
            ),
        )
        error?.let { Text(it, color = fg, fontWeight = FontWeight.SemiBold) }
        Button(
            onClick = {
                busy = true
                scope.launch {
                    val tried = pin
                    pin = ""
                    val now = System.currentTimeMillis()
                    when (withContext(Dispatchers.Default) { PinLock.check(prefs, tried, now, android.os.SystemClock.elapsedRealtime()) }) {
                        PinResult.NORMAL -> onOk(false)
                        PinResult.DURESS -> onOk(true)
                        PinResult.WRONG, PinResult.LOCKED -> {
                            val wait = PinLock.remaining(prefs, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
                            error = if (wait > 0) res.getString(R.string.pin_wait, ((wait + 999) / 1000).toInt()) else res.getString(R.string.pin_wrong)
                        }
                    }
                    busy = false
                }
            },
            enabled = Pins.isValid(pin) && !busy,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            colors = if (red) ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = StatusAlarm) else ButtonDefaults.buttonColors(),
        ) { Text(stringResource(R.string.confirm), style = MaterialTheme.typography.titleMedium) }
        OutlinedButton(
            onClick = onBack, Modifier.fillMaxWidth().height(56.dp), border = if (red) OnRed else ButtonDefaults.outlinedButtonBorder(true),
        ) { Text(stringResource(R.string.back), color = if (red) Color.White else Color.Unspecified) }
    }
}

@Composable
private fun PartnerSosScreen(prefs: SharedPreferences, now: Long, close: () -> Unit) {
    val activity = LocalActivity.current as SosActivity
    val name = People.name(prefs)
    val changed = rememberPrefsTick(prefs, everyMs = 0) // their new spot, or that they're safe, shows the moment it arrives
    val status = remember(now / 5000, changed) { PartnerStatus.load(prefs) }
    val sos = status.sos
    val c = status.checkIn
    if (sos == null || !sos.active) {
        Centered(MaterialTheme.colorScheme.background) {
            Text(stringResource(if (sos == null) R.string.sos_partner_none else R.string.sos_partner_safe, name), style = MaterialTheme.typography.headlineSmall)
            Button(onClick = close) { Text(stringResource(R.string.close)) }
        }
        return
    }
    val id = (prefs as? PersonPrefs)?.id
    // Their SOS screen shows "Opened". Never for a duress SOS: theirs has no screen, and nothing may hint at it.
    LaunchedEffect(sos.id) {
        if (!PartnerSos.sendsOpened(sos) || id == null) return@LaunchedEffect
        repeat(20) { // a cold start from the notification: the relay may need a minute to connect
            if (RelayLink.sendOpened(id, sos.id)) return@LaunchedEffect
            delay(3000)
        }
    }
    val photo = rememberPhoto(Photos.of(activity, id ?: ""), prefs.getLong("partnerPhoto", 0))
    val phone = prefs.getString("partnerPhone", null)?.takeIf { it.isNotEmpty() }
    val lat = c?.lat
    val lon = c?.lon
    Red {
        Column(Modifier.fillMaxWidth().weight(1f).scrollWithBar(), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(name, Color.White, 96.dp, photo)
            Text(
                stringResource(if (sos.duress) R.string.sos_partner_duress else R.string.sos_partner_needs_help, name),
                style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
            )
            if (sos.duress) {
                Text(stringResource(R.string.sos_partner_duress_screen), textAlign = TextAlign.Center)
            }
            Text(
                listOf(
                    c?.let { stringResource(R.string.sos_partner_update_battery, ago(status.heard * 1000, now).str(), it.battery) } ?: stringResource(R.string.sos_partner_update, ago(status.heard * 1000, now).str()),
                    if (lat != null) stringResource(R.string.sos_partner_location, ago(c.fixTime * 1000, now).str(), c.accuracy) else stringResource(R.string.sos_partner_no_location),
                ).joinToString("\n"),
                textAlign = TextAlign.Center,
            )
            // The card they put in their room for this SOS (internet), or just the blood group from the SOS text.
            val card = prefs.getString("partnerMedical", null)?.let(MedCard::decode)?.takeUnless { it.isEmpty() }
                ?.let { it.copy(blood = it.blood.ifEmpty { sos.blood }) } ?: sos.blood.takeIf { it.isNotEmpty() }?.let { MedCard(blood = it) }
            card?.let { EmergencyInfo(it) }
            if (id != null) LiveListenCard(prefs as PersonPrefs, sos.id) // m23a-W: only when both of you agreed
            if (!sos.duress) Text(stringResource(R.string.sos_partner_opened_note, name), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
        // Always on screen: Call first, then Directions, two equal big buttons. Under duress a call may be overheard,
        // so Directions comes first. With neither a number nor a location, 112 is the one thing left to do.
        val call: @Composable (Modifier) -> Unit = { m -> BigAction(stringResource(R.string.call_person, name), Icons.Filled.Call, m) { activity.unlockThen(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone"))) } }
        val go: @Composable (Modifier) -> Unit = { m -> BigAction(stringResource(R.string.directions), Icons.Filled.LocationOn, m) { activity.unlockThen(Intent(Intent.ACTION_VIEW, Uri.parse(Emergency.directions(lat!!, lon!!)))) } }
        val actions = listOfNotNull(call.takeIf { phone != null }, go.takeIf { lat != null && lon != null }).let { if (sos.duress) it.reversed() else it }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            actions.forEach { it(Modifier.weight(1f)) }
            if (actions.isEmpty()) BigAction(stringResource(R.string.call_person, Emergency.NUMBER), Icons.Filled.Call, Modifier.weight(1f)) {
                activity.unlockThen(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Emergency.NUMBER}")))
            }
        }
        OutlinedButton(onClick = close, Modifier.fillMaxWidth().height(56.dp), border = OnRed) { Text(stringResource(R.string.close), color = Color.White) }
    }
}

/** A big white square button on the red screen: icon over a word. */
@Composable
private fun BigAction(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) = Button(
    onClick, modifier.height(104.dp), shape = MaterialTheme.shapes.extraLarge,
    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = StatusAlarm), contentPadding = PaddingValues(8.dp),
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, null, Modifier.size(28.dp))
        Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A full red screen: scrolling content on top (give it a weight), buttons at the bottom. */
@Composable
private fun Red(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
    Surface(Modifier.fillMaxSize(), color = StatusAlarm, contentColor = Color.White) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 20.dp, vertical = 24.dp).semantics { isTraversalGroup = true },
            verticalArrangement = Arrangement.spacedBy(12.dp), content = content,
        )
    }

/** A darker panel on the red screens: white text on it stays readable (lighter panels fell under 4.5:1 on the dark-theme red). */
internal val Recess = Color.Black.copy(alpha = 0.18f)

/** The countdown (M14): who gets the SOS, what will happen, and a huge Cancel. [note]: a line on top (the dev preview). */
@Composable
internal fun CountdownView(preview: SosPreview, left: Long, total: Long, onCancel: () -> Unit, onSendNow: () -> Unit, note: String? = null) = Red {
    Column(Modifier.weight(1f).scrollWithBar(), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        note?.let { Text(it, Modifier.background(Recess, CircleShape).padding(horizontal = 14.dp, vertical = 6.dp), fontWeight = FontWeight.SemiBold) }
        Text(stringResource(R.string.sos_sending_in), style = MaterialTheme.typography.titleLarge)
        CountdownRing(left, total, Color.White, 176.dp)
        Recipients(preview.people)
        Column(Modifier.fillMaxWidth().background(Recess, MaterialTheme.shapes.large).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.sos_what_happens), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            preview.lines.forEach {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Filled.Check, null, Modifier.padding(top = 2.dp).size(18.dp))
                    Text(it.str(), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
    Button(
        onCancel, Modifier.fillMaxWidth().height(120.dp).semantics { traversalIndex = -1f }, // TalkBack reaches Cancel first
        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = StatusAlarm),
    ) { Text(stringResource(R.string.cancel), fontSize = 40.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
    OutlinedButton(onSendNow, Modifier.fillMaxWidth().height(56.dp), border = OnRed) {
        Text(stringResource(R.string.sos_send_now), color = Color.White, style = MaterialTheme.typography.titleMedium)
    }
}

/** Who gets it: their pictures (or initials) overlapping, then their names. */
@Composable
private fun Recipients(people: List<PersonPrefs>) {
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box {
            people.take(5).forEachIndexed { i, p ->
                Box(Modifier.padding(start = (30 * i).dp)) { Avatar(People.name(p), Color.White, 44.dp, rememberPhoto(Photos.of(context, p.id), p.getLong("partnerPhoto", 0))) }
            }
        }
        Text(People.names(people).str(), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

/** Your SOS while it runs (M14): when it started, the next update, and how far it got with each person. */
@Composable
internal fun SosProgress(subtitle: String, count: Int, rows: List<SosTrail.Row>, onSafe: () -> Unit, onCall: () -> Unit, onHide: () -> Unit) = Red {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Beacon(56.dp)
        Column {
            Text(stringResource(R.string.sos_active), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium)
        }
    }
    Column(Modifier.weight(1f).scrollWithBar(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LiveSenderCard() // m23a-W: "Your people can hear you", while the microphone may be heard
        rows.forEach { PersonTrail(it) }
        val reached = rows.count { it.state == SosTrail.State.REACHED || it.state == SosTrail.State.OPENED }
        Text(
            listOfNotNull(
                stringResource(R.string.sos_reached_of, reached, rows.size).takeIf { rows.size > 1 },
                stringResource(R.string.sos_not_reached_why).takeIf { rows.any { it.state == SosTrail.State.SENT } },
                if (count > 0) pluralStringResource(R.plurals.sos_updates, count, count) else null,
                stringResource(R.string.sos_keeps_going),
            ).joinToString(" "),
            Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
        )
    }
    Button(
        onSafe, Modifier.fillMaxWidth().height(88.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = StatusAlarm),
    ) { Text(stringResource(R.string.sos_im_safe), fontSize = 28.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onCall, Modifier.weight(1f).height(52.dp), border = OnRed) { Text(stringResource(R.string.call_person, Emergency.NUMBER), color = Color.White) }
        OutlinedButton(onHide, Modifier.weight(1f).height(52.dp), border = OnRed) { Text(stringResource(R.string.hide), color = Color.White) }
    }
    Text(stringResource(R.string.sos_call_never_itself, Emergency.NUMBER), Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
}

/** One person in your running SOS: picture, name, a pill (icon and word) and the times it got somewhere. */
@Composable
private fun PersonTrail(r: SosTrail.Row) {
    val context = LocalContext.current
    val photo = rememberPhoto(Photos.of(context, r.person), People.get(context.prefs(), r.person).getLong("partnerPhoto", 0))
    val got = r.state == SosTrail.State.REACHED || r.state == SosTrail.State.OPENED
    Column(Modifier.fillMaxWidth().background(Recess, MaterialTheme.shapes.large).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Avatar(r.name, Color.White, 36.dp, photo)
            Text(r.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(
                Modifier.background(if (got) Color.White else Recess, CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    when (r.state) {
                        SosTrail.State.WAITING -> Icons.Filled.Refresh
                        SosTrail.State.SENT -> Icons.AutoMirrored.Filled.Send
                        else -> Icons.Filled.Check
                    },
                    null, Modifier.size(14.dp), tint = if (got) StatusAlarm else Color.White,
                )
                Text(stringResource(r.state.word), color = if (got) StatusAlarm else Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }
        }
        r.lines.forEach { l ->
            Row(Modifier.padding(start = 46.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (l.time > 0) clock(l.time) else "", Modifier.widthIn(min = 44.dp), style = MaterialTheme.typography.bodyMedium, softWrap = false)
                Text(l.text.str(), style = MaterialTheme.typography.bodyMedium, fontWeight = if (l.strong) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

private val OnRed = BorderStroke(1.dp, Color.White)

/** What the person put in their emergency card, for whoever is helping. */
@Composable
private fun EmergencyInfo(c: MedCard) {
    Column(Modifier.fillMaxWidth().background(Recess, MaterialTheme.shapes.medium).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.med_title), color = Color.White, fontWeight = FontWeight.SemiBold)
        listOf(R.string.med_blood to c.blood, R.string.med_allergies to c.allergies, R.string.med_conditions to c.conditions, R.string.med_meds to c.meds, R.string.med_notes to c.notes)
            .filter { it.second.isNotBlank() }.forEach { (k, v) -> Text(stringResource(R.string.med_line, stringResource(k), v), color = Color.White) }
        if (c.donor) Text(stringResource(R.string.med_donor_yes), color = Color.White)
    }
}

/** The time left, inside a ring that drains with it. Over 99 s it shows minutes:seconds. */
@Composable
internal fun CountdownRing(left: Long, total: Long, color: Color, diameter: Dp = 208.dp) {
    val frac by animateFloatAsState((left.toFloat() / total).coerceIn(0f, 1f), tween(250, easing = LinearEasing), label = "drain")
    val secs = ((left + 999) / 1000).coerceAtLeast(0)
    val label = if (secs > 99) String.format(Locale.ROOT, "%d:%02d", secs / 60, secs % 60) else "$secs"
    val left = pluralStringResource(R.plurals.sos_seconds_left, secs.toInt(), secs.toInt())
    val fit = diameter.value / 208f / LocalDensity.current.fontScale // the digits must stay inside the ring at any font size
    Box(
        Modifier.size(diameter).semantics {
            contentDescription = left
            liveRegion = LiveRegionMode.Polite
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = 10.dp.toPx()
            val box = Size(size.width - w, size.height - w)
            drawArc(color.copy(alpha = 0.25f), 0f, 360f, false, Offset(w / 2, w / 2), box, style = Stroke(w))
            drawArc(color, -90f, 360f * frac, false, Offset(w / 2, w / 2), box, style = Stroke(w, cap = StrokeCap.Round))
        }
        AnimatedContent(
            label,
            transitionSpec = {
                (slideInVertically(tween(220, easing = EaseOut)) { it / 3 } + fadeIn(tween(160))) togetherWith
                    (slideOutVertically(tween(160)) { -it / 3 } + fadeOut(tween(120)))
            },
            label = "seconds",
        ) { Text(it, color = color, fontSize = ((if (it.length > 3) 64f else 96f) * fit).sp, fontWeight = FontWeight.Bold, maxLines = 1) }
    }
}

/** A slow pulse: the SOS is still going out. Calm on purpose, nothing that flashes. */
@Composable
private fun Beacon(size: Dp) {
    val pulse = rememberInfiniteTransition(label = "beacon")
    val t by pulse.animateFloat(0f, 1f, infiniteRepeatable(tween(2400, easing = EaseOut)), label = "t")
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(size).graphicsLayer { scaleX = 0.4f + 0.6f * t; scaleY = 0.4f + 0.6f * t; alpha = 0.5f * (1 - t) }
                .border(3.dp, Color.White, CircleShape),
        )
        Box(Modifier.size(size / 4).background(Color.White, CircleShape))
    }
}

@Composable
internal fun Centered(background: Color, content: @Composable () -> Unit) {
    // Surface sets the matching text colour (light on dark in dark mode); a plain background left text black.
    val fg = if (background == StatusAlarm) Color.White else MaterialTheme.colorScheme.onBackground
    Surface(Modifier.fillMaxSize(), color = background, contentColor = fg) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) { content() }
    }
}

/** SOS settings and Practice SOS (the SOS tab in Settings). */
@Composable
fun SosSettings(prefs: SharedPreferences) {
    val context = LocalContext.current
    var countdown by remember { mutableIntStateOf(Sos.countdownMs(prefs).toInt() / 1000) }
    val shorter = stringResource(R.string.sos_countdown_shorter)
    val longer = stringResource(R.string.sos_countdown_longer)
    val step = { d: Int ->
        countdown = (countdown + d).coerceIn(5, 10)
        prefs.edit { putInt("sosCountdown", countdown) }
    }
    PageIntro(stringResource(R.string.sos_intro), link = false)
    SectionTitle(stringResource(R.string.sos_sec_countdown))
    Block {
        BlockRow(LineIcons.clock, stringResource(R.string.sos_countdown_setting), stringResource(R.string.sos_countdown_line))
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp), horizontalArrangement = Arrangement.End) {
            RoundStepper(stringResource(R.string.seconds_short, countdown), shorter, longer, { step(-1) }, { step(1) })
        }
    }
    SectionHeader(stringResource(R.string.sos_sec_start), listOf(stringResource(R.string.sos_shake_line), stringResource(R.string.sos_countdown_line)))
    Block {
        SettingBlockRow(prefs, "shake", true, LineIcons.vibrate, stringResource(R.string.shake_title), stringResource(R.string.sos_shake_line)) {
            SyncService.start(context, fromBackground = false) // starts or stops listening
        }
        AddTile(ShakeTile::class.java, stringResource(R.string.tile_shake), R.drawable.ic_shake, tonal = true)
    }
    SectionHeader(stringResource(R.string.sos_sec_calling), listOf(stringResource(R.string.call112_text, Emergency.NUMBER)))
    Block { Call112Setting(prefs) }
}

/** Settings > Alarms and alerts: what rings on this phone when something happens to someone else. */
@Composable
fun AlarmSettings(prefs: SharedPreferences) {
    val context = LocalContext.current
    SectionTitle(stringResource(R.string.alarms_someones_sos))
    Block {
        SettingBlockRow(prefs, "alarmLoud", true, LineIcons.bell, stringResource(R.string.alarms_loud), stringResource(R.string.alarms_loud_text))
        BlockDivider()
        AlarmVolume(prefs)
        BlockDivider()
        SettingBlockRow(prefs, "callBeep", true, LineIcons.phone, stringResource(R.string.alarms_call_beep), stringResource(R.string.alarms_call_beep_text))
    }
    Block {
        WorkModeRow(prefs)
        BlockDivider()
        SettingBlockRow(prefs, "workEndRing", true, LineIcons.speaker, stringResource(R.string.work_end_ring), stringResource(R.string.work_end_ring_line))
        Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) { AddTile(WorkTile::class.java, stringResource(R.string.tile_work), R.drawable.ic_work) }
    }
    SectionTitle(stringResource(R.string.alarms_other))
    Block {
        PinBlockRow( // duress-R: off needs the PIN
            prefs, "missedAlerts", true, LineIcons.calendar, stringResource(R.string.alarms_missed), stringResource(R.string.alarms_missed_text),
        ) { SyncService.start(context, fromBackground = false) }
        BlockDivider()
        SettingBlockRow(prefs, "partnerLoud", false, LineIcons.bell, stringResource(R.string.alarms_partner_loud), stringResource(R.string.alarms_partner_loud_text))
    }
}

/** Settings > Duress PIN: what the second PIN does, and the two choices about it. */
@Composable
fun DuressSettings(prefs: SharedPreferences) {
    val partner = People.who(prefs, "S").str()
    Hint(stringResource(R.string.duress_hint, partner))
    SetDuress(prefs)
    PinSetting( // duress-R: off needs the PIN
        prefs, "duressFast", false, stringResource(R.string.duress_fast),
        stringResource(R.string.duress_fast_text, partner),
    )
    Reveal(prefs)
}

/**
 * duress-R: brings back what the duress PIN only hid ([Covert.reveal]), after the real PIN. The duress PIN looks the
 * same (same "done"), changes nothing and starts a hidden SOS, like every other duress path.
 */
@Composable
private fun Reveal(prefs: SharedPreferences) {
    val context = LocalContext.current
    val ask = rememberPinGate(prefs)
    var done by remember { mutableStateOf(false) }
    Panel {
        Text(stringResource(R.string.duress_reveal), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.duress_reveal_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (done) StatusPill(stringResource(R.string.duress_revealed), Tone.OK)
        SecondaryButton(stringResource(R.string.duress_reveal), {
            ask { duress ->
                withContext(NonCancellable + Dispatchers.IO) {
                    if (duress) Sos.step(context) { p, o, n, c -> Sos.startHidden(p, o, n, c, row = null) } else Covert.reveal(prefs)
                    Watch.afterChange(context)
                }
                done = true
            }
        }, Modifier.fillMaxWidth())
    }
}

/**
 * Set or change the duress PIN, after the normal PIN (which counts toward the wrong-PIN wait). Looks the same
 * whether one is set or not, so the page never tells an onlooker. The duress PIN typed as "Your PIN" looks like a
 * save, changes nothing and starts a hidden SOS, like every other duress path.
 */
@Composable
private fun SetDuress(prefs: SharedPreferences) {
    val context = LocalContext.current
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var duress by remember { mutableStateOf("") }
    var duress2 by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Panel {
        Text(stringResource(R.string.duress_set), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.duress_set_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        listOf<Triple<String, String, (String) -> Unit>>(
            Triple(stringResource(R.string.duress_your_pin), pin) { pin = it }, Triple(stringResource(R.string.duress_new), duress) { duress = it }, Triple(stringResource(R.string.duress_repeat), duress2) { duress2 = it },
        ).forEach { (label, v, set) ->
            OutlinedTextField(
                v, { set(it.filter(Char::isDigit).take(8)); error = null; saved = false }, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
                visualTransformation = PinMask, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
        if (duress2.length >= duress.length && duress2.isNotEmpty() && duress2 != duress) Text(stringResource(R.string.duress_no_match), color = MaterialTheme.colorScheme.error)
        if (pin.isNotEmpty() && pin == duress) Text(stringResource(R.string.duress_same), color = MaterialTheme.colorScheme.error)
        if (saved) StatusPill(stringResource(R.string.duress_saved), Tone.OK)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        MainButton(stringResource(R.string.duress_save), {
            busy = true
            scope.launch {
                val r = withContext(Dispatchers.Default) {
                    when (PinLock.check(prefs, pin, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())) {
                        PinResult.LOCKED -> res.getString(R.string.duress_locked)
                        PinResult.NORMAL -> prefs.getString("pins", null)?.let(PinRecord::decode)?.withDuress(duress)?.let { rec ->
                            prefs.edit(commit = true) { putString("pins", rec.encode()) }
                            null
                        } ?: res.getString(R.string.duress_invalid)
                        PinResult.DURESS -> {
                            withContext(NonCancellable + Dispatchers.IO) {
                                Sos.step(context) { p, o, n, c -> Sos.startHidden(p, o, n, c, row = null) }
                                Watch.afterChange(context)
                            }
                            null
                        }
                        else -> res.getString(R.string.duress_not_your_pin)
                    }
                }
                busy = false
                pin = ""
                if (r == null) {
                    duress = ""
                    duress2 = ""
                    saved = true
                } else error = r
            }
        }, Modifier.fillMaxWidth(), enabled = !busy && Pins.isValid(pin) && Pins.isValid(duress) && duress == duress2 && duress != pin)
    }
}

/** A small heading inside a settings page. */
@Composable
internal fun Group(title: String) = Text(title, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)

/** One plain line at the top of a settings page saying what it's for. */
@Composable
internal fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** How loud someone's SOS rings, as a share of the phone's alarm volume. Letting go plays 3 seconds of it. */
@Composable
private fun AlarmVolume(prefs: SharedPreferences) {
    val context = LocalContext.current
    var v by remember { mutableFloatStateOf(prefs.getInt("alarmVolume", Siren.VOLUME).toFloat()) }
    val volume = stringResource(R.string.alarm_volume)
    BlockRow(
        LineIcons.speaker, stringResource(R.string.alarm_volume_value, v.toInt()), stringResource(R.string.alarm_volume_text),
        below = {
            Slider(
                value = v, onValueChange = { v = it }, valueRange = 10f..100f, steps = 8, colors = accentSliderColors(),
                onValueChangeFinished = {
                    prefs.edit { putInt("alarmVolume", v.toInt()) }
                    Siren.preview(context)
                },
                modifier = Modifier.semantics { contentDescription = volume },
            )
        },
    )
}

/** A button that asks Android to add one of our quick settings buttons (the panel you pull down from the top of the screen). */
@Composable
private fun AddTile(cls: Class<*>, label: String, icon: Int, tonal: Boolean = false) {
    val context = LocalContext.current
    val res = LocalResources.current
    var said by remember { mutableStateOf<String?>(null) }
    val inside = if (tonal) Modifier.padding(horizontal = 14.dp, vertical = 8.dp) else Modifier
    if (Build.VERSION.SDK_INT >= 33) {
        val add = {
            context.getSystemService(android.app.StatusBarManager::class.java).requestAddTileService(
                android.content.ComponentName(context, cls), label, android.graphics.drawable.Icon.createWithResource(context, icon), context.mainExecutor,
            ) { r ->
                said = when (r) {
                    android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> res.getString(R.string.tile_added)
                    android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> res.getString(R.string.tile_already)
                    android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> null
                    else -> res.getString(R.string.tile_failed, label)
                }
            }
        }
        if (tonal) TonalTileButton(stringResource(R.string.sos_qs_title), stringResource(R.string.sos_qs_line, label), add)
        else SecondaryButton(stringResource(R.string.tile_add, label), add, Modifier.fillMaxWidth())
    } else {
        Text(stringResource(R.string.tile_how, label), inside, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    said?.let { Text(it, inside, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable
internal fun Setting(prefs: SharedPreferences, key: String, default: Boolean, title: String, text: String, onChange: () -> Unit = {}) {
    var on by remember { mutableStateOf(prefs.getBoolean(key, default)) }
    SwitchRow(title, text, on) {
        on = it
        prefs.edit(commit = true) { putBoolean(key, it) }
        onChange()
    }
    Spacer(Modifier.height(4.dp))
}
