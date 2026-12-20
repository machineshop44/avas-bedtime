package com.avas.bedtime.plex

import android.util.Log
import java.io.IOException
import java.net.URI
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Keeps the Plex token off the public cleartext internet.
 * Local LAN HTTP and plex.direct are allowed; anything else must be HTTPS.
 *
 * Android's network security config cannot express "private IP ranges only", so base
 * cleartext stays on for home Plex (http://192.168.x.x:32400) and this object is the
 * real policy gate. Every OkHttp client that carries the token must be built through
 * [hardened] so a redirect cannot carry the token to a public http:// host either.
 */
object PlexTransport {
    private const val TAG = "PlexTransport"
    internal const val TOKEN_HEADER = "X-Plex-Token"
    private const val MAX_REDIRECTS = 5

    fun isSafeForToken(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "https") return true
        if (scheme != "http") return false
        val host = uri.host?.lowercase()?.trim('.')?.removeSurrounding("[", "]") ?: return false
        return isPrivateOrLocalHost(host) || host.endsWith(".plex.direct")
    }

    fun requireSafeForToken(url: String) {
        if (!isSafeForToken(url)) {
            Log.w(TAG, "Blocked cleartext Plex URL outside LAN/plex.direct")
            error(
                "This Plex address uses plain HTTP on the public internet. " +
                    "Use HTTPS, a .plex.direct link, or the home Wi‑Fi address."
            )
        }
    }

    fun isPrivateOrLocalHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1" || host == "::1") return true
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() != null }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            return when {
                a == 10 -> true
                a == 192 && b == 168 -> true
                a == 172 && b in 16..31 -> true
                a == 127 -> true
                else -> false
            }
        }
        return false
    }

    /**
     * Turns a client builder into one that never follows a redirect blindly:
     * OkHttp forwards custom headers (unlike Authorization) across hosts, so an
     * http:// → http://public-host redirect would otherwise leak X-Plex-Token.
     */
    fun hardened(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        builder
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(SafeRedirectInterceptor())

    /** Follows redirects by hand, refusing any hop that would carry the token somewhere unsafe. */
    internal class SafeRedirectInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            var request = chain.request()
            var hops = 0
            while (true) {
                val carriesToken = request.header(TOKEN_HEADER) != null
                if (carriesToken && !isSafeForToken(request.url.toString())) {
                    throw IOException(
                        "Refusing to send the Plex token to a plain HTTP address on the public internet"
                    )
                }
                val response = chain.proceed(request)
                if (!response.isRedirect) return response
                val location = response.header("Location") ?: return response
                val target = response.request.url.resolve(location) ?: return response
                response.close()
                if (++hops > MAX_REDIRECTS) throw IOException("Too many redirects")
                if (carriesToken && !isSafeForToken(target.toString())) {
                    Log.w(TAG, "Blocked redirect that would carry the Plex token off the LAN")
                    throw IOException(
                        "Refusing to follow a redirect to a plain HTTP address on the public internet"
                    )
                }
                val code = response.code
                val rebuilt = request.newBuilder().url(target)
                if ((code == 301 || code == 302 || code == 303) &&
                    request.method != "GET" && request.method != "HEAD"
                ) {
                    rebuilt.get()
                }
                request = rebuilt.build()
            }
        }
    }
}
