package com.avas.bedtime.util

import android.util.Log

/**
 * Logging for code that touches Plex or Discord. Messages and stack traces are
 * scrubbed so a library exception that happens to echo a URL or header cannot
 * put the Plex token or the Discord webhook into logcat.
 *
 * Rule enforced by LogSecretsTest: never interpolate token / webhook values into
 * any Log call; use these helpers for exceptions on network paths.
 */
object SafeLog {
    private const val MASK = "[redacted]"

    private val plexTokenHeader =
        Regex("(?i)(x-plex-token[\"'=:\\s]+)[A-Za-z0-9_\\-]{6,}")
    private val tokenQuery =
        Regex("(?i)([?&](?:x-plex-token|token|auth_?token|access_?token)=)[^&\\s\"'<>]+")
    private val discordWebhook =
        Regex("(?i)https?://(?:[a-z0-9-]+\\.)*discord(?:app)?\\.com/api/webhooks/[^\\s\"'<>]+")

    fun redact(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        return text
            .replace(discordWebhook, "https://discord.com/api/webhooks/$MASK")
            .replace(plexTokenHeader, "$1$MASK")
            .replace(tokenQuery, "$1$MASK")
    }

    fun w(tag: String, message: String, error: Throwable? = null) {
        Log.w(tag, render(message, error))
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        Log.e(tag, render(message, error))
    }

    private fun render(message: String, error: Throwable?): String {
        val base = redact(message)
        if (error == null) return base
        val trace = runCatching { Log.getStackTraceString(error) }.getOrNull()
            ?: error.toString()
        return base + "\n" + redact(trace)
    }
}
