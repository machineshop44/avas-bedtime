package com.avas.bedtime.notify

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.util.concurrent.TimeUnit
import org.json.JSONObject

object DiscordWebhookSender {
    private const val TAG = "DiscordWebhook"
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val asyncExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "DiscordWebhook").apply { isDaemon = true }
    }
    private val webhookPath = Regex("^/api/webhooks/\\d+/[A-Za-z0-9_-]+$")

    /**
     * Accepts only real Discord webhook URLs: https, host discord(app).com,
     * path /api/webhooks/{id}/{token}, no user-info tricks.
     */
    fun isValidWebhookUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        val host = uri.host?.lowercase() ?: return false
        if (host != "discord.com" && host != "discordapp.com") return false
        if (uri.port != -1 && uri.port != 443) return false
        val path = uri.path ?: return false
        return webhookPath.matches(path) && uri.query.isNullOrEmpty() && uri.fragment.isNullOrEmpty()
    }

    /**
     * Fire-and-forget POST (UI / tests). Prefer [sendNightSummarySync] from the service
     * so the process is not killed before the request finishes.
     */
    fun sendNightSummaryAsync(webhookUrl: String, title: String, body: String) {
        asyncExecutor.execute {
            sendNightSummarySync(webhookUrl, title, body)
        }
    }

    /**
     * Blocking POST. Call from a background thread / IO dispatcher before [android.app.Service.stopSelf]
     * so wake-timer endings still reach Discord (manual STOP used to work because the app stayed alive).
     */
    fun sendNightSummarySync(webhookUrl: String, title: String, body: String): Boolean {
        val url = webhookUrl.trim()
        if (!isValidWebhookUrl(url)) {
            if (url.isNotBlank()) Log.w(TAG, "Ignoring invalid Discord webhook URL")
            return false
        }
        val payload = JSONObject()
            .put(
                "embeds",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("title", title.take(256))
                        .put("description", body.take(4000))
                        .put("color", 0xC4A574)
                )
            )
            .toString()

        val request = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(jsonMedia))
            .header("User-Agent", "AvaBedtime")
            .build()

        repeat(2) { attempt ->
            val ok = runCatching {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.e(TAG, "Discord webhook HTTP ${response.code} (attempt ${attempt + 1})")
                        false
                    } else {
                        Log.i(TAG, "Discord night summary sent")
                        true
                    }
                }
            }.onFailure {
                com.avas.bedtime.util.SafeLog.e(TAG, "Discord webhook failed (attempt ${attempt + 1})", it)
            }.getOrDefault(false)
            if (ok) return true
            if (attempt < 1) Thread.sleep(1_500L * (attempt + 1))
        }
        return false
    }
}
