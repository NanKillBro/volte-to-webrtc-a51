package dev.voltewebrtc.core.crypto

import dev.voltewebrtc.core.protocol.CallDirection
import dev.voltewebrtc.core.protocol.CallPayload
import dev.voltewebrtc.core.protocol.DeviceRole
import dev.voltewebrtc.core.protocol.EncryptedEnvelopeBody
import dev.voltewebrtc.core.protocol.SignalEvents
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.Base64

class E2eeCipherTest {
    @Test
    fun encryptAndDecryptBodyRoundTrip() {
        val key = E2eeCipher.generateKey()
        val cipher = E2eeCipher(key)
        val body = EncryptedEnvelopeBody(
            callId = "call-42",
            event = SignalEvents.CALL_OFFER,
            ts = 1_750_000_000_000L,
            seq = 1L,
            payload = CallPayload.CallOffer(
                sdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 AA:BB",
                direction = CallDirection.INCOMING,
                remoteNumber = "+84901234567",
            ),
        )

        val frame = cipher.encryptBody(body, senderRole = DeviceRole.GATEWAY)
        val decrypted = cipher.decryptBody(
            ciphertextB64 = frame.ciphertextB64,
            nonceB64 = frame.nonceB64,
            expectedEvent = SignalEvents.CALL_OFFER,
            expectedCallId = "call-42",
            senderRole = DeviceRole.GATEWAY,
        )

        assertEquals(body, decrypted)
        // Fresh random nonce on every encryption
        val frame2 = cipher.encryptBody(body, senderRole = DeviceRole.GATEWAY)
        assertNotEquals(frame.nonceB64, frame2.nonceB64)
        assertNotEquals(frame.ciphertextB64, frame2.ciphertextB64)
    }

    @Test
    fun rejectsWrongKeyAadMismatchAndCiphertextTampering() {
        val key1 = E2eeCipher.generateKey()
        val key2 = E2eeCipher.generateKey()
        val cipher1 = E2eeCipher(key1)
        val cipher2 = E2eeCipher(key2)

        val body = EncryptedEnvelopeBody(
            callId = "call-99",
            event = SignalEvents.CALL_CONTROL,
            ts = 1_750_000_000_000L,
            payload = CallPayload.CallControl(action = "accept"),
        )
        val frame = cipher1.encryptBody(body, senderRole = DeviceRole.CLIENT)

        // Wrong key
        assertThrows(E2eeException::class.java) {
            cipher2.decryptBody(frame.ciphertextB64, frame.nonceB64, SignalEvents.CALL_CONTROL, "call-99", DeviceRole.CLIENT)
        }
        // Tampered callId in outer wire header
        assertThrows(E2eeException::class.java) {
            cipher1.decryptBody(frame.ciphertextB64, frame.nonceB64, SignalEvents.CALL_CONTROL, "call-100", DeviceRole.CLIENT)
        }
        // Tampered event in outer wire header
        assertThrows(E2eeException::class.java) {
            cipher1.decryptBody(frame.ciphertextB64, frame.nonceB64, SignalEvents.CALL_OFFER, "call-99", DeviceRole.CLIENT)
        }
        // Reflection attack (wrong senderRole)
        assertThrows(E2eeException::class.java) {
            cipher1.decryptBody(frame.ciphertextB64, frame.nonceB64, SignalEvents.CALL_CONTROL, "call-99", DeviceRole.GATEWAY)
        }
        // Flipped bit in ciphertext
        val rawCt = Base64.getDecoder().decode(frame.ciphertextB64)
        rawCt[0] = (rawCt[0].toInt() xor 0x01).toByte()
        val tamperedCt = Base64.getEncoder().encodeToString(rawCt)
        assertThrows(E2eeException::class.java) {
            cipher1.decryptBody(tamperedCt, frame.nonceB64, SignalEvents.CALL_CONTROL, "call-99", DeviceRole.CLIENT)
        }
    }

    @Test
    fun keyEncodingAndFingerprintAreStable() {
        val key = E2eeCipher.generateKey()
        val encoded = E2eeCipher.encodeKey(key)
        val decoded = E2eeCipher.decodeKey(encoded)
        assertArrayEquals(key, decoded)
        assertEquals(16, E2eeCipher.keyFingerprint(key).length)
        assertEquals(E2eeCipher.keyFingerprint(key), E2eeCipher.keyFingerprint(decoded))
    }
}
