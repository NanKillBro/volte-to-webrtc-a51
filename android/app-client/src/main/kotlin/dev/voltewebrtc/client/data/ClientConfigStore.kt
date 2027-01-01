package dev.voltewebrtc.client.data

import android.content.Context
import dev.voltewebrtc.core.crypto.E2eeCipher
import dev.voltewebrtc.core.protocol.ProtocolJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

@Serializable
data class FirebaseClientConfig(
    val projectId: String,
    val projectNumber: String,
    val applicationId: String,
    val apiKey: String,
)

data class ClientConfig(
    val wsUrl: String = "",
    val deviceId: String = "",
    val bearerToken: String = "",
    val e2eeKeyB64: String = "",
    val gatewayDeviceId: String = "",
    val relayOnly: Boolean = false,
    val mediaAudioMode: Boolean = false,
    val uplinkGain: Float = DEFAULT_UPLINK_GAIN,
    val autoRecordCalls: Boolean = false,
    val wsBackgroundEnabled: Boolean = true,
    val wsBackgroundWifiOnly: Boolean = true,
    val fcmEnabled: Boolean = false,
    val fcmToken: String = "",
    val firebaseConfig: FirebaseClientConfig? = null,
) {
    val isPaired: Boolean
        get() = wsUrl.isNotBlank() && bearerToken.isNotBlank() && e2eeKeyB64.isNotBlank()

    fun e2eeFingerprint(): String {
        if (e2eeKeyB64.isBlank()) return ""
        return runCatching { E2eeCipher.keyFingerprint(E2eeCipher.decodeKey(e2eeKeyB64)) }.getOrDefault("")
    }

    companion object {
        const val MIN_UPLINK_GAIN = 0.05f
        const val MAX_UPLINK_GAIN = 1.0f
        const val DEFAULT_UPLINK_GAIN = 0.25f
    }
}

class ClientConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _config = MutableStateFlow(load())
    val config: StateFlow<ClientConfig> = _config.asStateFlow()

    fun current(): ClientConfig = _config.value

    fun update(transform: (ClientConfig) -> ClientConfig): ClientConfig {
        val next = transform(_config.value)
        save(next)
        _config.value = next
        return next
    }

    fun clearPairing() {
        update {
            it.copy(
                deviceId = "",
                bearerToken = "",
                e2eeKeyB64 = "",
                gatewayDeviceId = "",
            )
        }
    }

    private fun load(): ClientConfig {
        val fbJson = prefs.getString(KEY_FIREBASE_CONFIG, null)
        val fbCfg = fbJson?.let {
            runCatching { ProtocolJson.decodeFromString(FirebaseClientConfig.serializer(), it) }.getOrNull()
        }
        return ClientConfig(
            wsUrl = prefs.getString(KEY_WS_URL, "") ?: "",
            deviceId = prefs.getString(KEY_DEVICE_ID, "") ?: "",
            bearerToken = prefs.getString(KEY_BEARER_TOKEN, "") ?: "",
            e2eeKeyB64 = prefs.getString(KEY_E2EE_KEY, "") ?: "",
            gatewayDeviceId = prefs.getString(KEY_GATEWAY_ID, "") ?: "",
            relayOnly = prefs.getBoolean(KEY_RELAY_ONLY, false),
            mediaAudioMode = prefs.getBoolean(KEY_MEDIA_AUDIO, false),
            uplinkGain = prefs.getFloat(KEY_UPLINK_GAIN, ClientConfig.DEFAULT_UPLINK_GAIN)
                .coerceIn(ClientConfig.MIN_UPLINK_GAIN, ClientConfig.MAX_UPLINK_GAIN),
            autoRecordCalls = prefs.getBoolean(KEY_AUTO_RECORD_CALLS, false),
            wsBackgroundEnabled = prefs.getBoolean(KEY_WS_BG, true),
            wsBackgroundWifiOnly = prefs.getBoolean(KEY_WS_BG_WIFI_ONLY, true),
            fcmEnabled = prefs.getBoolean(KEY_FCM_ENABLED, false),
            fcmToken = prefs.getString(KEY_FCM_TOKEN, "") ?: "",
            firebaseConfig = fbCfg,
        )
    }

    private fun save(cfg: ClientConfig) {
        val fbJson = cfg.firebaseConfig?.let {
            ProtocolJson.encodeToString(FirebaseClientConfig.serializer(), it)
        }
        prefs.edit()
            .putString(KEY_WS_URL, cfg.wsUrl.trim())
            .putString(KEY_DEVICE_ID, cfg.deviceId.trim())
            .putString(KEY_BEARER_TOKEN, cfg.bearerToken.trim())
            .putString(KEY_E2EE_KEY, cfg.e2eeKeyB64.trim())
            .putString(KEY_GATEWAY_ID, cfg.gatewayDeviceId.trim())
            .putBoolean(KEY_RELAY_ONLY, cfg.relayOnly)
            .putBoolean(KEY_MEDIA_AUDIO, cfg.mediaAudioMode)
            .putFloat(
                KEY_UPLINK_GAIN,
                cfg.uplinkGain.coerceIn(ClientConfig.MIN_UPLINK_GAIN, ClientConfig.MAX_UPLINK_GAIN),
            )
            .putBoolean(KEY_AUTO_RECORD_CALLS, cfg.autoRecordCalls)
            .putBoolean(KEY_WS_BG, cfg.wsBackgroundEnabled)
            .putBoolean(KEY_WS_BG_WIFI_ONLY, cfg.wsBackgroundWifiOnly)
            .putBoolean(KEY_FCM_ENABLED, cfg.fcmEnabled)
            .putString(KEY_FCM_TOKEN, cfg.fcmToken.trim())
            .putString(KEY_FIREBASE_CONFIG, fbJson)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "volte_client_config"
        private const val KEY_WS_URL = "ws_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_BEARER_TOKEN = "bearer_token"
        private const val KEY_E2EE_KEY = "e2ee_key"
        private const val KEY_GATEWAY_ID = "gateway_id"
        private const val KEY_RELAY_ONLY = "relay_only"
        private const val KEY_MEDIA_AUDIO = "media_audio_mode"
        private const val KEY_UPLINK_GAIN = "uplink_gain"
        private const val KEY_AUTO_RECORD_CALLS = "auto_record_calls"
        private const val KEY_WS_BG = "ws_bg_enabled"
        private const val KEY_WS_BG_WIFI_ONLY = "ws_bg_wifi_only"
        private const val KEY_FCM_ENABLED = "fcm_enabled"
        private const val KEY_FCM_TOKEN = "fcm_token"
        private const val KEY_FIREBASE_CONFIG = "firebase_config_json"
    }
}
