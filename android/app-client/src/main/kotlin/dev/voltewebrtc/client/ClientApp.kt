package dev.voltewebrtc.client

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import dev.voltewebrtc.client.audio.CallRecordingManager
import dev.voltewebrtc.client.bridge.ClientCallController
import dev.voltewebrtc.client.data.CallHistoryStore
import dev.voltewebrtc.client.data.ClientConfigStore
import dev.voltewebrtc.client.data.LocalContactResolver
import dev.voltewebrtc.client.data.SmsStore
import dev.voltewebrtc.client.service.ClientWakeService
import dev.voltewebrtc.client.service.FcmRegistrar
import dev.voltewebrtc.client.sms.SmsNotificationHelper
import dev.voltewebrtc.client.telecom.TelecomAccountRegistrar
import dev.voltewebrtc.core.signaling.ApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ClientApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var configStore: ClientConfigStore
        private set
    lateinit var historyStore: CallHistoryStore
        private set
    lateinit var smsStore: SmsStore
        private set
    lateinit var contactResolver: LocalContactResolver
        private set
    lateinit var smsNotifications: SmsNotificationHelper
        private set
    lateinit var recordingManager: CallRecordingManager
        private set
    lateinit var apiClient: ApiClient
        private set
    lateinit var callController: ClientCallController
        private set

    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()
        configStore = ClientConfigStore(this)
        historyStore = CallHistoryStore(this)
        smsStore = SmsStore(this)
        contactResolver = LocalContactResolver(this)
        smsNotifications = SmsNotificationHelper(this, smsStore, contactResolver)
        recordingManager = CallRecordingManager(this)
        apiClient = ApiClient()
        FcmRegistrar.ensureInitialized(this, configStore)
        TelecomAccountRegistrar.ensureRegistered(this)
        callController = ClientCallController(
            appContext = this,
            configStore = configStore,
            historyStore = historyStore,
            smsStore = smsStore,
            contactResolver = contactResolver,
            smsNotifications = smsNotifications,
            recordingManager = recordingManager,
            apiClient = apiClient,
        )

        registerForegroundTracking()
        registerWifiBackgroundWatcher()

        // Automatically verify/re-register FCM token on startup so users never need to toggle FCM.
        appScope.launch {
            FcmRegistrar.autoSyncIfEnabled(this@ClientApp, configStore, apiClient)
        }
    }

    private fun registerForegroundTracking() {
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    startedActivities++
                    if (startedActivities == 1) {
                        callController.setUiForeground(true)
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    startedActivities = (startedActivities - 1).coerceAtLeast(0)
                    if (startedActivities == 0) {
                        callController.setUiForeground(false)
                    }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    private fun registerWifiBackgroundWatcher() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        evaluateNetworkPolicy()
                    }

                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        evaluateNetworkPolicy()
                    }

                    override fun onLost(network: Network) {
                        evaluateNetworkPolicy()
                    }
                },
            )
        }
    }

    fun evaluateNetworkPolicy() {
        val cfg = configStore.current()
        if (!cfg.isPaired) return
        val keepBg = ClientWakeService.shouldKeepBackgroundWs(this, cfg)
        if (keepBg) {
            // Start FGS when allowed; if Android 15 blocks FGS launch from background, still keep
            // signaling alive while this process is resident on Wi-Fi.
            if (!ClientWakeService.start(this)) {
                callController.ensureSignalingStarted()
            }
        } else {
            ClientWakeService.reevaluateIfRunning(this)
            callController.onBackgroundPolicyChanged()
        }
    }

    companion object {
        fun from(context: Context): ClientApp = context.applicationContext as ClientApp
    }
}
