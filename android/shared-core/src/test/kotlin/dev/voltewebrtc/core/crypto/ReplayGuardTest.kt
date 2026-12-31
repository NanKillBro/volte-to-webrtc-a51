package dev.voltewebrtc.core.crypto

import dev.voltewebrtc.core.protocol.DeviceRole
import dev.voltewebrtc.core.protocol.SignalEvents
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReplayGuardTest {
    @Test
    fun rejectsDuplicateNoncesAndStaleLiveTimestamps() {
        var nowMs = 1_750_000_000_000L
        val guard = ReplayGuard(
            maxLiveSkewMs = 60_000L,
            maxOfflineAgeMs = 24 * 60 * 60_000L,
            maxTrackedNonces = 100,
            clockMs = { nowMs },
        )

        // Fresh live event accepted once
        assertTrue(guard.accept(DeviceRole.GATEWAY, SignalEvents.CALL_OFFER, "nonce-1", nowMs))
        // Immediate replay rejected
        assertFalse(guard.accept(DeviceRole.GATEWAY, SignalEvents.CALL_OFFER, "nonce-1", nowMs))
        // Same nonce from opposite role is a distinct key namespace
        assertTrue(guard.accept(DeviceRole.CLIENT, SignalEvents.CALL_ANSWER, "nonce-1", nowMs))

        // Live event older than skew window rejected
        assertFalse(guard.accept(DeviceRole.GATEWAY, SignalEvents.CALL_CONTROL, "nonce-old", nowMs - 120_000L))
        // Live event too far in the future rejected
        assertFalse(guard.accept(DeviceRole.GATEWAY, SignalEvents.CALL_CONTROL, "nonce-future", nowMs + 120_000L))
    }

    @Test
    fun allowsHistoricalOfflineMissedCallsWhileBlockingReplays() {
        val nowMs = 1_750_000_000_000L
        val guard = ReplayGuard(
            maxLiveSkewMs = 60_000L,
            maxOfflineAgeMs = 7 * 24 * 60 * 60_000L,
            clockMs = { nowMs },
        )

        val twoDaysAgo = nowMs - 2 * 24 * 60 * 60_000L
        assertTrue(guard.accept(DeviceRole.GATEWAY, SignalEvents.CALL_MISSED, "missed-nonce-1", twoDaysAgo))
        assertFalse(guard.accept(DeviceRole.GATEWAY, SignalEvents.CALL_MISSED, "missed-nonce-1", twoDaysAgo))

        // Too old (8 days) rejected even for offline events
        val eightDaysAgo = nowMs - 8 * 24 * 60 * 60_000L
        assertFalse(guard.accept(DeviceRole.GATEWAY, SignalEvents.CALL_MISSED, "missed-nonce-old", eightDaysAgo))
    }
}
