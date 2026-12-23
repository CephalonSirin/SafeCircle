package app.safecircle

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.service.quicksettings.TileService
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import kotlinx.coroutines.delay
import java.util.Locale

// ---- Rules (Android-free, unit-tested) ----

/**
 * What someone's people see during an SOS (M12). Own phone: prefs `med.blood`, `med.allergies`, `med.conditions`,
 * `med.meds`, `med.notes`, `med.donor`; `medShare` (on) is the switch. Free text is kept to [Medical.MAX_BYTES] UTF-8 bytes each.
 */
data class MedCard(
    val blood: String = "", val allergies: String = "", val conditions: String = "", val meds: String = "", val notes: String = "",
    val donor: Boolean = false,
) {
    fun isEmpty() = blood.isEmpty() && allergies.isBlank() && conditions.isBlank() && meds.isBlank() && notes.isBlank() && !donor

    /**
     * "g=O+ a=<b64> c=<b64> m=<b64> n=<b64> o=1", empty ones left out. Free text is base64url of its UTF-8, because a
     * sealed body may only hold [A-Za-z0-9.,:;=+/_-] words. Rides in a sealed "I" message, internet only.
     */
    fun encode() = buildList {
        if (blood.isNotEmpty()) add("g=$blood")
        listOf("a" to allergies, "c" to conditions, "m" to meds, "n" to notes).forEach { (k, v) ->
            Medical.cut(v).takeIf { it.isNotEmpty() }?.let { add("$k=${b64(it.toByteArray())}") }
        }
        if (donor) add("o=1")
    }.joinToString(" ")

    companion object {
        /** null if malformed: anything unknown, too long, or not text. */
        fun decode(body: String): MedCard? {
            val f = fields(body) ?: return null
            if (f.keys.any { it !in setOf("g", "a", "c", "m", "n", "o") }) return null
            val blood = f["g"] ?: ""
            if (blood.isNotEmpty() && !Medical.validBlood(blood)) return null
            fun text(k: String): String? {
                val v = f[k] ?: return ""
                val bytes = runCatching { b64d(v) }.getOrNull()?.takeIf { it.size <= Medical.MAX_BYTES } ?: return null
                return String(bytes, Charsets.UTF_8).let { s -> if (s.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) null else s }
            }
            return MedCard(blood, text("a") ?: return null, text("c") ?: return null, text("m") ?: return null, text("n") ?: return null, f["o"] == "1")
        }
    }
}

object Medical {
    val BLOOD = listOf("A+", "A-", "B+", "B-", "AB+", "AB-", "O+", "O-")
    const val MAX_BYTES = 60
    const val PLAIN = 512 // sealed size of the card (type I): never an SMS, so it can be roomy. The rules in SPEC.md check its length.

    fun validBlood(s: String) = s in BLOOD

