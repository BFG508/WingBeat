package com.shareaudio.offline

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothHelperTest {

    @Test
    fun delayPrefKeySanitizesHeadsetNamesAndFallsBackWhenBlank() {
        assertEquals("delay_ms", BluetoothHelper.delayPrefKey(""))
        assertEquals("delay_ms", BluetoothHelper.delayPrefKey("   "))
        assertEquals("delay_ms", BluetoothHelper.delayPrefKey("!!!"))
        assertEquals("delay_ms_bt_sony_wh_1000xm5", BluetoothHelper.delayPrefKey("Sony WH-1000XM5"))
        assertEquals("delay_ms_bt_airpods_pro", BluetoothHelper.delayPrefKey("  AirPods   Pro!  "))
        assertEquals(
            BluetoothHelper.delayPrefKey("Galaxy Buds 2"),
            BluetoothHelper.delayPrefKey("galaxy-buds-2")
        )
    }

    @Test
    fun supportedOutputDeviceTypesIncludeBtWiredAndUsb() {
        assertTrue(BluetoothHelper.isSupportedOutputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(BluetoothHelper.isSupportedOutputDeviceType(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertTrue(BluetoothHelper.isSupportedOutputDeviceType(AudioDeviceInfo.TYPE_BLE_SPEAKER))
        assertTrue(BluetoothHelper.isSupportedOutputDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertTrue(BluetoothHelper.isSupportedOutputDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertTrue(BluetoothHelper.isSupportedOutputDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertTrue(BluetoothHelper.isSupportedOutputDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertFalse(BluetoothHelper.isSupportedOutputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertFalse(BluetoothHelper.isSupportedOutputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
    }
}
