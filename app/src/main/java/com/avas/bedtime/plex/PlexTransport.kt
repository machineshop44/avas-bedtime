package com.avas.bedtime.plex

import android.util.Log
import java.net.URI

/**
 * Keeps the Plex token off the public cleartext internet.
 * Local LAN HTTP and plex.direct are allowed; anything else must be HTTPS.
 */
object PlexTransport {
    private const val TAG = "PlexTransport"

    fun isSafeForToken(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "https") return true
        if (scheme != "http") return false
        val host = uri.host?.lowercase()?.trim('.') ?: return false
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
}
