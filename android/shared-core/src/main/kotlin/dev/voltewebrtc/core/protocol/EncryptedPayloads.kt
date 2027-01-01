package dev.voltewebrtc.core.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

object CallDirection {
    const val INCOMING = "incoming"
    const val OUTGOING = "outgoing"
}

object ControlAction {
    const val ACCEPT = "accept"
    const val REJECT = "reject"
    const val HANGUP = "hangup"
    const val DTMF_START = "dtmf_start"
    const val DTMF_STOP = "dtmf_stop"
    const val STATE_UPDATE = "state_update"
    const val ICE_RESTART_REQUEST = "ice_restart_request"
    const val SET_UPLINK_GAIN = "set_uplink_gain"
}

object SmsDeliveryStatus {
    const val RECEIVED = "received"
    const val SENDING = "sending"
    const val SENT = "sent"
    const val DELIVERED = "delivered"
    const val FAILED = "failed"
}

@Serializable
data class EncryptedEnvelopeBody(
    val v: Int = 1,
    val callId: String,
    val event: String,
    val ts: Long,
    val seq: Long = 0L,
    val payload: CallPayload,
)

@Serializable
sealed class CallPayload {
    @Serializable
    @SerialName("call_offer")
    data class CallOffer(
        val sdp: String,
        val direction: String,
        val remoteNumber: String? = null,
        val remoteName: String? = null,
        val simSlot: Int = 0,
    ) : CallPayload()

    @Serializable
    @SerialName("call_answer")
    data class CallAnswer(
        val sdp: String,
        val uplinkGain: Float? = null,
    ) : CallPayload()

    @Serializable
    @SerialName("ice_candidate")
    data class IceCandidate(
        val sdpMid: String? = null,
        val sdpMLineIndex: Int,
        val sdp: String,
    ) : CallPayload()

    @Serializable
    @SerialName("dial_request")
    data class DialRequest(
        val number: String,
        val simSlot: Int = 0,
    ) : CallPayload()

    @Serializable
    @SerialName("call_control")
    data class CallControl(
        val action: String,
        val state: String? = null,
        val reason: String? = null,
        val dtmfDigit: String? = null,
        val gain: Float? = null,
    ) : CallPayload()

    @Serializable
    @SerialName("missed_call")
    data class MissedCall(
        val remoteNumber: String? = null,
        val startedAtMs: Long,
        val reason: String = "missed",
    ) : CallPayload()

    @Serializable
    @SerialName("history_sync")
    data class HistorySync(
        val entries: List<CallHistoryEntry>,
    ) : CallPayload()

    @Serializable
    @SerialName("sms_received")
    data class SmsReceived(
        val smsId: String,
        val sender: String,
        val body: String,
        val receivedAtMs: Long,
        val simSlot: Int = 0,
        val subId: Int = -1,
    ) : CallPayload()

    @Serializable
    @SerialName("sms_send_request")
    data class SmsSendRequest(
        val smsId: String,
        val recipient: String,
        val body: String,
        val simSlot: Int = 0,
        val subId: Int = -1,
    ) : CallPayload()

    @Serializable
    @SerialName("sms_send_result")
    data class SmsSendResult(
        val smsId: String,
        val status: String,
        val errorCode: Int? = null,
        val errorMessage: String? = null,
        val updatedAtMs: Long,
    ) : CallPayload()

    @Serializable
    @SerialName("sms_sync_request")
    data class SmsSyncRequest(
        val syncId: String,
        val limit: Int = 300,
        val sinceTimestampMs: Long = 0L,
    ) : CallPayload()

    @Serializable
    @SerialName("sms_sync_batch")
    data class SmsSyncBatch(
        val syncId: String,
        val batchIndex: Int,
        val totalBatches: Int,
        val items: List<SmsHistoryItem>,
    ) : CallPayload()

    @Serializable
    @SerialName("ussd_request")
    data class UssdRequest(
        val requestId: String,
        val code: String,
        val simSlot: Int = 0,
        val subId: Int = -1,
    ) : CallPayload()

    @Serializable
    @SerialName("ussd_response")
    data class UssdResponse(
        val requestId: String,
        val code: String,
        val success: Boolean,
        val message: String? = null,
        val failureCode: Int? = null,
        val respondedAtMs: Long,
    ) : CallPayload()

    /** Forward-compatible extension hook for future features (multi-SIM, etc.). */
    @Serializable
    @SerialName("extension")
    data class Extension(
        val kind: String,
        val dataJson: String,
    ) : CallPayload()
}

@Serializable
data class CallHistoryEntry(
    val callId: String,
    val direction: String,
    val remoteNumber: String? = null,
    val startedAtMs: Long,
    val durationMs: Long = 0L,
    val outcome: String,
    val recordingPath: String? = null,
)

@Serializable
data class SmsHistoryItem(
    val gatewaySmsId: Long,
    val address: String,
    val body: String,
    val direction: String,
    val timestampMs: Long,
    val subId: Int = -1,
    val read: Boolean = true,
)
