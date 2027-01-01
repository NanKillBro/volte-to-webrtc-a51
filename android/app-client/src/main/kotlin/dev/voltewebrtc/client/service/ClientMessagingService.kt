package dev.voltewebrtc.client.service

import android.content.Context
import android.os.PowerManager
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.voltewebrtc.client.ClientApp
import dev.voltewebrtc.client.data.ClientConfigStore
import dev.voltewebrtc.client.data.FirebaseClientConfig
import dev.voltewebrtc.core.signaling.ApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.resume

object FcmRegistrar {
    private val _status = MutableStateFlow("Not configured")
    val status: StateFlow<String> = _status.asStateFlow()

    private val syncMutex = Mutex()
    @Volatile
    private var syncedTokenThisSession: String? = null

    fun ensureInitialized(context: Context, store: ClientConfigStore): Boolean {
        val appCtx = context.applicationContext
        val initialized = if (isAvailable(appCtx)) {
            true
        } else {
            val saved = store.current().firebaseConfig
            if (saved != null) initializeWithConfig(appCtx, saved) else false
        }
        refreshStatusFromStore(initialized, store)
        return initialized
    }

    private fun refreshStatusFromStore(initialized: Boolean, store: ClientConfigStore) {
        val cfg = store.current()
        _status.value = when {
            !initialized -> "Not configured"
            !cfg.isPaired -> "Firebase ready (pair client first)"
            !cfg.fcmEnabled -> "Off (Firebase ready)"
            syncedTokenThisSession != null && syncedTokenThisSession == cfg.fcmToken -> "Ready (registered with VPS)"
            cfg.fcmToken.isNotBlank() -> "Ready (verifying with VPS...)"
            else -> "Pending registration..."
        }
    }

    fun isAvailable(context: Context): Boolean {
        return runCatching { FirebaseApp.getApps(context.applicationContext).isNotEmpty() }.getOrDefault(false)
    }

    fun parseGoogleServicesJson(rawJson: String, targetPackage: String = "dev.voltewebrtc.client"): FirebaseClientConfig {
        val root = Json.parseToJsonElement(rawJson).jsonObject
        val projectInfo = root["project_info"]?.jsonObject
            ?: throw IllegalArgumentException("Missing project_info in google-services.json")
        val projectId = projectInfo["project_id"]?.jsonPrimitive?.content.orEmpty().trim()
        val projectNumber = projectInfo["project_number"]?.jsonPrimitive?.content.orEmpty().trim()
        val clients = root["client"]?.jsonArray
            ?: throw IllegalArgumentException("Missing client array in google-services.json")
        val clientObj = clients.map { it.jsonObject }.firstOrNull { c ->
            c["client_info"]?.jsonObject
                ?.get("android_client_info")?.jsonObject
                ?.get("package_name")?.jsonPrimitive?.content == targetPackage
        } ?: clients.firstOrNull()?.jsonObject
            ?: throw IllegalArgumentException("No Android client found in google-services.json")

        val appId = clientObj["client_info"]?.jsonObject
            ?.get("mobilesdk_app_id")?.jsonPrimitive?.content.orEmpty().trim()
        val apiKey = clientObj["api_key"]?.jsonArray
            ?.firstOrNull()?.jsonObject
            ?.get("current_key")?.jsonPrimitive?.content.orEmpty().trim()

        if (projectId.isBlank() || projectNumber.isBlank() || appId.isBlank() || apiKey.isBlank()) {
            throw IllegalArgumentException("Incomplete google-services.json")
        }
        return FirebaseClientConfig(
            projectId = projectId,
            projectNumber = projectNumber,
            applicationId = appId,
            apiKey = apiKey,
        )
    }

    fun importGoogleServicesJson(context: Context, store: ClientConfigStore, rawJson: String): Result<String> {
        return runCatching {
            val cfg = parseGoogleServicesJson(rawJson, context.packageName)
            store.update { it.copy(firebaseConfig = cfg) }
            val appCtx = context.applicationContext
            runCatching { FirebaseApp.getApps(appCtx).forEach { it.delete() } }
            check(initializeWithConfig(appCtx, cfg)) { "FirebaseApp initialization failed" }
            syncedTokenThisSession = null
            _status.value = "Imported (${cfg.projectId})"
            cfg.projectId
        }
    }

    private fun initializeWithConfig(appCtx: Context, cfg: FirebaseClientConfig): Boolean {
        return runCatching {
            val opts = FirebaseOptions.Builder()
                .setProjectId(cfg.projectId)
                .setGcmSenderId(cfg.projectNumber)
                .setApplicationId(cfg.applicationId)
                .setApiKey(cfg.apiKey)
                .build()
            FirebaseApp.initializeApp(appCtx, opts) != null
        }.getOrDefault(false)
    }

