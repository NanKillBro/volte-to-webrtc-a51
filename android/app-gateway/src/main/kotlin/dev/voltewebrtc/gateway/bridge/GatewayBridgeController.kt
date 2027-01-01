package dev.voltewebrtc.gateway.bridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.util.Log
import androidx.core.content.ContextCompat
import dev.voltewebrtc.core.crypto.E2eeCipher
import dev.voltewebrtc.core.protocol.CallDirection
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
import dev.voltewebrtc.core.webrtc.IceHealthState
import dev.voltewebrtc.core.webrtc.IceServerMapper
import dev.voltewebrtc.core.webrtc.IceTransportMode
import dev.voltewebrtc.core.webrtc.WebRtcPeerSession
import dev.voltewebrtc.core.webrtc.WebRtcSessionConfig
import dev.voltewebrtc.core.webrtc.WebRtcSessionListener
import dev.voltewebrtc.gateway.config.GatewayConfig
import dev.voltewebrtc.gateway.config.GatewayConfigStore
import dev.voltewebrtc.gateway.root.RootAudioForwarder
import dev.voltewebrtc.gateway.sms.GatewaySmsSender
import dev.voltewebrtc.gateway.sms.SmsHistoryReader
import dev.voltewebrtc.gateway.telecom.GatewayUssdRunner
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

data class ActiveCallSummary(
    val callId: String,
    val direction: String,
    val telecomState: String,
    val iceState: IceHealthState,
    val startedAtMs: Long,
)

