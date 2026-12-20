package com.hinnka.mycasting.protocol.dlna

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.util.Log
import kotlin.math.roundToInt

/**
 * Abstraction over logical 0..100 volume & mute control for DLNA RenderingControl:1.
 * Caches the logical percentage so discrete Android AudioManager steps never cause
 * sender volume sliders to jump backward.
 */
interface DlnaVolumeController {
    fun getVolume(): Int
    fun setVolume(volumePercent: Int): Int
    fun isMuted(): Boolean
    fun setMuted(muted: Boolean): Boolean
}

/**
 * Pure in-memory volume controller (used in unit tests or headless environments).
 */
class InMemoryDlnaVolumeController(
    initialVolume: Int = 100,
    initialMuted: Boolean = false,
) : DlnaVolumeController {
    @Volatile
    private var volume: Int = initialVolume.coerceIn(0, 100)

    @Volatile
    private var muted: Boolean = initialMuted

    override fun getVolume(): Int = volume

    override fun setVolume(volumePercent: Int): Int {
        val clamped = volumePercent.coerceIn(0, 100)
        volume = clamped
        return clamped
    }

    override fun isMuted(): Boolean = muted

    override fun setMuted(muted: Boolean): Boolean {
        this.muted = muted
        return muted
    }
}

/**
 * Android `AudioManager.STREAM_MUSIC`-backed volume controller with logical 0..100 caching.
 */
class AndroidDlnaVolumeController(
    context: Context,
) : DlnaVolumeController {

    private val audioManager: AudioManager? =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val lock = Any()
    private var cachedVolumePercent: Int = 100
    private var lastAppliedStreamIndex: Int = -1
    private var cachedMuted: Boolean = false

    init {
        syncFromSystemLocked()
    }

    override fun getVolume(): Int = synchronized(lock) {
        val am = audioManager
        if (am != null) {
            val maxVol = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (maxVol > 0) {
                val currentIdx = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(maxVol)
                if (lastAppliedStreamIndex == -1 || currentIdx != lastAppliedStreamIndex) {
                    cachedVolumePercent = ((currentIdx.toFloat() / maxVol.toFloat()) * 100f)
                        .roundToInt()
                        .coerceIn(0, 100)
                    lastAppliedStreamIndex = currentIdx
                }
            }
        }
        cachedVolumePercent
    }

    override fun setVolume(volumePercent: Int): Int = synchronized(lock) {
        val clamped = volumePercent.coerceIn(0, 100)
        cachedVolumePercent = clamped
        val am = audioManager
        if (am != null) {
            val maxVol = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (maxVol > 0) {
                val targetIndex = ((clamped / 100f) * maxVol).roundToInt().coerceIn(0, maxVol)
                runCatching {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, 0)
                    lastAppliedStreamIndex = targetIndex
                }.onFailure { err ->
                    Log.w(TAG, "Failed setting STREAM_MUSIC volume to $targetIndex", err)
                }
            }
        }
        clamped
    }

    override fun isMuted(): Boolean = synchronized(lock) {
        val am = audioManager
        if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val maxVol = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (maxVol > 0) {
                val sysMuted = runCatching { am.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrNull()
                if (sysMuted != null) {
                    cachedMuted = sysMuted
                }
            }
        }
        cachedMuted
    }

    override fun setMuted(muted: Boolean): Boolean = synchronized(lock) {
        cachedMuted = muted
        val am = audioManager
        if (am != null) {
            val maxVol = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (maxVol > 0) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val direction = if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
                    } else {
                        @Suppress("DEPRECATION")
                        am.setStreamMute(AudioManager.STREAM_MUSIC, muted)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Failed setting mute=$muted", err)
                }
            }
        }
        muted
    }

    private fun syncFromSystemLocked() {
        val am = audioManager ?: return
        val maxVol = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        if (maxVol > 0) {
            val currentIdx = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(maxVol)
            cachedVolumePercent = ((currentIdx.toFloat() / maxVol.toFloat()) * 100f)
                .roundToInt()
                .coerceIn(0, 100)
            lastAppliedStreamIndex = currentIdx
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cachedMuted = runCatching { am.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)
            }
        }
    }

    companion object {
        private const val TAG = "AndroidDlnaVolume"
    }
}
