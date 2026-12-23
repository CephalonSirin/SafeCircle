package app.safecircle

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.IconButton
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.delay
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The person page's way in (M23a): "Live audio" and where it stands with them. */
@Composable
fun LiveAudioRow(p: PersonPrefs, open: () -> Unit) {
    val name = People.name(p)
    BlockRow(
        LineIcons.live, stringResource(R.string.audio_title),
        when (LiveAudio.state(p)) {
            LiveAudio.State.ON -> stringResource(R.string.audio_row_on)
            LiveAudio.State.WAITING -> stringResource(R.string.audio_row_waiting, name)
            LiveAudio.State.OFF -> stringResource(if (LiveAudio.theirs(p)) R.string.audio_row_asked else R.string.audio_row_off, name)
        },
        onClick = open, trailing = { Chevron() },
    )
}

/** Screen 1: the opt-in for one person. The switch is only ever mine: it never looks on because theirs is. */
@Composable
fun LiveAudioPage(p: PersonPrefs, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val name = People.name(p)
    val tick = rememberPrefsTick(p)
    var resumed by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { // back from the microphone or overlay settings
        resumed++
        onPauseOrDispose { }
    }
    val mine = remember(tick) { LiveAudio.looksOn(p) }
    val theirs = remember(tick) { LiveAudio.theirs(p) }
    val mic = remember(tick, resumed) { SyncService.has(context, Manifest.permission.RECORD_AUDIO) }
    val overlay = remember(tick, resumed) { Settings.canDrawOverlays(context) }
    val vMine = remember(tick) { LiveAudio.videoLooksOn(p) } // m23b-V
    val vTheirs = remember(tick) { LiveAudio.videoTheirs(p) }
    val cam = remember(tick, resumed) { SyncService.has(context, Manifest.permission.CAMERA) }
    var pin by remember { mutableStateOf<Char?>(null) } // 'a' audio, 'v' video
    val set = { on: Boolean ->
        scope.launch { withContext(NonCancellable + Dispatchers.IO) { Sos.step(context) { _, o, n, _ -> LiveAudio.set(p, o, on, n) } } }
        Unit
    }
    val setVideo = { on: Boolean ->
        scope.launch { withContext(NonCancellable + Dispatchers.IO) { Sos.step(context) { _, o, n, _ -> LiveAudio.setVideo(p, o, on, n) } } }
        Unit
    }
    // Off during my SOS: behind the PIN ([LiveAudio.off], [LiveAudio.offVideo]). A hidden (duress) SOS looks like none, so no PIN, but the same duress off.
    val off = { what: Char, duress: Boolean ->
        scope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                Sos.step(context) { _, o, n, _ -> if (what == 'v') LiveAudio.offVideo(p, o, duress, n) else LiveAudio.off(p, o, duress, n) }
            }
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) set(true) }
    val askCam = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) setVideo(true) }
    pin?.let { what ->
        return PinEntry(
            People.main(p), onBack = { pin = null }, red = false,
            title = stringResource(if (what == 'v') R.string.video_pin_off else R.string.audio_pin_off, name),
        ) { duress ->
            off(what, duress).join()
            pin = null
        }
    }
    androidx.activity.compose.BackHandler(onBack = back)
    Page(stringResource(R.string.audio_title), back) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            PageIntro(stringResource(R.string.av_intro, name), how = listOf(stringResource(R.string.av_note)))
            val ink = MaterialTheme.colorScheme.onSurface
            Block {
                Row(Modifier.fillMaxWidth().padding(vertical = 14.dp, horizontal = 8.dp)) {
                    Fact(Icons.Filled.Lock, stringResource(R.string.audio_fact_encrypted), ink, Modifier.weight(1f))
                    Fact(LineIcons.record, stringResource(R.string.audio_fact_not_recorded), ink, Modifier.weight(1f))
                    Fact(Icons.Filled.Check, stringResource(R.string.audio_fact_choice), ink, Modifier.weight(1f))
                }
            }
            Block {
                BlockRow(
                    LineIcons.mute, stringResource(R.string.av_listen, name), stringResource(R.string.av_audio_line),
                    trailing = {
                        AccentSwitch(mine, { on ->
                            val main = People.main(p)
                            when {
                                on && !mic -> ask.launch(Manifest.permission.RECORD_AUDIO)
                                on || !Sos.active(main) -> set(on)
                                Sos.shown(main) -> pin = 'a'
                                else -> off('a', true)
                            }
                        })
                    },
                )
                Box(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) { Agreement(mine, theirs, name) }
                if (mine && !mic) {
                    Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.audio_mic_needed, name), color = StatusWarn, style = MaterialTheme.typography.bodySmall)
                        SecondaryButton(stringResource(R.string.audio_mic_allow), { ask.launch(Manifest.permission.RECORD_AUDIO) }, Modifier.fillMaxWidth())
                    }
                }
            }
            // m23b-V: video, a separate switch, only usable while audio is on; the same PIN rule to turn it off.
            Block {
                BlockRow(
                    LineIcons.video, stringResource(R.string.av_see, name),
                    if (mine) stringResource(R.string.video_switch_caption, name) else stringResource(R.string.video_needs_audio),
                    trailing = {
                        AccentSwitch(vMine, { on ->
                            val main = People.main(p)
                            when {
                                on && !cam -> askCam.launch(Manifest.permission.CAMERA)
                                on || !Sos.active(main) -> setVideo(on)
                                Sos.shown(main) -> pin = 'v'
                                else -> off('v', true)
                            }
                        }, enabled = mine)
                    },
                )
                Box(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) { Agreement(vMine, vTheirs, name) }
                if (vMine && !cam) {
                    Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.video_cam_needed, name), color = StatusWarn, style = MaterialTheme.typography.bodySmall)
                        SecondaryButton(stringResource(R.string.video_cam_allow), { askCam.launch(Manifest.permission.CAMERA) }, Modifier.fillMaxWidth())
                    }
                }
            }
            if (mine && !overlay) {
                Block {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.audio_bg), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold))
                        Text(stringResource(R.string.audio_bg_text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SecondaryButton(stringResource(R.string.audio_bg_allow), {
                            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName))) }
                        }, Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

