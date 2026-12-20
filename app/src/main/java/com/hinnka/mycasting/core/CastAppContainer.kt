package com.hinnka.mycasting.core

import android.content.Context
import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.bus.ProtocolRegistry
import com.hinnka.mycasting.core.media.ByteBufferPool
import com.hinnka.mycasting.core.media.MediaPipelineHost
import com.hinnka.mycasting.core.network.NetworkHelper
import com.hinnka.mycasting.core.settings.SettingsRepository

/**
 * Lightweight zero-reflection service locator shared across CastReceiverService,
 * BootReceiver, and UI activities.
 */
class CastAppContainer private constructor(appContext: Context) {

    val settingsRepository: SettingsRepository = SettingsRepository(appContext)
    val networkHelper: NetworkHelper = NetworkHelper(appContext)
    val sessionManager: CastSessionManager = CastSessionManager()
    val bufferPool: ByteBufferPool = ByteBufferPool()
    val mediaPipeline: MediaPipelineHost = MediaPipelineHost(
        context = appContext,
        sessionManager = sessionManager,
        settingsRepository = settingsRepository,
        bufferPool = bufferPool,
    )
    val protocolRegistry: ProtocolRegistry = ProtocolRegistry()

    init {
        sessionManager.updateDeviceName(settingsRepository.settings.value.deviceName)
    }

    companion object {
        @Volatile
        private var instance: CastAppContainer? = null

        fun get(context: Context): CastAppContainer {
            return instance ?: synchronized(this) {
                instance ?: CastAppContainer(context.applicationContext).also { instance = it }
            }
        }
    }
}
