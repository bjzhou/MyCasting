package com.hinnka.mycasting.core.bus

import android.content.Context
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.network.NetworkHelper
import com.hinnka.mycasting.protocol.airplay.AirPlayProtocolFactory
import com.hinnka.mycasting.protocol.dlna.DlnaProtocolFactory
import com.hinnka.mycasting.protocol.lanmirror.LanMirrorProtocolFactory
import com.hinnka.mycasting.protocol.lelink.LelinkProtocolFactory
import com.hinnka.mycasting.protocol.miracast.MiracastProtocolFactory

/**
 * Registry of all protocol receiver factories loaded by [com.hinnka.mycasting.service.CastReceiverService].
 *
 * Phase 2 protocol workers replace the implementation inside their package's `*ProtocolFactory`
 * without ever touching this registry or CastReceiverService.
 */
class ProtocolRegistry(
    private val factories: List<ProtocolReceiverFactory> = defaultFactories(),
) {

    fun createAll(
        context: Context,
        sessionManager: CastSessionManager,
        networkHelper: NetworkHelper,
        mediaPipeline: MediaPipelineHost,
    ): Map<CastProtocol, ProtocolReceiver> {
        return factories.associate { factory ->
            factory.protocol to factory.create(context, sessionManager, networkHelper, mediaPipeline)
        }
    }

    companion object {
        fun defaultFactories(): List<ProtocolReceiverFactory> = listOf(
            DlnaProtocolFactory(),
            AirPlayProtocolFactory(),
            MiracastProtocolFactory(),
            LanMirrorProtocolFactory(),
            LelinkProtocolFactory(),
        )
    }
}
