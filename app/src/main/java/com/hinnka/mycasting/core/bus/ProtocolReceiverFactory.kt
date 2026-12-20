package com.hinnka.mycasting.core.bus

import android.content.Context
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.network.NetworkHelper

/**
 * Factory hook allowing each Phase 2 protocol module to plug into CastReceiverService
 * without modifying service internals.
 */
interface ProtocolReceiverFactory {
    val protocol: CastProtocol

    fun create(
        context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
    ): ProtocolReceiver
}