    /** At most [max] UTF-8 bytes, whole characters only, no control characters. [trim]: false while someone is still typing. */
    fun cut(s: String, max: Int = MAX_BYTES, trim: Boolean = true): String {
        val clean = s.filter { Character.getType(it) != Character.FORMAT.toInt() } // invisible direction marks could fake what's shown
            .map { if (it.isISOControl()) ' ' else it }.joinToString("").let { if (trim) it.trim() else it }
        val out = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < clean.length) {
            val cp = clean.codePointAt(i)
            val n = String(Character.toChars(cp)).toByteArray().size
            if (bytes + n > max) break
            out.appendCodePoint(cp)
            bytes += n
            i += Character.charCount(cp)
        }
        return if (trim) out.toString().trim() else out.toString()
    }

    fun load(p: SharedPreferences) = MedCard(
        p.getString("med.blood", "")!!.takeIf(::validBlood) ?: "", p.getString("med.allergies", "")!!, p.getString("med.conditions", "")!!,
        p.getString("med.meds", "")!!, p.getString("med.notes", "")!!, p.getBoolean("med.donor", false),
    )

    fun save(p: SharedPreferences, c: MedCard) = p.edit {
        putString("med.blood", c.blood)
        putString("med.allergies", cut(c.allergies, trim = false))
        putString("med.conditions", cut(c.conditions, trim = false))
        putString("med.meds", cut(c.meds, trim = false))
        putString("med.notes", cut(c.notes, trim = false))
        putBoolean("med.donor", c.donor)
    }

    private fun shared(p: SharedPreferences) = p.getBoolean("medShare", true)

    /** The one thing that rides in the SOS text itself (it works without internet): the blood group. */
    fun short(p: SharedPreferences): String? = if (shared(p)) load(p).blood.takeIf { it.isNotEmpty() } else null

    /** The whole card, for the internet; null if switched off or empty. */
    fun body(p: SharedPreferences): String? = if (shared(p)) load(p).takeUnless { it.isEmpty() }?.encode() else null

    /**
     * Who has the card in their room right now: whoever gets this phone's SOS, while an SOS is running (shown or
     * hidden after a duress PIN: their SOS is still on, and a hidden one must look the same to them as a shown one).
     */
    fun recipients(p: SharedPreferences): List<PersonPrefs> =
        if (!Sos.active(p) || body(p) == null) emptyList() else People.confirmed(p).filter { People.gets(it, "S") }

    /**
     * A genuine, current card from [m] (already opened with their key), else null. [last]: the time of the newest card
     * taken from them, so an older one put back in their box can't come back on the SOS screen.
     */
    fun accept(m: Message?, nowS: Long, last: Long = 0): MedCard? =
        if (m == null || m.type != 'I' || !Messages.inWindow(m.time, nowS) || m.time < last) null else MedCard.decode(m.body)

    /** Puts the card where [recipients] can read it, and takes it out of everyone else's room (SOS over, switch off). */
    fun publish(context: Context) {
        val p = context.prefs()
        val to = recipients(p).map { it.id }.toSet()
        RelayLink.sendMedical(to, if (to.isEmpty()) "" else body(p) ?: "")
    }
}

object Emergency {
    const val NUMBER = "112"

    /** Turn-by-turn from wherever the helper is. A web link, so the Maps app takes it if it's there and a browser otherwise. */
    fun directions(lat: Double, lon: Double) =
        String.format(Locale.ROOT, "https://www.google.com/maps/dir/?api=1&destination=%.5f,%.5f&travelmode=driving", lat, lon)

    enum class Call { DIAL, CALL }

    /** Straight to ringing only if the user switched it on AND Android's phone permission is still there; otherwise the dialler with 112 filled in. */
    fun callAction(direct: Boolean, granted: Boolean) = if (direct && granted) Call.CALL else Call.DIAL
}

object InCall {
    /** An SOS that rings (not a quiet re-post) arrived while a call is on and the user hasn't switched the beep off. */
    fun beepNow(loud: Boolean, inCall: Boolean, on: Boolean) = loud && inCall && on
}

object FakeCall {
    val DELAYS = listOf(0, 10, 60, 300) // seconds
    const val MAX_NAME = 24
    const val RING_MS = 45_000L // a real call stops ringing about then too

    fun clean(name: String?) = Medical.cut(name ?: "", MAX_NAME)

    /** Who seems to be calling: the name typed in Settings, else "Mum" in this phone's language. */
    fun name(c: Context) = clean(c.prefs().getString("fakeName", null)).ifEmpty { c.getString(R.string.fake_default_name) }
    fun delayS(p: SharedPreferences) = p.getInt("fakeDelay", 10).takeIf { it in DELAYS } ?: 10
    fun label(s: Int) = when { s == 0 -> txt(R.string.now); s < 60 -> txt(R.string.seconds_short, s); else -> txt(R.string.minutes_short, s / 60) }
}

// ---- Android glue ----

/** The beep and buzz for an SOS that arrives during a call: Android mutes alarm sounds then, but the earpiece stream isn't muted. */
object InCallAlert {
    private const val BEEPS = 3
    private const val GAP_MS = 1600L

    /** Three guard tones on the voice-call stream (only the person on the call hears them) and a strong buzz. */
    fun play(context: Context) {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 100)
            val h = Handler(Looper.getMainLooper())
            repeat(BEEPS) { i -> h.postDelayed({ tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 800) }, i * GAP_MS) }
            h.postDelayed({ tone.release() }, BEEPS * GAP_MS + 1000)
        }
        // ponytail: USAGE_ALARM may still be muted during a call on some phones; check on a real call, then try USAGE_COMMUNICATION_REQUEST.
        runCatching {
            vibrator(context).vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 600, 300, 600, 300, 600), -1),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
            )
        }
    }
}

