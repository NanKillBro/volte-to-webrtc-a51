package dev.voltewebrtc.core.protocol

import dev.voltewebrtc.core.crypto.E2eeCipher
import dev.voltewebrtc.core.crypto.ReplayGuard
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UssdProtocolTest {
    @Test
    fun `detects valid USSD codes and leaves voice numbers and CLIR prefixes untouched`() {
        assertTrue(UssdCodeHelper.isUssdCode("*101#"))
        assertTrue(UssdCodeHelper.isUssdCode("  *102#  "))
        assertTrue(UssdCodeHelper.isUssdCode("*100*123456789012#"))
        assertTrue(UssdCodeHelper.isUssdCode("*#21#"))
        assertTrue(UssdCodeHelper.isUssdCode("##002#"))
        assertTrue(UssdCodeHelper.isUssdCode("#31#"))

        assertFalse(UssdCodeHelper.isUssdCode(""))
        assertFalse(UssdCodeHelper.isUssdCode("*#"))
        assertFalse(UssdCodeHelper.isUssdCode("###"))
        assertFalse(UssdCodeHelper.isUssdCode("900"))
        assertFalse(UssdCodeHelper.isUssdCode("0901234567"))
        assertFalse(UssdCodeHelper.isUssdCode("+84901234567"))
        assertFalse(UssdCodeHelper.isUssdCode("*31#0901234567"))
        assertFalse(UssdCodeHelper.isUssdCode("#31#0901234567"))
        assertFalse(UssdCodeHelper.isUssdCode("*88"))
        assertFalse(UssdCodeHelper.isUssdCode("*101#abc"))
    }

    @Test
    fun `encrypts and decrypts USSD request and response payloads end-to-end`() {
        val cipher = E2eeCipher(E2eeCipher.generateKey())
        val reqBody = EncryptedEnvelopeBody(
            callId = "ussd-1",
            event = SignalEvents.USSD_REQUEST,
            ts = 1_767_200_000_000L,
            payload = CallPayload.UssdRequest(requestId = "ussd-1", code = "*101#"),
        )
        val encReq = cipher.encryptBody(reqBody, DeviceRole.CLIENT)
        val decReq = cipher.decryptBody(
            ciphertextB64 = encReq.ciphertextB64,
            nonceB64 = encReq.nonceB64,
            expectedEvent = SignalEvents.USSD_REQUEST,
            expectedCallId = "ussd-1",
            senderRole = DeviceRole.CLIENT,
        )
        assertEquals(reqBody, decReq)

        val resBody = EncryptedEnvelopeBody(
            callId = "ussd-1",
            event = SignalEvents.USSD_RESPONSE,
            ts = 1_767_200_001_500L,
            payload = CallPayload.UssdResponse(
                requestId = "ussd-1",
                code = "*101#",
                success = true,
                message = "TKC: 50.000d. HSD: 01/06/2027",
                respondedAtMs = 1_767_200_001_500L,
            ),
        )
        val encRes = cipher.encryptBody(resBody, DeviceRole.GATEWAY)
        val decRes = cipher.decryptBody(
            ciphertextB64 = encRes.ciphertextB64,
            nonceB64 = encRes.nonceB64,
            expectedEvent = SignalEvents.USSD_RESPONSE,
            expectedCallId = "ussd-1",
            senderRole = DeviceRole.GATEWAY,
        )
        assertEquals(resBody, decRes)
    }

    @Test
    fun `replay guard treats USSD events as live-only`() {
        val now = 1_767_200_000_000L
        val guard = ReplayGuard(clockMs = { now })
        val stale = now - 10 * 60_000L

        assertTrue(guard.accept(DeviceRole.CLIENT, SignalEvents.USSD_REQUEST, "n-1", now))
        assertFalse(guard.accept(DeviceRole.CLIENT, SignalEvents.USSD_REQUEST, "n-2", stale))
        assertFalse(guard.accept(DeviceRole.GATEWAY, SignalEvents.USSD_RESPONSE, "n-3", stale))
    }
}
