package app.safecircle

import com.google.firebase.auth.FirebaseAuth
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.PeerConnection
import java.net.HttpURLConnection
import java.net.URL

/**
 * The relay servers for live SOS audio (M23b). With TURN_WORKER_URL set: short-lived Cloudflare TURN from our Worker
 * (tools/turn-worker), asked with this phone's Firebase sign-in and kept in memory until an hour before it runs out,
 * with the Metered TURN added as a second relay. Anything wrong (or no answer within [BUDGET_MS]): the Metered TURN and
 * STUN from local.properties, as before, and the Worker isn't asked again for [RETRY_MS]. Credentials are never logged.
 */
object Turn {
    enum class Source { CLOUDFLARE, METERED, STUN_ONLY }
    class Ice(val urls: List<String>, val user: String = "", val pass: String = "")
    class Got(val ice: List<Ice>, val until: Long)

    private const val EARLY = 60 * 60_000L
    private const val TIMEOUT = 1_500 // each of: the sign-in token, connecting, reading
    private const val BUDGET_MS = 3_000L // a call waits no longer than this for the Worker
    private const val RETRY_MS = 5 * 60_000L
    @Volatile private var cache: Got? = null
    @Volatile private var failedAt = Long.MIN_VALUE / 2

    /** Asks for the relay list now, in the background, so a call that starts soon finds it cached (an SOS just started or came in). */
    fun warm() {
        CoroutineScope(Dispatchers.IO).launch { runCatching { ice() } }
    }

    suspend fun servers(): List<PeerConnection.IceServer> = ice().first.map {
        PeerConnection.IceServer.builder(it.urls).setUsername(it.user).setPassword(it.pass).createIceServer()
    }

    suspend fun ice(
        now: Long = System.currentTimeMillis(),
        url: String = BuildConfig.TURN_WORKER_URL,
        fetch: suspend (String) -> String? = ::fetch,
    ): Pair<List<Ice>, Source> {
        val old = fallback()
        if (url.isNotBlank()) {
            var got = cache?.takeIf { now < it.until - EARLY }
            if (got == null && now - failedAt !in 0 until RETRY_MS) {
                got = ask(url, fetch)?.let { parse(it, now) }
                if (got != null) cache = got else failedAt = now
            }
            if (got != null) return (if (old.second == Source.METERED) got.ice + old.first else got.ice) to Source.CLOUDFLARE
        }
        return old
    }

    /**
     * [fetch] within [BUDGET_MS] (the blocking request itself ends by its own timeouts, off to the side). A failure is
     * null; a cancelled caller stays cancelled (nothing here swallows its CancellationException).
     */
    private suspend fun ask(url: String, fetch: suspend (String) -> String?): String? =
        withTimeoutOrNull(BUDGET_MS) { CoroutineScope(Dispatchers.IO).async { runCatching { fetch(url) }.getOrNull() }.await() }

    /** The Worker's `{"iceServers":[{"urls":[..],"username":..,"credential":..}],"ttl":7200}`; null unless it has a usable TURN entry. */
    fun parse(body: String, now: Long): Got? = runCatching {
        val o = JsonParser.parseString(body).asJsonObject
        val ttl = o.get("ttl").asLong.takeIf { it > 0 } ?: return null
        val ice = o.getAsJsonArray("iceServers").map { it.asJsonObject }.mapNotNull { s ->
            val u = s.get("urls")
            val raw = if (u.isJsonArray) u.asJsonArray.map { it.asString } else listOf(u.asString)
            val urls = raw.filter { r -> listOf("stun:", "turn:", "turns:").any { r.startsWith(it) } }
            val user = s.get("username")?.asString.orEmpty()
            val pass = s.get("credential")?.asString.orEmpty()
            urls.takeIf { it.isNotEmpty() }?.let { Ice(it, user, pass) }
        }
        if (ice.none { s -> s.user.isNotEmpty() && s.pass.isNotEmpty() && s.urls.any { it.startsWith("turn") } }) return null
        Got(ice, now + ttl * 1000)
    }.getOrNull()

    /** What M23a used: STUN (a public default if none set) plus the Metered TURN, if the build has one. */
    fun fallback(): Pair<List<Ice>, Source> {
        val stun = LiveAudio.urls(BuildConfig.STUN_URLS, "stun").ifEmpty { listOf("stun:stun.cloudflare.com:3478") }
        val turn = LiveAudio.urls(BuildConfig.TURN_URLS, "turn", "turns")
        if (turn.isEmpty()) return listOf(Ice(stun)) to Source.STUN_ONLY
        return listOf(Ice(stun), Ice(turn, BuildConfig.TURN_USER, BuildConfig.TURN_PASS)) to Source.METERED
    }

    private suspend fun fetch(url: String): String? = withContext(Dispatchers.IO) {
        val token = withTimeoutOrNull(TIMEOUT.toLong()) { FirebaseAuth.getInstance().currentUser?.getIdToken(false)?.await()?.token } ?: return@withContext null
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = TIMEOUT
            c.readTimeout = TIMEOUT
            c.setRequestProperty("Authorization", "Bearer $token")
            c.doOutput = true
            c.outputStream.close() // empty body
            if (c.responseCode != 200) null else c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
