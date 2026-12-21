package com.hinnka.mycasting.core.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import com.hinnka.mycasting.core.model.AudioCodec
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-latency real-time audio player for Miracast and AirPlay mirroring.
 *
 * Supports direct 16-bit PCM as well as AAC-LC / AAC-ELD via MediaCodec decoding into a bounded
 * circular PCM ring buffer with drift/overflow trimming and underrun monitoring.
 */
class LowLatencyAudioPlayer {

    private val lock = Any()
    private val decoderLock = Any()
    private val running = AtomicBoolean(false)

    private var audioTrack: AudioTrack? = null
    private var aacDecoder: MediaCodec? = null
    private var aacBufferInfo = MediaCodec.BufferInfo()
    private var pcmScratch = ByteArray(4096)
    private var renderThread: Thread? = null

    private var codec: AudioCodec = AudioCodec.PCM
    private var sampleRate: Int = 44100
    private var channelCount: Int = 2
    private var frameSizeBytes: Int = 4 // 16-bit stereo
    private var lowLatencyMode: Boolean = true

    @Volatile
    private var volume: Float = 1.0f

    @Volatile
    private var muted: Boolean = false

    // Bounded circular PCM ring buffer
    private var ringBuffer: ByteArray = ByteArray(1)
    private var readPos: Int = 0
    private var writePos: Int = 0
    private var availableBytes: Int = 0
    private val ringLock = Object()

    private val localUnderruns = AtomicLong(0L)
    private val droppedOverflowBytes = AtomicLong(0L)

    val underrunCount: Long
        get() {
            val trackUnderruns = runCatching { audioTrack?.underrunCount?.toLong() ?: 0L }.getOrDefault(0L)
            return trackUnderruns + localUnderruns.get()
        }

