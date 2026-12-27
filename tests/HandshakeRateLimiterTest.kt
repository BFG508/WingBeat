package com.shareaudio.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class HandshakeRateLimiterTest {

    @Test
    fun locksOutOnFifthFailureAndUnlocksAfterCooldown() {
        val limiter = HandshakeRateLimiter(maxAttempts = 5L, lockoutMs = 60_000L, maxTrackedIps = 64)
        val ip = InetAddress.getByName("192.168.43.10")
        val t0 = 1_000_000L

        for (i in 1..4) {
            limiter.registerFailure(ip, t0 + i)
            assertFalse("Must not lock out after $i failures", limiter.isLockedOut(ip, t0 + i))
        }

        limiter.registerFailure(ip, t0 + 5)
        assertTrue(limiter.isLockedOut(ip, t0 + 5))
        assertTrue(limiter.isLockedOut(ip, t0 + 60_004))
        assertFalse(limiter.isLockedOut(ip, t0 + 60_005))
    }

    @Test
    fun clearSuccessResetsFailureCount() {
        val limiter = HandshakeRateLimiter(maxAttempts = 5L, lockoutMs = 60_000L, maxTrackedIps = 64)
        val ip = InetAddress.getByName("192.168.43.11")
        val t0 = 2_000_000L

        repeat(4) { limiter.registerFailure(ip, t0) }
        limiter.clearSuccess(ip)
        assertFalse(limiter.isLockedOut(ip, t0))
        repeat(4) { limiter.registerFailure(ip, t0 + 10) }
        assertFalse(limiter.isLockedOut(ip, t0 + 10))
    }

    @Test
    fun prunesExpiredEntriesAndBoundsTrackedIps() {
        val limiter = HandshakeRateLimiter(maxAttempts = 2L, lockoutMs = 1_000L, maxTrackedIps = 4)
        for (i in 1..6) {
            val ip = InetAddress.getByName("10.0.0.$i")
            limiter.registerFailure(ip, 100L)
        }
        assertTrue(limiter.trackedCount() <= 4)
        assertEquals(0, limiter.trackedCount().let { limiter.clearAll(); limiter.trackedCount() })
    }
}
