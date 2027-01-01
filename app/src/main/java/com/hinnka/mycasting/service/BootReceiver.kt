package com.hinnka.mycasting.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.hinnka.mycasting.core.CastAppContainer

/**
 * Starts [CastReceiverService] automatically when an Android TV / projector boots,
 * if enabled in user settings.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != ACTION_QUICKBOOT_POWERON &&
            action != ACTION_HTC_QUICKBOOT_POWERON &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val settings = CastAppContainer.get(context).settingsRepository.settings.value
        if (!settings.autoStartOnBoot) {
            Log.i(TAG, "Auto-start on boot disabled; skipping service start")
            return
        }

        Log.i(TAG, "Received $action; starting CastReceiverService")
        CastReceiverService.start(context)
    }

    companion object {
        private const val TAG = "BootReceiver"
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
    }
}
