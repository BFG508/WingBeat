package com.shareaudio.offline

import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe IP lockout limiter for the `WBM2` handshake endpoint.
 * Default policy: 5 consecutive failed attempts lock out the peer IP for 60 seconds.
 */
class HandshakeRateLimiter(
    private val maxAttempts: Long = 5L,
    private val lockoutMs: Long = 60_000L,
    private val maxTrackedIps: Int = 64
) {
    private val entries = ConcurrentHashMap<InetAddress, LongArray>()

    fun isLockedOut(ip: InetAddress, nowMs: Long): Boolean {
        prune(nowMs)
        val entry = entries[ip] ?: return false
        return entry[1] > 0L && nowMs < entry[1]
    }

    fun registerFailure(ip: InetAddress, nowMs: Long) {
        prune(nowMs)
        entries.compute(ip) { _, cur ->
            if (cur == null || (cur[1] > 0L && nowMs >= cur[1])) {
                longArrayOf(1L, 0L)
            } else {
                cur[0]++
                if (cur[0] >= maxAttempts) {
                    cur[0] = 0L
                    cur[1] = nowMs + lockoutMs
                }
                cur
            }
        }
    }

    fun clearSuccess(ip: InetAddress) {
        entries.remove(ip)
    }

    fun clearAll() {
        entries.clear()
    }

    fun trackedCount(): Int = entries.size

    private fun prune(nowMs: Long) {
        if (entries.size < maxTrackedIps) return
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value[1] > 0L && nowMs >= e.value[1]) {
                it.remove()
            }
        }
        if (entries.size >= maxTrackedIps) {
            entries.clear()
        }
    }
}
