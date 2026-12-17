package com.avas.bedtime.player

import android.content.Context
import android.media.AudioAttributes
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Speaks a short bedtime warning on the media stream (the Bluetooth speaker),
 * then calls back so the quiet offline tone can continue underneath.
 */
class UnreachableAnnouncer(context: Context) : TextToSpeech.OnInitListener {
    private val app = context.applicationContext
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null
    private var whenDone: (() -> Unit)? = null

    fun speak(text: String, onDone: () -> Unit) {
        whenDone = onDone
        if (ready) {
            say(text)
            return
        }
        pending = text
        if (tts == null) {
            tts = TextToSpeech(app, this)
        }
    }

    override fun onInit(status: Int) {
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            Log.w(TAG, "Text-to-speech unavailable (status=$status)")
            finish()
            return
        }
        engine.language = Locale.US
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finish()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finish()
            override fun onError(utteranceId: String?, errorCode: Int) = finish()
        })
        ready = true
        val text = pending
        pending = null
        if (text != null) say(text) else finish()
    }

    fun shutdown() {
        pending = null
        whenDone = null
        ready = false
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
    }

    private fun say(text: String) {
        val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
        if (result == TextToSpeech.ERROR) finish()
    }

    private fun finish() {
        val done = whenDone
        whenDone = null
        pending = null
        done?.invoke()
    }

    companion object {
        private const val TAG = "UnreachableAnnouncer"
        private const val UTTERANCE_ID = "plex-unreachable"

        fun hasInternet(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        fun message(context: Context, childName: String, reason: OfflineReason): String {
            val name = childName.trim().ifBlank { "Ava" }
            return when (reason) {
                OfflineReason.EmptyPlaylist ->
                    "$name's bedtime playlist is empty. Grown-ups need to pick music in Settings."
                OfflineReason.Auth ->
                    "Plex signed $name's bedtime out. Grown-ups need to sign in again."
                OfflineReason.UnsafeUrl ->
                    "The Plex address isn't safe for bedtime. Grown-ups need to pick the home or secure link."
                OfflineReason.Playback ->
                    "There's a problem playing the music files. Trying a quiet bedtime tone instead."
                OfflineReason.Unreachable ->
                    if (hasInternet(context)) {
                        "$name's bedtime can't reach the Plex server."
                    } else {
                        "The internet is down, so $name's bedtime can't reach the Plex server."
                    }
            }
        }

        fun statusLine(reason: OfflineReason): String = when (reason) {
            OfflineReason.EmptyPlaylist -> "Playlist is empty"
            OfflineReason.Auth -> "Plex sign-in needed"
            OfflineReason.UnsafeUrl -> "Plex address isn't safe"
            OfflineReason.Playback -> "Playback problem"
            OfflineReason.Unreachable -> "Can't reach the Plex server"
        }
    }
}
