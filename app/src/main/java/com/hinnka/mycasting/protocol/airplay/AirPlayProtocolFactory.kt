package com.hinnka.mycasting.protocol.airplay

import android.content.Context
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.bus.ProtocolReceiver
import com.hinnka.mycasting.core.bus.ProtocolReceiverFactory
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.network.NetworkHelper

/**
 * Entry-point factory for the AirPlay protocol module.
 */
class AirPlayProtocolFactory : ProtocolReceiverFactory {
    override val protocol: CastProtocol = CastProtocol.AIRPLAY

    override fun create(
        context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
    ): ProtocolReceiver = AirPlayReceiver(
        context = context,
        sessionManager = sessionManager,
        networkHelper = networkHelper,
        mediaPipeline = mediaPipeline,
    )
}
