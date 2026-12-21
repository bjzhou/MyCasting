package com.hinnka.mycasting.core.media

import android.content.Context
import android.view.Surface
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.model.AudioCodec
import com.hinnka.mycasting.core.model.CastSession
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackStatus
import com.hinnka.mycasting.core.settings.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates the shared rendering Surface, [LowLatencyVideoDecoder], [LowLatencyAudioPlayer],
 * and [UrlMediaPlayer] across all casting protocols and the TV playback UI.
 *
 * Protocols submit raw video/audio frames or start [MediaSource.UrlMedia] sessions via
 * [CastSessionManager]; the UI only needs to attach/detach its [Surface] and observe [videoSize].
 */
class MediaPipelineHost(
    context: Context,
    private val sessionManager: CastSessionManager,
    private val settingsRepository: SettingsRepository,
    val bufferPool: ByteBufferPool = ByteBufferPool(),
) {

    private val _videoSize = MutableStateFlow(0 to 0)
    val videoSize: StateFlow<Pair<Int, Int>> = _videoSize.asStateFlow()

    @Volatile
    private var attachedSurface: Surface? = null

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeUrlSessionId: String? = null

    val videoDecoder: LowLatencyVideoDecoder = LowLatencyVideoDecoder(
        bufferPool = bufferPool,
        onVideoSizeChanged = { w, h -> _videoSize.value = w to h },
        onStatsUpdated = { stats ->
            val sid = activeSessionId ?: return@LowLatencyVideoDecoder
            sessionManager.updateStreamStats(
                sid,
                stats.copy(audioUnderruns = audioPlayer.underrunCount),
            )
        },
        onKeyFrameRequested = {
            sessionManager.dispatchCommand(PlaybackCommand.RequestKeyFrame)
        },
    )

    val audioPlayer: LowLatencyAudioPlayer = LowLatencyAudioPlayer()

    val urlPlayer: UrlMediaPlayer = UrlMediaPlayer(
        context = context.applicationContext,
        onPlaybackStateChanged = { playbackState ->
            val sid = activeUrlSessionId ?: return@UrlMediaPlayer
            if (sid == activeSessionId) {
                sessionManager.updatePlaybackState(sid) { playbackState }
            }
        },
        onVideoSizeChanged = { w, h -> _videoSize.value = w to h },
    )

    init {
        sessionManager.setLocalCommandHandler(::handleLocalCommand)
        sessionManager.addLifecycleListener(::onSessionChanged)
    }

    fun attachSurface(surface: Surface) {
        attachedSurface = surface
        when (sessionManager.state.value.activeSession?.mediaSource) {
            is MediaSource.RawStreamMedia -> {
                val targetSessionId = activeSessionId
                urlPlayer.stopAndDetachSurface {
                    if (attachedSurface === surface && activeSessionId == targetSessionId &&
                        sessionManager.state.value.activeSession?.mediaSource is MediaSource.RawStreamMedia
                    ) {
                        videoDecoder.attachSurface(surface)
                    }
                }
            }
            is MediaSource.UrlMedia -> {
                videoDecoder.detachSurface()
                urlPlayer.setSurface(surface)
            }
            else -> {
                // Keep surface reference so next session attaches immediately
                urlPlayer.setSurface(surface)
            }
        }
    }

    fun detachSurface(surface: Surface) {
        if (attachedSurface === surface) {
            attachedSurface = null
        }
        videoDecoder.detachSurface(surface)
        urlPlayer.setSurface(null)
    }

    /**
     * Configures and starts raw mirroring video/audio decoding for the active session.
     */
    fun startRawStream(
        source: MediaSource.RawStreamMedia,
        audioSpecificConfig: ByteArray? = null,
    ) {
        val settings = settingsRepository.settings.value
        val targetSessionId = activeSessionId
        activeUrlSessionId = null

        videoDecoder.configure(
            codec = source.videoCodec,
            width = source.width,
            height = source.height,
            fps = source.fps,
            preferHardware = settings.preferHardwareDecode,
            lowLatencyMode = settings.lowLatencyMode && source.lowLatency,
        )
        videoDecoder.start()

        // Ensure ExoPlayer fully detaches from Surface on Main BEFORE MediaCodec attaches
        urlPlayer.stopAndDetachSurface {
            val surf = attachedSurface
            if (surf != null && activeSessionId == targetSessionId &&
                sessionManager.state.value.activeSession?.mediaSource is MediaSource.RawStreamMedia
            ) {
                videoDecoder.attachSurface(surf)
            }
        }

        val audioCodec = source.audioCodec
        if (audioCodec != null) {
            audioPlayer.start(
                codec = audioCodec,
                sampleRate = source.audioSampleRate,
                channelCount = source.audioChannels,
                lowLatencyMode = settings.lowLatencyMode && source.lowLatency,
                audioSpecificConfig = audioSpecificConfig,
            )
        } else {
            audioPlayer.stop()
        }
    }

    fun submitVideoAccessUnit(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        ptsUs: Long,
        isAvcc: Boolean = false,
    ) {
        videoDecoder.submitAccessUnit(data, offset, length, ptsUs, isAvcc)
    }

    /**
     * Reconfigures the active raw video decoder when a mirroring stream changes resolution
     * mid-session (e.g. AirPlay portrait <-> landscape switch). No-op when dimensions match.
     */
    fun reconfigureVideoDimensions(width: Int, height: Int) {
        if (width < 16 || height < 16) return
        val source = sessionManager.state.value.activeSession?.mediaSource as? MediaSource.RawStreamMedia ?: return
        val settings = settingsRepository.settings.value
        videoDecoder.configure(
            codec = source.videoCodec,
            width = width,
            height = height,
            fps = source.fps,
            preferHardware = settings.preferHardwareDecode,
            lowLatencyMode = settings.lowLatencyMode && source.lowLatency,
        )
    }

    fun submitAudioPcm(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        audioPlayer.writePcm(data, offset, length)
    }

    fun submitAudioCompressed(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        ptsUs: Long = 0L,
    ) {
        audioPlayer.writeCompressedAudio(data, offset, length, ptsUs)
    }

    fun configureAudioOnly(
        codec: AudioCodec,
        sampleRate: Int,
        channels: Int,
        audioSpecificConfig: ByteArray? = null,
    ) {
        val lowLatency = settingsRepository.settings.value.lowLatencyMode
        audioPlayer.start(codec, sampleRate, channels, lowLatency, audioSpecificConfig)
    }

    fun trimMemory(critical: Boolean) {
        if (critical) bufferPool.clear() else bufferPool.trim()
    }

    fun release() {
        videoDecoder.stop()
        audioPlayer.stop()
        urlPlayer.release()
        bufferPool.clear()
    }

    private fun onSessionChanged(previous: CastSession?, current: CastSession?) {
        activeSessionId = current?.sessionId

        if (current == null) {
            activeUrlSessionId = null
            videoDecoder.stop()
            audioPlayer.stop()
            urlPlayer.stopAndDetachSurface()
            bufferPool.trim()
            _videoSize.value = 0 to 0
            return
        }

        val sourceChanged = previous?.sessionId != current.sessionId || previous.mediaSource != current.mediaSource
        if (!sourceChanged) return

        when (val source = current.mediaSource) {
            is MediaSource.UrlMedia -> {
                videoDecoder.stop()
                audioPlayer.stop()
                activeUrlSessionId = current.sessionId
                attachedSurface?.let { urlPlayer.setSurface(it) }
                urlPlayer.playUrl(source)
            }

            is MediaSource.RawStreamMedia -> {
                activeUrlSessionId = null
                startRawStream(source)
                sessionManager.updatePlaybackState(current.sessionId) {
                    it.copy(status = PlaybackStatus.PLAYING)
                }
            }

            is MediaSource.PhotoMedia -> {
                activeUrlSessionId = null
                videoDecoder.stop()
                audioPlayer.stop()
                urlPlayer.stopAndDetachSurface()
                sessionManager.updatePlaybackState(current.sessionId) {
                    it.copy(status = PlaybackStatus.PLAYING)
                }
            }
        }
    }

    private fun handleLocalCommand(session: CastSession, command: PlaybackCommand): Boolean {
        return when (session.mediaSource) {
            is MediaSource.UrlMedia -> {
                when (command) {
                    PlaybackCommand.Play -> urlPlayer.play()
                    PlaybackCommand.Pause -> urlPlayer.pause()
                    PlaybackCommand.Stop -> urlPlayer.stop()
                    is PlaybackCommand.SeekTo -> urlPlayer.seekTo(command.positionMs)
                    is PlaybackCommand.SetVolume -> urlPlayer.setVolume(command.volume)
                    is PlaybackCommand.SetMute -> urlPlayer.setMuted(command.muted)
                    is PlaybackCommand.SetPlaybackSpeed -> urlPlayer.setPlaybackSpeed(command.speed)
                    PlaybackCommand.RequestKeyFrame -> return false
                }
                true
            }

            is MediaSource.RawStreamMedia -> {
                when (command) {
                    is PlaybackCommand.SetVolume -> {
                        audioPlayer.setVolume(command.volume)
                        sessionManager.updatePlaybackState(session.sessionId) {
                            it.copy(volume = command.volume.coerceIn(0f, 1f))
                        }
                        true
                    }
                    is PlaybackCommand.SetMute -> {
                        audioPlayer.setMuted(command.muted)
                        sessionManager.updatePlaybackState(session.sessionId) {
                            it.copy(muted = command.muted)
                        }
                        true
                    }
                    PlaybackCommand.Stop -> {
                        videoDecoder.stop()
                        audioPlayer.stop()
                        true
                    }
                    else -> false
                }
            }

            is MediaSource.PhotoMedia -> {
                command is PlaybackCommand.Stop
            }
        }
    }
}
