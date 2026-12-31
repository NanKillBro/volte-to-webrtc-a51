package dev.voltewebrtc.core.signaling

import dev.voltewebrtc.core.crypto.E2eeCipher
import dev.voltewebrtc.core.crypto.E2eeException
import dev.voltewebrtc.core.crypto.ReplayGuard
import dev.voltewebrtc.core.protocol.CallPayload
import dev.voltewebrtc.core.protocol.EncryptedEnvelopeBody
import dev.voltewebrtc.core.protocol.PresencePayload
import dev.voltewebrtc.core.protocol.ProtocolJson
import dev.voltewebrtc.core.protocol.SignalMessage
import dev.voltewebrtc.core.protocol.WireType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    AUTH_FAILED,
    REVOKED,
}

data class SignalingConfig(
    val wsUrl: String,
    val bearerToken: String,
    val localRole: String,
    val e2eeKey: ByteArray,
    val initialBackoffMs: Long = 1_000L,
    val maxBackoffMs: Long = 30_000L,
)

data class DecryptedSignalEvent(
    val wireId: String?,
    val from: String,
    val fromRole: String,
    val callId: String,
    val event: String,
    val body: EncryptedEnvelopeBody,
    val receivedAtMs: Long,
)

class SignalingClient(
    private val config: SignalingConfig,
    private val okHttpClient: OkHttpClient = defaultWebSocketClient(),
    private val replayGuard: ReplayGuard = ReplayGuard(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onDiagnostic: ((String) -> Unit)? = null,
) {
    private val cipher = E2eeCipher(config.e2eeKey)
    private val seqCounter = AtomicLong(0L)
    private val reconnectSignal = Channel<Unit>(Channel.CONFLATED)

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _presence = MutableStateFlow<PresencePayload?>(null)
    val presence: StateFlow<PresencePayload?> = _presence.asStateFlow()

    private val _events = MutableSharedFlow<DecryptedSignalEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<DecryptedSignalEvent> = _events.asSharedFlow()

    @Volatile
    private var activeSocket: WebSocket? = null
    private var loopJob: Job? = null

    @Synchronized
    fun start() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch { runLoop() }
    }

    @Synchronized
    fun stop() {
        loopJob?.cancel()
        loopJob = null
        activeSocket?.close(1000, "client stopping")
        activeSocket = null
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    fun forceReconnect() {
        activeSocket?.cancel()
        reconnectSignal.trySend(Unit)
    }

    fun sendEncrypted(
        event: String,
        callId: String,
        payload: CallPayload,
        to: String? = null,
        wakeIfOffline: Boolean = false,
        queueIfOffline: Boolean = false,
        wireId: String = UUID.randomUUID().toString(),
    ): Boolean {
        val now = System.currentTimeMillis()
        val body = EncryptedEnvelopeBody(
            v = 1,
            callId = callId,
            event = event,
            ts = now,
            seq = seqCounter.incrementAndGet(),
            payload = payload,
        )
        val encrypted = cipher.encryptBody(body, senderRole = config.localRole)
        val wire = SignalMessage(
            v = 1,
            type = WireType.ENVELOPE,
            id = wireId,
            callId = callId,
            to = to,
            event = event,
            queueIfOffline = queueIfOffline,
            wakeIfOffline = wakeIfOffline,
            ciphertext = encrypted.ciphertextB64,
            nonce = encrypted.nonceB64,
            ts = now,
        )
        return sendWire(wire)
    }

    fun sendAck(wireId: String? = null, callId: String? = null): Boolean {
        return sendWire(
            SignalMessage(
                v = 1,
                type = WireType.ACK,
                id = wireId,
                callId = callId,
                ts = System.currentTimeMillis(),
            ),
        )
    }

    fun sendPing(id: String = UUID.randomUUID().toString()): Boolean {
        return sendWire(
            SignalMessage(
                v = 1,
                type = WireType.PING,
                id = id,
                ts = System.currentTimeMillis(),
            ),
        )
    }

    private fun sendWire(msg: SignalMessage): Boolean {
        val ws = activeSocket ?: return false
        val encoded = ProtocolJson.encodeToString(SignalMessage.serializer(), msg)
        return ws.send(encoded)
    }

    private suspend fun runLoop() {
        var backoffMs = config.initialBackoffMs.coerceAtLeast(100L)
        val normalizedUrl = ApiClient.normalizeWsUrl(config.wsUrl)

        while (scope.isActive) {
            _connectionState.value = ConnectionState.CONNECTING
            val closedSignal = CompletableDeferred<Int?>()

            val request = Request.Builder()
                .url(normalizedUrl)
                .header("Authorization", "Bearer ${config.bearerToken}")
                .build()

            val ws = okHttpClient.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        backoffMs = config.initialBackoffMs.coerceAtLeast(100L)
                        _connectionState.value = ConnectionState.CONNECTED
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        handleRawMessage(text)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (activeSocket === webSocket) activeSocket = null
                        closedSignal.complete(null)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (activeSocket === webSocket) activeSocket = null
                        closedSignal.complete(response?.code)
                    }
                },
            )
            activeSocket = ws

            val failureHttpCode = try {
                closedSignal.await()
            } catch (e: Throwable) {
                ws.cancel()
                throw e
            }

            if (failureHttpCode == 410) {
                _connectionState.value = ConnectionState.REVOKED
                return
            }
            if (failureHttpCode == 401) {
                _connectionState.value = ConnectionState.AUTH_FAILED
                return
            }

            _connectionState.value = ConnectionState.DISCONNECTED

            val waitMs = backoffMs
            backoffMs = min(backoffMs * 2, config.maxBackoffMs)

            // Wait for backoff or wake immediately on forceReconnect().
            val sleepJob = scope.launch { delay(waitMs) }
            select<Unit> {
                sleepJob.onJoin {}
                reconnectSignal.onReceive { sleepJob.cancel() }
            }
        }
    }

    private fun handleRawMessage(text: String) {
        val wire = try {
            ProtocolJson.decodeFromString(SignalMessage.serializer(), text)
        } catch (_: Exception) {
            onDiagnostic?.invoke("Dropped malformed wire JSON")
            return
        }

        when (wire.type) {
            WireType.PRESENCE -> {
                _presence.value = wire.presence
            }
            WireType.PING -> {
                sendWire(
                    SignalMessage(
                        v = 1,
                        type = WireType.PONG,
                        id = wire.id,
                        ts = System.currentTimeMillis(),
                    ),
                )
            }
            WireType.ENVELOPE -> handleEnvelope(wire)
            WireType.ERROR -> onDiagnostic?.invoke("Server signaling error: ${wire.error ?: "unknown"}")
            WireType.PONG, WireType.ACK -> Unit
        }
    }

    private fun handleEnvelope(wire: SignalMessage) {
        val from = wire.from ?: return
        val fromRole = wire.fromRole ?: return
        val event = wire.event ?: return
        val callId = wire.callId ?: ""
        val ciphertext = wire.ciphertext ?: return
        val nonce = wire.nonce ?: return

        // Reject reflected frames claiming to originate from our own role.
        if (fromRole == config.localRole) {
            onDiagnostic?.invoke("Dropped reflected envelope from own role")
            return
        }

        val body = try {
            cipher.decryptBody(
                ciphertextB64 = ciphertext,
                nonceB64 = nonce,
                expectedEvent = event,
                expectedCallId = callId,
                senderRole = fromRole,
            )
        } catch (_: E2eeException) {
            onDiagnostic?.invoke("Dropped envelope failing E2EE authentication")
            return
        }

        if (!replayGuard.accept(senderRole = fromRole, event = event, nonceB64 = nonce, tsMs = body.ts)) {
            onDiagnostic?.invoke("Dropped replayed or stale envelope")
            return
        }

        _events.tryEmit(
            DecryptedSignalEvent(
                wireId = wire.id,
                from = from,
                fromRole = fromRole,
                callId = callId,
                event = event,
                body = body,
                receivedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    companion object {
        fun defaultWebSocketClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }
}