    fun start(
        codec: AudioCodec = AudioCodec.PCM,
        sampleRate: Int = 44100,
        channelCount: Int = 2,
        lowLatencyMode: Boolean = true,
        audioSpecificConfig: ByteArray? = null,
    ) {
        synchronized(lock) {
            stopLocked()

            this.codec = codec
            this.sampleRate = sampleRate.coerceIn(8000, 96000)
            this.channelCount = channelCount.coerceIn(1, 2)
            this.frameSizeBytes = this.channelCount * 2 // ENCODING_PCM_16BIT
            this.lowLatencyMode = lowLatencyMode

            // Cap ring buffer latency to ~180ms in low-latency mode (~400ms normal) to prevent A/V drift buildup
            val maxBufferMs = if (lowLatencyMode) 180 else 400
            val bytesPerMs = (this.sampleRate * this.frameSizeBytes) / 1000
            val ringCapacity = ((bytesPerMs * maxBufferMs) / frameSizeBytes) * frameSizeBytes
            synchronized(ringLock) {
                ringBuffer = ByteArray(ringCapacity.coerceAtLeast(frameSizeBytes * 1024))
                readPos = 0
                writePos = 0
                availableBytes = 0
            }

            localUnderruns.set(0L)
            droppedOverflowBytes.set(0L)

            val track = createAudioTrack(this.sampleRate, this.channelCount, lowLatencyMode)
            if (track == null) {
                Log.e(TAG, "Failed to create AudioTrack for ${this.sampleRate}Hz ${this.channelCount}ch")
                return
            }
            audioTrack = track
            applyGainLocked()

            if (codec == AudioCodec.AAC_LC || codec == AudioCodec.AAC_ELD) {
                synchronized(decoderLock) {
                    aacDecoder = createAacDecoder(codec, this.sampleRate, this.channelCount, audioSpecificConfig)
                }
            }

            running.set(true)
            track.play()

            val thread = Thread(::renderLoop, "MyCasting-AudioPlayer")
            thread.start()
            renderThread = thread
            Log.i(TAG, "Started LowLatencyAudioPlayer ($codec, ${this.sampleRate}Hz, ${this.channelCount}ch)")
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    fun setVolume(newVolume: Float) {
        volume = newVolume.coerceIn(0f, 1f)
        synchronized(lock) { applyGainLocked() }
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        synchronized(lock) { applyGainLocked() }
    }

    /**
     * Enqueues raw 16-bit little-endian PCM bytes into the low-latency ring buffer.
     */
    fun writePcm(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        if (!running.get() || length <= 0 || offset < 0 || offset + length > data.size) return

        // Align to whole audio frames
        val alignedLen = (length / frameSizeBytes) * frameSizeBytes
        if (alignedLen <= 0) return

        synchronized(ringLock) {
            val capacity = ringBuffer.size
            if (alignedLen >= capacity) {
                // Keep only the newest tail that fits cleanly
                val srcStart = offset + (alignedLen - capacity)
                System.arraycopy(data, srcStart, ringBuffer, 0, capacity)
                readPos = 0
                writePos = 0
                availableBytes = capacity
                droppedOverflowBytes.addAndGet((alignedLen - capacity).toLong())
                ringLock.notifyAll()
                return
            }

            // Drift/overflow trimming: drop oldest frames if incoming audio outpaces DAC clock
            val free = capacity - availableBytes
            if (alignedLen > free) {
                val overflow = ((alignedLen - free + frameSizeBytes - 1) / frameSizeBytes) * frameSizeBytes
                readPos = (readPos + overflow) % capacity
                availableBytes = (availableBytes - overflow).coerceAtLeast(0)
                droppedOverflowBytes.addAndGet(overflow.toLong())
            }

            val firstChunk = minOf(alignedLen, capacity - writePos)
            System.arraycopy(data, offset, ringBuffer, writePos, firstChunk)
            val remaining = alignedLen - firstChunk
            if (remaining > 0) {
                System.arraycopy(data, offset + firstChunk, ringBuffer, 0, remaining)
            }
            writePos = (writePos + alignedLen) % capacity
            availableBytes += alignedLen
            ringLock.notifyAll()
        }
    }

    /**
     * Submits a compressed AAC frame (AAC-LC / AAC-ELD) to the internal MediaCodec audio decoder
     * and feeds decoded PCM into the ring buffer.
     */
    fun writeCompressedAudio(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        ptsUs: Long = 0L,
    ) {
        if (!running.get() || length <= 0) return

        synchronized(decoderLock) {
            if (!running.get()) return
            val decoder = aacDecoder ?: return

            try {
                val inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = decoder.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        inBuf.put(data, offset, length)
                        decoder.queueInputBuffer(inIdx, 0, length, ptsUs, 0)
                    }
                }

                var outIdx = decoder.dequeueOutputBuffer(aacBufferInfo, 0L)
                while (outIdx >= 0) {
                    val outBuf = decoder.getOutputBuffer(outIdx)
                    val outSize = aacBufferInfo.size
                    if (outBuf != null && outSize > 0) {
                        outBuf.position(aacBufferInfo.offset)
                        outBuf.limit(aacBufferInfo.offset + outSize)
                        if (pcmScratch.size < outSize) {
                            pcmScratch = ByteArray(outSize)
                        }
                        outBuf.get(pcmScratch, 0, outSize)
                        writePcm(pcmScratch, 0, outSize)
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    outIdx = decoder.dequeueOutputBuffer(aacBufferInfo, 0L)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error decoding compressed audio frame", e)
            }
        }
    }

    private fun renderLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val chunkBytes = ((sampleRate * frameSizeBytes) / 100) // ~10ms chunks
            .coerceAtLeast(frameSizeBytes * 64)
            .let { (it / frameSizeBytes) * frameSizeBytes }
        val temp = ByteArray(chunkBytes)

        while (running.get()) {
            val bytesRead: Int
            synchronized(ringLock) {
                while (running.get() && availableBytes == 0) {
                    try {
                        ringLock.wait(25L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (running.get() && availableBytes == 0) {
                        localUnderruns.incrementAndGet()
                    }
                }
                if (!running.get()) break

                val toRead = minOf(availableBytes, chunkBytes)
                val alignedRead = (toRead / frameSizeBytes) * frameSizeBytes
                if (alignedRead <= 0) continue

                val capacity = ringBuffer.size
                val firstChunk = minOf(alignedRead, capacity - readPos)
                System.arraycopy(ringBuffer, readPos, temp, 0, firstChunk)
                val remaining = alignedRead - firstChunk
                if (remaining > 0) {
                    System.arraycopy(ringBuffer, 0, temp, firstChunk, remaining)
                }
                readPos = (readPos + alignedRead) % capacity
                availableBytes -= alignedRead
                bytesRead = alignedRead
            }

            val track = audioTrack ?: break
            try {
                track.write(temp, 0, bytesRead, AudioTrack.WRITE_BLOCKING)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "AudioTrack.write failed", e)
                break
            }
        }
    }

    private fun stopLocked() {
        running.set(false)
        synchronized(ringLock) {
            ringLock.notifyAll()
        }

        // Pause & flush AudioTrack BEFORE joining renderThread so any blocked WRITE_BLOCKING exits promptly
        val trackToRelease = audioTrack
        audioTrack = null
        trackToRelease?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
        }

        renderThread?.let { thread ->
            runCatching { thread.join(500L) }
        }
        renderThread = null

        trackToRelease?.let { track ->
            runCatching { track.release() }
        }

        synchronized(decoderLock) {
            aacDecoder?.let { decoder ->
                runCatching { decoder.stop() }
                runCatching { decoder.release() }
            }
            aacDecoder = null
        }
    }

    private fun applyGainLocked() {
        val gain = if (muted) 0f else volume
        runCatching { audioTrack?.setVolume(gain) }
    }

    private fun createAudioTrack(
        sampleRate: Int,
        channels: Int,
        lowLatency: Boolean,
    ): AudioTrack? {
        val channelMask = if (channels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null

        val bufferSize = if (lowLatency) minBuf * 2 else minBuf * 4

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && lowLatency) {
            buildAudioTrack(sampleRate, channelMask, bufferSize, useLowLatency = true)?.let { return it }
            Log.w(TAG, "Low-latency AudioTrack unavailable on this HAL; falling back to standard mode")
        }

        return buildAudioTrack(sampleRate, channelMask, minBuf * 4, useLowLatency = false)
    }

    private fun buildAudioTrack(
        sampleRate: Int,
        channelMask: Int,
        bufferSize: Int,
        useLowLatency: Boolean,
    ): AudioTrack? {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        val builder = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && useLowLatency) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }

