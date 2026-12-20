package com.hinnka.mycasting.core.media

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackState
import com.hinnka.mycasting.core.model.PlaybackStatus

/**
 * Low-memory Media3 ExoPlayer wrapper for DLNA and AirPlay URL video/audio playback
 * (HTTP progressive, HLS, DASH) with custom HTTP header support and live position reporting.
 *
 * All public methods are thread-safe and automatically marshal calls onto the Main Looper.
 */
@OptIn(UnstableApi::class)
class UrlMediaPlayer(
    context: Context,
    private val onPlaybackStateChanged: ((PlaybackState) -> Unit)? = null,
    private val onVideoSizeChanged: ((width: Int, height: Int) -> Unit)? = null,
    private val onPlaybackCompleted: (() -> Unit)? = null,
) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var player: ExoPlayer? = null
    private var boundSurface: Surface? = null
    private var boundSurfaceView: SurfaceView? = null
    private var currentVolume: Float = 1.0f
    private var isMuted: Boolean = false
    private var currentSpeed: Float = 1.0f
    private var lastErrorMessage: String? = null
    private var isPolling: Boolean = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isPolling) return
            emitStateOnMain()
            mainHandler.postDelayed(this, POSITION_POLL_INTERVAL_MS)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                stopPollingOnMain()
                emitStateOnMain(overrideStatus = PlaybackStatus.STOPPED)
                onPlaybackCompleted?.invoke()
            } else {
                emitStateOnMain()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                startPollingOnMain()
            } else {
                stopPollingOnMain()
            }
            emitStateOnMain()
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "ExoPlayer playback error: ${error.errorCodeName}", error)
            lastErrorMessage = error.localizedMessage ?: error.errorCodeName
            stopPollingOnMain()
            emitStateOnMain(overrideStatus = PlaybackStatus.ERROR)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                onVideoSizeChanged?.invoke(videoSize.width, videoSize.height)
            }
        }
    }

    fun setSurface(surface: Surface?) {
        runOnMain {
            boundSurface = surface
            boundSurfaceView = null
            player?.setVideoSurface(surface)
        }
    }

    fun setSurfaceView(surfaceView: SurfaceView?) {
        runOnMain {
            boundSurfaceView = surfaceView
            boundSurface = null
            player?.setVideoSurfaceView(surfaceView)
        }
    }

    fun playUrl(source: MediaSource.UrlMedia) {
        runOnMain {
            lastErrorMessage = null
            val exo = ensurePlayerOnMain()

            val httpFactory = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
                .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)
                .setUserAgent(source.headers["User-Agent"] ?: DEFAULT_USER_AGENT)

            if (source.headers.isNotEmpty()) {
                httpFactory.setDefaultRequestProperties(source.headers)
            }

            val dataSourceFactory = DefaultDataSource.Factory(appContext, httpFactory)
            val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)

            val itemBuilder = MediaItem.Builder().setUri(Uri.parse(source.url))
            source.mimeType?.takeIf { it.isNotBlank() }?.let { itemBuilder.setMimeType(it) }
            val mediaSource = mediaSourceFactory.createMediaSource(itemBuilder.build())

            exo.setMediaSource(mediaSource)
            if (source.startPositionMs > 0L) {
                exo.seekTo(source.startPositionMs)
            }
            exo.volume = if (isMuted) 0f else currentVolume
            exo.playbackParameters = PlaybackParameters(currentSpeed)
            exo.prepare()
            exo.playWhenReady = true
            startPollingOnMain()
            emitStateOnMain()
        }
    }

    fun play() {
        runOnMain {
            player?.play()
            emitStateOnMain()
        }
    }

    fun pause() {
        runOnMain {
            player?.pause()
            emitStateOnMain()
        }
    }

    fun seekTo(positionMs: Long) {
        runOnMain {
            player?.seekTo(positionMs.coerceAtLeast(0L))
            emitStateOnMain()
        }
    }

    fun setVolume(volume: Float) {
        runOnMain {
            currentVolume = volume.coerceIn(0f, 1f)
            if (!isMuted) {
                player?.volume = currentVolume
            }
            emitStateOnMain()
        }
    }

    fun setMuted(muted: Boolean) {
        runOnMain {
            isMuted = muted
            player?.volume = if (muted) 0f else currentVolume
            emitStateOnMain()
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        runOnMain {
            currentSpeed = speed.coerceIn(0.25f, 4.0f)
            player?.playbackParameters = PlaybackParameters(currentSpeed)
            emitStateOnMain()
        }
    }

    fun stop(onStopped: (() -> Unit)? = null) {
        runOnMain {
            stopPollingOnMain()
            player?.stop()
            player?.clearMediaItems()
            emitStateOnMain(overrideStatus = PlaybackStatus.STOPPED)
            onStopped?.invoke()
        }
    }

    /**
     * Stops playback and detaches the video Surface on Main before invoking [onDetached],
     * preventing Surface producer conflicts when preempting URL playback with RawStreamMedia.
     */
    fun stopAndDetachSurface(onDetached: (() -> Unit)? = null) {
        runOnMain {
            stopPollingOnMain()
            boundSurface = null
            boundSurfaceView = null
            player?.let { exo ->
                exo.stop()
                exo.clearMediaItems()
                exo.setVideoSurface(null)
            }
            onDetached?.invoke()
        }
    }

    fun release() {
        runOnMain {
            stopPollingOnMain()
            player?.removeListener(playerListener)
            player?.release()
            player = null
            boundSurface = null
            boundSurfaceView = null
        }
    }

    private fun ensurePlayerOnMain(): ExoPlayer {
        player?.let { return it }

        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val targetBufferBytes = if (activityManager?.isLowRamDevice == true) {
            LOW_RAM_TARGET_BUFFER_BYTES
        } else {
            STANDARD_TARGET_BUFFER_BYTES
        }

        // Tuned specifically for low-RAM Android TV & projector devices
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setBufferDurationsMs(
                MIN_BUFFER_MS,
                MAX_BUFFER_MS,
                BUFFER_FOR_PLAYBACK_MS,
                BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            )
            .setTargetBufferBytes(targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)

        val exo = ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .build()

        exo.addListener(playerListener)
        boundSurfaceView?.let { exo.setVideoSurfaceView(it) }
            ?: boundSurface?.let { exo.setVideoSurface(it) }

        player = exo
        return exo
    }

    private fun startPollingOnMain() {
        if (isPolling) return
        isPolling = true
        mainHandler.postDelayed(pollRunnable, POSITION_POLL_INTERVAL_MS)
    }

    private fun stopPollingOnMain() {
        isPolling = false
        mainHandler.removeCallbacks(pollRunnable)
    }

    private fun emitStateOnMain(overrideStatus: PlaybackStatus? = null) {
        val exo = player
        val status = overrideStatus ?: when {
            exo == null -> PlaybackStatus.IDLE
            exo.playerError != null -> PlaybackStatus.ERROR
            exo.playbackState == Player.STATE_BUFFERING -> PlaybackStatus.BUFFERING
            exo.playbackState == Player.STATE_ENDED -> PlaybackStatus.STOPPED
            exo.playbackState == Player.STATE_READY && exo.isPlaying -> PlaybackStatus.PLAYING
            exo.playbackState == Player.STATE_READY && !exo.playWhenReady -> PlaybackStatus.PAUSED
            exo.playbackState == Player.STATE_READY -> PlaybackStatus.BUFFERING
            else -> PlaybackStatus.IDLE
        }

        val duration = exo?.duration?.takeIf { it != C.TIME_UNSET && it >= 0L } ?: 0L
        val position = exo?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val buffered = exo?.bufferedPosition?.coerceAtLeast(0L) ?: 0L

        onPlaybackStateChanged?.invoke(
            PlaybackState(
                status = status,
                positionMs = position,
                durationMs = duration,
                bufferedPositionMs = buffered,
                volume = currentVolume,
                muted = isMuted,
                playbackSpeed = currentSpeed,
                errorMessage = lastErrorMessage,
            ),
        )
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "UrlMediaPlayer"
        private const val POSITION_POLL_INTERVAL_MS = 500L
        private const val HTTP_CONNECT_TIMEOUT_MS = 10_000
        private const val HTTP_READ_TIMEOUT_MS = 15_000
        private const val MIN_BUFFER_MS = 5_000
        private const val MAX_BUFFER_MS = 20_000
        private const val BUFFER_FOR_PLAYBACK_MS = 1_500
        private const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 3_000
        private const val LOW_RAM_TARGET_BUFFER_BYTES = 10 * 1024 * 1024 // 10 MB cap on low-RAM projectors
        private const val STANDARD_TARGET_BUFFER_BYTES = 16 * 1024 * 1024 // 16 MB cap on standard TV boxes
        private const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Linux; Android TV) MyCasting/1.0 ExoPlayer"
    }
}
