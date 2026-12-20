package com.hinnka.mycasting.core.model

enum class ProtocolState {
    DISABLED,
    STARTING,
    READY,
    CONNECTED,
    ERROR,
    UNSUPPORTED,
}

data class ProtocolStatus(
    val protocol: CastProtocol,
    val state: ProtocolState = ProtocolState.DISABLED,
    val detail: String = "",
    val port: Int? = null,
    val errorMessage: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
)
