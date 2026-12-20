package com.hinnka.mycasting.core.model

data class CastSession(
    val sessionId: String,
    val protocol: CastProtocol,
    val clientName: String,
    val clientAddress: String = "",
    val mediaSource: MediaSource,
    val startedAtMs: Long = System.currentTimeMillis(),
    val playbackState: PlaybackState = PlaybackState(),
    val streamStats: StreamStats = StreamStats(),
)
