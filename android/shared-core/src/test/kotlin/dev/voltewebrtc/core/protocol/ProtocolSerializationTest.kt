package dev.voltewebrtc.core.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProtocolSerializationTest {
    @Test
    fun wireSignalMessageMatchesGoServerSchema() {
        val goJson = """
            {
              "v": 1,
              "type": "presence",
              "ts": 1750000000123,
              "presence": {
                "gatewayOnline": true,
                "clientsOnline": 1,
                "devices": [
                  {"deviceId": "a51-gw", "role": "gateway"},
                  {"deviceId": "xiaomi-14t", "role": "client"}
                ]
              },
              "futureFieldFromV2": "ignored-cleanly"
            }
        """.trimIndent()

        val decoded = ProtocolJson.decodeFromString(SignalMessage.serializer(), goJson)
        assertEquals(1, decoded.v)
        assertEquals(WireType.PRESENCE, decoded.type)
        assertTrue(decoded.presence?.gatewayOnline == true)
        assertEquals(1, decoded.presence?.clientsOnline)
        assertEquals(2, decoded.presence?.devices?.size)
    }

    @Test
    fun allCallPayloadVariantsRoundTrip() {
        val samples = listOf(
            CallPayload.CallOffer(sdp = "v=0", direction = CallDirection.INCOMING, remoteNumber = "900"),
            CallPayload.CallAnswer(sdp = "v=0", uplinkGain = 0.25f),
            CallPayload.IceCandidate(sdpMid = "0", sdpMLineIndex = 0, sdp = "candidate:1 1 UDP 2122252543 1.2.3.4 5000 typ host"),
            CallPayload.DialRequest(number = "900", simSlot = 1),
            CallPayload.CallControl(action = ControlAction.DTMF_START, dtmfDigit = "1"),
            CallPayload.CallControl(action = ControlAction.SET_UPLINK_GAIN, gain = 0.25f),
            CallPayload.MissedCall(remoteNumber = "+84900000000", startedAtMs = 1_750_000_000_000L),
            CallPayload.HistorySync(
                entries = listOf(
                    CallHistoryEntry(
                        callId = "c1",
                        direction = CallDirection.OUTGOING,
                        remoteNumber = "900",
                        startedAtMs = 1_750_000_000_000L,
                        durationMs = 45_000L,
                        outcome = "answered",
                    ),
                ),
            ),
            CallPayload.Extension(kind = "sms.rx", dataJson = """{"sender":"900","body":"hi"}"""),
        )

        for (payload in samples) {
            val env = EncryptedEnvelopeBody(
                callId = "call-1",
                event = SignalEvents.CALL_CONTROL,
                ts = 1_750_000_000_000L,
                payload = payload,
            )
            val json = ProtocolJson.encodeToString(EncryptedEnvelopeBody.serializer(), env)
            val roundTripped = ProtocolJson.decodeFromString(EncryptedEnvelopeBody.serializer(), json)
            assertEquals(env, roundTripped)
        }
    }

    @Test
    fun pairingQrPayloadRoundTrips() {
        val qr = PairingQrPayload(
            wsUrl = "wss://voice.example.com/ws",
            pairCode = "abcdef1234567890",
            e2eeKey = "base64urlkey",
            gatewayDeviceId = "a51-gw",
        )
        val encoded = ProtocolJson.encodeToString(PairingQrPayload.serializer(), qr)
        assertTrue(encoded.contains("\"gwId\":\"a51-gw\""))
        assertEquals(qr, ProtocolJson.decodeFromString(PairingQrPayload.serializer(), encoded))
    }
}
