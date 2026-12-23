package app.safecircle

import android.Manifest
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

// DEV ONLY (M23b, live SOS video): Settings > Testing > My SOS. Nothing here opens the camera or sends video: the only
// way to a real picture is a real SOS, both video switches on, and the listener tapping "Show video". Removed in the public clone.

@Composable
fun DevVideo(prefs: SharedPreferences) {
    val context = LocalContext.current
    var out by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf(false) }
    SecondaryButton("Video: show everyone's video switches", { // lang-ok
        val now = System.currentTimeMillis()
        val see = LiveAudio.videoTargets(prefs, now).map { it.id }.toSet()
        out = (People.confirmed(prefs).map { p ->
            "${People.name(p)}: mine ${if (LiveAudio.videoMine(p)) "on" else "off"}" + // lang-ok
                (if (LiveAudio.videoMine(p) && !LiveAudio.videoLooksOn(p)) " (looks off)" else "") + // lang-ok
                ", theirs ${if (LiveAudio.videoTheirs(p)) "on" else "off"}" + // lang-ok
                (if (LiveAudio.canWatch(p)) " · you may ask to see" else "") + (if (p.id in see) " · may see you now" else "") // lang-ok
        }.ifEmpty { listOf("Nobody paired.") } + listOf( // lang-ok
            "Camera allowed: ${SyncService.has(context, Manifest.permission.CAMERA)}", // lang-ok
            "Mic service with camera: ${AudioService.camera} · camera to: ${Talk.seeing.value.ifEmpty { listOf("nobody") }.joinToString()}", // lang-ok
            "Listening with video: ${Listen.video.value != null} · request: ${Listen.watching.value}", // lang-ok
        )).joinToString("\n")
    }, Modifier.fillMaxWidth())
    SecondaryButton("Preview: video cards (no camera)", { preview = true }, Modifier.fillMaxWidth()) // lang-ok
    SecondaryButton("Signalling check: audio + video SDP size", { out = avCheck() }, Modifier.fillMaxWidth()) // lang-ok
    if (out.isNotEmpty()) Text(out, style = MaterialTheme.typography.bodyMedium)
    if (preview) Dialog({ preview = false }) {
        Surface(color = StatusAlarm, contentColor = Color.White, shape = MaterialTheme.shapes.large) {
            Column(Modifier.scrollWithBar().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Preview · tap outside to close", style = MaterialTheme.typography.labelLarge) // lang-ok
                SenderCard(1, 0.4f, "Test person") // lang-ok
                val fake = @Composable { m: Modifier ->
                    Box(m.background(Color.DarkGray), contentAlignment = Alignment.Center) { Text("Camera picture", color = Color.White) } // lang-ok
                }
                val at = android.os.SystemClock.elapsedRealtime() - 3 * 60_000
                listOf(
                    Listen.Watch(), Listen.Watch(at), Listen.Watch(at, seen = true),
                    Listen.Watch(why = 't'), Listen.Watch(why = 'b'), Listen.Watch(why = 'h'), Listen.Watch(why = 'c'),
                ).forEach { w ->
                    Text("Watch: at=${if (w.at > 0) "asked" else "0"} seen=${w.seen} why=${w.why}", style = MaterialTheme.typography.labelMedium) // lang-ok
                    Column(Modifier.heightIn(min = 48.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        VideoPanel(w, 7, fake, {}, {}, {})
                    }
                }
                ListenerCard("Test person", Listen.Phase.LIVE, 0.5f, true, {}, {}, {}, video = { VideoPanel(Listen.Watch(at, seen = true), 7, fake, {}, {}, {}) }) // lang-ok
            }
        }
    }
}

