package com.bikemode.callassistant

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

/** Helpers for finding Bluetooth earphones and switching the microphone to them. */
object AudioRoutes {
    private const val TAG = "AudioRoutes"

    private val BT_OUTPUT_TYPES = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
    )

    fun bluetoothOutputs(am: AudioManager): List<AudioDeviceInfo> =
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in BT_OUTPUT_TYPES }

    fun isBluetoothAudioConnected(am: AudioManager) = bluetoothOutputs(am).isNotEmpty()

    fun bluetoothName(am: AudioManager): String? =
        bluetoothOutputs(am).firstOrNull()?.productName?.toString()?.takeIf { it.isNotBlank() }

    /**
     * Routes the microphone to the Bluetooth headset (hands-free profile) so the rider's voice
     * is picked up inside the helmet. Returns true if a headset mic was selected.
     */
    @Suppress("DEPRECATION")
    fun startHeadsetMic(am: AudioManager): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                val dev = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: return false
                val ok = am.setCommunicationDevice(dev)
                if (ok) Thread.sleep(300) // give the headset a moment to open its mic
                ok
            } else {
                if (!am.isBluetoothScoAvailableOffCall) return false
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
                Thread.sleep(1000)
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not switch to headset mic", e)
            false
        }
    }

    @Suppress("DEPRECATION")
    fun stopHeadsetMic(am: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                am.clearCommunicationDevice()
            } else {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not release headset mic", e)
        }
    }
}
