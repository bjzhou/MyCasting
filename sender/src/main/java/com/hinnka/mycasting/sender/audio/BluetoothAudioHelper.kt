package com.hinnka.mycasting.sender.audio

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed class AudioRouteState {
    data class BluetoothConnected(val deviceName: String) : AudioRouteState()
    data class WiredConnected(val deviceName: String) : AudioRouteState()
    data object PhoneSpeaker : AudioRouteState()
}

/**
 * Monitors active Android audio outputs via [AudioManager.getDevices] and [AudioDeviceCallback].
 *
 * Requires ZERO dangerous Bluetooth runtime permissions (`BLUETOOTH_CONNECT` is not needed).
 * Phone audio stays 100% controlled by Android and routes cleanly to Bluetooth A2DP / wired output.
 */
class BluetoothAudioHelper(
    context: Context,
    private val defaultBluetoothName: String = "蓝牙音频设备",
    private val defaultWiredName: String = "有线耳机"
) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _audioRouteState = MutableStateFlow<AudioRouteState>(AudioRouteState.PhoneSpeaker)
    val audioRouteState: StateFlow<AudioRouteState> = _audioRouteState.asStateFlow()

    private var registered = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refresh()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refresh()
        }
    }

    fun start() {
        if (!registered) {
            audioManager?.registerAudioDeviceCallback(deviceCallback, mainHandler)
            registered = true
        }
        refresh()
    }

    fun stop() {
        if (registered) {
            audioManager?.unregisterAudioDeviceCallback(deviceCallback)
            registered = false
        }
    }

    fun refresh(): AudioRouteState {
        val manager = audioManager
        if (manager == null) {
            _audioRouteState.value = AudioRouteState.PhoneSpeaker
            return AudioRouteState.PhoneSpeaker
        }
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val detected = detectRoute(outputs)
        _audioRouteState.value = detected
        return detected
    }

    private fun detectRoute(outputs: Array<AudioDeviceInfo>): AudioRouteState {
        var bluetoothDevice: AudioDeviceInfo? = null
        var wiredDevice: AudioDeviceInfo? = null

        for (device in outputs) {
            if (!device.isSink) continue
            if (isBluetoothOutputType(device.type)) {
                if (bluetoothDevice == null || device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                    bluetoothDevice = device
                }
            } else if (isWiredOutputType(device.type)) {
                if (wiredDevice == null) {
                    wiredDevice = device
                }
            }
        }

        if (bluetoothDevice != null) {
            val name = bluetoothDevice.productName?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: defaultBluetoothName
            return AudioRouteState.BluetoothConnected(name)
        }

        if (wiredDevice != null) {
            val name = wiredDevice.productName?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: defaultWiredName
            return AudioRouteState.WiredConnected(name)
        }

        return AudioRouteState.PhoneSpeaker
    }

    private fun isBluetoothOutputType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            ) {
                return true
            }
        }
        return false
    }

    private fun isWiredOutputType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            type == AudioDeviceInfo.TYPE_USB_HEADSET
        ) {
            return true
        }
        return false
    }

    companion object {
        fun openBluetoothSettings(context: Context) {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                    if (context !is android.app.Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                context.startActivity(fallback)
            }
        }
    }
}