    suspend fun fetchToken(context: Context): String? {
        if (!isAvailable(context)) return null
        return suspendCancellableCoroutine { cont ->
            runCatching {
                FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                    if (cont.isActive) {
                        cont.resume(if (task.isSuccessful) task.result else null)
                    }
                }
            }.onFailure {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    /**
     * Automatically ensures the FCM token is registered with the VPS on app startup or
     * network/WS reconnect without requiring the user to toggle FCM off and on.
     */
    suspend fun autoSyncIfEnabled(
        context: Context,
        store: ClientConfigStore,
        apiClient: ApiClient,
        force: Boolean = false,
    ): Result<Unit> {
        val cfg = store.current()
        if (!cfg.isPaired || !cfg.fcmEnabled) {
            refreshStatusFromStore(ensureInitialized(context, store), store)
            return Result.success(Unit)
        }
        if (!force && syncedTokenThisSession != null && syncedTokenThisSession == cfg.fcmToken) {
            _status.value = "Ready (registered with VPS)"
            return Result.success(Unit)
        }
        return syncRegistration(context, store, apiClient)
    }

    suspend fun syncRegistration(
        context: Context,
        store: ClientConfigStore,
        apiClient: ApiClient,
    ): Result<Unit> = syncMutex.withLock {
        if (!ensureInitialized(context, store)) {
            _status.value = "Import google-services.json first"
            return Result.failure(IllegalStateException("Firebase not initialized"))
        }
        val cfg = store.current()
        if (!cfg.isPaired) {
            _status.value = "Pair client first"
            return Result.failure(IllegalStateException("Client not paired"))
        }
        _status.value = "Registering FCM token..."
        val token = fetchToken(context)
        if (token.isNullOrBlank()) {
            _status.value = if (cfg.fcmToken.isNotBlank()) {
                "Waiting for FCM token refresh..."
            } else {
                "Failed getting FCM token"
            }
            return Result.failure(IllegalStateException("Could not obtain FCM token"))
        }
        return runCatching {
            apiClient.registerFcmToken(cfg.wsUrl, cfg.bearerToken, token)
            store.update { it.copy(fcmEnabled = true, fcmToken = token) }
            syncedTokenThisSession = token
            _status.value = "Ready (registered with VPS)"
        }.onFailure { err ->
            syncedTokenThisSession = null
            _status.value = "FCM sync error: ${err.message}"
        }
    }

    suspend fun unregister(store: ClientConfigStore, apiClient: ApiClient) = syncMutex.withLock {
        val cfg = store.current()
        if (cfg.isPaired) {
            runCatching { apiClient.unregisterFcmToken(cfg.wsUrl, cfg.bearerToken) }
        }
        syncedTokenThisSession = null
        store.update { it.copy(fcmEnabled = false) }
        _status.value = "Off"
    }

    internal fun markTokenSynced(token: String) {
        syncedTokenThisSession = token
        _status.value = "Ready (registered with VPS)"
    }

    internal fun markTokenNeedsSync() {
        syncedTokenThisSession = null
    }
}

class ClientMessagingService : FirebaseMessagingService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        val app = ClientApp.from(this)
        val cfg = app.configStore.update { it.copy(fcmToken = token) }
        FcmRegistrar.markTokenNeedsSync()
        app.callController.logDiag("Refreshed FCM token")
        if (cfg.fcmEnabled && cfg.isPaired) {
            scope.launch {
                runCatching {
                    app.apiClient.registerFcmToken(cfg.wsUrl, cfg.bearerToken, token)
                    FcmRegistrar.markTokenSynced(token)
                    app.callController.logDiag("Synced refreshed FCM token with VPS")
                }.onFailure {
                    app.callController.logDiag("Failed syncing refreshed FCM token: ${it.message}")
                }
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        val type = data["type"].orEmpty()
        val callId = data["callId"].orEmpty()
        val eventId = data["eventId"].orEmpty()

        val isCallWake = type == "incoming_call" && callId.isNotBlank()
        val isSmsWake = type == "incoming_sms"
        if (!isCallWake && !isSmsWake) return

        val staleLimitMs = if (isCallWake) STALE_CALL_WAKE_MS else STALE_SMS_WAKE_MS
        if (message.sentTime > 0L && System.currentTimeMillis() - message.sentTime > staleLimitMs) {
            return
        }

        val app = ClientApp.from(this)
        if (!app.configStore.current().isPaired) return

        // Hold a short PARTIAL_WAKE_LOCK while starting the foreground wake service so Doze cannot
        // suspend the CPU before WSS reconnects and drains the E2EE call offer or queued SMS.
        val pm = getSystemService(PowerManager::class.java)
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "volteclient:fcm_wake").apply {
            setReferenceCounted(false)
            acquire(15_000L)
        }
        try {
            if (isCallWake) {
                app.callController.logDiag("Zero-PII FCM call wake received")
                ClientWakeService.wakeForIncomingCall(applicationContext, callId)
            } else {
                app.callController.logDiag("Zero-PII FCM SMS wake received")
                ClientWakeService.wakeForIncomingSms(applicationContext, eventId)
            }
        } finally {
            runCatching { if (wl.isHeld) wl.release() }
        }
    }

    companion object {
        private const val STALE_CALL_WAKE_MS = 45_000L
        private const val STALE_SMS_WAKE_MS = 3_600_000L
    }
}
