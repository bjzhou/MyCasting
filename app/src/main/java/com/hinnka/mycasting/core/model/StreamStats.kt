package com.hinnka.mycasting.core.model

data class StreamStats(
    val fps: Float = 0f,
    val bitrateKbps: Int = 0,
    val codec: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val droppedFrames: Long = 0L,
    val totalFrames: Long = 0L,
    val latencyMs: Long = 0L,
    val isHardwareAccelerated: Boolean = true,
    val audioUnderruns: Long = 0L,
)
