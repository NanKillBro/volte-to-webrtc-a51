package dev.voltewebrtc.core.protocol

import dev.voltewebrtc.core.crypto.E2eeCipher
import dev.voltewebrtc.core.crypto.ReplayGuard
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmsProtocolTest {
    @Test
    fun `encrypts and decrypts unicode Vietnamese SMS payloads end-to-end`() {
        val cipher = E2eeCipher(E2eeCipher.generateKey())
        val body = EncryptedEnvelopeBody(
            callId = "sms-uuid-1",
            event = SignalEvents.SMS_RECEIVED,
            ts = 1_700_000_000_000L,
            payload = CallPayload.SmsReceived(
                smsId = "sms-uuid-1",
                sender = "+84901234567",
                body = "Mã xác thực OTP của bạn là 482910. Không chia sẻ cho ai!",
                receivedAtMs = 1_700_000_000_000L,
                simSlot = 1,
                subId = 2,
            ),
        )
        val enc = cipher.encryptBody(body, DeviceRole.GATEWAY)
        val restored = cipher.decryptBody(
            ciphertextB64 = enc.ciphertextB64,
            nonceB64 = enc.nonceB64,
            expectedEvent = SignalEvents.SMS_RECEIVED,
            expectedCallId = "sms-uuid-1",
            senderRole = DeviceRole.GATEWAY,
        )

        val sms = restored.payload as CallPayload.SmsReceived
        assertEquals("sms-uuid-1", sms.smsId)
        assertEquals("+84901234567", sms.sender)
        assertEquals("Mã xác thực OTP của bạn là 482910. Không chia sẻ cho ai!", sms.body)
        assertEquals(2, sms.subId)
    }

    @Test
    fun `replay guard allows offline queued sms_received up to 7 days while rejecting duplicates`() {
        val now = 1_700_500_000_000L
        val guard = ReplayGuard(clockMs = { now })
        val twoDaysAgo = now - 2 * 24 * 60 * 60_000L

        assertTrue(guard.accept(DeviceRole.GATEWAY, SignalEvents.SMS_RECEIVED, "nonce-sms-1", twoDaysAgo))
        assertFalse(guard.accept(DeviceRole.GATEWAY, SignalEvents.SMS_RECEIVED, "nonce-sms-1", twoDaysAgo))

        // Outgoing sms.send_request is live-only and rejects stale 2-day-old replay.
        assertFalse(guard.accept(DeviceRole.CLIENT, SignalEvents.SMS_SEND_REQUEST, "nonce-req-1", twoDaysAgo))
    }
}
