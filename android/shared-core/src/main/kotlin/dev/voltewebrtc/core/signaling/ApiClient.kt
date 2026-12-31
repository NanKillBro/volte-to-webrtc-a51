package dev.voltewebrtc.core.signaling

import dev.voltewebrtc.core.protocol.BasicResultResponse
import dev.voltewebrtc.core.protocol.FcmRegisterRequest
import dev.voltewebrtc.core.protocol.IceCredentialsRequest
import dev.voltewebrtc.core.protocol.IceCredentialsResponse
import dev.voltewebrtc.core.protocol.ProtocolJson
import dev.voltewebrtc.core.protocol.RedeemPairRequest
import dev.voltewebrtc.core.protocol.RedeemPairResponse
import dev.voltewebrtc.core.protocol.ServerStatusResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(
    val httpCode: Int,
    val resultCode: String?,
    message: String,
) : IOException(message)

class ApiClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    suspend fun redeemPair(
        serverUrl: String,
        pairCode: String,
        label: String? = null,
    ): RedeemPairResponse {
        return postJson(
            url = "${normalizeHttpBaseUrl(serverUrl)}/api/v1/pair/redeem",
            bearerToken = null,
            requestBody = RedeemPairRequest(pairCode = pairCode, label = label),
            requestSerializer = RedeemPairRequest.serializer(),
            responseDeserializer = RedeemPairResponse.serializer(),
        )
    }

    suspend fun getStatus(
        serverUrl: String,
        bearerToken: String,
    ): ServerStatusResponse = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${normalizeHttpBaseUrl(serverUrl)}/api/v1/status")
            .header("Authorization", "Bearer $bearerToken")
            .get()
            .build()
        executeJson(req, ServerStatusResponse.serializer())
    }

    suspend fun fetchIceCredentials(
        serverUrl: String,
        bearerToken: String,
        ttlSeconds: Int = 600,
        relayOnly: Boolean = false,
    ): IceCredentialsResponse {
        return postJson(
            url = "${normalizeHttpBaseUrl(serverUrl)}/api/v1/ice-credentials",
            bearerToken = bearerToken,
            requestBody = IceCredentialsRequest(ttlSeconds = ttlSeconds, relayOnly = relayOnly),
            requestSerializer = IceCredentialsRequest.serializer(),
            responseDeserializer = IceCredentialsResponse.serializer(),
        )
    }

    suspend fun registerFcmToken(
        serverUrl: String,
        bearerToken: String,
        fcmToken: String,
    ): BasicResultResponse {
        return postJson(
            url = "${normalizeHttpBaseUrl(serverUrl)}/api/v1/fcm/register",
            bearerToken = bearerToken,
            requestBody = FcmRegisterRequest(fcmToken = fcmToken),
            requestSerializer = FcmRegisterRequest.serializer(),
            responseDeserializer = BasicResultResponse.serializer(),
        )
    }

    suspend fun unregisterFcmToken(
        serverUrl: String,
        bearerToken: String,
    ): BasicResultResponse = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${normalizeHttpBaseUrl(serverUrl)}/api/v1/fcm/unregister")
            .header("Authorization", "Bearer $bearerToken")
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .build()
        executeJson(req, BasicResultResponse.serializer())
    }

    private suspend fun <Req, Res> postJson(
        url: String,
        bearerToken: String?,
        requestBody: Req,
        requestSerializer: SerializationStrategy<Req>,
        responseDeserializer: DeserializationStrategy<Res>,
    ): Res = withContext(Dispatchers.IO) {
        val raw = ProtocolJson.encodeToString(requestSerializer, requestBody)
        val builder = Request.Builder()
            .url(url)
            .post(raw.toRequestBody(JSON_MEDIA_TYPE))
        if (!bearerToken.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $bearerToken")
        }
        executeJson(builder.build(), responseDeserializer)
    }

    private fun <Res> executeJson(
        request: Request,
        deserializer: DeserializationStrategy<Res>,
    ): Res {
        httpClient.newCall(request).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val resultCode = runCatching {
                    ProtocolJson.decodeFromString(BasicResultResponse.serializer(), bodyStr).result
                }.getOrNull()
                throw ApiException(
                    httpCode = resp.code,
                    resultCode = resultCode,
                    message = "HTTP ${resp.code}${if (resultCode != null) " ($resultCode)" else ""}",
                )
            }
            return ProtocolJson.decodeFromString(deserializer, bodyStr)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

        fun normalizeHttpBaseUrl(rawUrl: String): String {
            var u = rawUrl.trim().trimEnd('/')
            u = when {
                u.startsWith("wss://", ignoreCase = true) -> "https://" + u.substring(6)
                u.startsWith("ws://", ignoreCase = true) -> "http://" + u.substring(5)
                else -> u
            }
            if (u.endsWith("/ws", ignoreCase = true)) {
                u = u.dropLast(3)
            }
            return u.trimEnd('/')
        }

        fun normalizeWsUrl(rawUrl: String): String {
            var u = rawUrl.trim().trimEnd('/')
            u = when {
                u.startsWith("https://", ignoreCase = true) -> "wss://" + u.substring(8)
                u.startsWith("http://", ignoreCase = true) -> "ws://" + u.substring(7)
                else -> u
            }
            if (!u.endsWith("/ws", ignoreCase = true)) {
                u = "$u/ws"
            }
            return u
        }
    }
}
