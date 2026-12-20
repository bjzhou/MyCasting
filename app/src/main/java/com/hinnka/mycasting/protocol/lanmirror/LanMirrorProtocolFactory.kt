package com.hinnka.mycasting.protocol.lanmirror

import android.content.Context
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.bus.ProtocolReceiver
import com.hinnka.mycasting.core.bus.ProtocolReceiverFactory
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.network.NetworkHelper

/**
 * Entry-point factory for the LAN Wi-Fi direct video mirroring protocol module (`CastProtocol.LAN_MIRROR`).
 */
class LanMirrorProtocolFactory : ProtocolReceiverFactory {
    override val protocol: CastProtocol = CastProtocol.LAN_MIRROR

    override fun create(
        context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
    ): ProtocolReceiver = LanMirrorReceiver(
        context = context,
        sessionManager = sessionManager,
        networkHelper = networkHelper,
        mediaPipeline = mediaPipeline,
    )
}
