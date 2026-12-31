package com.hinnka.mycasting.sender.stream

enum class QualityPreset(
    val id: String,
    val maxWidth: Int,
    val maxHeight: Int
) {
    P720("720p", 1280, 720),
    P1080("1080p", 1920, 1080),
    P1440("1440p", 2560, 1440);

    companion object {
        fun fromId(id: String?): QualityPreset {
            if (id.equals("2k", ignoreCase = true)) return P1440
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: P1080
        }
    }
}

data class MirrorConfig(
    val receiverName: String,
    val ip: String,
    val port: Int,
    val quality: QualityPreset = QualityPreset.P1080,
    val fps: Int = 60,
    val bitrateMbps: Int = DEFAULT_BITRATE_MBPS
) {
    companion object {
        const val MIN_BITRATE_MBPS = 2
        const val MAX_BITRATE_MBPS = 25
        const val DEFAULT_BITRATE_MBPS = 8
        val BITRATE_PRESETS_MBPS: List<Int> = listOf(4, 8, 16, 25)

        fun normalizeSavedBitrate(savedMbps: Int): Int = when {
            savedMbps in BITRATE_PRESETS_MBPS -> savedMbps
            savedMbps == 12 -> 16
            else -> DEFAULT_BITRATE_MBPS
        }
    }
}

data class SenderStats(
    val fps: Int = 0,
    val bitrateMbps: Float = 0f,
    val rttMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val tvSyncDelayMs: Int = 0
)

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CASTING
}

sealed class MirrorState {
    abstract val connectionStatus: ConnectionStatus

    val isSessionActive: Boolean
        get() = connectionStatus != ConnectionStatus.DISCONNECTED

    data object Idle : MirrorState() {
        override val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED
    }

    data class Connecting(
        val targetName: String,
        val targetIp: String,
        val targetPort: Int
    ) : MirrorState() {
        override val connectionStatus: ConnectionStatus = ConnectionStatus.CONNECTING
    }

    data class Streaming(
        val targetName: String,
        val targetIp: String,
        val targetPort: Int,
        val stats: SenderStats
    ) : MirrorState() {
        override val connectionStatus: ConnectionStatus = ConnectionStatus.CASTING
    }

    data class Error(
        val message: String
    ) : MirrorState() {
        override val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED
    }
}
