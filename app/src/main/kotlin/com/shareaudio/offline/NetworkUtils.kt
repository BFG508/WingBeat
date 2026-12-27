package com.shareaudio.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale

data class QrPairingPayload(
    val ssid: String,
    val pass: String,
    val ip: String,
    val pin: String,
    val deviceName: String
)

object NetworkUtils {

    val HANDSHAKE_MAGIC: ByteArray = "WBM2".toByteArray(Charsets.UTF_8)
    const val PK_BYTES = 1184
    const val CT_BYTES = 1088
    const val SID_BYTES = 8
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 16
    const val TAG_BYTES = 32

    private const val QR_PREFIX = "WB2|"
    private val PIN_REGEX = Regex("^\\d{6}$")
    private val rng = SecureRandom()

    fun isValidPin(pin: String?): Boolean = pin != null && PIN_REGEX.matches(pin)

    fun generatePin(): String = String.format(Locale.US, "%06d", rng.nextInt(1_000_000))

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { rng.nextBytes(it) }

    fun isPrivateIp(addr: InetAddress?): Boolean {
        if (addr !is Inet4Address || addr.isLoopbackAddress) return false
        val b = addr.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 10 ||
            (b0 == 172 && b1 in 16..31) ||
            (b0 == 192 && b1 == 168) ||
            (b0 == 169 && b1 == 254)
    }

    fun parseIpv4Strict(ip: String?): InetAddress? {
        if (ip == null) return null
        val p = ip.trim().split('.')
        if (p.size != 4) return null
        val b = ByteArray(4)
        return try {
            for (i in 0..3) {
                val seg = p[i]
                if (seg.isEmpty() || seg.length > 3 || seg.any { !it.isDigit() }) return null
                val v = seg.toInt()
                if (v !in 0..255) return null
                b[i] = v.toByte()
            }
            InetAddress.getByAddress(b)
        } catch (_: Exception) {
            null
        }
    }

    fun isPrivateIpStr(ip: String?): Boolean {
        val a = parseIpv4Strict(ip) ?: return false
        return isPrivateIp(a)
    }

    fun isCellularOrVpnInterface(name: String): Boolean {
        val n = name.lowercase(Locale.US)
        return n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp") ||
            n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("clat") ||
            n.startsWith("v4-rmnet") || n.startsWith("dummy")
    }

    fun isApInterface(name: String): Boolean {
        val n = name.lowercase(Locale.US)
        return n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") ||
            n.startsWith("wlan1") || n.startsWith("wlan2") || n.startsWith("p2p") ||
            n.startsWith("rndis")
    }

    fun getLocalIps(): List<String> {
        val priority = ArrayList<String>()
        val others = ArrayList<String>()
        try {
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp || nif.isLoopback) continue
                if (isCellularOrVpnInterface(nif.name)) continue
                val isApIf = isApInterface(nif.name)
                for (a in Collections.list(nif.inetAddresses)) {
                    if (!isPrivateIp(a)) continue
                    val host = a.hostAddress ?: continue
                    if (isApIf || host.endsWith(".1")) {
                        if (host !in priority) priority.add(host)
                    } else if (host !in others) {
                        others.add(host)
                    }
                }
            }
        } catch (_: Exception) {
        }
        priority.addAll(others)
        return priority
    }

    fun getBroadcasts(): List<InetAddress> {
        val out = ArrayList<InetAddress>()
        try {
            out.add(InetAddress.getByName("255.255.255.255"))
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    val bc = ia.broadcast
                    if (bc is Inet4Address && bc !in out) out.add(bc)
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun firstPrivateGateway(cm: ConnectivityManager, net: android.net.Network): String {
        val lp = cm.getLinkProperties(net) ?: return ""
        for (route in lp.routes) {
            val gw = route.gateway
            if (gw != null && isPrivateIp(gw)) {
                return gw.hostAddress ?: ""
            }
        }
        return ""
    }

    fun getGatewayIp(ctx: Context): String {
        return try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return ""
            val active = cm.activeNetwork
            if (active != null) {
                val gw = firstPrivateGateway(cm, active)
                if (gw.isNotEmpty()) return gw
            }
            // Fallback for local-only Wi-Fi / Hotspot networks while cellular remains activeNetwork
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            for (net in networks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                val gw = firstPrivateGateway(cm, net)
                if (gw.isNotEmpty()) return gw
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    fun encodeQrPayload(payload: QrPairingPayload): String {
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
        return buildString {
            append(QR_PREFIX)
            append(enc(payload.ssid)).append('|')
            append(enc(payload.pass)).append('|')
            append(enc(payload.ip)).append('|')
            append(enc(payload.pin)).append('|')
            append(enc(payload.deviceName.take(40)))
        }
    }

    fun isSupportedQrPrefix(raw: String?): Boolean =
        raw != null && raw.startsWith(QR_PREFIX)

    fun parseQrPayload(raw: String?): QrPairingPayload? {
        if (raw == null || raw.length > 512 || !raw.startsWith(QR_PREFIX)) return null

        val parts = raw.split('|')
        if (parts.size < 5) return null
        return try {
            fun dec(s: String): String = URLDecoder.decode(s, "UTF-8")
            val ssid = dec(parts[1])
            val pass = dec(parts[2])
            val ip = dec(parts[3]).trim()
            val pin = dec(parts[4]).trim()
            val name = if (parts.size >= 6) dec(parts[5]).trim().take(40) else ""
            if (ssid.length > 64 || pass.length > 64) return null
            if (!isPrivateIpStr(ip) || !isValidPin(pin)) return null
            QrPairingPayload(ssid, pass, ip, pin, name)
        } catch (_: Exception) {
            null
        }
    }
}