class GatewayBridgeController(
    private val appContext: Context,
    private val configStore: GatewayConfigStore,
    val rootAudio: RootAudioForwarder,
    private val apiClient: ApiClient = ApiClient(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateMutex = Mutex()

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _presence = MutableStateFlow<PresencePayload?>(null)
    val presence: StateFlow<PresencePayload?> = _presence.asStateFlow()

    private val _activeCall = MutableStateFlow<ActiveCallSummary?>(null)
    val activeCall: StateFlow<ActiveCallSummary?> = _activeCall.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _diagnostics = MutableStateFlow<List<String>>(emptyList())
    val diagnostics: StateFlow<List<String>> = _diagnostics.asStateFlow()

    @Volatile
    var onActiveCallChanged: ((Boolean) -> Unit)? = null

    private var signalingClient: SignalingClient? = null
    private var collectorJobs = mutableListOf<Job>()

    private var currentCall: ManagedCall? = null
    private var pendingOutgoing: PendingOutgoing? = null
    private val smsQueueLock = Any()
    private val pendingIncomingSms = mutableListOf<CallPayload.SmsReceived>()

    private val smsSender = GatewaySmsSender(
        appContext = appContext,
        onStatusUpdate = { smsId, status, errorCode, errorMessage ->
            sendSmsResult(smsId, status, errorCode, errorMessage)
        },
        onDiag = { logDiag(it) },
    )
    private val smsHistoryReader = SmsHistoryReader(appContext)
    private val ussdRunner = GatewayUssdRunner(
        appContext = appContext,
        scope = scope,
        onResult = { requestId, code, success, message, failureCode ->
            sendUssdResponse(requestId, code, success, message, failureCode)
        },
        onDiag = { logDiag(it) },
    )

    private data class PendingOutgoing(
        val callId: String,
        val number: String,
        val simSlot: Int,
        val requestedAtMs: Long,
    )

    private class ManagedCall(
        val callId: String,
        val direction: String,
        val remoteNumber: String?,
        val telecomCall: Call,
        val startedAtMs: Long,
        var answered: Boolean = false,
        var ended: Boolean = false,
        var webRtc: WebRtcPeerSession? = null,
        var callback: Call.Callback? = null,
        var teardownFallbackJob: Job? = null,
    )

    fun logDiag(msg: String) {
        Log.i(TAG, msg)
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] $msg"
        val updated = (_diagnostics.value + line).takeLast(80)
        _diagnostics.value = updated
    }

    fun startSignaling() {
        val cfg = configStore.current()
        if (!cfg.isConfigured) {
            logDiag("Cannot start signaling: gateway not paired yet")
            return
        }
        val keyBytes = runCatching { E2eeCipher.decodeKey(cfg.e2eeKeyB64) }.getOrElse {
            logDiag("Invalid E2EE key in config")
            return
        }

        stopSignaling()
        _serviceRunning.value = true

        scope.launch {
            rootAudio.ensureReady()
        }

        val client = SignalingClient(
            config = SignalingConfig(
                wsUrl = cfg.wsUrl,
                bearerToken = cfg.bearerToken,
                localRole = DeviceRole.GATEWAY,
                e2eeKey = keyBytes,
            ),
            scope = scope,
            onDiagnostic = { logDiag("WS: $it") },
        )
        signalingClient = client

        collectorJobs += scope.launch {
            client.connectionState.collect { st ->
                _connectionState.value = st
                logDiag("Signaling state -> $st")
                if (st == ConnectionState.CONNECTED) {
                    flushPendingIncomingSms()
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
        logDiag("Gateway signaling started")
    }

    fun stopSignaling() {
        collectorJobs.forEach { it.cancel() }
        collectorJobs.clear()
        signalingClient?.stop()
        signalingClient = null
        _serviceRunning.value = false
        _connectionState.value = ConnectionState.DISCONNECTED
        _presence.value = null
    }

    fun forceReconnect() {
        signalingClient?.forceReconnect()
    }

    fun setUplinkGain(gain: Float) {
        val clamped = gain.coerceIn(GatewayConfig.MIN_UPLINK_GAIN, GatewayConfig.MAX_UPLINK_GAIN)
        configStore.update { it.copy(uplinkGain = clamped) }
        scope.launch {
            stateMutex.withLock {
                currentCall?.takeIf { !it.ended }?.webRtc?.setRemotePlaybackGain(clamped.toDouble())
            }
        }
        logDiag("Uplink TX gain -> ${(clamped * 100).toInt()}%")
    }

    fun onTelecomCallAdded(call: Call) {
        scope.launch {
            stateMutex.withLock {
                val state = call.details.state
                val isIncoming = state == Call.STATE_RINGING

                val existing = currentCall
                if (existing != null && !existing.ended) {
                    logDiag("Rejecting second concurrent call (single-call v1 bridge)")
                    if (isIncoming) {
                        runCatching { call.reject(false, null) }
                    } else {
                        runCatching { call.disconnect() }
                    }
                    return@withLock
                }

                val matchedPending = if (!isIncoming) {
                    pendingOutgoing?.takeIf { System.currentTimeMillis() - it.requestedAtMs < 20_000L }
                } else {
                    null
                }
                if (matchedPending != null) {
                    pendingOutgoing = null
                }

                val callId = matchedPending?.callId ?: UUID.randomUUID().toString()
                val direction = if (isIncoming) CallDirection.INCOMING else CallDirection.OUTGOING
                val remoteNumber = call.details.handle?.schemeSpecificPart ?: matchedPending?.number

                val managed = ManagedCall(
                    callId = callId,
                    direction = direction,
                    remoteNumber = remoteNumber,
                    telecomCall = call,
                    startedAtMs = System.currentTimeMillis(),
                    answered = !isIncoming,
                )
                currentCall = managed

                val cb = object : Call.Callback() {
                    override fun onStateChanged(c: Call, newState: Int) {
                        handleTelecomStateChanged(managed, newState)
                    }
                }
                managed.callback = cb
                call.registerCallback(cb, Handler(Looper.getMainLooper()))

                updateActiveSummary(managed, stateName(state), IceHealthState.NEW)
                onActiveCallChanged?.invoke(true)
                logDiag("Telecom call added ($direction, state=${stateName(state)})")

                // Arm g_call_forwarding_enable=true BEFORE opening WebRTC audio or answering.
                rootAudio.setCallForwarding(true)
                maximizeVoiceCallVolume()

                startWebRtcOfferLocked(managed, wakeIfOffline = isIncoming)
            }
        }
    }

    fun onTelecomCallRemoved(call: Call) {
        scope.launch {
            stateMutex.withLock {
                val managed = currentCall ?: return@withLock
                if (managed.telecomCall === call) {
                    finalizeTeardownLocked(managed, reason = "removed")
                }
            }
        }
    }

    private fun handleTelecomStateChanged(managed: ManagedCall, newState: Int) {
        scope.launch {
            stateMutex.withLock {
                if (currentCall !== managed || managed.ended) return@withLock
                val label = stateName(newState)
                logDiag("Telecom state -> $label")
                updateActiveSummary(managed, label, _activeCall.value?.iceState ?: IceHealthState.NEW)

                if (newState == Call.STATE_ACTIVE) {
                    managed.answered = true
                    managed.webRtc?.setMicrophoneMuted(false)
                    managed.webRtc?.setSpeakerMuted(false)
                }

                signalingClient?.sendEncrypted(
                    event = SignalEvents.CALL_CONTROL,
                    callId = managed.callId,
                    payload = CallPayload.CallControl(
                        action = ControlAction.STATE_UPDATE,
                        state = label.lowercase(Locale.US),
                    ),
                )

                if (newState == Call.STATE_DISCONNECTED) {
                    finalizeTeardownLocked(managed, reason = "disconnected")
                }
            }
        }
    }

    private suspend fun handleSignalingEvent(ev: DecryptedSignalEvent) {
        if (ev.wireId != null) {
            signalingClient?.sendAck(wireId = ev.wireId, callId = ev.callId)
        }
        when (val payload = ev.body.payload) {
            is CallPayload.DialRequest -> handleDialRequest(ev.callId, payload)
            is CallPayload.CallAnswer -> handleRemoteAnswer(ev.callId, payload)
            is CallPayload.IceCandidate -> handleRemoteIce(ev.callId, payload)
            is CallPayload.CallControl -> handleRemoteControl(ev.callId, payload)
            is CallPayload.SmsSendRequest -> handleSmsSendRequest(payload)
            is CallPayload.SmsSyncRequest -> handleSmsSyncRequest(payload)
            is CallPayload.UssdRequest -> handleUssdRequest(payload)
            else -> Unit
        }
    }

    fun onIncomingSms(sender: String, body: String, receivedAtMs: Long, subId: Int) {
        val smsId = UUID.randomUUID().toString()
        val payload = CallPayload.SmsReceived(
            smsId = smsId,
            sender = sender,
            body = body,
            receivedAtMs = receivedAtMs,
            subId = subId,
        )
        scope.launch {
            val sent = signalingClient?.sendEncrypted(
                event = SignalEvents.SMS_RECEIVED,
                callId = smsId,
                payload = payload,
                queueIfOffline = true,
                wakeIfOffline = true,
            ) ?: false
            if (sent) {
                logDiag("Relayed E2EE incoming SMS (subId=$subId)")
            } else {
                synchronized(smsQueueLock) {
                    pendingIncomingSms.add(payload)
                    if (pendingIncomingSms.size > 100) {
                        pendingIncomingSms.removeAt(0)
                    }
                }
                logDiag("Buffered incoming SMS until VPS WS reconnects")
            }
        }
    }

    private fun flushPendingIncomingSms() {
        val batch = synchronized(smsQueueLock) {
            if (pendingIncomingSms.isEmpty()) return
            pendingIncomingSms.toList().also { pendingIncomingSms.clear() }
        }
        val unsent = mutableListOf<CallPayload.SmsReceived>()
        for (item in batch) {
            val ok = signalingClient?.sendEncrypted(
                event = SignalEvents.SMS_RECEIVED,
                callId = item.smsId,
                payload = item,
                queueIfOffline = true,
                wakeIfOffline = true,
            ) ?: false
            if (!ok) {
                unsent.add(item)
            }
        }
        if (unsent.isNotEmpty()) {
            synchronized(smsQueueLock) {
                pendingIncomingSms.addAll(0, unsent)
            }
        } else {
            logDiag("Flushed ${batch.size} buffered incoming SMS message(s)")
        }
    }

    private fun handleSmsSendRequest(req: CallPayload.SmsSendRequest) {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            logDiag("SEND_SMS permission missing on A51")
            sendSmsResult(req.smsId, SmsDeliveryStatus.FAILED, -1, "SEND_SMS permission missing on A51")
            return
        }
        smsSender.sendSms(
            smsId = req.smsId,
            recipient = req.recipient,
            body = req.body,
            subId = req.subId,
        )
    }

    private fun handleSmsSyncRequest(req: CallPayload.SmsSyncRequest) {
        scope.launch {
            if (!smsHistoryReader.hasPermission()) {
                logDiag("READ_SMS permission missing on A51 — sending empty sync")
                signalingClient?.sendEncrypted(
                    event = SignalEvents.SMS_SYNC_BATCH,
                    callId = req.syncId,
                    payload = CallPayload.SmsSyncBatch(
                        syncId = req.syncId,
                        batchIndex = 0,
                        totalBatches = 1,
                        items = emptyList(),
                    ),
                )
                return@launch
            }
            val allItems = smsHistoryReader.readRecent(
                limit = req.limit,
                sinceTimestampMs = req.sinceTimestampMs,
            )
            // Chunk by item count and rough body character budget so each E2EE WS frame stays well under 128 KB.
            val batches = mutableListOf<List<dev.voltewebrtc.core.protocol.SmsHistoryItem>>()
            var current = mutableListOf<dev.voltewebrtc.core.protocol.SmsHistoryItem>()
            var currentChars = 0
            for (item in allItems) {
                val itemChars = item.body.length + item.address.length + 64
                if (current.isNotEmpty() && (current.size >= 20 || currentChars + itemChars > 18_000)) {
                    batches.add(current)
                    current = mutableListOf()
                    currentChars = 0
                }
                current.add(item)
                currentChars += itemChars
            }
            if (current.isNotEmpty() || batches.isEmpty()) {
                batches.add(current)
            }
            val total = batches.size
            for ((idx, batch) in batches.withIndex()) {
                val ok = signalingClient?.sendEncrypted(
                    event = SignalEvents.SMS_SYNC_BATCH,
                    callId = req.syncId,
                    payload = CallPayload.SmsSyncBatch(
                        syncId = req.syncId,
                        batchIndex = idx,
                        totalBatches = total,
                        items = batch,
                    ),
                ) ?: false
                if (!ok) {
                    logDiag("SMS history sync interrupted at batch ${idx + 1}/$total (WS disconnected)")
                    return@launch
                }
                if (idx + 1 < total) {
                    delay(40L)
                }
            }
            logDiag("Synced ${allItems.size} historical SMS message(s) in $total batch(es)")
        }
    }

    private fun sendSmsResult(
        smsId: String,
        status: String,
        errorCode: Int?,
        errorMessage: String?,
    ) {
        scope.launch {
            signalingClient?.sendEncrypted(
                event = SignalEvents.SMS_SEND_RESULT,
                callId = smsId,
                payload = CallPayload.SmsSendResult(
                    smsId = smsId,
                    status = status,
                    errorCode = errorCode,
                    errorMessage = errorMessage,
                    updatedAtMs = System.currentTimeMillis(),
                ),
                queueIfOffline = true,
            )
        }
    }

    private fun handleUssdRequest(req: CallPayload.UssdRequest) {
        ussdRunner.execute(
            requestId = req.requestId,
            rawCode = req.code,
            subId = req.subId,
        )
    }

    private fun sendUssdResponse(
        requestId: String,
        code: String,
        success: Boolean,
        message: String?,
        failureCode: Int?,
    ) {
        scope.launch {
            signalingClient?.sendEncrypted(
                event = SignalEvents.USSD_RESPONSE,
                callId = requestId,
                payload = CallPayload.UssdResponse(
                    requestId = requestId,
                    code = code,
                    success = success,
                    message = message,
                    failureCode = failureCode,
                    respondedAtMs = System.currentTimeMillis(),
                ),
            )
        }
    }

    private suspend fun handleDialRequest(callId: String, req: CallPayload.DialRequest) {
        val number = req.number.trim()
        if (number.isEmpty()) return

        if (UssdCodeHelper.isUssdCode(number)) {
            logDiag("Dial request contains USSD code; rejecting voice dial so audio routing stays clean")
            ussdRunner.execute(requestId = callId, rawCode = number, subId = -1)
            signalingClient?.sendEncrypted(
                event = SignalEvents.CALL_END,
                callId = callId,
                payload = CallPayload.CallControl(action = ControlAction.HANGUP, reason = "ussd_redirected"),
            )
            return
        }

        stateMutex.withLock {
            if (currentCall != null && !currentCall!!.ended) {
                logDiag("Ignoring dial request while another call is active")
                signalingClient?.sendEncrypted(
                    event = SignalEvents.CALL_END,
                    callId = callId,
                    payload = CallPayload.CallControl(action = ControlAction.HANGUP, reason = "busy"),
                )
                return
            }

            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
                logDiag("CALL_PHONE permission missing; cannot place outgoing call")
                signalingClient?.sendEncrypted(
                    event = SignalEvents.CALL_END,
                    callId = callId,
                    payload = CallPayload.CallControl(action = ControlAction.HANGUP, reason = "permission_denied"),
                )
                return
            }

            // Verified Exynos 9611 invariant: enable g_call_forwarding_enable=true BEFORE placeCall().
            rootAudio.setCallForwarding(true)
            maximizeVoiceCallVolume()
            pendingOutgoing = PendingOutgoing(
                callId = callId,
                number = number,
                simSlot = req.simSlot,
                requestedAtMs = System.currentTimeMillis(),
            )

            val telecom = appContext.getSystemService(TelecomManager::class.java)
            val uri = Uri.fromParts("tel", number, null)
            val extras = Bundle().apply {
                putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, false)
            }
            try {
                telecom.placeCall(uri, extras)
                logDiag("Placed outgoing cellular call via TelecomManager")
            } catch (e: SecurityException) {
                pendingOutgoing = null
                rootAudio.setCallForwarding(false)
                logDiag("placeCall failed: ${e.javaClass.simpleName}")
                signalingClient?.sendEncrypted(
                    event = SignalEvents.CALL_END,
                    callId = callId,
                    payload = CallPayload.CallControl(action = ControlAction.HANGUP, reason = "dial_failed"),
                )
            }
        }
    }

    private suspend fun handleRemoteAnswer(callId: String, answer: CallPayload.CallAnswer) {
        stateMutex.withLock {
            val managed = currentCall ?: return
            if (managed.callId != callId || managed.ended) return
            answer.uplinkGain?.let { requested ->
                val clamped = requested.coerceIn(GatewayConfig.MIN_UPLINK_GAIN, GatewayConfig.MAX_UPLINK_GAIN)
                configStore.update { it.copy(uplinkGain = clamped) }
                managed.webRtc?.setRemotePlaybackGain(clamped.toDouble())
                logDiag("Applied client uplink TX gain ${(clamped * 100).toInt()}%")
            }
            runCatching {
                managed.webRtc?.setRemoteAnswer(answer.sdp)
                logDiag("Applied remote WebRTC SDP answer")
            }.onFailure {
                logDiag("Failed to apply remote answer: ${it.message}")
            }
        }
    }

    private suspend fun handleRemoteIce(callId: String, candidate: CallPayload.IceCandidate) {
        stateMutex.withLock {
            val managed = currentCall ?: return
            if (managed.callId != callId || managed.ended) return
            managed.webRtc?.addRemoteIceCandidate(candidate)
        }
    }

    private suspend fun handleRemoteControl(callId: String, control: CallPayload.CallControl) {
        stateMutex.withLock {
            val managed = currentCall ?: return
            if (managed.callId != callId || managed.ended) return

            when (control.action) {
                ControlAction.ACCEPT -> {
                    logDiag("Remote client accepted incoming call")
                    rootAudio.setCallForwarding(true)
                    managed.answered = true
                    managed.webRtc?.setMicrophoneMuted(false)
                    managed.webRtc?.setSpeakerMuted(false)
                    runCatching { managed.telecomCall.answer(VideoProfile.STATE_AUDIO_ONLY) }
                }
                ControlAction.REJECT -> {
                    logDiag("Remote client rejected incoming call")
                    managed.answered = true // Explicitly rejected, not missed
                    disconnectTelecomFirstLocked(managed, isReject = true)
                }
                ControlAction.HANGUP -> {
                    logDiag("Remote client requested hangup")
                    disconnectTelecomFirstLocked(managed, isReject = false)
                }
                ControlAction.DTMF_START -> {
                    val digit = control.dtmfDigit?.firstOrNull()
                    if (digit != null) {
                        runCatching { managed.telecomCall.playDtmfTone(digit) }
                    }
                }
                ControlAction.DTMF_STOP -> {
                    runCatching { managed.telecomCall.stopDtmfTone() }
                }
                ControlAction.ICE_RESTART_REQUEST -> {
                    triggerIceRestartLocked(managed)
                }
                ControlAction.SET_UPLINK_GAIN -> {
                    control.gain?.let { requested ->
                        val clamped = requested.coerceIn(GatewayConfig.MIN_UPLINK_GAIN, GatewayConfig.MAX_UPLINK_GAIN)
                        configStore.update { it.copy(uplinkGain = clamped) }
                        managed.webRtc?.setRemotePlaybackGain(clamped.toDouble())
                        logDiag("Live uplink TX gain -> ${(clamped * 100).toInt()}%")
                    }
                }
            }
        }
    }

    private suspend fun startWebRtcOfferLocked(managed: ManagedCall, wakeIfOffline: Boolean) {
        val cfg = configStore.current()
        val iceServers = runCatching {
            val creds = apiClient.fetchIceCredentials(
                serverUrl = cfg.wsUrl,
                bearerToken = cfg.bearerToken,
                relayOnly = cfg.relayOnly,
            )
            IceServerMapper.fromCredentials(creds)
        }.onFailure {
            logDiag("ICE credentials fetch failed, falling back to direct/STUN: ${it.message}")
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
                    audioProfile = AudioProfile.GATEWAY_A51_RAW,
                    remotePlaybackGain = cfg.uplinkGain.toDouble(),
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
                            stateMutex.withLock {
                                if (currentCall === managed && !managed.ended) {
                                    updateActiveSummary(
                                        managed,
                                        _activeCall.value?.telecomState ?: "ACTIVE",
                                        state,
                                    )
                                }
                            }
                        }
                        logDiag("WebRTC ICE -> $state")
                    }

                    override fun onRequestIceRestart() {
                        scope.launch {
                            stateMutex.withLock {
                                if (currentCall === managed && !managed.ended) {
                                    triggerIceRestartLocked(managed)
                                }
                            }
                        }
                    }

                    override fun onDisconnectTimeout() {
                        scope.launch {
                            stateMutex.withLock {
                                if (currentCall === managed && !managed.ended) {
                                    logDiag("15s WebRTC disconnect watchdog fired -> hanging up cellular call")
                                    disconnectTelecomFirstLocked(managed, isReject = false)
                                }
                            }
                        }
                    }
                },
            )
        } catch (e: Exception) {
            logDiag("WebRTC session creation failed: ${e.message}")
            return
        }

        // Mute audio while an incoming call is still ringing before client acceptance.
        if (managed.direction == CallDirection.INCOMING && !managed.answered) {
            session.setMicrophoneMuted(true)
            session.setSpeakerMuted(true)
        }
        managed.webRtc = session

        val offerSdp = runCatching { session.createOffer(iceRestart = false) }.getOrElse {
            logDiag("createOffer failed: ${it.message}")
            return
        }

        signalingClient?.sendEncrypted(
            event = SignalEvents.CALL_OFFER,
            callId = managed.callId,
            payload = CallPayload.CallOffer(
                sdp = offerSdp,
                direction = managed.direction,
                remoteNumber = managed.remoteNumber,
            ),
            wakeIfOffline = wakeIfOffline,
        )
        logDiag("Sent E2EE call.offer (wakeIfOffline=$wakeIfOffline)")
    }

    private suspend fun triggerIceRestartLocked(managed: ManagedCall) {
        val webRtc = managed.webRtc ?: return
        logDiag("Initiating WebRTC ICE restart")
        val sdp = runCatching { webRtc.createOffer(iceRestart = true) }.getOrElse {
            logDiag("ICE restart createOffer failed: ${it.message}")
            return
        }
        signalingClient?.sendEncrypted(
            event = SignalEvents.CALL_OFFER,
            callId = managed.callId,
            payload = CallPayload.CallOffer(
                sdp = sdp,
                direction = managed.direction,
                remoteNumber = managed.remoteNumber,
            ),
            wakeIfOffline = false,
        )
    }

    /**
     * Enforces the verified Exynos 9611 teardown order: disconnect/reject cellular call FIRST,
     * then wait for STATE_DISCONNECTED (with 3s fallback) before resetting g_call_forwarding_enable=false.
     */
    private fun disconnectTelecomFirstLocked(managed: ManagedCall, isReject: Boolean) {
        runCatching {
            if (isReject && managed.telecomCall.details.state == Call.STATE_RINGING) {
                managed.telecomCall.reject(false, null)
            } else {
                managed.telecomCall.disconnect()
            }
        }
        if (managed.teardownFallbackJob == null) {
            managed.teardownFallbackJob = scope.launch {
                delay(3_000L)
                stateMutex.withLock {
                    if (currentCall === managed && !managed.ended) {
                        logDiag("Teardown fallback timer fired; finalizing HAL cleanup")
                        finalizeTeardownLocked(managed, reason = "timeout_cleanup")
                    }
                }
            }
        }
    }

    private suspend fun finalizeTeardownLocked(managed: ManagedCall, reason: String) {
        if (managed.ended) return
        managed.ended = true
        managed.teardownFallbackJob?.cancel()
        managed.teardownFallbackJob = null
        managed.callback?.let { runCatching { managed.telecomCall.unregisterCallback(it) } }

        managed.webRtc?.dispose()
        managed.webRtc = null

        // Reset HAL parameter ONLY after Telecom call is disconnected.
        rootAudio.setCallForwarding(false)

        signalingClient?.sendEncrypted(
            event = SignalEvents.CALL_END,
            callId = managed.callId,
            payload = CallPayload.CallControl(action = ControlAction.HANGUP, reason = reason),
        )

        if (managed.direction == CallDirection.INCOMING && !managed.answered) {
            signalingClient?.sendEncrypted(
                event = SignalEvents.CALL_MISSED,
                callId = managed.callId,
                payload = CallPayload.MissedCall(
                    remoteNumber = managed.remoteNumber,
                    startedAtMs = managed.startedAtMs,
                ),
                queueIfOffline = true,
            )
            logDiag("Queued E2EE missed-call record")
        }

        if (currentCall === managed) {
            currentCall = null
        }
        _activeCall.value = null
        onActiveCallChanged?.invoke(false)
        logDiag("Call teardown complete ($reason)")
    }

    // A51 local speaker/mic are disconnected under call_forwarding_primary, so max voice volume only
    // raises the RIL/CP voice gain feeding the bridge (default index left it at 0.625).
    private fun maximizeVoiceCallVolume() {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val cur = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            if (cur < max) {
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, max, 0)
                logDiag("Voice call volume $cur -> $max")
            }
        }.onFailure {
            logDiag("Voice call volume change failed: ${it.javaClass.simpleName}")
        }
    }

    private fun updateActiveSummary(managed: ManagedCall, telecomState: String, iceState: IceHealthState) {
        _activeCall.value = ActiveCallSummary(
            callId = managed.callId,
            direction = managed.direction,
            telecomState = telecomState,
            iceState = iceState,
            startedAtMs = managed.startedAtMs,
        )
    }

    private fun stateName(state: Int): String = when (state) {
        Call.STATE_NEW -> "NEW"
        Call.STATE_DIALING -> "DIALING"
        Call.STATE_RINGING -> "RINGING"
        Call.STATE_HOLDING -> "HOLDING"
        Call.STATE_ACTIVE -> "ACTIVE"
        Call.STATE_DISCONNECTED -> "DISCONNECTED"
        Call.STATE_CONNECTING -> "CONNECTING"
        Call.STATE_DISCONNECTING -> "DISCONNECTING"
        else -> "STATE_$state"
    }

    companion object {
        private const val TAG = "GatewayBridge"
    }
}
