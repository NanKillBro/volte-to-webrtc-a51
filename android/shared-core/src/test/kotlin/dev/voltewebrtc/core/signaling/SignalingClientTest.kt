package dev.voltewebrtc.core.signaling

import dev.voltewebrtc.core.crypto.E2eeCipher
import dev.voltewebrtc.core.protocol.CallPayload
import dev.voltewebrtc.core.protocol.ControlAction
import dev.voltewebrtc.core.protocol.DeviceRole
import dev.voltewebrtc.core.protocol.EncryptedEnvelopeBody
import dev.voltewebrtc.core.protocol.OnlineDevice
import dev.voltewebrtc.core.protocol.PresencePayload
import dev.voltewebrtc.core.protocol.ProtocolJson
import dev.voltewebrtc.core.protocol.SignalEvents
import dev.voltewebrtc.core.protocol.SignalMessage
import dev.voltewebrtc.core.protocol.WireType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SignalingClientTest {
    private lateinit var server: MockWebServer

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun apiClientNormalizesUrlsAndParsesResponses() = runBlocking {
        assertEquals("https://voice.example.com", ApiClient.normalizeHttpBaseUrl("wss://voice.example.com/ws"))
        assertEquals("wss://voice.example.com/ws", ApiClient.normalizeWsUrl("https://voice.example.com"))

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"result":"OK","urls":["stun:turn.example.com:3478","turn:turn.example.com:3478?transport=udp"],"username":"1999:abc","credential":"pass","ttlSeconds":300,"relayOnly":true}""",
                ),
        )

        val api = ApiClient()
        val baseUrl = server.url("/").toString()
        val ice = api.fetchIceCredentials(baseUrl, bearerToken = "dev-tok", ttlSeconds = 300, relayOnly = true)

        assertEquals("OK", ice.result)
        assertEquals(2, ice.urls.size)
        assertTrue(ice.relayOnly)

        val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/ice-credentials", recorded.path)
        assertEquals("Bearer dev-tok", recorded.getHeader("Authorization"))
    }

    @Test
    fun signalingClientDecryptsInboundAndSendsEncryptedOutbound() = runBlocking {
        val key = E2eeCipher.generateKey()
        val gatewayCipher = E2eeCipher(key)
        val serverGotOutbound = CountDownLatch(1)
        var capturedOutbound: SignalMessage? = null
        var serverSocket: WebSocket? = null

        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverSocket = webSocket
                        val presenceMsg = SignalMessage(
                            v = 1,
                            type = WireType.PRESENCE,
                            ts = System.currentTimeMillis(),
                            presence = PresencePayload(
                                gatewayOnline = true,
                                clientsOnline = 1,
                                devices = listOf(OnlineDevice("a51-gw", DeviceRole.GATEWAY)),
                            ),
                        )
                        webSocket.send(ProtocolJson.encodeToString(SignalMessage.serializer(), presenceMsg))

                        val body = EncryptedEnvelopeBody(
                            callId = "call-live-1",
                            event = SignalEvents.CALL_CONTROL,
                            ts = System.currentTimeMillis(),
                            payload = CallPayload.CallControl(action = ControlAction.STATE_UPDATE, state = "ringing"),
                        )
                        val encrypted = gatewayCipher.encryptBody(body, senderRole = DeviceRole.GATEWAY)
                        val envMsg = SignalMessage(
                            v = 1,
                            type = WireType.ENVELOPE,
                            id = "msg-1",
                            callId = "call-live-1",
                            from = "a51-gw",
                            fromRole = DeviceRole.GATEWAY,
                            event = SignalEvents.CALL_CONTROL,
                            ciphertext = encrypted.ciphertextB64,
                            nonce = encrypted.nonceB64,
                            ts = body.ts,
                        )
                        webSocket.send(ProtocolJson.encodeToString(SignalMessage.serializer(), envMsg))
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        capturedOutbound = ProtocolJson.decodeFromString(SignalMessage.serializer(), text)
                        serverGotOutbound.countDown()
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }
                },
            ),
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val okHttp = SignalingClient.defaultWebSocketClient()
        val client = SignalingClient(
            config = SignalingConfig(
                wsUrl = server.url("/ws").toString(),
                bearerToken = "client-bearer-token",
                localRole = DeviceRole.CLIENT,
                e2eeKey = key,
            ),
            okHttpClient = okHttp,
            scope = scope,
        )

        try {
            client.start()
            withTimeout(3_000L) {
                client.connectionState.first { it == ConnectionState.CONNECTED }
                val presence = client.presence.first { it?.gatewayOnline == true }
                assertEquals(1, presence?.clientsOnline)

                val event = client.events.first()
                assertEquals("call-live-1", event.callId)
                assertEquals("a51-gw", event.from)
                val control = event.body.payload as CallPayload.CallControl
                assertEquals("ringing", control.state)
            }

            assertTrue(
                client.sendEncrypted(
                    event = SignalEvents.CALL_CONTROL,
                    callId = "call-live-1",
                    payload = CallPayload.CallControl(action = ControlAction.ACCEPT),
                ),
            )
            assertTrue(serverGotOutbound.await(3, TimeUnit.SECONDS))
            val outWire = capturedOutbound!!
            assertEquals(WireType.ENVELOPE, outWire.type)
            val decryptedByGateway = gatewayCipher.decryptBody(
                ciphertextB64 = outWire.ciphertext!!,
                nonceB64 = outWire.nonce!!,
                expectedEvent = SignalEvents.CALL_CONTROL,
                expectedCallId = "call-live-1",
                senderRole = DeviceRole.CLIENT,
            )
            assertEquals(ControlAction.ACCEPT, (decryptedByGateway.payload as CallPayload.CallControl).action)
        } finally {
            client.stop()
            serverSocket?.close(1000, "test done")
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
            scope.cancel()
        }
    }

    @Test
    fun stopsReconnectOnRevoked410() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(410).setBody("""{"result":"DEVICE_REVOKED"}"""))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = SignalingClient(
            config = SignalingConfig(
                wsUrl = server.url("/ws").toString(),
                bearerToken = "revoked-token",
                localRole = DeviceRole.CLIENT,
                e2eeKey = E2eeCipher.generateKey(),
            ),
            scope = scope,
        )
        try {
            client.start()
            withTimeout(3_000L) {
                val state = client.connectionState.first { it == ConnectionState.REVOKED }
                assertEquals(ConnectionState.REVOKED, state)
            }
        } finally {
            client.stop()
            scope.cancel()
        }
    }
}
