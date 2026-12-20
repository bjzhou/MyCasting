package com.hinnka.mycasting

import android.app.Application
import android.content.ComponentCallbacks2
import com.hinnka.mycasting.core.CastAppContainer

class MyCastingApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // Pre-warm core container so settings and state are ready before service/UI bind
        CastAppContainer.get(this)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val shouldTrim = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        if (shouldTrim) {
            val critical = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
            CastAppContainer.get(this).mediaPipeline.trimMemory(critical = critical)
        }
    }
}
