package dev.voltewebrtc.gateway.config

import dev.voltewebrtc.core.crypto.E2eeCipher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GatewayConfigTest {
    @Test
    fun configuredFlagAndFingerprintWork() {
        val empty = GatewayConfig()
        assertFalse(empty.isConfigured)
        assertEquals("", empty.e2eeFingerprint())

        val key = E2eeCipher.encodeKey(E2eeCipher.generateKey())
        val configured = GatewayConfig(
            wsUrl = "wss://voice.example.com/ws",
            deviceId = "a51-gw",
            bearerToken = "tok-123",
            e2eeKeyB64 = key,
        )
        assertTrue(configured.isConfigured)
        assertEquals(16, configured.e2eeFingerprint().length)
        assertEquals(GatewayConfig.DEFAULT_UPLINK_GAIN, configured.uplinkGain)
    }
}