/** "You: On" and "Name: On", side by side, with the rule under them. On is green only when that person really agreed. */
@Composable
private fun Agreement(mine: Boolean, theirs: Boolean, name: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val you = stringResource(R.string.you)
            if (mine) StatusPill(stringResource(R.string.av_pill_on, you), Tone.OK) else QuietPill(stringResource(R.string.av_pill_off, you))
            if (theirs) StatusPill(stringResource(R.string.av_pill_on, name), Tone.OK) else QuietPill(stringResource(R.string.av_pill_off, name))
        }
        Text(stringResource(R.string.av_both), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Fact(icon: ImageVector, text: String, ink: Color, modifier: Modifier) =
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, null, Modifier.size(20.dp), tint = ink)
        Text(text, color = ink, style = MaterialTheme.typography.labelMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }

/** Mic in a slowly pulsing ring (still when [pulse] is off). White, for the red SOS screens. */
@Composable
private fun MicRing(pulse: Boolean, size: Dp = 52.dp) {
    val t = rememberInfiniteTransition(label = "mic")
    val s by t.animateFloat(1f, 1.3f, infiniteRepeatable(tween(1200), RepeatMode.Restart), label = "ring")
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        if (pulse) Box(Modifier.size(size).scale(s).alpha((1.3f - s) / 0.3f * 0.5f).background(Color.White, CircleShape))
        Box(Modifier.size(size).background(Color.White, CircleShape), contentAlignment = Alignment.Center) {
            Icon(LineIcons.mute, null, Modifier.size(size / 2), tint = StatusAlarm)
        }
    }
}

/** Five small bars that follow the sound level (0..1). */
@Composable
private fun LevelBars(level: Float) {
    val l by animateFloatAsState(level, tween(250), label = "level")
    Row(Modifier.height(20.dp), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom) {
        listOf(0.35f, 0.7f, 1f, 0.6f, 0.4f).forEach { w ->
            Box(Modifier.width(4.dp).height((4 + 16 * (l * w * 2.5f).coerceIn(0f, 1f)).dp).background(Color.White, CircleShape))
        }
    }
}

