package com.hinnka.mycasting.core.model

data class ReceiverState(
    val deviceName: String = AppSettings.DEFAULT_DEVICE_NAME,
    val ipAddress: String? = null,
    val networkName: String? = null,
    val isNetworkConnected: Boolean = false,
    val protocolStatuses: Map<CastProtocol, ProtocolStatus> = CastProtocol.entries.associateWith {
        ProtocolStatus(protocol = it, state = ProtocolState.DISABLED)
    },
    val activeSession: CastSession? = null,
    val isServiceRunning: Boolean = false,
)