internal fun vibrator(context: Context): Vibrator =
    if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java).defaultVibrator
    else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)

/** A pretend incoming call: this phone rings, and the user can step away "to take it". Nothing is sent to anyone. */
object FakeCallLink {
    private const val CHANNEL = "fake_call"
    private const val ID = 40
    const val ACTION = "app.safecircle.FAKE_CALL"

    private fun screen(context: Context) = Intent(context, FakeCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Rings after [delayS] seconds: straight away from the app, or by an exact alarm and a full-screen notification. */
    fun start(context: Context, delayS: Int) {
        if (delayS <= 0) {
            runCatching { context.startActivity(screen(context)) }
            return
        }
        val at = System.currentTimeMillis() + delayS * 1000L
        context.prefs().edit(commit = true) { putLong("fakeCallAt", at) }
        context.alarmAt(at, alarm(context))
    }

    fun cancel(context: Context) {
        context.prefs().edit(commit = true) { remove("fakeCallAt") }
        context.getSystemService(android.app.AlarmManager::class.java).cancel(alarm(context))
    }

    private fun alarm(context: Context) = PendingIntent.getBroadcast(
        context, 40, Intent(context, FakeCallReceiver::class.java).setAction(ACTION), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The alarm went off: a high-priority "incoming call" notification that opens the call screen over the lock screen. */
    @SuppressLint("MissingPermission")
    fun ring(context: Context) {
        context.prefs().edit(commit = true) { remove("fakeCallAt") }
        val nm = NotificationManagerCompat.from(context)
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH).setName(context.getString(R.string.fake_call))
                .setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                )
                .setVibrationEnabled(true).setVibrationPattern(longArrayOf(0, 1000, 1000, 1000)).build(),
        )
        val open = PendingIntent.getActivity(context, 41, screen(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(FakeCall.name(context))
            .setContentText(context.getString(R.string.fake_incoming))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setTimeoutAfter(FakeCall.RING_MS)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .build()
        n.flags = n.flags or android.app.Notification.FLAG_INSISTENT
        runCatching { nm.notify(ID, n) }
    }

    fun stopRinging(context: Context) = NotificationManagerCompat.from(context).cancel(ID)
}

class FakeCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == FakeCallLink.ACTION) FakeCallLink.ring(context)
    }
}

/** Quick-settings tile: starts a fake call after the delay chosen in Settings > Fake call. */
class FakeCallTile : TileService() {
    override fun onClick() {
        val s = FakeCall.delayS(prefs())
        if (s > 0) return FakeCallLink.start(this, s)
        openAndCollapse(Intent(this, FakeCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), 42)
    }
}

// Samsung One UI's own call screen, on purpose the same in every theme and in light and dark. Only this look for now;
// other phones (Google Phone, Oppo/Realme/OnePlus, Vivo) and a "Looks like" picker come later (SPEC M18).
private val CallTop = Color(0xFF2E4A5C)
private val CallMid = Color(0xFF142430)
private val CallBottom = Color(0xFF0C151C)
private val CallAvatar = Color(0xFF6D8FA3)
private val CallGreen = Color(0xFF34A853)
private val CallRed = Color(0xFFE5484D) // the phone's own decline red: the one red here that isn't an SOS, on purpose

/** The pretend call: rings (ringtone and buzz) for up to 45 s, Answer shows a call timer, Decline and End close it. */
class FakeCallActivity : ComponentActivity() {
    private var ringtone: Ringtone? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // Light status bar icons on the dark call screen in every theme, like the real one.
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        FakeCallLink.stopRinging(this) // the notification's own ring stops; this screen rings now
        val name = FakeCall.name(this)
        startRinging()
        setContent { SafeCircleTheme { CallScreen(name, onAnswer = ::stopRinging, onEnd = ::finish) } }
    }

    private fun startRinging() {
        ringtone = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))?.apply {
            audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            if (Build.VERSION.SDK_INT >= 28) isLooping = true
            play()
        }
        runCatching {
            vibrator(this).vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 1000, 1000), 0),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build(),
            )
        }
    }

    private fun stopRinging() {
        ringtone?.stop()
        ringtone = null
        runCatching { vibrator(this).cancel() }
    }

    override fun onDestroy() {
        stopRinging()
        super.onDestroy()
    }
}

