package com.hinnka.mycasting.core.model

enum class PlaybackStatus {
    IDLE,
    BUFFERING,
    PLAYING,
    PAUSED,
    STOPPED,
    ERROR,
}

data class PlaybackState(
    val status: PlaybackStatus = PlaybackStatus.IDLE,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val volume: Float = 1.0f,
    val muted: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val errorMessage: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
)
