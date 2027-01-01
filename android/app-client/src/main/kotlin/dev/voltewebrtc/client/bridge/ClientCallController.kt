package dev.voltewebrtc.client.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import dev.voltewebrtc.client.audio.CallRecordingManager
import dev.voltewebrtc.client.data.CallHistoryStore
import dev.voltewebrtc.client.data.ClientConfig
import dev.voltewebrtc.client.data.ClientConfigStore
import dev.voltewebrtc.client.data.LocalContactResolver
import dev.voltewebrtc.client.data.SmsStore
import dev.voltewebrtc.client.service.ClientWakeService
import dev.voltewebrtc.client.service.FcmRegistrar
import dev.voltewebrtc.client.sms.SmsNotificationHelper
import dev.voltewebrtc.client.telecom.AudioRouteOption
import dev.voltewebrtc.client.telecom.BridgeCallConnection
import dev.voltewebrtc.client.telecom.TelecomAccountRegistrar
import dev.voltewebrtc.client.telecom.TelecomAudioSnapshot
import dev.voltewebrtc.client.ui.CallActivity
import dev.voltewebrtc.client.ui.MainActivity
import dev.voltewebrtc.core.crypto.E2eeCipher
import dev.voltewebrtc.core.protocol.CallDirection
import dev.voltewebrtc.core.protocol.CallHistoryEntry
import dev.voltewebrtc.core.protocol.CallPayload
import dev.voltewebrtc.core.protocol.ControlAction
import dev.voltewebrtc.core.protocol.DeviceRole
import dev.voltewebrtc.core.protocol.PresencePayload
import dev.voltewebrtc.core.protocol.SignalEvents
import dev.voltewebrtc.core.protocol.SmsDeliveryStatus
import dev.voltewebrtc.core.protocol.UssdCodeHelper
import dev.voltewebrtc.core.signaling.ApiClient
import dev.voltewebrtc.core.signaling.ConnectionState
import dev.voltewebrtc.core.signaling.DecryptedSignalEvent
import dev.voltewebrtc.core.signaling.SignalingClient
import dev.voltewebrtc.core.signaling.SignalingConfig
import dev.voltewebrtc.core.webrtc.AudioProfile
import dev.voltewebrtc.core.webrtc.DualChannelWavRecorder
import dev.voltewebrtc.core.webrtc.IceHealthState
import dev.voltewebrtc.core.webrtc.IceServerMapper
import dev.voltewebrtc.core.webrtc.IceTransportMode
import dev.voltewebrtc.core.webrtc.PcmAudioTap
import dev.voltewebrtc.core.webrtc.WebRtcPeerSession
import dev.voltewebrtc.core.webrtc.WebRtcSessionConfig
import dev.voltewebrtc.core.webrtc.WebRtcSessionListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class ClientCallPhase {
    RINGING,
    DIALING,
    CONNECTING,
    ACTIVE,
}

data class ClientCallUiState(
    val callId: String,
    val direction: String,
    val remoteNumber: String?,
    val displayName: String?,
    val phase: ClientCallPhase,
    val iceState: IceHealthState = IceHealthState.NEW,
    val startedAtMs: Long = System.currentTimeMillis(),
    val connectedAtMs: Long? = null,
    val isMuted: Boolean = false,
    val audioRoute: AudioRouteOption = AudioRouteOption.EARPIECE,
    val bluetoothAvailable: Boolean = false,
    val relayOnly: Boolean = false,
    val mediaMode: Boolean = false,
    val isRecording: Boolean = false,
    val recordingStartedAtMs: Long? = null,
)

data class SmsSyncUiState(
    val syncing: Boolean = false,
    val receivedBatches: Int = 0,
    val totalBatches: Int = 0,
    val importedCount: Int = 0,
    val statusText: String = "",
)

data class UssdUiState(
    val requestId: String,
    val code: String,
    val loading: Boolean,
    val success: Boolean? = null,
    val message: String? = null,
    val failureCode: Int? = null,
)

