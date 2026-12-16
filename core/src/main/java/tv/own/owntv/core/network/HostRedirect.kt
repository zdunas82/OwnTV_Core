package tv.own.owntv.core.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Poterx: one panel reached under a second address.
 *
 * A provider's panel can be blocked by a customer's internet provider while the same panel still
 * answers under another address. Every stored URL — the playlist's server, channel and film links,
 * the guide feed, downloads, recordings — keeps the address it was saved with, so favourites,
 * history, the user's channel order and everything keyed by them stay as they are. Only at the
 * moment a request leaves is the scheme, host and port of [Rule.from] swapped for those of
 * [Rule.to]; path and query are kept.
 *
 * Two places apply it: the shared [OkHttpClient] (the panel API, guide downloads, every ExoPlayer
 * engine, timeshift, downloads, recordings and images all use it or a client derived from it with
 * `newBuilder()`, which inherits the interceptors), and mpv's `loadfile`, which has networking of
 * its own. A redirect the panel sends back to the old address is turned too ([Redirects]), for the
 * OkHttp side; mpv follows redirects inside FFmpeg, out of reach.
 *
 * With no rule set nothing changes: [rewrite] hands every URL back untouched.
 */
object HostRedirect {

    /** `scheme://host:port`, lower case, the port always explicit. */
    data class Origin(val scheme: String, val host: String, val port: Int) {
        override fun toString(): String = "$scheme://$host:$port"

        companion object {
            /** The origin of an http(s) [url], or null for anything else or anything unparseable. */
            fun of(url: String): Origin? = url.trim().toHttpUrlOrNull()?.let(::of)

            fun of(url: HttpUrl): Origin = Origin(url.scheme, url.host.lowercase(), url.port)
        }
    }

    data class Rule(val from: Origin, val to: Origin)

    @Volatile
    var rule: Rule? = null
        private set

    /** Send what goes to [from] to [to] from now on; false (and no change) when either is not an http(s) address or both are the same. */
    fun set(from: String, to: String): Boolean {
        val a = Origin.of(from) ?: return false
        val b = Origin.of(to) ?: return false
        if (a == b) return false
        rule = Rule(a, b)
        return true
    }

    /** Back to the addresses as stored. */
    fun clear() {
        rule = null
    }

    /** [url] with the rule's origin swapped in when it points at the rule's [Rule.from]; [url] itself otherwise. */
    fun rewrite(url: HttpUrl): HttpUrl {
        val r = rule ?: return url
        if (Origin.of(url) != r.from) return url
        return url.newBuilder().scheme(r.to.scheme).host(r.to.host).port(r.to.port).build()
    }

    /** The same for a URL handed over as text (mpv); anything that is not an http(s) URL is returned as it came. */
    fun rewrite(url: String): String {
        if (rule == null) return url
        val parsed = url.toHttpUrlOrNull() ?: return url
        val out = rewrite(parsed)
        return if (out === parsed) url else out.toString()
    }

    /** Applies the rule to each request, before OkHttp opens a connection. */
    object Requests : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val to = rewrite(request.url)
            return chain.proceed(if (to === request.url) request else request.newBuilder().url(to).build())
        }
    }

    /**
     * A network interceptor: a redirect whose `Location` points at the old address is turned to the new
     * one before OkHttp follows it (application interceptors never see the follow-up request).
     */
    object Redirects : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val response = chain.proceed(chain.request())
            if (rule == null || !response.isRedirect) return response
            val location = response.header("Location") ?: return response
            val target = response.request.url.resolve(location) ?: return response
            val to = rewrite(target)
            return if (to === target) response else response.newBuilder().header("Location", to.toString()).build()
        }
    }

    /** A builder (from `newBuilder()` of the shared client) with both interceptors taken out: for a look at an address exactly as given. */
    fun direct(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder.apply {
        interceptors().removeAll { it === Requests }
        networkInterceptors().removeAll { it === Redirects }
    }
}
