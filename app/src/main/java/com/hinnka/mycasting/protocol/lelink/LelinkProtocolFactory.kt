package com.hinnka.mycasting.protocol.lelink

import android.content.Context
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.bus.ProtocolReceiver
import com.hinnka.mycasting.core.bus.ProtocolReceiverFactory
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.network.NetworkHelper

/**
 * Entry-point factory for Lebo Lelink v1 receiver support (`CastProtocol.LELINK`).
 */
class LelinkProtocolFactory : ProtocolReceiverFactory {
    override val protocol: CastProtocol = CastProtocol.LELINK

    override fun create(
        context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
    ): ProtocolReceiver = LelinkReceiver(context, sessionManager, networkHelper, mediaPipeline)
}