        val track = runCatching { builder.build() }
            .onFailure { Log.w(TAG, "AudioTrack.Builder failed (lowLatency=$useLowLatency)", it) }
            .getOrNull() ?: return null

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            Log.w(TAG, "AudioTrack not initialized (state=${track.state}, lowLatency=$useLowLatency)")
            runCatching { track.release() }
            return null
        }
        return track
    }

    private fun createAacDecoder(
        codec: AudioCodec,
        sampleRate: Int,
        channels: Int,
        customAsc: ByteArray?,
    ): MediaCodec? {
        val asc = customAsc ?: buildAacAudioSpecificConfig(codec, sampleRate, channels)
        val candidates = selectAacDecoderNames(codec)
        for (codecName in candidates) {
            tryCreateAacDecoderByName(codecName, codec, sampleRate, channels, asc)?.let { decoder ->
                Log.i(TAG, "Initialized AAC decoder ($codec) using $codecName")
                return decoder
            }
        }
        // Final fallback to platform default decoder lookup
        return tryCreateAacDecoderByName(null, codec, sampleRate, channels, asc).also { decoder ->
            if (decoder == null) {
                Log.e(TAG, "Failed to initialize any AAC decoder ($codec ${sampleRate}Hz ${channels}ch)")
            }
        }
    }

    private fun selectAacDecoderNames(codec: AudioCodec): List<String> {
        val available = runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.mapNotNull { info ->
                if (info.isEncoder) return@mapNotNull null
                val lower = info.name.lowercase()
                if (lower.endsWith(".secure")) return@mapNotNull null
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) }) {
                    return@mapNotNull null
                }
                info.name
            }
        }.getOrDefault(emptyList())
        return rankAacDecoderNames(available, codec)
    }

    private fun tryCreateAacDecoderByName(
        codecName: String?,
        codec: AudioCodec,
        sampleRate: Int,
        channels: Int,
        asc: ByteArray,
    ): MediaCodec? {
        // Attempt 1: with explicit KEY_AAC_PROFILE; Attempt 2: rely on csd-0 AudioSpecificConfig only
        for (includeProfile in listOf(true, false)) {
            var decoder: MediaCodec? = null
            try {
                decoder = if (codecName != null) {
                    MediaCodec.createByCodecName(codecName)
                } else {
                    MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                }
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    sampleRate,
                    channels,
                )
                if (includeProfile) {
                    val profile = if (codec == AudioCodec.AAC_ELD) {
                        MediaCodecInfo.CodecProfileLevel.AACObjectELD
                    } else {
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC
                    }
                    format.setInteger(MediaFormat.KEY_AAC_PROFILE, profile)
                }
                format.setInteger(MediaFormat.KEY_IS_ADTS, 0)
                format.setByteBuffer("csd-0", ByteBuffer.wrap(asc))

                decoder.configure(format, null, null, 0)
                decoder.start()
                return decoder
            } catch (e: Exception) {
                Log.w(
                    TAG,
                    "AAC decoder init failed (${codecName ?: "default"}, $codec, profile=$includeProfile): ${e.message}",
                )
                runCatching { decoder?.release() }
            }
        }
        return null
    }

    companion object {
        private const val TAG = "LowLatencyAudioPlayer"
        private const val CODEC_TIMEOUT_US = 5_000L

        private val AAC_SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
        )

        /**
         * Ranks available `audio/mp4a-latm` decoders so AirPlay AAC-ELD streams prefer Android's
         * FDK-AAC software decoders (`c2.android.aac.decoder` / `OMX.google.aac.decoder`), which
         * reliably support 480-sample AAC-ELD unlike many TV SoC vendor AAC decoders.
         */
        internal fun rankAacDecoderNames(availableNames: List<String>, codec: AudioCodec): List<String> {
            val filtered = availableNames
                .filter { !it.lowercase().endsWith(".secure") }
                .distinct()
            if (codec != AudioCodec.AAC_ELD) {
                return filtered
            }
            return filtered.sortedBy { name ->
                when (name.lowercase()) {
                    "c2.android.aac.decoder" -> 0
                    "omx.google.aac.decoder" -> 1
                    else -> if (name.lowercase().startsWith("c2.android.") || name.lowercase().startsWith("omx.google.")) 2 else 3
                }
            }
        }

        /**
         * Builds a minimal ISO/IEC 14496-3 AudioSpecificConfig for AAC-LC (objectType=2) or
         * AAC-ELD (objectType=39, extended 5-bit escape).
         */
        fun buildAacAudioSpecificConfig(codec: AudioCodec, sampleRate: Int, channels: Int): ByteArray {
            val freqIdx = AAC_SAMPLE_RATES.indexOf(sampleRate).let { if (it >= 0) it else 4 } // 44100 fallback
            return if (codec == AudioCodec.AAC_ELD) {
                // AAC-ELD: audioObjectType=39 -> 5-bit 31 (0x1F) + 6-bit (39-32=7) + 4-bit freqIdx + 4-bit ch
                // Common AirPlay 44100Hz stereo ELD config: 0xF8 0xE8 0x50 0x00
                if (sampleRate == 44100 && channels == 2) {
                    byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50.toByte(), 0x00.toByte())
                } else {
                    val b0 = 0xF8 or ((7 shr 3) and 0x07)
                    val b1 = ((7 and 0x07) shl 5) or ((freqIdx and 0x0F) shl 1) or ((channels shr 3) and 0x01)
                    val b2 = ((channels and 0x07) shl 5)
                    byteArrayOf(b0.toByte(), b1.toByte(), b2.toByte(), 0x00.toByte())
                }
            } else {
                // AAC-LC: 5-bit objectType (2) + 4-bit freqIdx + 4-bit channels + 3-bit 0
                val b0 = (2 shl 3) or ((freqIdx shr 1) and 0x07)
                val b1 = ((freqIdx and 0x01) shl 7) or ((channels and 0x0F) shl 3)
                byteArrayOf(b0.toByte(), b1.toByte())
            }
        }
    }
}
