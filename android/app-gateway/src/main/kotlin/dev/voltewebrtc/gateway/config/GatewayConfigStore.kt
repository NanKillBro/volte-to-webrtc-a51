package dev.voltewebrtc.gateway.config

import android.content.Context
import dev.voltewebrtc.core.crypto.E2eeCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class GatewayConfig(
    val wsUrl: String = "",
    val deviceId: String = "",
    val bearerToken: String = "",
    val e2eeKeyB64: String = "",
    val relayOnly: Boolean = false,
    val autoStart: Boolean = true,
    val uplinkGain: Float = DEFAULT_UPLINK_GAIN,
) {
    companion object {
        const val MIN_UPLINK_GAIN = 0.05f
        const val MAX_UPLINK_GAIN = 1.0f
        const val DEFAULT_UPLINK_GAIN = 0.25f
    }
    val isConfigured: Boolean
        get() = wsUrl.isNotBlank() && bearerToken.isNotBlank() && e2eeKeyB64.isNotBlank()

    fun e2eeFingerprint(): String {
        if (e2eeKeyB64.isBlank()) return ""
        return runCatching { E2eeCipher.keyFingerprint(E2eeCipher.decodeKey(e2eeKeyB64)) }.getOrDefault("")
    }
}

class GatewayConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _config = MutableStateFlow(load())
    val config: StateFlow<GatewayConfig> = _config.asStateFlow()

    fun current(): GatewayConfig = _config.value

    fun update(transform: (GatewayConfig) -> GatewayConfig): GatewayConfig {
        val next = transform(_config.value)
        save(next)
        _config.value = next
        return next
    }

    fun ensureE2eeKey(): String {
        val cur = _config.value
        if (cur.e2eeKeyB64.isNotBlank()) return cur.e2eeKeyB64
        val generated = E2eeCipher.encodeKey(E2eeCipher.generateKey())
        update { it.copy(e2eeKeyB64 = generated) }
        return generated
    }

    fun rotateE2eeKey(): String {
        val generated = E2eeCipher.encodeKey(E2eeCipher.generateKey())
        update { it.copy(e2eeKeyB64 = generated) }
        return generated
    }

    fun clearCredentials() {
        update { it.copy(deviceId = "", bearerToken = "") }
    }

    private fun load(): GatewayConfig = GatewayConfig(
        wsUrl = prefs.getString(KEY_WS_URL, "") ?: "",
        deviceId = prefs.getString(KEY_DEVICE_ID, "") ?: "",
        bearerToken = prefs.getString(KEY_BEARER_TOKEN, "") ?: "",
        e2eeKeyB64 = prefs.getString(KEY_E2EE_KEY, "") ?: "",
        relayOnly = prefs.getBoolean(KEY_RELAY_ONLY, false),
        autoStart = prefs.getBoolean(KEY_AUTO_START, true),
        uplinkGain = prefs.getFloat(KEY_UPLINK_GAIN, GatewayConfig.DEFAULT_UPLINK_GAIN)
            .coerceIn(GatewayConfig.MIN_UPLINK_GAIN, GatewayConfig.MAX_UPLINK_GAIN),
    )

    private fun save(cfg: GatewayConfig) {
        prefs.edit()
            .putString(KEY_WS_URL, cfg.wsUrl.trim())
            .putString(KEY_DEVICE_ID, cfg.deviceId.trim())
            .putString(KEY_BEARER_TOKEN, cfg.bearerToken.trim())
            .putString(KEY_E2EE_KEY, cfg.e2eeKeyB64.trim())
            .putBoolean(KEY_RELAY_ONLY, cfg.relayOnly)
            .putBoolean(KEY_AUTO_START, cfg.autoStart)
            .putFloat(
                KEY_UPLINK_GAIN,
                cfg.uplinkGain.coerceIn(GatewayConfig.MIN_UPLINK_GAIN, GatewayConfig.MAX_UPLINK_GAIN),
            )
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "volte_gateway_config"
        private const val KEY_WS_URL = "ws_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_BEARER_TOKEN = "bearer_token"
        private const val KEY_E2EE_KEY = "e2ee_key"
        private const val KEY_RELAY_ONLY = "relay_only"
        private const val KEY_AUTO_START = "auto_start"
        private const val KEY_UPLINK_GAIN = "uplink_gain"
    }
}