/** "Encrypted | Not recording", under a divider. */
@Composable
private fun Promise() {
    HorizontalDivider(color = Color.White.copy(alpha = 0.3f))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Filled.Lock, null, Modifier.size(16.dp))
            Text(stringResource(R.string.audio_encrypted), style = MaterialTheme.typography.labelLarge)
        }
        Box(Modifier.width(1.dp).height(16.dp).background(Color.White.copy(alpha = 0.3f)))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(LineIcons.record, null, Modifier.size(16.dp))
            Text(stringResource(R.string.audio_not_recording), style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** Screen 2: on your SOS screen while the microphone may be heard. [listening] = people connected now. */
@Composable
fun SenderCard(listening: Int, level: Float, seeing: String? = null) {
    Column(Modifier.fillMaxWidth().background(Recess, MaterialTheme.shapes.large).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            MicRing(pulse = listening > 0)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(if (seeing != null) R.string.video_see_you else R.string.audio_hear_you), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).background(Color.White.copy(alpha = if (listening > 0) 1f else 0.5f), CircleShape))
                    Text(
                        if (listening > 0) pluralStringResource(R.plurals.audio_listening, listening, listening) else stringResource(R.string.audio_waiting_people),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (seeing != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) { // m23b-V
                    Icon(LineIcons.video, null, Modifier.size(16.dp))
                    Text(stringResource(R.string.video_camera_on, seeing), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (listening > 0) LevelBars(level)
        }
        Promise()
    }
}

/** [SenderCard] while the microphone service runs, also after a duress PIN (the one allowed difference). */
@Composable
fun LiveSenderCard() {
    val on by Talk.on.collectAsState()
    val n by Talk.listening.collectAsState()
    val level by Talk.level.collectAsState()
    val seeing by Talk.seeing.collectAsState()
    if (on) SenderCard(n, level, seeing.takeIf { it.isNotEmpty() }?.let { People.join(it).str() })
}

/** Screen 3: listening to [name]'s SOS. Pure, so the Testing page can show every state. */
@Composable
fun ListenerCard(
    name: String, phase: Listen.Phase, level: Float, speaker: Boolean, onSpeaker: (Boolean) -> Unit,
    onStop: () -> Unit, onRetry: () -> Unit, video: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().background(Recess, MaterialTheme.shapes.large).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (phase) {
            Listen.Phase.CONNECTING -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                CircularProgressIndicator(Modifier.size(28.dp), color = Color.White, strokeWidth = 3.dp)
                Text(stringResource(R.string.audio_connecting, name), style = MaterialTheme.typography.bodyLarge)
            }
            Listen.Phase.FAILED, Listen.Phase.OFF -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    MicRing(pulse = false, size = 40.dp)
                    Text(
                        stringResource(if (phase == Listen.Phase.FAILED) R.string.audio_failed else R.string.audio_stopped, name),
                        Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
                    )
                }
                Surface(onClick = onRetry, shape = CircleShape, color = Color.White, contentColor = StatusAlarm, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(stringResource(if (phase == Listen.Phase.FAILED) R.string.audio_retry else R.string.audio_listen), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Listen.Phase.LIVE -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    MicRing(pulse = true)
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(10.dp).background(Color.White, CircleShape))
                        Text(stringResource(R.string.audio_from, name), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                    LevelBars(level)
                }
                video?.invoke() // m23b-V
                Promise()
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(LineIcons.speaker, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.audio_speaker), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Switch(speaker, onSpeaker, colors = SwitchDefaults.colors(checkedThumbColor = StatusAlarm, checkedTrackColor = Color.White))
                }
                TextButton(onStop, Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.audio_stop), color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                Text(stringResource(if (video != null) R.string.video_stop_caption else R.string.audio_stop_caption), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * On [p]'s SOS screen, only when both of you agreed: starts listening when the screen opens (a visible screen, as
 * Android requires), until you stop it, their SOS ends or either of you says no.
 */
@Composable
fun LiveListenCard(p: PersonPrefs, sosId: String) {
    val context = LocalContext.current
    if (!LiveAudio.looksOn(p) || !LiveAudio.theirs(p)) return
    var stopped by rememberSaveable(sosId) { mutableStateOf(false) }
    val phase by Listen.phase.collectAsState()
    val level by Listen.level.collectAsState()
    var speaker by remember { mutableStateOf(context.prefs().getBoolean("audioSpeaker", true)) }
    androidx.compose.runtime.LaunchedEffect(sosId) { if (!stopped) ListenService.start(context, p.id) }
    val shown = if (Listen.person == p.id) phase else if (stopped) Listen.Phase.OFF else Listen.Phase.CONNECTING
    ListenerCard(
        People.name(p), shown, level, speaker,
        onSpeaker = {
            speaker = it
            ListenService.speaker(context, it)
        },
        onStop = {
            stopped = true
            ListenService.stop(context)
        },
        onRetry = {
            stopped = false
            ListenService.start(context, p.id)
        },
        video = if (LiveAudio.canWatch(p)) ({ LiveVideo(context) }) else null,
    )
}

/** The real video part: their picture while asked; "Stop video" when this screen goes (video is for watching, not holding open). */
@Composable
private fun LiveVideo(context: android.content.Context) {
    val track by Listen.video.collectAsState()
    val w by Listen.watching.collectAsState()
    val t = track ?: return // this call began without video: "Try again" after both switches are on
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) {
            delay(1_000)
            value = SystemClock.elapsedRealtime()
        }
    }
    LifecycleStartEffect(Unit) {
        onStopOrDispose { // a turn of the screen comes straight back: the video goes on
            val turning = (context as? android.app.Activity)?.isChangingConfigurations == true
            if (!turning && Listen.watching.value.at > 0) Listen.askVideo(context.applicationContext, false)
        }
    }
    val app = context.applicationContext // askVideo runs on after this screen may be gone
    VideoPanel(
        w, LiveAudio.minutesLeft(w.at, now).toInt(), { m -> Picture(t, m) },
        onShow = { Listen.askVideo(app, true) },
        onSwitch = { Listen.askVideo(app, true, if (w.cam == 'b') 'f' else 'b') },
        onStop = { Listen.askVideo(app, false) },
    )
}