/** Seals a realistic audio+video answer (every codec, 12 candidates per section) the way a real one goes; no network. */
private fun avCheck(): String {
    val key = randomBytes(32)
    val sdp = devAvSdp()
    val body = LiveAudio.body("abcdEFGH", 'a', sdp)
    val wire = Messages.seal(key, 'F', body, plain = LiveAudio.PLAIN)
    val back = LiveAudio.parse(Messages.open(key, wire, LiveAudio.PLAIN), Messages.now())
    return listOf( // lang-ok
        "SDP ${sdp.length} bytes -> signal body ${body.length} of ${LiveAudio.PLAIN} (${body.length * 100 / LiveAudio.PLAIN} %)", // lang-ok
        "Relay length: ${Relay.payload(wire).length} (rules want 4134)", // lang-ok
        "Opens and keeps the fingerprint: ${back?.sdp?.let(LiveAudio::fingerprint) != null}", // lang-ok
    ).joinToString("\n")
}

/** A libwebrtc-style audio+video answer: Opus and its extras, 9 video codecs each with rtx, red, ulpfec, candidates per section. */
private fun devAvSdp(): String {
    val cands = (1..12).map { i ->
        "a=candidate:${1000000 + i * 7919} 1 udp ${2122260223 - i * 65536} 192.0.2.$i ${49152 + i} typ ${listOf("host", "srflx", "relay")[i % 3]} generation 0 ufrag Ab3d network-id ${i % 4} network-cost 10" // lang-ok
    }
    val fp = "a=fingerprint:sha-256 " + (1..32).joinToString(":") { String.format(java.util.Locale.ROOT, "%02X", it * 7 % 256) }
    val common = listOf("c=IN IP4 0.0.0.0", "a=rtcp:9 IN IP4 0.0.0.0") + cands + listOf("a=ice-ufrag:Ab3d", "a=ice-pwd:q8Zr4xLw2Vn7pK1sYc6tHd0J", fp, "a=setup:active") // lang-ok
    val codecs = listOf("VP8", "VP9", "VP9", "AV1", "H264", "H264", "H264", "H264", "H265")
    val video = codecs.indices.flatMap { i ->
        val pt = 96 + i * 2
        listOf("a=rtpmap:$pt ${codecs[i]}/90000", "a=rtcp-fb:$pt goog-remb", "a=rtcp-fb:$pt transport-cc", "a=rtcp-fb:$pt ccm fir", "a=rtcp-fb:$pt nack", "a=rtcp-fb:$pt nack pli", // lang-ok
            "a=fmtp:$pt level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f", "a=rtpmap:${pt + 1} rtx/90000", "a=fmtp:${pt + 1} apt=$pt") // lang-ok
    } + listOf("a=rtpmap:118 red/90000", "a=rtpmap:119 rtx/90000", "a=fmtp:119 apt=118", "a=rtpmap:120 ulpfec/90000") // lang-ok
    val ext = (1..11).map { "a=extmap:$it urn:ietf:params:rtp-hdrext:example-$it" } // lang-ok
    return (listOf("v=0", "o=- 4611731400430051336 2 IN IP4 127.0.0.1", "s=-", "t=0 0", "a=group:BUNDLE 0 1", "a=msid-semantic: WMS", // lang-ok
        "m=audio 9 UDP/TLS/RTP/SAVPF 111 63 9 0 8 13 110 126") + common + listOf("a=mid:0", "a=sendonly", "a=rtcp-mux", "a=rtpmap:111 opus/48000/2", // lang-ok
        "a=fmtp:111 minptime=10;useinbandfec=1", "a=ssrc:1234567890 cname:Qw3rTy7uIoP9aSdF") + // lang-ok
        listOf("m=video 9 UDP/TLS/RTP/SAVPF " + (96..120).joinToString(" ")) + common + listOf("a=mid:1", "a=sendonly", "a=rtcp-mux", "a=rtcp-rsize") + ext + video + // lang-ok
        listOf("a=ssrc-group:FID 2222222222 3333333333", "a=ssrc:2222222222 cname:Qw3rTy7uIoP9aSdF", "a=ssrc:3333333333 cname:Qw3rTy7uIoP9aSdF")) // lang-ok
        .joinToString("\r\n", postfix = "\r\n")
}
