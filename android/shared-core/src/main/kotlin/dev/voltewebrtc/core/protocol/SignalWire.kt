package dev.voltewebrtc.core.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object DeviceRole {
    const val GATEWAY = "gateway"
    const val CLIENT = "client"
}

object WireType {
    const val ENVELOPE = "envelope"
    const val ACK = "ack"
    const val PRESENCE = "presence"
    const val PING = "ping"
    const val PONG = "pong"
    const val ERROR = "error"
}

object SignalEvents {
    const val CALL_OFFER = "call.offer"
    const val CALL_ANSWER = "call.answer"
    const val CALL_ICE = "call.ice"
    const val CALL_CONTROL = "call.control"
    const val CALL_DIAL = "call.dial"
    const val CALL_END = "call.end"
    const val CALL_REJECT = "call.reject"
    const val CALL_MISSED = "call.missed"
    const val HISTORY_SYNC = "history.sync"

    const val SMS_RECEIVED = "sms.received"
    const val SMS_SEND_REQUEST = "sms.send_request"
    const val SMS_SEND_RESULT = "sms.send_result"
    const val SMS_SYNC_REQUEST = "sms.sync_request"
    const val SMS_SYNC_BATCH = "sms.sync_batch"

    const val USSD_REQUEST = "ussd.request"
    const val USSD_RESPONSE = "ussd.response"

    // Events allowed to arrive with older timestamps when drained from VPS OfflineQueue.
    val OFFLINE_REPLAYABLE_EVENTS: Set<String> = setOf(
        CALL_MISSED,
        HISTORY_SYNC,
        SMS_RECEIVED,
        SMS_SEND_RESULT,
    )
}

@OptIn(ExperimentalSerializationApi::class)
val ProtocolJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
data class SignalMessage(
    val v: Int = 1,
    val type: String,
    val id: String? = null,
    val callId: String? = null,
    val from: String? = null,
    val fromRole: String? = null,
    val to: String? = null,
    val event: String? = null,
    val queueIfOffline: Boolean = false,
    val wakeIfOffline: Boolean = false,
    val ciphertext: String? = null,
    val nonce: String? = null,
    val ts: Long = 0L,
    val presence: PresencePayload? = null,
    val error: String? = null,
)

@Serializable
data class OnlineDevice(
    val deviceId: String,
    val role: String,
)

@Serializable
data class PresencePayload(
    val gatewayOnline: Boolean = false,
    val clientsOnline: Int = 0,
    val devices: List<OnlineDevice> = emptyList(),
)

@Serializable
data class RedeemPairRequest(
    val pairCode: String,
    val label: String? = null,
)

@Serializable
data class RedeemPairResponse(
    val result: String,
    val deviceId: String? = null,
    val role: String? = null,
    val label: String? = null,
    val token: String? = null,
    val wsUrl: String? = null,
    val bootstrapBlob: String? = null,
)

@Serializable
data class ServerStatusResponse(
    val result: String,
    val deviceId: String? = null,
    val role: String? = null,
    val gatewayOnline: Boolean = false,
    val clientsOnline: Int = 0,
    val turnEnabled: Boolean = false,
    val fcmEnabled: Boolean = false,
)

@Serializable
data class IceCredentialsRequest(
    val ttlSeconds: Int = 600,
    val relayOnly: Boolean = false,
)

@Serializable
data class IceCredentialsResponse(
    val result: String,
    val urls: List<String> = emptyList(),
    val username: String? = null,
    val credential: String? = null,
    val ttlSeconds: Int = 600,
    val relayOnly: Boolean = false,
)

@Serializable
data class FcmRegisterRequest(
    val fcmToken: String,
)

@Serializable
data class BasicResultResponse(
    val result: String,
)

/**
 * Out-of-band pairing QR payload scanned directly between A51 and 14T Pro.
 * Never uploaded to the VPS in plaintext so the server cannot learn the E2EE key.
 */
@Serializable
data class PairingQrPayload(
    val v: Int = 1,
    val wsUrl: String,
    val pairCode: String,
    val e2eeKey: String,
    @SerialName("gwId") val gatewayDeviceId: String? = null,
)