@Composable
private fun CallScreen(name: String, onAnswer: () -> Unit, onEnd: () -> Unit) {
    var answeredAt by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    BackHandler(onBack = onEnd)
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            now = System.currentTimeMillis()
        }
    }
    // Nobody answered: a real call stops ringing after a while.
    LaunchedEffect(Unit) {
        delay(FakeCall.RING_MS)
        if (answeredAt == 0L) onEnd()
    }
    val ringing = answeredAt == 0L
    androidx.compose.material3.ProvideTextStyle(androidx.compose.ui.text.TextStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Default, fontWeight = androidx.compose.ui.text.font.FontWeight.Normal)) {
    Column(
        Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(CallTop, CallMid, CallBottom))).safeDrawingPadding()
            .padding(horizontal = 28.dp).padding(top = if (ringing) 96.dp else 72.dp, bottom = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val big = if (ringing) 96.dp else 72.dp
        Box(Modifier.size(big).background(CallAvatar, CircleShape), contentAlignment = Alignment.Center) {
            Text(name.take(1).uppercase(), color = Color.White, fontSize = if (ringing) 42.sp else 32.sp)
        }
        Text(name, Modifier.padding(top = 20.dp), color = Color.White, fontSize = if (ringing) 34.sp else 30.sp, textAlign = TextAlign.Center)
        Text(
            if (ringing) stringResource(R.string.fake_mobile) else String.format(Locale.ROOT, "%02d:%02d", ((now - answeredAt) / 60_000).coerceAtLeast(0), ((now - answeredAt) / 1000 % 60).coerceAtLeast(0)),
            Modifier.padding(top = 6.dp), color = Color.White.copy(alpha = 0.75f), fontSize = 16.sp,
        )
        Box(Modifier.weight(1f))
        if (ringing) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                SwipeCall(stringResource(R.string.fake_answer), CallGreen, 0f) {
                    answeredAt = System.currentTimeMillis()
                    now = answeredAt
                    onAnswer()
                }
                SwipeCall(stringResource(R.string.fake_decline), CallRed, 135f, onEnd)
            }
            Surface(onClick = onEnd, Modifier.padding(top = 28.dp), shape = CircleShape, color = Color.White.copy(alpha = 0.16f), contentColor = Color.White) {
                Text(stringResource(R.string.fake_send_message), Modifier.padding(horizontal = 20.dp, vertical = 10.dp), fontSize = 14.sp)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(26.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    CallToggle(stringResource(R.string.fake_record), LineIcons.record)
                    CallToggle(stringResource(R.string.fake_video), LineIcons.video)
                    CallToggle(stringResource(R.string.fake_bluetooth), LineIcons.bluetooth)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    CallToggle(stringResource(R.string.fake_speaker), LineIcons.speaker)
                    CallToggle(stringResource(R.string.fake_mute), LineIcons.mute)
                    CallToggle(stringResource(R.string.fake_keypad), LineIcons.keypad)
                }
            }
            Box(
                Modifier.padding(top = 40.dp).size(72.dp).clip(CircleShape).background(CallRed).clickable(role = Role.Button, onClickLabel = stringResource(R.string.fake_end), onClick = onEnd),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.Call, stringResource(R.string.fake_end), Modifier.size(30.dp).rotate(135f), tint = Color.White) }
        }
    }
    }
}

/** One UI's round call button: drag it away (any way) to act, like the real one; a tap works too (TalkBack). */
@Composable
private fun SwipeCall(label: String, color: Color, rotate: Float, onDone: () -> Unit) {
    // Follows the finger as plain state (read at once on release); springs back when let go too early.
    var drag by remember { mutableStateOf(Offset.Zero) }
    var held by remember { mutableStateOf(false) }
    val off by animateOffsetAsState(if (held) drag else Offset.Zero, if (held) snap() else spring(), label = "swipe")
    val limit = with(LocalDensity.current) { 100.dp.toPx() }
    Box(
        Modifier.offset { IntOffset(off.x.roundToInt(), off.y.roundToInt()) }.size(72.dp).clip(CircleShape).background(color)
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { held = true; drag = Offset.Zero },
                    onDragEnd = {
                        held = false
                        if (drag.getDistance() > limit) onDone()
                    },
                    onDragCancel = { held = false },
                ) { change, d ->
                    change.consume()
                    drag += d
                }
            }
            .clickable(role = Role.Button, onClickLabel = label, onClick = onDone),
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.Filled.Call, label, Modifier.size(30.dp).rotate(rotate), tint = Color.White) }
}

