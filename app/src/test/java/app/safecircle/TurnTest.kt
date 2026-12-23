package app.safecircle

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** M23b: the Worker's ICE servers are read right, kept until 10 min before they run out, and anything odd falls back. */
class TurnTest {
    private val good = """{"iceServers":[{"urls":["stun:stun.cloudflare.com:3478","stun:stun.cloudflare.com:443"]},
        {"urls":["turn:turn.cloudflare.com:3478?transport=udp","turns:turn.cloudflare.com:443?transport=tcp","http://x"],
        "username":"u1","credential":"c1"}],"ttl":7200}"""

    @Test fun parsesTheWorkerReply() {
        val g = Turn.parse(good, 1_000L)!!
        assertEquals(1_000L + 7_200_000L, g.until)
        assertEquals(2, g.ice.size)
        assertEquals(listOf("stun:stun.cloudflare.com:3478", "stun:stun.cloudflare.com:443"), g.ice[0].urls)
        assertEquals("", g.ice[0].user)
        assertEquals(listOf("turn:turn.cloudflare.com:3478?transport=udp", "turns:turn.cloudflare.com:443?transport=tcp"), g.ice[1].urls) // http dropped
        assertEquals("u1", g.ice[1].user)
        assertEquals("c1", g.ice[1].pass)
        // A single url string is fine too.
        assertNotNull(Turn.parse("""{"iceServers":[{"urls":"turn:a:3478","username":"u","credential":"c"}],"ttl":60}""", 0))
    }

    @Test fun refusesBadReplies() {
        listOf(
            "", "not json", "{}", "[]", """{"ttl":7200}""",
            """{"iceServers":[{"urls":["stun:a:3478"]}],"ttl":7200}""", // no TURN at all
            """{"iceServers":[{"urls":["turn:a:3478"],"username":"u"}],"ttl":7200}""", // no credential
            """{"iceServers":[{"urls":["turn:a:3478"],"username":"u","credential":"c"}]}""", // no ttl
            """{"iceServers":[{"urls":["turn:a:3478"],"username":"u","credential":"c"}],"ttl":0}""",
        ).forEach { assertNull(it, Turn.parse(it, 0)) }
    }

    @Test fun cachesThenRefetchesThenFallsBack() = runBlocking {
        var calls = 0
        var reply: String? = good
        val fetch: suspend (String) -> String? = { calls++; reply }
        val t0 = 5_000_000_000_000L
        val url = "https://example.workers.dev"
        assertEquals(Turn.Source.CLOUDFLARE, Turn.ice(t0, url, fetch).second)
        assertEquals(Turn.Source.CLOUDFLARE, Turn.ice(t0 + 49 * 60_000, url, fetch).second) // 2 h ttl: still more than an hour left
        assertEquals(1, calls)
        assertEquals(Turn.Source.CLOUDFLARE, Turn.ice(t0 + 111 * 60_000, url, fetch).second) // 9 min left: ask again
        assertEquals(2, calls)
        // Expired and the Worker answers nonsense, nothing, or throws: the old Metered / STUN servers.
        val later = t0 + 10 * 3_600_000L
        reply = "{}"
        assertEquals(Turn.fallback().second, Turn.ice(later, url, fetch).second)
        reply = null
        assertEquals(Turn.fallback().second, Turn.ice(later + 60_000, url, fetch).second) // a failure is remembered for 5 min
        assertEquals(3, calls)
        assertEquals(Turn.fallback().second, Turn.ice(later + 6 * 60_000, url, fetch).second)
        assertEquals(Turn.fallback().second, Turn.ice(later + 12 * 60_000, url) { error("offline") }.second)
        assertEquals(4, calls)
        // No Worker in the build: never asked.
        assertEquals(Turn.fallback().second, Turn.ice(later + 18 * 60_000, "", fetch).second)
        assertEquals(4, calls)
        assert(Turn.fallback().second != Turn.Source.CLOUDFLARE)
    }
}
