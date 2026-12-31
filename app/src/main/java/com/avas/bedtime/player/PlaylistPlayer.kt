package com.avas.bedtime.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.avas.bedtime.R
import com.avas.bedtime.plex.PlexApi
import com.avas.bedtime.plex.PlexHeaders
import com.avas.bedtime.plex.PlexTimelineReporter
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class PlaylistPlayer(
    context: Context,
    private val scope: CoroutineScope,
    private val shouldAutoResume: () -> Boolean = { false }
) {
    private val appContext = context.applicationContext
    private val artworkPng: ByteArray by lazy { loadArtworkPng(appContext) }

    /** Token goes in headers — not the stream URL — so it stays out of logs/proxies. */
    private val httpDataSourceFactory = DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(30_000)
        .setAllowCrossProtocolRedirects(true)

    private val player = ExoPlayer.Builder(appContext)
        .setMediaSourceFactory(DefaultMediaSourceFactory(httpDataSourceFactory))
        .setHandleAudioBecomingNoisy(true)
        .build()
        .apply {
            repeatMode = Player.REPEAT_MODE_ALL
            setWakeMode(C.WAKE_MODE_NETWORK)
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true
            )
        }

    private var tracks: List<PlexApi.Track> = emptyList()
    private var timeline: PlexTimelineReporter? = null
    private var usingLocalDemo = false
    private var recoverySkips = 0
    private var resumeJob: Job? = null
    private var healthyResetJob: Job? = null

    var onTrackChanged: (() -> Unit)? = null
    var onPlaybackError: ((String) -> Unit)? = null
    /** Fires once each time playback drops from Plex onto the local tone. */
    var onOfflineFallback: ((OfflineReason) -> Unit)? = null

    val isLocalDemo: Boolean
        get() = usingLocalDemo

    val isPlaying: Boolean
        get() = player.isPlaying

    fun currentTitle(): String =
        player.currentMediaItem?.mediaMetadata?.title?.toString()
            ?: "Bedtime music"

    fun currentProgress(): PlaylistProgress {
        val count = player.mediaItemCount
        if (count <= 0) {
            return PlaylistProgress(
                index = -1,
                trackCount = 0,
                title = currentTitle(),
                positionMs = 0L
            )
        }
        return PlaylistProgress(
            index = player.currentMediaItemIndex.coerceIn(0, count - 1),
            trackCount = count,
            title = currentTitle(),
            positionMs = player.currentPosition.coerceAtLeast(0L)
        )
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) scheduleRecoveryReset() else healthyResetJob?.cancel()
                val reporter = timeline ?: return
                if (isPlaying) reporter.onPlaying() else reporter.onPaused()
                if (!isPlaying && shouldAutoResume()) {
                    resumeJob?.cancel()
                    resumeJob = scope.launch {
                        delay(1_500L)
                        if (shouldAutoResume() && !player.isPlaying && player.mediaItemCount > 0) {
                            Log.i(TAG, "Auto-resuming after focus/noisy pause")
                            player.play()
                        }
                    }
                } else if (isPlaying) {
                    resumeJob?.cancel()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // A track that played all the way through means playback is healthy again.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && recoverySkips > 0) {
                    Log.i(TAG, "Track finished normally — recovery counter reset")
                    recoverySkips = 0
                    healthyResetJob?.cancel()
                }
                bindCurrentTrackToTimeline()
                timeline?.onSeekOrTrackChange()
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                    onTrackChanged?.invoke()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    timeline?.onStopped()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                healthyResetJob?.cancel()
                com.avas.bedtime.util.SafeLog.e(TAG, "Playback error: ${error.errorCodeName}", error)
                onPlaybackError?.invoke(error.errorCodeName ?: "playback_error")
                recoverFromError()
            }
        })
    }

    fun setTracks(
        api: PlexApi,
        serverUrl: String,
        token: String,
        clientId: String,
        tracks: List<PlexApi.Track>
    ) {
        com.avas.bedtime.plex.PlexTransport.requireSafeForToken(serverUrl)
        this.tracks = tracks
        usingLocalDemo = false
        recoverySkips = 0
        httpDataSourceFactory.setDefaultRequestProperties(
            mapOf(
                "X-Plex-Token" to token,
                "X-Plex-Client-Identifier" to clientId.ifBlank { "ava-bedtime" },
                "X-Plex-Product" to PlexHeaders.PRODUCT,
                "X-Plex-Version" to PlexHeaders.VERSION,
                "X-Plex-Platform" to PlexHeaders.PLATFORM,
                "X-Plex-Device" to "Android",
                "X-Plex-Device-Name" to "Ava Bedtime",
                "Accept" to "*/*"
            )
        )
        timeline?.onStopped()
        timeline = PlexTimelineReporter(
            serverUrl = serverUrl,
            token = token,
            clientId = clientId,
            scope = scope
        )
        val mediaItems = tracks.map { track ->
            MediaItem.Builder()
                .setUri(api.streamUrl(serverUrl, track.partKey))
                .setMediaId(track.ratingKey)
                .setMediaMetadata(bedtimeMetadata(track.title, track.artist))
                .build()
        }
        player.repeatMode = Player.REPEAT_MODE_ALL
        player.setMediaItems(mediaItems, /* resetPosition = */ true)
        player.prepare()
        bindCurrentTrackToTimeline()
        player.play()
        timeline?.onPlaying()
        Log.i(TAG, "Playing ${tracks.size} Plex tracks (timeline reporting on)")
    }

    fun playDemoToneLoop(reason: OfflineReason = OfflineReason.Unreachable) {
        val firstFallback = !usingLocalDemo
        timeline?.onStopped()
        timeline = null
        tracks = emptyList()
        usingLocalDemo = true
        recoverySkips = 0
        val demo = OfflineDemoTone.file(appContext)
        val item = MediaItem.Builder()
            .setUri(Uri.fromFile(demo))
            .setMediaId("offline-demo")
            .setMediaMetadata(bedtimeMetadata("Offline bedtime tone", "Ava Bedtime"))
            .build()
        player.setMediaItem(item)
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.prepare()
        player.play()
        Log.i(TAG, "Local offline demo loop started (${demo.length()} bytes) reason=$reason")
        if (firstFallback) onOfflineFallback?.invoke(reason)
    }

    fun play() {
        player.play()
    }

    fun pause() {
        player.pause()
    }

    fun stopAndClear() {
        resumeJob?.cancel()
        healthyResetJob?.cancel()
        timeline?.onStopped()
        timeline = null
        tracks = emptyList()
        usingLocalDemo = false
        recoverySkips = 0
        runCatching {
            player.pause()
            player.stop()
            player.clearMediaItems()
        }
    }

    fun restartFromBeginning() {
        if (player.mediaItemCount == 0) return
        player.seekTo(0, 0L)
        bindCurrentTrackToTimeline()
        player.play()
        timeline?.onSeekOrTrackChange()
        Log.i(TAG, "Playlist restarted from beginning")
    }

    fun currentPositionMs(): Long = player.currentPosition.coerceAtLeast(0L)

    fun currentDurationMs(): Long = player.duration.coerceAtLeast(0L)

    fun release() {
        resumeJob?.cancel()
        healthyResetJob?.cancel()
        timeline?.onStopped()
        timeline = null
        player.release()
    }

    /**
     * After a recovery skip, [HEALTHY_PLAYBACK_RESET_MS] of uninterrupted playback forgives
     * earlier errors, so a few hiccups spread across a whole night don't add up to the cap.
     * Errors that keep coming (each within the window) still reach the cap and fall back.
     */
    private fun scheduleRecoveryReset() {
        healthyResetJob?.cancel()
        if (recoverySkips == 0 || usingLocalDemo) return
        healthyResetJob = scope.launch {
            delay(HEALTHY_PLAYBACK_RESET_MS)
            if (!usingLocalDemo && player.isPlaying && recoverySkips > 0) {
                Log.i(TAG, "Healthy playback for ${HEALTHY_PLAYBACK_RESET_MS / 1000}s — recovery counter reset (was $recoverySkips)")
                recoverySkips = 0
            }
        }
    }

    private fun recoverFromError() {
        if (usingLocalDemo) {
            playDemoToneLoop(OfflineReason.Playback)
            return
        }
        val count = player.mediaItemCount
        if (count <= 0 || recoverySkips >= MAX_RECOVERY_SKIPS) {
            Log.w(TAG, "Recovery cap reached ($recoverySkips) — offline demo")
            playDemoToneLoop(OfflineReason.Playback)
            return
        }
        recoverySkips++
        val next = (player.currentMediaItemIndex + 1) % count
        runCatching {
            player.seekTo(next, 0L)
            player.prepare()
            player.play()
            bindCurrentTrackToTimeline()
            timeline?.onSeekOrTrackChange()
            Log.i(TAG, "Recovered by skipping to index $next (skip #$recoverySkips)")
            // Start the forgiveness window even if the playing state did not toggle.
            scheduleRecoveryReset()
        }.onFailure {
            com.avas.bedtime.util.SafeLog.e(TAG, "Skip recovery failed — falling back to offline demo", it)
            playDemoToneLoop(OfflineReason.Playback)
        }
    }

    private fun bedtimeMetadata(title: String, artist: String?): MediaMetadata =
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist?.ifBlank { null } ?: "Ava Bedtime")
            .setAlbumTitle("Bedtime")
            .setArtworkData(artworkPng, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .build()

    private fun bindCurrentTrackToTimeline() {
        val reporter = timeline ?: return
        val index = player.currentMediaItemIndex
        val track = tracks.getOrNull(index) ?: return
        val duration = when {
            track.durationMs > 0L -> track.durationMs
            player.duration > 0L -> player.duration
            else -> 1L
        }
        reporter.attach(
            ratingKey = track.ratingKey,
            durationMs = duration,
            positionMs = { player.currentPosition.coerceAtLeast(0L) }
        )
    }

    companion object {
        private const val TAG = "PlaylistPlayer"
        private const val MAX_RECOVERY_SKIPS = 8
        private const val HEALTHY_PLAYBACK_RESET_MS = 30_000L

        private fun loadArtworkPng(context: Context): ByteArray {
            val size = (128 * context.resources.displayMetrics.density).toInt().coerceAtLeast(128)
            val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher)
                ?: ContextCompat.getDrawable(context, R.drawable.ic_notification)
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            if (drawable != null) {
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
            } else {
                canvas.drawColor(0xFF2E1F4A.toInt())
            }
            return try {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}

data class PlaylistProgress(
    val index: Int,
    val trackCount: Int,
    val title: String,
    val positionMs: Long
)

enum class OfflineReason {
    Unreachable,
    EmptyPlaylist,
    Auth,
    Playback,
    UnsafeUrl
}
