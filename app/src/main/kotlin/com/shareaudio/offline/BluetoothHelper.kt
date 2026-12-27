package com.shareaudio.offline

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Client-side Bluetooth routing helpers and per-headset delay profile persistence.
 */
object BluetoothHelper {

    const val DEFAULT_DELAY_PREF = "delay_ms"
    const val DEFAULT_DELAY_MS = 5

    fun hasConnectPermission(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun isBluetoothEnabled(adapter: BluetoothAdapter?): Boolean = adapter?.isEnabled == true

    // AudioDeviceInfo.TYPE_BLE_HEADSET (26) and TYPE_BLE_SPEAKER (27) were added in API 31.
    private const val TYPE_BLE_HEADSET_API31 = 26
    private const val TYPE_BLE_SPEAKER_API31 = 27

    private fun isBleAudioOutputType(type: Int): Boolean =
        type == TYPE_BLE_HEADSET_API31 || type == TYPE_BLE_SPEAKER_API31

    fun isSupportedOutputDeviceType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            isBleAudioOutputType(type) ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE

    fun isBluetoothOutputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || isBleAudioOutputType(type)

    fun getConnectedAudioOutputNames(audioManager: AudioManager?, btEnabled: Boolean): Set<String> {
        val set = LinkedHashSet<String>()
        if (audioManager == null) return set
        for (dev in audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            val t = dev.type
            if (!isSupportedOutputDeviceType(t)) continue
            if (isBluetoothOutputType(t) && !btEnabled) continue
            val pn = dev.productName
            val fallback = when {
                t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ->
                    "Auriculares con cable"
                t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_USB_DEVICE ->
                    "Auriculares USB"
                else -> "Auriculares Bluetooth"
            }
            set.add(if (!pn.isNullOrEmpty()) pn.toString() else fallback)
        }
        return set
    }

    fun ensureNormalMediaRouting(audioManager: AudioManager?) {
        if (audioManager == null) return
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
            if (Build.VERSION.SDK_INT >= 31) {
                audioManager.clearCommunicationDevice()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Converts a headset name into a stable SharedPreferences key (`delay_ms_bt_<key>`).
     * Falls back to `"delay_ms"` when blank.
     */
    fun delayPrefKey(deviceName: String): String {
        val trimmed = deviceName.trim().lowercase()
        if (trimmed.isEmpty()) return DEFAULT_DELAY_PREF
        val sb = StringBuilder("delay_ms_bt_")
        var lastUnderscore = false
        for (ch in trimmed) {
            if (ch in 'a'..'z' || ch in '0'..'9') {
                sb.append(ch)
                lastUnderscore = false
            } else if (!lastUnderscore && sb.length > "delay_ms_bt_".length) {
                sb.append('_')
                lastUnderscore = true
            }
            if (sb.length >= 60) break
        }
        val key = sb.toString().trimEnd('_')
        return if (key == "delay_ms_bt") DEFAULT_DELAY_PREF else key
    }

    fun loadDelayForHeadset(prefs: SharedPreferences, deviceName: String): Int {
        val global = prefs.getInt(DEFAULT_DELAY_PREF, DEFAULT_DELAY_MS).coerceIn(0, 500)
        val key = delayPrefKey(deviceName)
        return if (key == DEFAULT_DELAY_PREF) {
            global
        } else {
            prefs.getInt(key, global).coerceIn(0, 500)
        }
    }

    fun saveDelayForHeadset(prefs: SharedPreferences, deviceName: String, delayMs: Int) {
        val clamped = delayMs.coerceIn(0, 500)
        val ed = prefs.edit().putInt(DEFAULT_DELAY_PREF, clamped)
        val key = delayPrefKey(deviceName)
        if (key != DEFAULT_DELAY_PREF) {
            ed.putInt(key, clamped)
        }
        ed.apply()
    }
}
