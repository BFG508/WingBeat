package com.shareaudio.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NetworkUtilsTest {

    @Test
    fun privateIpv4ValidationAllowsRfc1918AndLinkLocalOnly() {
        val valid = listOf(
            "10.0.0.1",
            "10.255.255.254",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.0.1",
            "192.168.43.1",
            "169.254.12.34"
        )
        for (ip in valid) {
            assertTrue("Expected private IP: $ip", NetworkUtils.isPrivateIpStr(ip))
            assertNotNull(NetworkUtils.parseIpv4Strict(ip))
        }

        val invalid = listOf(
            "",
            "127.0.0.1",
            "8.8.8.8",
            "1.1.1.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.169.1.1",
            "256.168.1.1",
            "192.168.1",
            "192.168.1.1.1",
            "192.168.a.1",
            "255.255.255.255",
            "::1"
        )
        for (ip in invalid) {
            assertFalse("Expected rejected IP: $ip", NetworkUtils.isPrivateIpStr(ip))
        }
        assertFalse(NetworkUtils.isPrivateIp(InetAddress.getByName("127.0.0.1")))
    }

    @Test
    fun qrPayloadV2RoundtripHandlesDelimitersAndUnicode() {
        val original = QrPairingPayload(
            ssid = "WiFi|Avión 5G",
            pass = "p@ss|word=123+ok",
            ip = "192.168.49.1",
            pin = "042819",
            deviceName = "Pixel|Pro Ñ"
        )
        val encoded = NetworkUtils.encodeQrPayload(original)
        assertTrue(encoded.startsWith("WB2|"))
        assertTrue(NetworkUtils.isSupportedQrPrefix(encoded))

        val decoded = NetworkUtils.parseQrPayload(encoded)
        assertNotNull(decoded)
        assertEquals(original, decoded)
    }

    @Test
    fun qrPayloadRejectsLegacyV1AndInvalidPayloads() {
        val legacy = "WB1|Direct-WB|secret1234|192.168.43.1|123456|Galaxy S24"
        assertFalse(NetworkUtils.isSupportedQrPrefix(legacy))
        assertNull(NetworkUtils.parseQrPayload(legacy))

        assertNull(NetworkUtils.parseQrPayload("WB2|net|pass1234|8.8.8.8|123456|Dev"))
        assertNull(NetworkUtils.parseQrPayload("WB2|net|pass1234|192.168.43.1|12ab56|Dev"))
        assertNull(NetworkUtils.parseQrPayload("WB2|net|pass1234|192.168.43.1|12345|Dev"))
        assertNull(NetworkUtils.parseQrPayload("EVIL|net|pass1234|192.168.43.1|123456|Dev"))
        assertNull(NetworkUtils.parseQrPayload("WB2|only|three|parts"))
    }

    @Test
    fun pinGenerationAndValidation() {
        for (i in 0 until 20) {
            val pin = NetworkUtils.generatePin()
            assertTrue("Generated PIN must be 6 digits: $pin", NetworkUtils.isValidPin(pin))
        }
        assertFalse(NetworkUtils.isValidPin(null))
        assertFalse(NetworkUtils.isValidPin(""))
        assertFalse(NetworkUtils.isValidPin("12345"))
        assertFalse(NetworkUtils.isValidPin("1234567"))
        assertFalse(NetworkUtils.isValidPin("12345a"))
        assertEquals(16, NetworkUtils.randomBytes(16).size)
    }

    @Test
    fun networkInterfaceClassificationFiltersCellularAndVpn() {
        assertTrue(NetworkUtils.isCellularOrVpnInterface("rmnet0"))
        assertTrue(NetworkUtils.isCellularOrVpnInterface("ccmni1"))
        assertTrue(NetworkUtils.isCellularOrVpnInterface("tun0"))
        assertTrue(NetworkUtils.isCellularOrVpnInterface("v4-rmnet_data0"))
        assertFalse(NetworkUtils.isCellularOrVpnInterface("wlan0"))
        assertFalse(NetworkUtils.isCellularOrVpnInterface("swlan0"))

        assertTrue(NetworkUtils.isApInterface("ap0"))
        assertTrue(NetworkUtils.isApInterface("swlan0"))
        assertTrue(NetworkUtils.isApInterface("wlan1"))
        assertTrue(NetworkUtils.isApInterface("p2p-wlan0-0"))
        assertTrue(NetworkUtils.isApInterface("rndis0"))
        assertFalse(NetworkUtils.isApInterface("wlan0"))
    }
}
