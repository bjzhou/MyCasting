package com.hinnka.mycasting.protocol.dlna

import android.content.Context
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.bus.ProtocolReceiver
import com.hinnka.mycasting.core.bus.ProtocolReceiverFactory
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.network.NetworkHelper

/**
 * Entry-point factory for the DLNA / UPnP DMR protocol module.
 */
class DlnaProtocolFactory : ProtocolReceiverFactory {
    override val protocol: CastProtocol = CastProtocol.DLNA

    override fun create(
        context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
    ): ProtocolReceiver = DlnaReceiver(
        context = context,
        sessionManager = sessionManager,
        networkHelper = networkHelper,
        mediaPipeline = mediaPipeline,
    )
}
