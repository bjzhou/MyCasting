package com.hinnka.mycasting.core.bus

import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus

/**
 * Minimal no-op ProtocolReceiver used as a Phase 1 compile-time stub until the real
 * protocol stack replaces its factory implementation in Phase 2.
 */
class StubProtocolReceiver(
    override val protocol: CastProtocol,
    private val sessionManager: CastSessionManager,
) : ProtocolReceiver {

    @Volatile
    override var isRunning: Boolean = false
        private set

    override suspend fun start(settings: AppSettings) {
        isRunning = true
        sessionManager.updateProtocolStatus(
            ProtocolStatus(
                protocol = protocol,
                state = ProtocolState.READY,
                detail = "Stub ready (awaiting protocol implementation)",
            ),
        )
    }

    override suspend fun stop() {
        isRunning = false
        sessionManager.updateProtocolStatus(
            ProtocolStatus(
                protocol = protocol,
                state = ProtocolState.DISABLED,
                detail = "Stopped",
            ),
        )
    }
}