/** Their camera picture: decoded straight to the screen, never kept (no frames go anywhere else). */
@Composable
private fun Picture(track: VideoTrack, modifier: Modifier) {
    val egl = Listen.egl ?: return
    key(track) {
        AndroidView(
            factory = { c ->
                SurfaceViewRenderer(c).apply {
                    init(egl.eglBaseContext, null)
                    setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                    runCatching { track.addSink(this) } // the call may have ended (track disposed) just now
                }
            },
            modifier = modifier,
            onRelease = { r ->
                runCatching { track.removeSink(r) } // the call may have gone (track disposed) first
                r.release()
            },
        )
    }
}

/**
 * The listener's video part of "Listening live" (M23b): before asking, "Show video" (with why it stopped, if it did);
 * while asked, a 16:9 picture with "Live", full screen, "Switch camera" and "Stop video", and the minutes left.
 * Pure: [surface] draws the picture, so the Testing page can show every state.
 */
@Composable
fun VideoPanel(
    w: Listen.Watch, minutesLeft: Int, surface: @Composable (Modifier) -> Unit,
    onShow: () -> Unit, onSwitch: () -> Unit, onStop: () -> Unit,
) {
    var full by remember { mutableStateOf(false) }
    if (w.at == 0L) {
        when (w.why) {
            't' -> R.string.video_expired
            'b' -> R.string.video_paused_battery
            'h' -> R.string.video_paused_heat
            'c' -> R.string.video_unavailable
            else -> null
        }?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        Surface(
            onClick = onShow, shape = CircleShape, color = Color.Transparent, contentColor = Color.White,
            border = BorderStroke(1.5.dp, Color.White), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(LineIcons.video, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (w.why == 't') R.string.video_keep else R.string.video_show), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        }
        return
    }
    // A SurfaceView ignores rounded clipping: a square-cornered area.
    val area = @Composable { m: Modifier, big: Boolean ->
        Box(m.background(Color.Black)) {
            surface(Modifier.fillMaxSize())
            if (!w.seen) Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(28.dp), color = Color.White, strokeWidth = 3.dp)
                Text(stringResource(R.string.video_connecting), color = Color.White, style = MaterialTheme.typography.bodyMedium)
            } else Text(
                stringResource(R.string.video_live), Modifier.align(Alignment.TopStart).padding(8.dp).background(StatusAlarm, CircleShape).padding(horizontal = 10.dp, vertical = 3.dp),
                color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
            )
            IconButton({ full = !big }, Modifier.align(Alignment.TopEnd)) {
                Icon(if (big) Icons.Filled.Close else LineIcons.expand, stringResource(R.string.video_fullscreen), tint = Color.White)
            }
            Row(Modifier.align(Alignment.BottomCenter).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(LineIcons.flip, stringResource(R.string.video_switch_camera), onSwitch)
                Pill(Icons.Filled.Close, stringResource(R.string.video_stop), onStop)
            }
        }
    }
    if (!full) area(Modifier.fillMaxWidth().aspectRatio(16f / 9f), false)
    else {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black))
        Dialog({ full = false }, DialogProperties(usePlatformDefaultWidth = false)) { area(Modifier.fillMaxSize(), true) }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(LineIcons.clock, null, Modifier.size(16.dp))
        Text(stringResource(R.string.video_left, minutesLeft), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Pill(icon: ImageVector, text: String, onClick: () -> Unit) =
    Surface(onClick = onClick, shape = CircleShape, color = Color.Black.copy(alpha = 0.6f), contentColor = Color.White, modifier = Modifier.heightIn(min = 40.dp)) {
        Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(icon, null, Modifier.size(16.dp))
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
