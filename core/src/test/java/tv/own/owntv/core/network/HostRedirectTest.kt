package tv.own.owntv.core.network

import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class HostRedirectTest {

    private val servers = mutableListOf<HttpServer>()

    @After
    fun tearDown() {
        HostRedirect.clear()
        servers.forEach { it.stop(0) }
    }

    /** A local panel stand-in that records each path+query it is asked for and answers with [body]. */
    private fun panel(seen: MutableList<String>, body: String = "{\"user_info\":{}}", redirectTo: ((String) -> String?)? = null): String {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { ex ->
            val pathAndQuery = ex.requestURI.rawPath + (ex.requestURI.rawQuery?.let { "?$it" } ?: "")
            seen += pathAndQuery
            val location = redirectTo?.invoke(pathAndQuery)
            if (location != null) {
                ex.responseHeaders.add("Location", location)
                ex.sendResponseHeaders(302, -1)
            } else {
                val bytes = body.toByteArray()
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}"
    }

    /** An address nothing listens on: a blocked panel, as far as the television can tell. */
    private fun deadAddress(): String {
        val s = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = s.localPort
        s.close()
        return "http://127.0.0.1:$port"
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .addInterceptor(HostRedirect.Requests)
        .addNetworkInterceptor(HostRedirect.Redirects)
        .build()

    private fun get(c: OkHttpClient, url: String): String =
        c.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }

    @Test
    fun `nothing changes while no rule is set`() {
        val url = "http://panel.example:8080/player_api.php?username=u&password=p".toHttpUrl()
        assertSame(url, HostRedirect.rewrite(url))
        assertEquals("http://panel.example:8080/live/u/p/1.ts", HostRedirect.rewrite("http://panel.example:8080/live/u/p/1.ts"))
    }

    @Test
    fun `the origin is swapped and the path and query are kept`() {
        assertTrue(HostRedirect.set("http://panel.example:8080", "https://second.example:8443/"))
        assertEquals(
            "https://second.example:8443/player_api.php?username=u&password=p&action=get_live_streams",
            HostRedirect.rewrite("http://panel.example:8080/player_api.php?username=u&password=p&action=get_live_streams"),
        )
        assertEquals("https://second.example:8443/timeshift/u/p/60/2026-12-16:08-00/7.ts", HostRedirect.rewrite("http://PANEL.example:8080/timeshift/u/p/60/2026-12-16:08-00/7.ts"))
    }

    @Test
    fun `other addresses, ports and schemes are left alone`() {
        HostRedirect.set("http://panel.example:8080", "http://second.example:80")
        assertEquals("http://panel.example:8081/live/1.ts", HostRedirect.rewrite("http://panel.example:8081/live/1.ts"))
        assertEquals("https://panel.example:8080/live/1.ts", HostRedirect.rewrite("https://panel.example:8080/live/1.ts"))
        assertEquals("http://image.tmdb.example/p.jpg", HostRedirect.rewrite("http://image.tmdb.example/p.jpg"))
        assertEquals("content://downloads/1", HostRedirect.rewrite("content://downloads/1"))
        assertEquals("/storage/emulated/0/film.mkv", HostRedirect.rewrite("/storage/emulated/0/film.mkv"))
    }

    @Test
    fun `an implied port matches the explicit one`() {
        HostRedirect.set("http://panel.example", "http://second.example:8000")
        assertEquals("http://second.example:8000/get.php", HostRedirect.rewrite("http://panel.example:80/get.php"))
    }

    @Test
    fun `a rule from junk or onto itself is refused and the old rule stays`() {
        assertTrue(HostRedirect.set("http://a.example", "http://b.example"))
        val before = HostRedirect.rule
        assertFalse(HostRedirect.set("not a url", "http://b.example"))
        assertFalse(HostRedirect.set("http://a.example", ""))
        assertFalse(HostRedirect.set("http://a.example:80", "http://A.example/"))
        assertEquals(before, HostRedirect.rule)
        HostRedirect.clear()
        assertNull(HostRedirect.rule)
    }

    @Test
    fun `a request to the blocked panel is answered by the second one`() {
        val seen = CopyOnWriteArrayList<String>()
        val second = panel(seen)
        val blocked = deadAddress()
        try {
            get(client, "$blocked/player_api.php?username=u&password=p")
            fail("the blocked address should not answer")
        } catch (_: IOException) {
        }
        HostRedirect.set(blocked, second)
        assertEquals("{\"user_info\":{}}", get(client, "$blocked/player_api.php?username=u&password=p"))
        assertEquals(listOf("/player_api.php?username=u&password=p"), seen)
    }

    @Test
    fun `a redirect back to the blocked address is followed on the second one`() {
        val seen = CopyOnWriteArrayList<String>()
        val blocked = deadAddress()
        val second = panel(seen, body = "segment") { path -> if (path.startsWith("/live/")) "$blocked/hls/token/1.ts" else null }
        HostRedirect.set(blocked, second)
        assertEquals("segment", get(client, "$blocked/live/u/p/1.m3u8"))
        assertEquals(listOf("/live/u/p/1.m3u8", "/hls/token/1.ts"), seen)
    }

    @Test
    fun `a direct client asks the address exactly as given`() {
        val seen = CopyOnWriteArrayList<String>()
        val second = panel(seen)
        val blocked = deadAddress()
        HostRedirect.set(blocked, second)
        val direct = HostRedirect.direct(client.newBuilder()).build()
        assertTrue(direct.interceptors.none { it === HostRedirect.Requests })
        assertTrue(direct.networkInterceptors.none { it === HostRedirect.Redirects })
        try {
            get(direct, "$blocked/player_api.php")
            fail("a direct look must not be sent to the second address")
        } catch (_: IOException) {
        }
        assertTrue(seen.isEmpty())
    }
}