class ClientCallController(
    private val appContext: Context,
    private val configStore: ClientConfigStore,
    val historyStore: CallHistoryStore,
    val smsStore: SmsStore,
    val contactResolver: LocalContactResolver,
    val smsNotifications: SmsNotificationHelper,
    val recordingManager: CallRecordingManager,
    private val apiClient: ApiClient = ApiClient(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callMutex = Mutex()

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _presence = MutableStateFlow<PresencePayload?>(null)
    val presence: StateFlow<PresencePayload?> = _presence.asStateFlow()

    private val _activeCall = MutableStateFlow<ClientCallUiState?>(null)
    val activeCall: StateFlow<ClientCallUiState?> = _activeCall.asStateFlow()

    private val _diagnostics = MutableStateFlow<List<String>>(emptyList())
    val diagnostics: StateFlow<List<String>> = _diagnostics.asStateFlow()

    private val _smsSyncState = MutableStateFlow(SmsSyncUiState())
    val smsSyncState: StateFlow<SmsSyncUiState> = _smsSyncState.asStateFlow()

    private val _ussdState = MutableStateFlow<UssdUiState?>(null)
    val ussdState: StateFlow<UssdUiState?> = _ussdState.asStateFlow()

    @Volatile
    var onActiveCallChanged: ((Boolean) -> Unit)? = null

    @Volatile
    var activeSmsThreadKey: String? = null

    @Volatile
    var isUiForeground: Boolean = false
        private set

    private var foregroundIdleDisconnectJob: Job? = null
    private var activeSmsSyncId: String? = null
    private var smsSyncTimeoutJob: Job? = null
    private var activeUssdRequestId: String? = null
    private var ussdTimeoutJob: Job? = null

    private var signalingClient: SignalingClient? = null
    private val collectorJobs = mutableListOf<Job>()

    private var currentCall: ManagedClientCall? = null
    private var ringtone: Ringtone? = null
    private var toneGenerator: ToneGenerator? = null
    private var toneGeneratorStream: Int = -1
    private val mediaFocus = MediaAudioFocus(appContext)

    private class ManagedClientCall(
        val callId: String,
        val direction: String,
        val remoteNumber: String?,
        val displayName: String?,
        val startedAtMs: Long,
        var phase: ClientCallPhase,
        var connectedAtMs: Long? = null,
        var pendingOfferSdp: String? = null,
        val pendingRemoteIce: MutableList<CallPayload.IceCandidate> = mutableListOf(),
        var webRtc: WebRtcPeerSession? = null,
        var telecomConn: BridgeCallConnection? = null,
        var iceState: IceHealthState = IceHealthState.NEW,
        var isMuted: Boolean = false,
        var audioRoute: AudioRouteOption = AudioRouteOption.EARPIECE,
        var bluetoothAvailable: Boolean = false,
        var relayOnly: Boolean = false,
        val mediaMode: Boolean = false,
        var ended: Boolean = false,
        @Volatile var recorder: DualChannelWavRecorder? = null,
        var recordingStartedAtMs: Long? = null,
        var savedRecordingPath: String? = null,
    ) {
        val audioTapProxy: PcmAudioTap = object : PcmAudioTap {
            override fun onLocalPcm(pcm16Le: ByteArray, sampleRate: Int, channels: Int) {
                recorder?.onLocalPcm(pcm16Le, sampleRate, channels)
            }

            override fun onRemotePcm(pcm16Le: ByteArray, sampleRate: Int, channels: Int) {
                recorder?.onRemotePcm(pcm16Le, sampleRate, channels)
            }
        }
    }

    init {
        ensureNotificationChannels()
    }

    fun logDiag(msg: String) {
        Log.i(TAG, msg)
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        _diagnostics.value = (_diagnostics.value + "[$ts] $msg").takeLast(80)
    }

    fun ensureSignalingStarted() {
        if (signalingClient != null && _connectionState.value != ConnectionState.DISCONNECTED) {
            return
        }
        startSignaling()
    }

    fun startSignaling() {
        val cfg = configStore.current()
        if (!cfg.isPaired) {
            logDiag("Cannot start signaling: client not paired")
            return
        }
        val keyBytes = runCatching { E2eeCipher.decodeKey(cfg.e2eeKeyB64) }.getOrElse {
            logDiag("Invalid E2EE key")
            return
        }

        stopSignaling()

        val client = SignalingClient(
            config = SignalingConfig(
                wsUrl = cfg.wsUrl,
                bearerToken = cfg.bearerToken,
                localRole = DeviceRole.CLIENT,
                e2eeKey = keyBytes,
            ),
            scope = scope,
            onDiagnostic = { logDiag("WS: $it") },
        )
        signalingClient = client

        collectorJobs += scope.launch {
            client.connectionState.collect { st ->
                _connectionState.value = st
                logDiag("Signaling -> $st")
                if (st == ConnectionState.CONNECTED) {
                    scope.launch {
                        FcmRegistrar.autoSyncIfEnabled(appContext, configStore, apiClient)
                    }
                }
            }
        }
        collectorJobs += scope.launch {
            client.presence.collect { p ->
                _presence.value = p
            }
        }
        collectorJobs += scope.launch {
            client.events.collect { ev ->
                handleSignalingEvent(ev)
            }
        }

        client.start()
    }

    fun stopSignaling() {
        collectorJobs.forEach { it.cancel() }
        collectorJobs.clear()
        signalingClient?.stop()
        signalingClient = null
        _connectionState.value = ConnectionState.DISCONNECTED
        _presence.value = null
    }

    fun forceReconnect() {
        if (signalingClient == null) {
            startSignaling()
        } else {
            signalingClient?.forceReconnect()
        }
    }

    fun setUiForeground(foreground: Boolean) {
        isUiForeground = foreground
        val cfg = configStore.current()
        if (!cfg.isPaired) return
        if (foreground) {
            foregroundIdleDisconnectJob?.cancel()
            foregroundIdleDisconnectJob = null
            if (ClientWakeService.shouldKeepBackgroundWs(appContext, cfg)) {
                if (!ClientWakeService.start(appContext)) {
                    ensureSignalingStarted()
                }
            } else {
                // On 4G with Wi-Fi-only background WS, still connect WS while the user has the app open.
                ensureSignalingStarted()
            }
        } else {
            onBackgroundPolicyChanged()
        }
    }

    fun onBackgroundPolicyChanged() {
        val cfg = configStore.current()
        if (!cfg.isPaired) return
        if (ClientWakeService.shouldKeepBackgroundWs(appContext, cfg)) {
            foregroundIdleDisconnectJob?.cancel()
            foregroundIdleDisconnectJob = null
            return
        }
        if (isUiForeground || currentCall != null || ClientWakeService.isRunning) {
            return
        }
        foregroundIdleDisconnectJob?.cancel()
        foregroundIdleDisconnectJob = scope.launch {
            delay(15_000L)
            val latestCfg = configStore.current()
            if (!isUiForeground &&
                currentCall == null &&
                !ClientWakeService.isRunning &&
                !ClientWakeService.shouldKeepBackgroundWs(appContext, latestCfg)
            ) {
                logDiag("Closing foreground WS after leaving app (non-Wi-Fi; FCM wake active)")
                stopSignaling()
            }
        }
    }

    fun requestSmsHistorySync(limit: Int = 300) {
        if (_smsSyncState.value.syncing) return
        ensureSignalingStarted()
        val syncId = UUID.randomUUID().toString()
        activeSmsSyncId = syncId
        _smsSyncState.value = SmsSyncUiState(
            syncing = true,
            statusText = "Requesting SMS history from A51...",
        )
        smsSyncTimeoutJob?.cancel()
        smsSyncTimeoutJob = scope.launch {
            delay(25_000L)
            if (activeSmsSyncId == syncId && _smsSyncState.value.syncing) {
                activeSmsSyncId = null
                _smsSyncState.value = _smsSyncState.value.copy(
                    syncing = false,
                    statusText = "SMS sync timed out — check A51 connection",
                )
            }
        }
        scope.launch {
            val sent = signalingClient?.sendEncrypted(
                event = SignalEvents.SMS_SYNC_REQUEST,
                callId = syncId,
                payload = CallPayload.SmsSyncRequest(syncId = syncId, limit = limit),
            ) ?: false
            if (!sent) {
                smsSyncTimeoutJob?.cancel()
                activeSmsSyncId = null
                _smsSyncState.value = SmsSyncUiState(
                    syncing = false,
                    statusText = "Not connected to VPS",
                )
                logDiag("Failed sending SMS history sync request (WS disconnected)")
            } else {
                logDiag("Requested up to $limit historical SMS from Galaxy A51")
            }
        }
    }

    fun clearUssdState() {
        ussdTimeoutJob?.cancel()
        ussdTimeoutJob = null
        activeUssdRequestId = null
        _ussdState.value = null
    }

    fun sendUssdRequest(rawCode: String) {
        val code = rawCode.trim()
        if (!UssdCodeHelper.isUssdCode(code)) return
        ensureSignalingStarted()

        val requestId = UUID.randomUUID().toString()
        activeUssdRequestId = requestId
        _ussdState.value = UssdUiState(
            requestId = requestId,
            code = code,
            loading = true,
        )

        ussdTimeoutJob?.cancel()
        ussdTimeoutJob = scope.launch {
            delay(35_000L)
            if (activeUssdRequestId == requestId && _ussdState.value?.loading == true) {
                activeUssdRequestId = null
                _ussdState.value = UssdUiState(
                    requestId = requestId,
                    code = code,
                    loading = false,
                    success = false,
                    message = "USSD request timed out — check Galaxy A51 connection",
                )
            }
        }

        scope.launch {
            val sent = signalingClient?.sendEncrypted(
                event = SignalEvents.USSD_REQUEST,
                callId = requestId,
                payload = CallPayload.UssdRequest(
                    requestId = requestId,
                    code = code,
                ),
            ) ?: false
            if (!sent) {
                ussdTimeoutJob?.cancel()
                activeUssdRequestId = null
                _ussdState.value = UssdUiState(
                    requestId = requestId,
                    code = code,
                    loading = false,
                    success = false,
                    message = "Not connected to VPS — wait for A51 Online and try again",
                )
                logDiag("Failed sending USSD request (WS disconnected)")
            } else {
                logDiag("Sent E2EE USSD request to Galaxy A51")
            }
        }
    }

    fun placeOutgoingCall(rawNumber: String) {
        val number = rawNumber.trim()
        if (number.isEmpty()) return

        if (UssdCodeHelper.isUssdCode(number)) {
            sendUssdRequest(number)
            return
        }

        ClientWakeService.ensureRunningForCall(appContext)
        ensureSignalingStarted()

        scope.launch {
            callMutex.withLock {
                if (currentCall != null && !currentCall!!.ended) {
                    logDiag("Already in a call")
                    return@withLock
                }
                val callId = UUID.randomUUID().toString()
                val displayName = contactResolver.resolveDisplayName(number)
                val cfg = configStore.current()
                val managed = ManagedClientCall(
                    callId = callId,
                    direction = CallDirection.OUTGOING,
                    remoteNumber = number,
                    displayName = displayName,
                    startedAtMs = System.currentTimeMillis(),
                    phase = ClientCallPhase.DIALING,
                    relayOnly = cfg.relayOnly,
                    mediaMode = cfg.mediaAudioMode,
                )
                currentCall = managed
                publishCallUi(managed)
                onActiveCallChanged?.invoke(true)

                if (managed.mediaMode) {
                    mediaFocus.acquire()
                    logDiag("Media audio channel mode (Telecom bypassed)")
                } else {
                    TelecomAccountRegistrar.placeOutgoingCall(appContext, callId, number, displayName)
                }
                launchCallActivity(callId)

                val sent = signalingClient?.sendEncrypted(
                    event = SignalEvents.CALL_DIAL,
                    callId = callId,
                    payload = CallPayload.DialRequest(number = number),
                ) ?: false
                if (!sent) {
                    logDiag("Failed sending dial request (WS disconnected)")
                    endCallLocked(managed, outcome = "failed", notifyGateway = false)
                } else {
                    logDiag("Sent E2EE dial request to Galaxy A51")
                }
            }
        }
    }

    fun answerActiveCall() {
        scope.launch {
            callMutex.withLock {
                val managed = currentCall ?: return@withLock
                if (managed.ended || managed.phase != ClientCallPhase.RINGING) return@withLock
                stopRinging()
                cancelIncomingNotification()

                managed.phase = ClientCallPhase.CONNECTING
                publishCallUi(managed)
                onActiveCallChanged?.invoke(true)
                launchCallActivity(managed.callId)
                if (managed.mediaMode) {
                    mediaFocus.acquire()
                }

                val offerSdp = managed.pendingOfferSdp
                if (offerSdp.isNullOrBlank()) {
                    logDiag("No offer SDP ready yet when answering")
                    return@withLock
                }

                val answered = startWebRtcAndAnswerLocked(managed, offerSdp)
                if (answered) {
                    signalingClient?.sendEncrypted(
                        event = SignalEvents.CALL_CONTROL,
                        callId = managed.callId,
                        payload = CallPayload.CallControl(action = ControlAction.ACCEPT),
                    )
                    managed.telecomConn?.markActive()
                    managed.phase = ClientCallPhase.ACTIVE
                    if (managed.connectedAtMs == null) {
                        managed.connectedAtMs = System.currentTimeMillis()
                    }
                    if (configStore.current().autoRecordCalls) {
                        startRecordingLocked(managed)
                    }
                    publishCallUi(managed)
                    logDiag("Accepted incoming call and sent WebRTC answer")
                } else {
                    endCallLocked(managed, outcome = "failed", notifyGateway = true)
                }
            }
        }
    }

    fun rejectOrHangupCall() {
        scope.launch {
            callMutex.withLock {
                val managed = currentCall ?: return@withLock
                if (managed.ended) return@withLock
                val wasRinging = managed.phase == ClientCallPhase.RINGING
                val outcome = when {
                    wasRinging -> "rejected"
                    managed.connectedAtMs != null -> "answered"
                    else -> "canceled"
                }
                endCallLocked(
                    managed = managed,
                    outcome = outcome,
                    notifyGateway = true,
                    sendReject = wasRinging,
                )
            }
        }
    }

    fun toggleMute() {
        scope.launch {
            callMutex.withLock {
                val managed = currentCall ?: return@withLock
                if (managed.ended) return@withLock
                managed.isMuted = !managed.isMuted
                managed.webRtc?.setMicrophoneMuted(managed.isMuted)
                publishCallUi(managed)
            }
        }
    }

    fun setUplinkGain(gain: Float) {
        val clamped = gain.coerceIn(ClientConfig.MIN_UPLINK_GAIN, ClientConfig.MAX_UPLINK_GAIN)
        configStore.update { it.copy(uplinkGain = clamped) }
        scope.launch {
            val activeId = callMutex.withLock { currentCall?.takeIf { !it.ended }?.callId } ?: return@launch
            signalingClient?.sendEncrypted(
                event = SignalEvents.CALL_CONTROL,
                callId = activeId,
                payload = CallPayload.CallControl(
                    action = ControlAction.SET_UPLINK_GAIN,
                    gain = clamped,
                ),
            )
            logDiag("Synced live mic uplink gain ${(clamped * 100).toInt()}% to A51")
        }
    }

    fun toggleRecording() {
        scope.launch {
            callMutex.withLock {
                val managed = currentCall ?: return@withLock
                if (managed.ended) return@withLock
                if (managed.recorder?.isRecording == true) {
                    stopRecordingLocked(managed)
                } else {
                    startRecordingLocked(managed)
                }
                publishCallUi(managed)
            }
        }
    }

    fun sendSms(
        recipient: String,
        body: String,
        subId: Int = -1,
        retrySmsId: String? = null,
    ) {
        val cleanRecipient = recipient.trim()
        val cleanBody = body.trim()
        if (cleanRecipient.isEmpty() || cleanBody.isEmpty()) return

        val smsId = retrySmsId ?: UUID.randomUUID().toString()
        smsStore.recordOutgoingPending(
            smsId = smsId,
            recipient = cleanRecipient,
            body = cleanBody,
            subId = subId,
        )

        ensureSignalingStarted()
        scope.launch {
            val sent = signalingClient?.sendEncrypted(
                event = SignalEvents.SMS_SEND_REQUEST,
                callId = smsId,
                payload = CallPayload.SmsSendRequest(
                    smsId = smsId,
                    recipient = cleanRecipient,
                    body = cleanBody,
                    subId = subId,
                ),
            ) ?: false
            if (!sent) {
                smsStore.updateStatus(smsId, SmsDeliveryStatus.FAILED, "Not connected to VPS")
                logDiag("Failed sending E2EE SMS request (WS disconnected)")
            } else {
                logDiag("Sent E2EE SMS request to Galaxy A51")
            }
        }
    }

    fun deleteRecordingForCall(callId: String, path: String?) {
        recordingManager.deleteFile(path)
        historyStore.clearRecordingPath(callId)
    }

    fun deleteAllRecordings() {
        recordingManager.deleteAll()
        historyStore.clearAllRecordingPaths()
    }

    fun setAudioRoute(option: AudioRouteOption) {
        scope.launch {
            callMutex.withLock {
                val managed = currentCall ?: return@withLock
                if (managed.ended || managed.mediaMode) return@withLock
                managed.audioRoute = option
                val conn = managed.telecomConn
                if (conn != null) {
                    conn.selectRoute(option)
                } else {
                    applyLegacyAudioRoute(option)
                }
                publishCallUi(managed)
            }
        }
    }

    fun startDtmf(digit: Char) {
        scope.launch {
            val active = callMutex.withLock { currentCall?.takeIf { !it.ended } } ?: return@launch
            val callId = active.callId
            playLocalDtmf(digit, active.mediaMode)
            signalingClient?.sendEncrypted(
                event = SignalEvents.CALL_CONTROL,
                callId = callId,
                payload = CallPayload.CallControl(
                    action = ControlAction.DTMF_START,
                    dtmfDigit = digit.toString(),
                ),
            )
        }
    }

    fun stopDtmf() {
        scope.launch {
            val callId = callMutex.withLock { currentCall?.takeIf { !it.ended }?.callId } ?: return@launch
            stopLocalDtmf()
            signalingClient?.sendEncrypted(
                event = SignalEvents.CALL_CONTROL,
                callId = callId,
                payload = CallPayload.CallControl(action = ControlAction.DTMF_STOP),
            )
        }
    }

    fun attachTelecomConnection(conn: BridgeCallConnection) {
        scope.launch {
            callMutex.withLock {
                val managed = currentCall ?: return@withLock
                if (managed.callId == conn.callId && !managed.ended) {
                    managed.telecomConn = conn
                    if (managed.phase == ClientCallPhase.ACTIVE) {
                        conn.markActive()
                    }
                } else {
                    conn.finishWithCause(DisconnectCause.CANCELED)
                }
            }
        }
    }

    fun onTelecomShowIncomingUi(callId: String) {
        scope.launch {
            callMutex.withLock {
                val managed = currentCall ?: return@withLock
                if (managed.callId == callId && !managed.ended && managed.phase == ClientCallPhase.RINGING) {
                    showIncomingNotificationAndRing(managed)
                }
            }
        }
    }

    fun onTelecomAudioChanged(snapshot: TelecomAudioSnapshot) {
        scope.launch {
            callMutex.withLock {
                val managed = currentCall ?: return@withLock
                if (managed.ended) return@withLock
                managed.audioRoute = snapshot.activeRoute
                managed.bluetoothAvailable = snapshot.bluetoothAvailable
                publishCallUi(managed)
            }
        }
    }

    private suspend fun handleSignalingEvent(ev: DecryptedSignalEvent) {
        // Acknowledge immediately so VPS cancels any pending FCM fallback and clears offline queue items.
        signalingClient?.sendAck(wireId = ev.wireId, callId = ev.callId)

        when (val payload = ev.body.payload) {
            is CallPayload.CallOffer -> handleIncomingOffer(ev.callId, payload)
            is CallPayload.IceCandidate -> handleRemoteIce(ev.callId, payload)
            is CallPayload.CallControl -> handleRemoteControl(ev.callId, payload)
            is CallPayload.MissedCall -> handleMissedCall(ev.callId, payload)
            is CallPayload.HistorySync -> {
                payload.entries.forEach { historyStore.record(it) }
            }
            is CallPayload.SmsReceived -> handleIncomingSms(payload)
            is CallPayload.SmsSendResult -> handleSmsSendResult(payload)
            is CallPayload.SmsSyncBatch -> handleSmsSyncBatch(payload)
            is CallPayload.UssdResponse -> handleUssdResponse(payload)
            else -> Unit
        }
    }

    private fun handleUssdResponse(res: CallPayload.UssdResponse) {
        if (activeUssdRequestId != null && activeUssdRequestId != res.requestId) {
            return
        }
        ussdTimeoutJob?.cancel()
        ussdTimeoutJob = null
        activeUssdRequestId = null
        _ussdState.value = UssdUiState(
            requestId = res.requestId,
            code = res.code,
            loading = false,
            success = res.success,
            message = res.message?.takeIf { it.isNotBlank() }
                ?: if (res.success) "(Empty carrier response)" else "USSD request failed",
            failureCode = res.failureCode,
        )
        logDiag("Received E2EE USSD response (success=${res.success})")
    }

    private fun handleIncomingSms(sms: CallPayload.SmsReceived) {
        val threadKey = SmsStore.normalizeThreadKey(sms.sender)
        val viewingThread = activeSmsThreadKey == threadKey
        val rec = smsStore.recordIncoming(
            smsId = sms.smsId,
            sender = sms.sender,
            body = sms.body,
            receivedAtMs = sms.receivedAtMs,
            subId = sms.subId,
            markAsRead = viewingThread,
        )
        if (!viewingThread) {
            smsNotifications.showIncomingSmsNotification(rec)
        }
        logDiag("Received E2EE SMS from gateway")
    }

    private fun handleSmsSendResult(res: CallPayload.SmsSendResult) {
        smsStore.updateStatus(
            smsId = res.smsId,
            status = res.status,
            errorMessage = res.errorMessage,
        )
        logDiag("SMS status -> ${res.status}")
    }

    private fun handleSmsSyncBatch(batch: CallPayload.SmsSyncBatch) {
        val added = smsStore.mergeSyncedMessages(batch.items)
        val cur = _smsSyncState.value
        val received = cur.receivedBatches + 1
        val total = batch.totalBatches.coerceAtLeast(1)
        val imported = cur.importedCount + added
        val done = received >= total || batch.batchIndex + 1 >= total
        if (done) {
            smsSyncTimeoutJob?.cancel()
            activeSmsSyncId = null
            _smsSyncState.value = SmsSyncUiState(
                syncing = false,
                receivedBatches = total,
                totalBatches = total,
                importedCount = imported,
                statusText = if (imported > 0) {
                    "Synced $imported SMS from A51"
                } else {
                    "SMS history already up to date"
                },
            )
            logDiag("SMS history sync complete (+$imported new messages)")
        } else {
            _smsSyncState.value = SmsSyncUiState(
                syncing = true,
                receivedBatches = received,
                totalBatches = total,
                importedCount = imported,
                statusText = "Syncing SMS ($received/$total)...",
            )
        }
    }

    private suspend fun handleIncomingOffer(callId: String, offer: CallPayload.CallOffer) {
        callMutex.withLock {
            val existing = currentCall
            if (existing != null && !existing.ended && existing.callId == callId) {
                // Either outgoing call's early-media offer OR an in-call ICE restart offer!
                existing.pendingOfferSdp = offer.sdp
                if (existing.webRtc != null) {
                    logDiag("Applying ICE restart offer from gateway")
                    runCatching {
                        val answerSdp = existing.webRtc!!.createAnswer(offer.sdp)
                        signalingClient?.sendEncrypted(
                            event = SignalEvents.CALL_ANSWER,
                            callId = callId,
                            payload = CallPayload.CallAnswer(
                                sdp = answerSdp,
                                uplinkGain = configStore.current().uplinkGain,
                            ),
                        )
                    }.onFailure {
                        logDiag("ICE restart answer failed: ${it.message}")
                    }
                } else if (existing.direction == CallDirection.OUTGOING) {
                    logDiag("Received early-media WebRTC offer for outgoing call")
                    startWebRtcAndAnswerLocked(existing, offer.sdp)
                }
                return
            }

            if (existing != null && !existing.ended) {
                logDiag("Ignoring overlapping incoming offer while busy")
                return
            }

            val displayName = contactResolver.resolveDisplayName(offer.remoteNumber)
            val cfg = configStore.current()
            val managed = ManagedClientCall(
                callId = callId,
                direction = CallDirection.INCOMING,
                remoteNumber = offer.remoteNumber,
                displayName = displayName,
                startedAtMs = System.currentTimeMillis(),
                phase = ClientCallPhase.RINGING,
                pendingOfferSdp = offer.sdp,
                relayOnly = cfg.relayOnly,
                mediaMode = cfg.mediaAudioMode,
            )
            currentCall = managed
            publishCallUi(managed)

            ClientWakeService.ensureRunningForCall(appContext)
            val addedToTelecom = if (managed.mediaMode) {
                false
            } else {
                TelecomAccountRegistrar.notifyIncomingCall(
                    context = appContext,
                    callId = callId,
                    remoteNumber = offer.remoteNumber,
                    displayName = displayName,
                )
            }
            // Always show CallStyle full-screen incoming notification + ring immediately if Telecom skips callback.
            if (!addedToTelecom) {
                showIncomingNotificationAndRing(managed)
            }
            logDiag("Incoming call ringing via Galaxy A51")
        }
    }

    private suspend fun handleRemoteIce(callId: String, candidate: CallPayload.IceCandidate) {
        callMutex.withLock {
            val managed = currentCall ?: return
            if (managed.callId != callId || managed.ended) return
            val rtc = managed.webRtc
            if (rtc != null) {
                rtc.addRemoteIceCandidate(candidate)
            } else {
                managed.pendingRemoteIce.add(candidate)
            }
        }
    }

    private suspend fun handleRemoteControl(callId: String, control: CallPayload.CallControl) {
        callMutex.withLock {
            val managed = currentCall ?: return
            if (managed.callId != callId || managed.ended) return

            when (control.action) {
                ControlAction.STATE_UPDATE -> {
                    when (control.state?.lowercase(Locale.US)) {
                        "active" -> {
                            managed.phase = ClientCallPhase.ACTIVE
                            if (managed.connectedAtMs == null) {
                                managed.connectedAtMs = System.currentTimeMillis()
                            }
                            if (configStore.current().autoRecordCalls) {
                                startRecordingLocked(managed)
                            }
                            managed.telecomConn?.markActive()
                            publishCallUi(managed)
                        }
                        "disconnected" -> {
                            val outcome = if (managed.connectedAtMs != null) "answered" else "missed"
                            endCallLocked(managed, outcome = outcome, notifyGateway = false)
                        }
                    }
                }
                ControlAction.HANGUP, ControlAction.REJECT -> {
                    val outcome = if (managed.connectedAtMs != null) "answered" else "missed"
                    endCallLocked(managed, outcome = outcome, notifyGateway = false)
                }
            }
        }
    }

    private fun handleMissedCall(callId: String, missed: CallPayload.MissedCall) {
        val entry = CallHistoryEntry(
            callId = callId,
            direction = CallDirection.INCOMING,
            remoteNumber = missed.remoteNumber,
            startedAtMs = missed.startedAtMs,
            durationMs = 0L,
            outcome = "missed",
        )
        historyStore.record(entry)
        postMissedCallNotification(missed.remoteNumber)
        logDiag("Recorded missed call from gateway")
    }

    private suspend fun startWebRtcAndAnswerLocked(managed: ManagedClientCall, offerSdp: String): Boolean {
        val cfg = configStore.current()
        val iceServers = runCatching {
            val creds = apiClient.fetchIceCredentials(
                serverUrl = cfg.wsUrl,
                bearerToken = cfg.bearerToken,
                relayOnly = cfg.relayOnly,
            )
            IceServerMapper.fromCredentials(creds)
        }.onFailure {
            logDiag("ICE credentials fetch failed: ${it.message}")
        }.getOrDefault(emptyList())

        val transportMode = if (cfg.relayOnly && iceServers.isNotEmpty()) {
            IceTransportMode.RELAY_ONLY
        } else {
            IceTransportMode.ALL
        }

        val session = try {
            WebRtcPeerSession(
                context = appContext,
                config = WebRtcSessionConfig(
                    iceServers = iceServers,
                    transportMode = transportMode,
                    audioProfile = if (managed.mediaMode) AudioProfile.CLIENT_MEDIA else AudioProfile.CLIENT_STANDARD,
                    audioTap = managed.audioTapProxy,
                ),
                scope = scope,
                listener = object : WebRtcSessionListener {
                    override fun onLocalIceCandidate(candidate: CallPayload.IceCandidate) {
                        signalingClient?.sendEncrypted(
                            event = SignalEvents.CALL_ICE,
                            callId = managed.callId,
                            payload = candidate,
                        )
                    }

                    override fun onIceStateChanged(state: IceHealthState) {
                        scope.launch {
                            callMutex.withLock {
                                if (currentCall === managed && !managed.ended) {
                                    managed.iceState = state
                                    publishCallUi(managed)
                                }
                            }
                        }
                        logDiag("WebRTC ICE -> $state")
                    }

                    override fun onRequestIceRestart() {
                        signalingClient?.sendEncrypted(
                            event = SignalEvents.CALL_CONTROL,
                            callId = managed.callId,
                            payload = CallPayload.CallControl(action = ControlAction.ICE_RESTART_REQUEST),
                        )
                    }

                    override fun onDisconnectTimeout() {
                        scope.launch {
                            callMutex.withLock {
                                if (currentCall === managed && !managed.ended) {
                                    logDiag("15s WebRTC disconnect timeout -> ending call")
                                    endCallLocked(managed, outcome = "dropped", notifyGateway = true)
                                }
                            }
                        }
                    }
                },
            )
        } catch (e: Exception) {
            logDiag("WebRTC init failed: ${e.message}")
            return false
        }

        managed.webRtc = session
        val answerSdp = runCatching { session.createAnswer(offerSdp) }.getOrElse {
            logDiag("createAnswer failed: ${it.message}")
            return false
        }

        managed.pendingRemoteIce.forEach { session.addRemoteIceCandidate(it) }
        managed.pendingRemoteIce.clear()

        signalingClient?.sendEncrypted(
            event = SignalEvents.CALL_ANSWER,
            callId = managed.callId,
            payload = CallPayload.CallAnswer(
                sdp = answerSdp,
                uplinkGain = cfg.uplinkGain,
            ),
        )
        return true
    }

    private fun endCallLocked(
        managed: ManagedClientCall,
        outcome: String,
        notifyGateway: Boolean,
        sendReject: Boolean = false,
    ) {
        if (managed.ended) return
        managed.ended = true
        stopRinging()
        stopLocalDtmf()
        cancelIncomingNotification()

        if (notifyGateway) {
            signalingClient?.sendEncrypted(
                event = if (sendReject) SignalEvents.CALL_REJECT else SignalEvents.CALL_CONTROL,
                callId = managed.callId,
                payload = CallPayload.CallControl(
                    action = if (sendReject) ControlAction.REJECT else ControlAction.HANGUP,
                ),
            )
        }

        managed.webRtc?.dispose()
        managed.webRtc = null
        stopRecordingLocked(managed)
        if (managed.mediaMode) {
            mediaFocus.release()
        }
        managed.telecomConn?.finishWithCause(
            if (notifyGateway) DisconnectCause.LOCAL else DisconnectCause.REMOTE,
        )
        managed.telecomConn = null

        val durationMs = managed.connectedAtMs?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) } ?: 0L
        historyStore.record(
            CallHistoryEntry(
                callId = managed.callId,
                direction = managed.direction,
                remoteNumber = managed.remoteNumber,
                startedAtMs = managed.startedAtMs,
                durationMs = durationMs,
                outcome = outcome,
                recordingPath = managed.savedRecordingPath,
            ),
        )

        if (currentCall === managed) {
            currentCall = null
        }
        _activeCall.value = null
        onActiveCallChanged?.invoke(false)
        logDiag("Call ended ($outcome, ${durationMs / 1000}s)")
    }

    private fun startRecordingLocked(managed: ManagedClientCall) {
        if (managed.recorder?.isRecording == true) return
        runCatching {
            val outFile = recordingManager.createOutputFile(managed.remoteNumber, System.currentTimeMillis())
            val rec = DualChannelWavRecorder()
            rec.start(outFile)
            managed.recorder = rec
            managed.recordingStartedAtMs = System.currentTimeMillis()
            logDiag("Call recording started")
        }.onFailure { err ->
            managed.recorder = null
            managed.recordingStartedAtMs = null
            logDiag("Call recording failed to start: ${err.message}")
        }
    }

    private fun stopRecordingLocked(managed: ManagedClientCall) {
        val rec = managed.recorder ?: return
        managed.recorder = null
        managed.recordingStartedAtMs = null
        val result = runCatching { rec.stop() }.getOrNull()
        if (result != null && result.file.isFile && result.dataBytes > 0L) {
            val wavFile = result.file
            val wavPath = wavFile.absolutePath
            managed.savedRecordingPath = wavPath
            logDiag("Call recording captured (${result.durationMs / 1000}s) — compressing to M4A")
            val callId = managed.callId
            scope.launch(Dispatchers.IO) {
                val compressed = recordingManager.compressWavToM4a(wavFile)
                val finalPath = compressed.absolutePath
                if (finalPath != wavPath) {
                    callMutex.withLock {
                        if (managed.savedRecordingPath == wavPath) {
                            managed.savedRecordingPath = finalPath
                        }
                    }
                    historyStore.updateRecordingPath(callId, wavPath, finalPath)
                    val kb = compressed.length() / 1024L
                    logDiag("Call recording saved as M4A (${kb} KB)")
                } else {
                    logDiag("Call recording kept as WAV (${wavFile.length() / 1024L} KB)")
                }
            }
        }
    }

    private fun publishCallUi(managed: ManagedClientCall) {
        _activeCall.value = ClientCallUiState(
            callId = managed.callId,
            direction = managed.direction,
            remoteNumber = managed.remoteNumber,
            displayName = managed.displayName,
            phase = managed.phase,
            iceState = managed.iceState,
            startedAtMs = managed.startedAtMs,
            connectedAtMs = managed.connectedAtMs,
            isMuted = managed.isMuted,
            audioRoute = managed.audioRoute,
            bluetoothAvailable = managed.bluetoothAvailable,
            relayOnly = managed.relayOnly,
            mediaMode = managed.mediaMode,
            isRecording = managed.recorder?.isRecording == true,
            recordingStartedAtMs = managed.recordingStartedAtMs,
        )
    }

    private fun showIncomingNotificationAndRing(managed: ManagedClientCall) {
        startRinging()

        val label = managed.displayName ?: managed.remoteNumber ?: "Unknown Caller"
        val fullScreenIntent = Intent(appContext, CallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(CallActivity.EXTRA_CALL_ID, managed.callId)
        }
        val fullScreenPi = PendingIntent.getActivity(
            appContext,
            100,
            fullScreenIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val answerPi = PendingIntent.getActivity(
            appContext,
            101,
            Intent(appContext, CallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(CallActivity.EXTRA_CALL_ID, managed.callId)
                putExtra(CallActivity.EXTRA_AUTO_ANSWER, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val declinePi = PendingIntent.getService(
            appContext,
            102,
            Intent(appContext, ClientWakeService::class.java).setAction(ClientWakeService.ACTION_REJECT_CALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val caller = Person.Builder().setName(label).setImportant(true).build()
        val notification = NotificationCompat.Builder(appContext, CHANNEL_INCOMING_CALL)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("Incoming VoLTE Bridge Call")
            .setContentText(label)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(fullScreenPi, true)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, declinePi, answerPi))
            .build()

        val nm = appContext.getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_INCOMING_CALL, notification)
    }

    private fun cancelIncomingNotification() {
        val nm = appContext.getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIF_INCOMING_CALL)
    }

    private fun postMissedCallNotification(remoteNumber: String?) {
        val label = contactResolver.resolveDisplayName(remoteNumber) ?: remoteNumber ?: "Unknown Caller"
        val openPi = PendingIntent.getActivity(
            appContext,
            200,
            Intent(appContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(appContext, CHANNEL_MISSED_CALL)
            .setSmallIcon(android.R.drawable.sym_call_missed)
            .setContentTitle("Missed VoLTE Bridge call")
            .setContentText(label)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()
        val nm = appContext.getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_MISSED_BASE + (System.currentTimeMillis() % 1000).toInt(), notif)
    }

    private fun launchCallActivity(callId: String) {
        val intent = Intent(appContext, CallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(CallActivity.EXTRA_CALL_ID, callId)
        }
        runCatching { appContext.startActivity(intent) }
    }

    private fun startRinging() {
        stopRinging()
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val rt = RingtoneManager.getRingtone(appContext, uri)
            rt.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            rt.isLooping = true
            rt.play()
            ringtone = rt
        }
        runCatching {
            val pattern = longArrayOf(0, 600, 1000)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appContext.getSystemService(VibratorManager::class.java)
                vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                appContext.getSystemService(Vibrator::class.java)
                    ?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            }
        }
    }

    private fun stopRinging() {
        runCatching { ringtone?.stop() }
        ringtone = null
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator?.cancel()
            } else {
                @Suppress("DEPRECATION")
                appContext.getSystemService(Vibrator::class.java)?.cancel()
            }
        }
    }

    private fun applyLegacyAudioRoute(option: AudioRouteOption) {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        am.isSpeakerphoneOn = (option == AudioRouteOption.SPEAKER)
    }

    private fun playLocalDtmf(digit: Char, mediaMode: Boolean) {
        val tone = when (digit) {
            '0' -> ToneGenerator.TONE_DTMF_0
            '1' -> ToneGenerator.TONE_DTMF_1
            '2' -> ToneGenerator.TONE_DTMF_2
            '3' -> ToneGenerator.TONE_DTMF_3
            '4' -> ToneGenerator.TONE_DTMF_4
            '5' -> ToneGenerator.TONE_DTMF_5
            '6' -> ToneGenerator.TONE_DTMF_6
            '7' -> ToneGenerator.TONE_DTMF_7
            '8' -> ToneGenerator.TONE_DTMF_8
            '9' -> ToneGenerator.TONE_DTMF_9
            '*' -> ToneGenerator.TONE_DTMF_S
            '#' -> ToneGenerator.TONE_DTMF_P
            else -> return
        }
        runCatching {
            val stream = if (mediaMode) AudioManager.STREAM_MUSIC else AudioManager.STREAM_VOICE_CALL
            if (toneGenerator == null || toneGeneratorStream != stream) {
                toneGenerator?.release()
                toneGenerator = ToneGenerator(stream, 70)
                toneGeneratorStream = stream
            }
            toneGenerator?.startTone(tone, 200)
        }
    }

    private fun stopLocalDtmf() {
        runCatching { toneGenerator?.stopTone() }
    }

    private fun ensureNotificationChannels() {
        val nm = appContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_INCOMING_CALL) == null) {
            val ch = NotificationChannel(
                CHANNEL_INCOMING_CALL,
                "Incoming Calls",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Full-screen incoming VoLTE Bridge call alerts"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null) // Ringtone managed directly so answer/hangup stops it instantly.
            }
            nm.createNotificationChannel(ch)
        }
        if (nm.getNotificationChannel(CHANNEL_MISSED_CALL) == null) {
            val ch = NotificationChannel(
                CHANNEL_MISSED_CALL,
                "Missed Calls",
                NotificationManager.IMPORTANCE_DEFAULT,
            )
            nm.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val TAG = "ClientCall"
        private const val CHANNEL_INCOMING_CALL = "volte_client_incoming_call"
        private const val CHANNEL_MISSED_CALL = "volte_client_missed_call"
        private const val NOTIF_INCOMING_CALL = 2001
        private const val NOTIF_MISSED_BASE = 2100
    }
}