@Composable
private fun CallToggle(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    var on by remember { mutableStateOf(false) }
    Column(
        Modifier.clip(MaterialTheme.shapes.medium).toggleable(on, role = Role.Switch) { on = it }.padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(56.dp).clip(CircleShape).background(if (on) Color.White else Color.White.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, Modifier.size(24.dp), tint = if (on) CallMid else Color.White) }
        Text(label, fontSize = 13.sp, color = Color.White.copy(alpha = 0.85f))
    }
}

// ---- Settings screens ----

/** Settings > Emergency info: what your people see during an SOS. Nothing is sent until you start one. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MedicalSettings(prefs: SharedPreferences) {
    var card by remember { mutableStateOf(Medical.load(prefs)) }
    val change = { c: MedCard ->
        card = c
        Medical.save(prefs, c)
    }
    var editing by remember { mutableStateOf<Int?>(null) } // which detail's text box is open
    val fields = listOf(
        MedField(R.string.med_allergies, R.string.med_hint_allergies, LineIcons.leaf, card.allergies) { c, v -> c.copy(allergies = v) },
        MedField(R.string.med_conditions, R.string.med_hint_conditions, LineIcons.health, card.conditions) { c, v -> c.copy(conditions = v) },
        MedField(R.string.med_meds, R.string.med_hint_meds, LineIcons.pill, card.meds) { c, v -> c.copy(meds = v) },
        MedField(R.string.med_notes, R.string.med_hint_notes, LineIcons.doc, card.notes) { c, v -> c.copy(notes = v) },
    )
    PageIntro(stringResource(R.string.med_intro), how = listOf(stringResource(R.string.med_page_text, People.who(prefs, "S").str()), stringResource(R.string.med_share_text)))
    Block { PinBlockRow(prefs, "medShare", true, LineIcons.share, stringResource(R.string.med_share), stringResource(R.string.med_share_line)) }
    SectionTitle(stringResource(R.string.med_blood))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(card.blood.isEmpty(), { change(card.copy(blood = "")) }, { Text(stringResource(R.string.med_not_set)) })
        Medical.BLOOD.forEach { b -> FilterChip(card.blood == b, { change(card.copy(blood = b)) }, { Text(b) }) }
    }
    SectionTitle(stringResource(R.string.med_sec_details))
    Block {
        fields.forEachIndexed { i, f ->
            if (i > 0) BlockDivider()
            BlockRow(
                f.icon, stringResource(f.label), f.value.ifEmpty { stringResource(f.hint) }, onClick = { editing = i },
                lineColor = if (f.value.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                trailing = { Chevron() },
            )
        }
    }
    Block { SettingBlockRow(prefs, "med.donor", false, LineIcons.heart, stringResource(R.string.med_donor), stringResource(R.string.med_donor_text)) { card = Medical.load(prefs) } }
    editing?.let { i ->
        MedEditDialog(stringResource(fields[i].label), fields[i].value, onClose = { editing = null }) { change(fields[i].set(card, it)) }
    }
}

private class MedField(val label: Int, val hint: Int, val icon: androidx.compose.ui.graphics.vector.ImageVector, val value: String, val set: (MedCard, String) -> MedCard)

/** Tapping a medical detail opens its text box; the limit is enforced quietly while typing. */
@Composable
private fun MedEditDialog(label: String, value: String, onClose: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(value) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onClose, title = { Text(label) },
        text = { OutlinedTextField(text, { text = Medical.cut(it, trim = false) }, Modifier.fillMaxWidth(), singleLine = true) },
        confirmButton = { TextButton({ onSave(text); onClose() }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Settings > Fake call: a pretend incoming call, to step away from a situation. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FakeCallSettings(prefs: SharedPreferences) {
    val context = LocalContext.current
    val fallback = stringResource(R.string.fake_default_name)
    var name by remember { mutableStateOf(prefs.getString("fakeName", null) ?: fallback) }
    var secs by remember { mutableIntStateOf(FakeCall.delayS(prefs)) }
    val pending = { prefs.getLong("fakeCallAt", 0).takeIf { it > System.currentTimeMillis() } ?: 0L } // a time that passed (a reboot ate the alarm) is nothing
    var at by remember { mutableLongStateOf(pending()) }
    LaunchedEffect(at) { // the pretend call rings by itself: stop showing "rings at" once it has
        while (at > 0) {
            delay(1000)
            at = pending()
        }
    }
    PageIntro(stringResource(R.string.fake_intro), how = listOf(stringResource(R.string.fake_page_text), stringResource(R.string.fake_on_home_text)))
    Block {
        BlockRow(LineIcons.phone, stringResource(R.string.fake_who), stringResource(R.string.fake_who_line))
        OutlinedTextField(
            name, { name = Medical.cut(it, FakeCall.MAX_NAME, trim = false); prefs.edit { putString("fakeName", name) } },
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp), singleLine = true,
        )
    }
    Block {
        BlockRow(LineIcons.clock, stringResource(R.string.fake_when_title), stringResource(R.string.fake_when_line))
        FlowRow(Modifier.padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FakeCall.DELAYS.forEach { s ->
                FilterChip(secs == s, { secs = s; prefs.edit { putInt("fakeDelay", s) } }, { Text(if (s == 0) stringResource(R.string.now) else stringResource(R.string.fake_in_delay, FakeCall.label(s).str())) })
            }
        }
        MainButton(if (secs == 0) stringResource(R.string.fake_call_now) else stringResource(R.string.fake_call_in, FakeCall.label(secs).str()), {
            FakeCallLink.start(context, secs)
            at = pending()
        }, Modifier.fillMaxWidth().padding(14.dp))
        if (at > 0) {
            Text(stringResource(R.string.fake_rings_at, clock(at)), Modifier.padding(horizontal = 14.dp), style = MaterialTheme.typography.bodyLarge)
            TextButton(onClick = { FakeCallLink.cancel(context); at = 0 }, Modifier.padding(horizontal = 6.dp)) { Text(stringResource(R.string.fake_cancel)) }
        }
    }
    Block { SettingBlockRow(prefs, "fakeOnHome", true, LineIcons.home, stringResource(R.string.fake_on_home), stringResource(R.string.fake_home_line)) }
}

/** "Call 112 directly" (SOS settings): asks for the phone permission only now, and stays off if it is refused. */
@Composable
fun Call112Setting(prefs: SharedPreferences) {
    val context = LocalContext.current
    var direct by remember { mutableStateOf(prefs.getBoolean("call112Direct", false) && SyncService.has(context, Manifest.permission.CALL_PHONE)) }
    val set = { on: Boolean ->
        direct = on
        prefs.edit(commit = true) { putBoolean("call112Direct", on) }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> set(granted) }
    BlockRow(
        LineIcons.phone, stringResource(R.string.call112_title, Emergency.NUMBER), stringResource(R.string.sos_call_line, Emergency.NUMBER),
        trailing = {
            AccentSwitch(direct, { on -> if (!on || SyncService.has(context, Manifest.permission.CALL_PHONE)) set(on) else ask.launch(Manifest.permission.CALL_PHONE) })
        },
    )
}

/** Dials 112 as the user chose in settings; a refused or revoked permission falls back to the dialler. */
fun callEmergency(activity: SosActivity) {
    val direct = activity.prefs().getBoolean("call112Direct", false)
    val granted = SyncService.has(activity, Manifest.permission.CALL_PHONE)
    val tel = Uri.parse("tel:${Emergency.NUMBER}")
    if (Emergency.callAction(direct, granted) == Emergency.Call.CALL) {
        if (runCatching { activity.startActivity(Intent(Intent.ACTION_CALL, tel)) }.isSuccess) return
    }
    activity.unlockThen(Intent(Intent.ACTION_DIAL, tel))
}
