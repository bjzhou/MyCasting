package com.hinnka.mycasting.sender.discovery

enum class DiscoverySource {
    MDNS,
    UDP,
    MANUAL
}

data class DiscoveredReceiver(
    val id: String,
    val name: String,
    val ip: String,
    val port: Int,
    val maxW: Int = 1920,
    val maxH: Int = 1080,
    val maxFps: Int = 60,
    val codecs: List<String> = listOf("h264"),
    val audio: String = "bt",
    val source: DiscoverySource = DiscoverySource.UDP,
    val lastSeenMs: Long = 0L
) {
    val endpointKey: String
        get() = "$ip:$port"

    val normalizedId: String
        get() = id.trim().lowercase()

    val dedupKey: String
        get() = normalizedId.ifEmpty { endpointKey }

    val resolutionSummary: String
        get() = "${maxW}×${maxH} · ${maxFps} FPS"
}
