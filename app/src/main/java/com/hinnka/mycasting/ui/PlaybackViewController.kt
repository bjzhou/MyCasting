package com.hinnka.mycasting.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.hinnka.mycasting.R
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.CastSession
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackStatus
import com.hinnka.mycasting.core.settings.SettingsRepository
import com.hinnka.mycasting.ui.util.AspectRatioCalculator
import com.hinnka.mycasting.ui.util.DoubleBackExitGuard
import com.hinnka.mycasting.ui.util.UiFormatters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/**
 * Controls the fullscreen video/mirroring SurfaceView stage, downsampled PhotoMedia renderer,
 * auto-hiding Playback OSD (4s timeout), toggleable StreamStats HUD, and TV remote controls.
 */
class PlaybackViewController(
    private val rootView: View,
    private val sessionManager: CastSessionManager,
    private val mediaPipeline: MediaPipelineHost,
    private val settingsRepository: SettingsRepository,
    private val uiScope: CoroutineScope,
    private val onShowFloatingBanner: (String, Long) -> Unit,
    private val onHideFloatingBanner: () -> Unit,
) {
    private val context: Context = rootView.context
    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    // Stage views
    private val surfaceView: SurfaceView = rootView.findViewById(R.id.video_surface_view)
    private val photoImageView: ImageView = rootView.findViewById(R.id.photo_image_view)
    private val statusOverlay: LinearLayout = rootView.findViewById(R.id.playback_status_overlay)
    private val loadingSpinner: ProgressBar = rootView.findViewById(R.id.pb_playback_loading)
    private val tvStatusMessage: TextView = rootView.findViewById(R.id.tv_playback_status_message)

    // Auto-hiding OSD views
    private val osdContainer: View = rootView.findViewById(R.id.playback_osd_container)
    private val tvOsdProtocol: TextView = rootView.findViewById(R.id.tv_osd_protocol)
    private val tvOsdTitle: TextView = rootView.findViewById(R.id.tv_osd_title)
    private val tvOsdClient: TextView = rootView.findViewById(R.id.tv_osd_client)
    private val btnOsdStatsToggle: View = rootView.findViewById(R.id.btn_osd_stats_toggle)

    private val ivOsdPlayPause: ImageView = rootView.findViewById(R.id.iv_osd_play_pause)
    private val tvOsdPlaybackStatus: TextView = rootView.findViewById(R.id.tv_osd_playback_status)
    private val seekBarProgress: SeekBar = rootView.findViewById(R.id.seekbar_osd_progress)
    private val tvOsdTime: TextView = rootView.findViewById(R.id.tv_osd_time)
    private val tvOsdSyncDelay: TextView = rootView.findViewById(R.id.tv_osd_sync_delay)
    private val ivOsdVolume: ImageView = rootView.findViewById(R.id.iv_osd_volume)
    private val tvOsdVolume: TextView = rootView.findViewById(R.id.tv_osd_volume)
    private val tvOsdHints: TextView = rootView.findViewById(R.id.tv_osd_hints)

    // Live StreamStats HUD
    private val statsHud: View = rootView.findViewById(R.id.stream_stats_hud)
    private val tvHudDecoderBadge: TextView = rootView.findViewById(R.id.tv_hud_decoder_badge)
    private val tvHudBody: TextView = rootView.findViewById(R.id.tv_hud_body)

    private val doubleBackExitGuard = DoubleBackExitGuard(DoubleBackExitGuard.DEFAULT_WINDOW_MS)

    private var activeSession: CastSession? = null
    private var lastSessionId: String? = null
    private var lastPhotoSource: MediaSource.PhotoMedia? = null
    private var videoWidth: Int = 0
    private var videoHeight: Int = 0
    private var statsHudVisible: Boolean = false

    private var osdHideJob: Job? = null
    private var photoLoadJob: Job? = null

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            mediaPipeline.attachSurface(holder.surface)
            applyAspectRatio()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            applyAspectRatio()
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            mediaPipeline.detachSurface(holder.surface)
        }
    }

    init {
        surfaceView.holder.addCallback(surfaceCallback)
        rootView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyAspectRatio()
        }
        btnOsdStatsToggle.setOnClickListener {
            toggleStatsHud()
        }
    }

    fun show() {
        if (rootView.visibility != View.VISIBLE) {
            rootView.visibility = View.VISIBLE
            showOsdTemporarily()
        }
    }

    fun hideAndReset() {
        osdHideJob?.cancel()
        photoLoadJob?.cancel()
        activeSession = null
        lastSessionId = null
        lastPhotoSource = null
        videoWidth = 0
        videoHeight = 0
        statsHudVisible = false
        doubleBackExitGuard.reset()

        osdContainer.visibility = View.GONE
        statsHud.visibility = View.GONE
        statusOverlay.visibility = View.GONE
        photoImageView.setImageDrawable(null)
        photoImageView.visibility = View.GONE
        surfaceView.visibility = View.GONE
        rootView.visibility = View.GONE
    }

    fun updateVideoSize(width: Int, height: Int) {
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        applyAspectRatio()
    }

    fun updateBtSyncDelay(delayMs: Int) {
        val session = activeSession ?: return
        if (session.protocol != CastProtocol.LAN_MIRROR) return
        tvOsdSyncDelay.text = UiFormatters.formatBtSyncDelayBadge(delayMs)
        if (statsHudVisible) {
            renderStatsHud(session)
        }
    }

    fun render(session: CastSession) {
        val isNewSession = session.sessionId != lastSessionId
        activeSession = session
        lastSessionId = session.sessionId

        if (isNewSession) {
            doubleBackExitGuard.reset()
            showOsdTemporarily()
        }

        when (val source = session.mediaSource) {
            is MediaSource.PhotoMedia -> renderPhotoMode(session, source)
            is MediaSource.UrlMedia -> renderVideoMode(session, isUrlMedia = true)
            is MediaSource.RawStreamMedia -> renderVideoMode(session, isUrlMedia = false)
        }

        renderOsd(session)
        if (statsHudVisible) {
            renderStatsHud(session)
        }
    }

    fun handleKeyDown(keyCode: Int): Boolean {
        val session = activeSession ?: return false
        val isUrlMedia = session.mediaSource is MediaSource.UrlMedia

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            -> {
                if (isUrlMedia) {
                    togglePlayPause(session)
                    showOsdTemporarily()
                } else {
                    toggleOsd()
                }
                true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (isUrlMedia) {
                    togglePlayPause(session)
                }
                showOsdTemporarily()
                true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (isUrlMedia) {
                    sessionManager.dispatchCommand(PlaybackCommand.Play)
                }
                showOsdTemporarily()
                true
            }

            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (isUrlMedia) {
                    sessionManager.dispatchCommand(PlaybackCommand.Pause)
                }
                showOsdTemporarily()
                true
            }

            KeyEvent.KEYCODE_MEDIA_STOP -> {
                onHideFloatingBanner()
                sessionManager.stopActiveSession()
                true
            }

            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND,
            -> {
                if (isUrlMedia) {
                    seekRelative(session, -SEEK_STEP_MS)
                    showOsdTemporarily()
                } else if (session.protocol == CastProtocol.LAN_MIRROR && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    adjustBtSyncDelay(-AppSettings.BT_SYNC_DELAY_STEP_MS)
                } else {
                    showOsdTemporarily()
                }
                true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            -> {
                if (isUrlMedia) {
                    seekRelative(session, SEEK_STEP_MS)
                    showOsdTemporarily()
                } else if (session.protocol == CastProtocol.LAN_MIRROR && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    adjustBtSyncDelay(AppSettings.BT_SYNC_DELAY_STEP_MS)
                } else {
                    showOsdTemporarily()
                }
                true
            }

            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_VOLUME_UP,
            -> {
                adjustVolume(session, raise = true)
                showOsdTemporarily()
                true
            }

            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            -> {
                adjustVolume(session, raise = false)
                showOsdTemporarily()
                true
            }

            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_MUTE,
            -> {
                toggleMute(session)
                showOsdTemporarily()
                true
            }

            KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_MENU,
            -> {
                toggleStatsHud()
                true
            }

            else -> false
        }
    }

    fun handleBackPressed() {
        if (doubleBackExitGuard.onBackPressed()) {
            onHideFloatingBanner()
            sessionManager.stopActiveSession()
        } else {
            onShowFloatingBanner(
                context.getString(R.string.playback_double_back_exit),
                DoubleBackExitGuard.DEFAULT_WINDOW_MS,
            )
        }
    }

    private fun renderVideoMode(session: CastSession, isUrlMedia: Boolean) {
        if (photoImageView.visibility != View.GONE) {
            photoLoadJob?.cancel()
            lastPhotoSource = null
            photoImageView.setImageDrawable(null)
            photoImageView.visibility = View.GONE
        }
        if (surfaceView.visibility != View.VISIBLE) {
            surfaceView.visibility = View.VISIBLE
        }

        if (isUrlMedia) {
            when (session.playbackState.status) {
                PlaybackStatus.BUFFERING -> {
                    statusOverlay.visibility = View.VISIBLE
                    loadingSpinner.visibility = View.VISIBLE
                    tvStatusMessage.setText(R.string.playback_buffering)
                }
                PlaybackStatus.ERROR -> {
                    statusOverlay.visibility = View.VISIBLE
                    loadingSpinner.visibility = View.GONE
                    tvStatusMessage.text = session.playbackState.errorMessage?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.playback_state_error)
                }
                else -> {
                    statusOverlay.visibility = View.GONE
                }
            }
        } else {
            statusOverlay.visibility = View.GONE
        }
    }

    private fun renderPhotoMode(session: CastSession, source: MediaSource.PhotoMedia) {
        if (surfaceView.visibility != View.GONE) {
            surfaceView.visibility = View.GONE
        }
        if (photoImageView.visibility != View.VISIBLE) {
            photoImageView.visibility = View.VISIBLE
        }

        if (source == lastPhotoSource) return
        lastPhotoSource = source

        photoLoadJob?.cancel()
        statusOverlay.visibility = View.VISIBLE
        loadingSpinner.visibility = View.VISIBLE
        tvStatusMessage.setText(R.string.playback_loading_photo)

        val targetW = rootView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val targetH = rootView.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels

        photoLoadJob = uiScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                loadDownsampledBitmap(source, targetW, targetH)
            }
            if (!isActive || activeSession?.sessionId != session.sessionId) {
                bitmap?.recycle()
                return@launch
            }
            if (bitmap != null) {
                photoImageView.setImageBitmap(bitmap)
                statusOverlay.visibility = View.GONE
            } else {
                statusOverlay.visibility = View.VISIBLE
                loadingSpinner.visibility = View.GONE
                tvStatusMessage.setText(R.string.playback_photo_error)
            }
        }
    }

    private fun loadDownsampledBitmap(
        source: MediaSource.PhotoMedia,
        reqWidth: Int,
        reqHeight: Int,
    ): Bitmap? {
        return try {
            val rawBytes = source.imageBytes ?: fetchImageBytes(source.imageUrl, source.headers) ?: return null
            if (rawBytes.isEmpty()) return null

            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
                return null
            }

            val sampleSize = AspectRatioCalculator.calculateSampleSize(
                srcWidth = boundsOpts.outWidth,
                srcHeight = boundsOpts.outHeight,
                reqWidth = reqWidth.coerceAtMost(MAX_PHOTO_DECODE_DIM),
                reqHeight = reqHeight.coerceAtMost(MAX_PHOTO_DECODE_DIM),
            )
            val preferRgb565 = source.mimeType.equals("image/jpeg", ignoreCase = true) ||
                source.mimeType.equals("image/jpg", ignoreCase = true)

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = if (preferRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
        } catch (oom: OutOfMemoryError) {
            Log.e(TAG, "OOM decoding cast photo", oom)
            null
        } catch (e: Exception) {
            Log.w(TAG, "Failed loading cast photo", e)
            null
        }
    }

    private fun fetchImageBytes(urlStr: String?, headers: Map<String, String>): ByteArray? {
        if (urlStr.isNullOrBlank()) return null
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = PHOTO_HTTP_TIMEOUT_MS
                readTimeout = PHOTO_HTTP_TIMEOUT_MS
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_PHOTO_BYTES) {
                        Log.w(TAG, "Photo exceeded $MAX_PHOTO_BYTES byte cap; aborting download")
                        return null
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed downloading photo URL", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun renderOsd(session: CastSession) {
        val isLanMirror = session.protocol == CastProtocol.LAN_MIRROR
        tvOsdProtocol.text = session.protocol.displayName

        val title = when (val src = session.mediaSource) {
            is MediaSource.UrlMedia -> src.title.ifBlank { session.protocol.displayName }
            is MediaSource.RawStreamMedia -> context.getString(
                if (isLanMirror) R.string.playback_lan_mirror_title else R.string.playback_mirroring_title,
            )
            is MediaSource.PhotoMedia -> src.title.ifBlank { context.getString(R.string.playback_photo_title) }
        }
        tvOsdTitle.text = title
        tvOsdClient.text = session.clientName.ifBlank { session.clientAddress }

        val playback = session.playbackState
        val isUrlMedia = session.mediaSource is MediaSource.UrlMedia

        if (isUrlMedia) {
            ivOsdPlayPause.visibility = View.VISIBLE
            tvOsdPlaybackStatus.visibility = View.VISIBLE
            seekBarProgress.visibility = View.VISIBLE
            tvOsdTime.visibility = View.VISIBLE
            tvOsdSyncDelay.visibility = View.GONE
            tvOsdHints.setText(R.string.playback_osd_hint_url)

            val isPaused = playback.status == PlaybackStatus.PAUSED
            ivOsdPlayPause.setImageResource(if (isPaused) R.drawable.ic_play else R.drawable.ic_pause)
            tvOsdPlaybackStatus.setText(
                when (playback.status) {
                    PlaybackStatus.PAUSED -> R.string.playback_state_paused
                    PlaybackStatus.BUFFERING -> R.string.playback_state_buffering
                    PlaybackStatus.ERROR -> R.string.playback_state_error
                    else -> R.string.playback_state_playing
                },
            )

            val duration = playback.durationMs
            if (duration > 0L) {
                val progress = ((playback.positionMs.coerceIn(0L, duration) * 1000L) / duration).toInt()
                val buffered = ((playback.bufferedPositionMs.coerceIn(0L, duration) * 1000L) / duration).toInt()
                seekBarProgress.progress = progress
                seekBarProgress.secondaryProgress = buffered
            } else {
                seekBarProgress.progress = 0
                seekBarProgress.secondaryProgress = 0
            }
            tvOsdTime.text = UiFormatters.formatProgressPair(playback.positionMs, playback.durationMs)
        } else {
            ivOsdPlayPause.visibility = View.GONE
            tvOsdPlaybackStatus.visibility = View.GONE
            seekBarProgress.visibility = View.GONE
            tvOsdTime.visibility = View.GONE
            if (isLanMirror) {
                tvOsdSyncDelay.visibility = View.VISIBLE
                tvOsdSyncDelay.text = UiFormatters.formatBtSyncDelayBadge(
                    settingsRepository.settings.value.btAudioSyncDelayMs,
                )
                tvOsdHints.setText(R.string.playback_osd_hint_lan_mirror)
            } else {
                tvOsdSyncDelay.visibility = View.GONE
                tvOsdHints.setText(R.string.playback_osd_hint_mirror)
            }
        }

        // Volume & Mute indicator
        val isMuted = playback.muted || isSystemStreamMuted()
        val volumePercent = (resolveDisplayVolume(playback.volume) * 100f).roundToInt().coerceIn(0, 100)
        ivOsdVolume.setImageResource(if (isMuted) R.drawable.ic_volume_mute else R.drawable.ic_volume)
        tvOsdVolume.text = if (isMuted) {
            context.getString(R.string.playback_muted)
        } else {
            context.getString(R.string.playback_volume_format, volumePercent)
        }
    }

    private fun renderStatsHud(session: CastSession) {
        val btSyncDelayMs = if (session.protocol == CastProtocol.LAN_MIRROR) {
            settingsRepository.settings.value.btAudioSyncDelayMs
        } else {
            null
        }
        val model = UiFormatters.formatStreamStatsHud(
            stats = session.streamStats,
            btSyncDelayMs = btSyncDelayMs,
        )
        tvHudDecoderBadge.text = model.decoderBadgeText
        tvHudDecoderBadge.setTextColor(
            ContextCompat.getColor(
                context,
                if (model.isHardwareAccelerated) R.color.status_ready else R.color.status_starting,
            ),
        )
        tvHudBody.text = model.formattedBody
    }

    private fun toggleStatsHud() {
        statsHudVisible = !statsHudVisible
        statsHud.visibility = if (statsHudVisible) View.VISIBLE else View.GONE
        if (statsHudVisible) {
            activeSession?.let { renderStatsHud(it) }
        }
    }

    private fun toggleOsd() {
        if (osdContainer.visibility == View.VISIBLE) {
            osdHideJob?.cancel()
            osdContainer.visibility = View.GONE
        } else {
            showOsdTemporarily()
        }
    }

    private fun showOsdTemporarily() {
        osdContainer.visibility = View.VISIBLE
        activeSession?.let { renderOsd(it) }
        osdHideJob?.cancel()
        osdHideJob = uiScope.launch {
            delay(OSD_AUTO_HIDE_MS)
            osdContainer.visibility = View.GONE
        }
    }

    private fun togglePlayPause(session: CastSession) {
        val command = if (session.playbackState.status == PlaybackStatus.PAUSED) {
            PlaybackCommand.Play
        } else {
            PlaybackCommand.Pause
        }
        sessionManager.dispatchCommand(command)
    }

    private fun seekRelative(session: CastSession, deltaMs: Long) {
        val current = session.playbackState.positionMs
        val duration = session.playbackState.durationMs
        val rawTarget = (current + deltaMs).coerceAtLeast(0L)
        val clamped = if (duration > 0L) rawTarget.coerceAtMost(duration) else rawTarget
        sessionManager.dispatchCommand(PlaybackCommand.SeekTo(clamped))
    }

    private fun adjustBtSyncDelay(deltaMs: Int) {
        var updatedDelayMs = settingsRepository.settings.value.btAudioSyncDelayMs
        settingsRepository.update { current ->
            val next = UiFormatters.stepBtSyncDelay(current.btAudioSyncDelayMs, deltaMs)
            updatedDelayMs = next
            current.copy(btAudioSyncDelayMs = next)
        }
        onShowFloatingBanner(
            UiFormatters.formatBtSyncDelayBanner(updatedDelayMs, deltaMs),
            BT_SYNC_BANNER_DURATION_MS,
        )
        activeSession?.let { session ->
            if (osdContainer.visibility == View.VISIBLE) {
                renderOsd(session)
            }
            if (statsHudVisible) {
                renderStatsHud(session)
            }
        }
    }

    private fun adjustVolume(session: CastSession, raise: Boolean) {
        val am = audioManager
        if (am != null) {
            val direction = if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            runCatching {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
            }
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
            val normalized = current.toFloat() / max.toFloat()
            val mutedNow = isSystemStreamMuted()
            // Keep player software gain at unity (1.0f); reflect STREAM_MUSIC level in PlaybackState only
            sessionManager.updatePlaybackState(session.sessionId) {
                it.copy(volume = normalized, muted = mutedNow)
            }
        } else {
            val prev = session.playbackState.volume
            val next = (prev + if (raise) 0.1f else -0.1f).coerceIn(0f, 1f)
            sessionManager.dispatchCommand(PlaybackCommand.SetVolume(next))
        }
    }

    private fun toggleMute(session: CastSession) {
        val am = audioManager
        val nextMuted = !(session.playbackState.muted || isSystemStreamMuted())
        if (am != null) {
            runCatching {
                val direction = if (nextMuted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
            }
            sessionManager.updatePlaybackState(session.sessionId) {
                it.copy(muted = nextMuted)
            }
        } else {
            sessionManager.dispatchCommand(PlaybackCommand.SetMute(nextMuted))
        }
    }

    private fun isSystemStreamMuted(): Boolean {
        val am = audioManager ?: return false
        return runCatching { am.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)
    }

    private fun resolveDisplayVolume(sessionVolume: Float): Float {
        val am = audioManager ?: return sessionVolume
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return sessionVolume
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (current.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    private fun applyAspectRatio() {
        val containerW = rootView.width
        val containerH = rootView.height
        if (containerW <= 0 || containerH <= 0) return

        val fit = AspectRatioCalculator.calculateFit(containerW, containerH, videoWidth, videoHeight)
        val params = surfaceView.layoutParams ?: ViewGroup.LayoutParams(fit.width, fit.height)
        if (params.width != fit.width || params.height != fit.height) {
            params.width = fit.width
            params.height = fit.height
            surfaceView.layoutParams = params
        }
    }

    companion object {
        private const val TAG = "PlaybackViewController"
        private const val OSD_AUTO_HIDE_MS = 4_000L
        private const val BT_SYNC_BANNER_DURATION_MS = 2_400L
        private const val SEEK_STEP_MS = 10_000L
        private const val PHOTO_HTTP_TIMEOUT_MS = 10_000
        private const val MAX_PHOTO_BYTES = 20 * 1024 * 1024
        private const val MAX_PHOTO_DECODE_DIM = 1920
    }
}
