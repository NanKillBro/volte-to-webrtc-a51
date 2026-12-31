package dev.voltewebrtc.core.crypto

import dev.voltewebrtc.core.protocol.EncryptedEnvelopeBody
import dev.voltewebrtc.core.protocol.ProtocolJson
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class E2eeException(message: String, cause: Throwable? = null) : GeneralSecurityException(message, cause)

data class EncryptedFrame(
    val ciphertextB64: String,
    val nonceB64: String,
)

class E2eeCipher(rawKey: ByteArray) {
    private val keySpec: SecretKeySpec
    private val secureRandom = SecureRandom()

    init {
        require(rawKey.size == KEY_BYTES) { "AES-256 key must be exactly $KEY_BYTES bytes" }
        keySpec = SecretKeySpec(rawKey.copyOf(), "AES")
    }

    fun encryptBody(body: EncryptedEnvelopeBody, senderRole: String): EncryptedFrame {
        val plaintext = ProtocolJson.encodeToString(EncryptedEnvelopeBody.serializer(), body)
            .toByteArray(StandardCharsets.UTF_8)
        val aad = buildAad(event = body.event, callId = body.callId, senderRole = senderRole)
        return encryptBytes(plaintext, aad)
    }

    fun decryptBody(
        ciphertextB64: String,
        nonceB64: String,
        expectedEvent: String,
        expectedCallId: String,
        senderRole: String,
    ): EncryptedEnvelopeBody {
        val aad = buildAad(event = expectedEvent, callId = expectedCallId, senderRole = senderRole)
        val plaintext = decryptBytes(ciphertextB64, nonceB64, aad)
        val body = try {
            ProtocolJson.decodeFromString(
                EncryptedEnvelopeBody.serializer(),
                String(plaintext, StandardCharsets.UTF_8),
            )
        } catch (e: Exception) {
            throw E2eeException("Failed to decode decrypted envelope body", e)
        }
        if (body.event != expectedEvent || body.callId != expectedCallId) {
            throw E2eeException("Decrypted envelope metadata mismatch")
        }
        return body
    }

    fun encryptBytes(plaintext: ByteArray, aad: ByteArray): EncryptedFrame {
        val nonce = ByteArray(NONCE_BYTES)
        secureRandom.nextBytes(nonce)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        return EncryptedFrame(
            ciphertextB64 = Base64.getEncoder().encodeToString(ciphertext),
            nonceB64 = Base64.getEncoder().encodeToString(nonce),
        )
    }

    fun decryptBytes(ciphertextB64: String, nonceB64: String, aad: ByteArray): ByteArray {
        val ciphertext = try {
            Base64.getDecoder().decode(ciphertextB64)
        } catch (e: IllegalArgumentException) {
            throw E2eeException("Invalid base64 ciphertext", e)
        }
        val nonce = try {
            Base64.getDecoder().decode(nonceB64)
        } catch (e: IllegalArgumentException) {
            throw E2eeException("Invalid base64 nonce", e)
        }
        if (nonce.size != NONCE_BYTES) {
            throw E2eeException("Invalid GCM nonce length: ${nonce.size}")
        }
        if (ciphertext.size < TAG_BYTES) {
            throw E2eeException("Ciphertext shorter than GCM tag")
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } catch (e: GeneralSecurityException) {
            throw E2eeException("AES-GCM authentication failed", e)
        }
    }

    companion object {
        const val KEY_BYTES = 32
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        const val TAG_BYTES = TAG_BITS / 8
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        fun generateKey(): ByteArray {
            val key = ByteArray(KEY_BYTES)
            SecureRandom().nextBytes(key)
            return key
        }

        fun encodeKey(rawKey: ByteArray): String {
            require(rawKey.size == KEY_BYTES) { "AES-256 key must be $KEY_BYTES bytes" }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(rawKey)
        }

        fun decodeKey(encoded: String): ByteArray {
            val trimmed = encoded.trim()
            val decoded = try {
                Base64.getUrlDecoder().decode(trimmed)
            } catch (_: IllegalArgumentException) {
                Base64.getDecoder().decode(trimmed)
            }
            require(decoded.size == KEY_BYTES) { "Decoded AES-256 key must be $KEY_BYTES bytes" }
            return decoded
        }

        fun keyFingerprint(rawKey: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(rawKey)
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        // Binds outer routing fields and sender role into GCM AAD to prevent VPS tampering or reflection.
        fun buildAad(event: String, callId: String, senderRole: String): ByteArray {
            return "volte-v1|$event|$callId|$senderRole".toByteArray(StandardCharsets.UTF_8)
        }
    }
}
