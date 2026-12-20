package com.hinnka.mycasting.sender.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin specification for a single encoder configuration attempt, allowing deterministic
 * unit verification of bitrate control (`CBR` -> `VBR` fallback) and hardware FPS capping keys.
 */
data class EncoderFormatSpec(
    val tierName: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val iFrameIntervalSec: Int,
    val repeatPreviousFrameAfterUs: Long,
    val bitrateMode: Int?,
    val maxFpsToEncoder: Float?,
    val captureRate: Int?,
    val operatingRate: Int?,
    val maxBFrames: Int?,
    val priority: Int?,
    val latency: Int?
)

/**
 * Video-only hardware H.264 (`video/avc`) surface encoder configured for ultra-low-latency LAN mirroring.
 *
 * Strictly encodes video frames from [inputSurface] (zero audio capture).
 * Enforces hardware FPS capping (`KEY_MAX_FPS_TO_ENCODER` on API 29+) and `BITRATE_MODE_CBR`
 * (with clean fallback if a device codec rejects CBR) to prevent 90/120/144 Hz scrolling spikes.
 * Emits Annex-B SPS/PPS via [onVideoConfig] (including right before every IDR) and Annex-B access
 * units via [onVideoFrame].
 */
class HardwareVideoEncoder(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    private val onVideoConfig: (ByteArray) -> Unit,
    private val onVideoFrame: (data: ByteArray, ptsUs: Long, isKeyFrame: Boolean) -> Unit,
    private val onError: (Throwable) -> Unit
) {

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var drainThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    @Volatile
    private var lastConfigBytes: ByteArray? = null

    val inputSurface: Surface
        get() = checkNotNull(surface) { "Encoder not started" }

    fun start(): Surface {
        check(!released.get()) { "Encoder already released" }
        val encoder = createAndConfigureCodec()
        val createdSurface = encoder.createInputSurface()
        encoder.start()

        codec = encoder
        surface = createdSurface
        running.set(true)

        drainThread = Thread(::drainLoop, "MyCastVideoEncoder").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        return createdSurface
    }

    fun requestSyncFrame() {
        val activeCodec = codec ?: return
        if (!running.get()) return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            activeCodec.setParameters(params)
        } catch (e: Exception) {
            Log.w(TAG, "requestSyncFrame failed: ${e.message}")
        }
    }

    fun updateBitrate(newBitrateBps: Int) {
        val activeCodec = codec ?: return
        if (!running.get()) return
        val clamped = newBitrateBps.coerceAtLeast(BitrateFeedbackController.ABSOLUTE_MIN_BITRATE_BPS)
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
            }
            activeCodec.setParameters(params)
        } catch (e: Exception) {
            Log.w(TAG, "updateBitrate($clamped) failed: ${e.message}")
        }
    }

    fun stopAndRelease() {
        if (!released.compareAndSet(false, true)) return
        running.set(false)

        try {
            codec?.signalEndOfInputStream()
        } catch (_: Exception) {
        }

        val worker = drainThread
        drainThread = null
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(1_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null

        try {
            surface?.release()
        } catch (_: Exception) {
        }
        surface = null
    }

    private fun createAndConfigureCodec(): MediaCodec {
        val specs = buildFormatSpecs(
            width = width,
            height = height,
            fps = fps,
            bitrateBps = bitrateBps,
            sdkInt = Build.VERSION.SDK_INT
        )
        var lastError: Exception? = null
        for (spec in specs) {
            val attempt = MediaCodec.createEncoderByType(MIME_AVC)
            try {
                attempt.configure(buildMediaFormat(spec), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.i(
                    TAG,
                    "Configured H.264 encoder tier=${spec.tierName} ${width}x${height}@${fps}fps " +
                        "bitrate=${bitrateBps / 1000}kbps maxFps=${spec.maxFpsToEncoder}"
                )
                return attempt
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Encoder config tier=${spec.tierName} rejected (${e.message}), trying next fallback")
                try {
                    attempt.release()
                } catch (_: Exception) {
                }
            }
        }
        throw lastError ?: IllegalStateException("Unable to configure H.264 encoder for ${width}x$height")
    }

    private fun buildMediaFormat(spec: EncoderFormatSpec): MediaFormat {
        return MediaFormat.createVideoFormat(MIME_AVC, spec.width, spec.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, spec.iFrameIntervalSec)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, spec.repeatPreviousFrameAfterUs)

            spec.bitrateMode?.let { mode ->
                setInteger(MediaFormat.KEY_BITRATE_MODE, mode)
            }
            spec.captureRate?.let { rate ->
                setInteger(MediaFormat.KEY_CAPTURE_RATE, rate)
            }
            spec.operatingRate?.let { rate ->
                setInteger(MediaFormat.KEY_OPERATING_RATE, rate)
            }
            spec.priority?.let { priority ->
                setInteger(MediaFormat.KEY_PRIORITY, priority)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                spec.maxFpsToEncoder?.let { maxFps ->
                    setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, maxFps)
                }
                spec.maxBFrames?.let { maxB ->
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, maxB)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                spec.latency?.let { latency ->
                    setInteger(MediaFormat.KEY_LATENCY, latency)
                }
            }
        }
    }

    private fun drainLoop() {
        val activeCodec = codec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        val startNano = System.nanoTime()
        var lastPtsUs = -1L
        var configSentImmediatelyPrior = false

        try {
            while (running.get()) {
                val index = activeCodec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val config = extractCsdAnnexB(activeCodec.outputFormat)
                        if (config != null && !config.contentEquals(lastConfigBytes)) {
                            lastConfigBytes = config
                            onVideoConfig(config)
                            configSentImmediatelyPrior = true
                        }
                    }
                    index >= 0 -> {
                        try {
                            val outBuffer = activeCodec.getOutputBuffer(index)
                            if (outBuffer != null && bufferInfo.size > 0) {
                                outBuffer.position(bufferInfo.offset)
                                outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                val data = ByteArray(bufferInfo.size)
                                outBuffer.get(data)

                                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                if (isConfig) {
                                    lastConfigBytes = data
                                    onVideoConfig(data)
                                    configSentImmediatelyPrior = true
                                } else {
                                    val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    // Always ensure fresh SPS/PPS precedes every IDR so TV decoder can
                                    // recover cleanly after any transient Wi-Fi jitter or mid-stream sync.
                                    if (isKeyFrame) {
                                        val cachedConfig = lastConfigBytes
                                        if (cachedConfig != null && !configSentImmediatelyPrior) {
                                            onVideoConfig(cachedConfig)
                                        }
                                    }

                                    val rawPtsUs = if (bufferInfo.presentationTimeUs > 0L) {
                                        bufferInfo.presentationTimeUs
                                    } else {
                                        (System.nanoTime() - startNano) / 1_000L
                                    }
                                    val monotonicPtsUs = if (rawPtsUs <= lastPtsUs) {
                                        lastPtsUs + 1L
                                    } else {
                                        rawPtsUs
                                    }
                                    lastPtsUs = monotonicPtsUs
                                    onVideoFrame(data, monotonicPtsUs, isKeyFrame)
                                    configSentImmediatelyPrior = false
                                }
                            }
                        } finally {
                            activeCodec.releaseOutputBuffer(index, false)
                        }

                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "Encoder drain loop error: ${t.message}", t)
                onError(t)
            }
        }
    }

    private fun extractCsdAnnexB(format: MediaFormat): ByteArray? {
        val csd0 = format.getByteBuffer("csd-0") ?: return null
        val csd1 = format.getByteBuffer("csd-1")
        val csd0Dup = csd0.duplicate()
        val csd0Bytes = ByteArray(csd0Dup.remaining()).also { csd0Dup.get(it) }
        if (csd1 == null) {
            return csd0Bytes.takeIf { it.isNotEmpty() }
        }
        val csd1Dup = csd1.duplicate()
        val csd1Bytes = ByteArray(csd1Dup.remaining()).also { csd1Dup.get(it) }
        val combined = ByteArray(csd0Bytes.size + csd1Bytes.size)
        System.arraycopy(csd0Bytes, 0, combined, 0, csd0Bytes.size)
        System.arraycopy(csd1Bytes, 0, combined, csd0Bytes.size, csd1Bytes.size)
        return combined.takeIf { it.isNotEmpty() }
    }

    companion object {
        private const val TAG = "HardwareVideoEncoder"
        private const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC
        const val I_FRAME_INTERVAL_SEC = 2
        const val REPEAT_FRAME_AFTER_US = 100_000L
        private const val DEQUEUE_TIMEOUT_US = 10_000L

        /**
         * Builds the ordered encoder configuration fallback chain:
         * 1. `cbr_low_latency`: CBR + `KEY_MAX_FPS_TO_ENCODER` (API 29+) + `KEY_CAPTURE_RATE` +
         *    `KEY_OPERATING_RATE` + `KEY_MAX_B_FRAMES = 0` + `KEY_PRIORITY = 0` + `KEY_LATENCY = 1`
         * 2. `cbr_standard`: CBR + `KEY_MAX_FPS_TO_ENCODER` (API 29+) + `KEY_CAPTURE_RATE` + `KEY_MAX_B_FRAMES = 0`
         * 3. `vbr_fallback`: VBR + `KEY_MAX_FPS_TO_ENCODER` (API 29+) + `KEY_CAPTURE_RATE` + `KEY_MAX_B_FRAMES = 0`
         * 4. `baseline_fps_capped`: codec default bitrate mode + `KEY_MAX_FPS_TO_ENCODER` (API 29+)
         * 5. `baseline_minimal`: required AVC keys only
         */
        fun buildFormatSpecs(
            width: Int,
            height: Int,
            fps: Int,
            bitrateBps: Int,
            sdkInt: Int
        ): List<EncoderFormatSpec> {
            val maxFpsCap = if (sdkInt >= Build.VERSION_CODES.Q) fps.toFloat() else null
            val maxBFrames = if (sdkInt >= Build.VERSION_CODES.Q) 0 else null
            val latency = if (sdkInt >= Build.VERSION_CODES.R) 1 else null

            val specs = mutableListOf(
                EncoderFormatSpec(
                    tierName = "cbr_low_latency",
                    width = width,
                    height = height,
                    fps = fps,
                    bitrateBps = bitrateBps,
                    iFrameIntervalSec = I_FRAME_INTERVAL_SEC,
                    repeatPreviousFrameAfterUs = REPEAT_FRAME_AFTER_US,
                    bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    maxFpsToEncoder = maxFpsCap,
                    captureRate = fps,
                    operatingRate = fps,
                    maxBFrames = maxBFrames,
                    priority = 0,
                    latency = latency
                ),
                EncoderFormatSpec(
                    tierName = "cbr_standard",
                    width = width,
                    height = height,
                    fps = fps,
                    bitrateBps = bitrateBps,
                    iFrameIntervalSec = I_FRAME_INTERVAL_SEC,
                    repeatPreviousFrameAfterUs = REPEAT_FRAME_AFTER_US,
                    bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    maxFpsToEncoder = maxFpsCap,
                    captureRate = fps,
                    operatingRate = null,
                    maxBFrames = maxBFrames,
                    priority = null,
                    latency = null
                ),
                EncoderFormatSpec(
                    tierName = "vbr_fallback",
                    width = width,
                    height = height,
                    fps = fps,
                    bitrateBps = bitrateBps,
                    iFrameIntervalSec = I_FRAME_INTERVAL_SEC,
                    repeatPreviousFrameAfterUs = REPEAT_FRAME_AFTER_US,
                    bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                    maxFpsToEncoder = maxFpsCap,
                    captureRate = fps,
                    operatingRate = null,
                    maxBFrames = maxBFrames,
                    priority = null,
                    latency = null
                )
            )

            if (maxFpsCap != null) {
                specs += EncoderFormatSpec(
                    tierName = "baseline_fps_capped",
                    width = width,
                    height = height,
                    fps = fps,
                    bitrateBps = bitrateBps,
                    iFrameIntervalSec = I_FRAME_INTERVAL_SEC,
                    repeatPreviousFrameAfterUs = REPEAT_FRAME_AFTER_US,
                    bitrateMode = null,
                    maxFpsToEncoder = maxFpsCap,
                    captureRate = null,
                    operatingRate = null,
                    maxBFrames = null,
                    priority = null,
                    latency = null
                )
            }

            specs += EncoderFormatSpec(
                tierName = "baseline_minimal",
                width = width,
                height = height,
                fps = fps,
                bitrateBps = bitrateBps,
                iFrameIntervalSec = I_FRAME_INTERVAL_SEC,
                repeatPreviousFrameAfterUs = REPEAT_FRAME_AFTER_US,
                bitrateMode = null,
                maxFpsToEncoder = null,
                captureRate = null,
                operatingRate = null,
                maxBFrames = null,
                priority = null,
                latency = null
            )

            return specs
        }

        /**
         * Safety guard against device hardware AVC encoders that reject very tall portrait or
         * ultrawide resolutions (e.g. `1080x2336`). Leaves [desired] completely untouched if the
         * device's AVC encoder reports support via `VideoCapabilities.isSizeSupported(w, h)`.
         */
        fun constrainToEncoderCapabilities(desired: VideoSize): VideoSize {
            val videoCaps = findPrimaryAvcVideoCapabilities() ?: return desired
            if (videoCaps.isSizeSupported(desired.width, desired.height)) {
                return desired
            }
            val rawAlign = maxOf(
                VideoDimensionCalculator.DEFAULT_ALIGNMENT,
                videoCaps.widthAlignment,
                videoCaps.heightAlignment
            )
            val evenAlign = if (rawAlign % 2 == 0) rawAlign else rawAlign + 1
            val clamped = VideoDimensionCalculator.clampToSupportedSize(
                desired = desired,
                alignment = evenAlign
            ) { w, h ->
                videoCaps.isSizeSupported(w, h)
            }
            Log.w(
                TAG,
                "AVC encoder rejected ${desired.width}x${desired.height}; clamped to ${clamped.width}x${clamped.height}"
            )
            return clamped
        }

        private fun findPrimaryAvcVideoCapabilities(): MediaCodecInfo.VideoCapabilities? {
            return try {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                val avcEncoders = infos.filter { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals(MIME_AVC, ignoreCase = true) }
                }
                val preferred = avcEncoders.firstOrNull { isHardwareEncoder(it) }
                    ?: avcEncoders.firstOrNull()
                    ?: return null
                preferred.getCapabilitiesForType(MIME_AVC)?.videoCapabilities
            } catch (e: Exception) {
                Log.w(TAG, "Unable to query AVC encoder VideoCapabilities: ${e.message}")
                null
            }
        }

        private fun isHardwareEncoder(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return info.isHardwareAccelerated
            }
            val lower = info.name.lowercase()
            return !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.")
        }
    }
}
