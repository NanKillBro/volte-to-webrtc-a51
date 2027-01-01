package dev.voltewebrtc.client.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.voltewebrtc.client.ClientApp
import dev.voltewebrtc.client.data.ClientConfig
import dev.voltewebrtc.client.ui.MainActivity
import dev.voltewebrtc.core.signaling.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ClientWakeService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var transientStopJob: Job? = null
    private var transientWakeUntilMs: Long = 0L
    private var inCallMode = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannel()
        val app = ClientApp.from(this)
        promoteForeground(inCall = false, statusText = "Connecting to VoLTE Bridge...")

        app.callController.onActiveCallChanged = { active ->
            serviceScope.launch {
                inCallMode = active
                if (active) {
                    transientStopJob?.cancel()
                    promoteForeground(inCall = true, statusText = "VoLTE Bridge call in progress")
                } else {
                    promoteForeground(inCall = false, statusText = statusTextFor(app.callController.connectionState.value, app.configStore.current()))
                    if (!shouldKeepBackgroundWs(this@ClientWakeService, app.configStore.current())) {
                        scheduleTransientIdleStop(app, delayMs = 20_000L)
                    }
                }
            }
        }

        serviceScope.launch {
            app.callController.connectionState.collect { st ->
                if (!inCallMode) {
                    updateNotification(statusTextFor(st, app.configStore.current()))
                }
            }
        }

        val cm = getSystemService(ConnectivityManager::class.java)
        if (cm != null) {
            connectivityManager = cm
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    serviceScope.launch { handleNetworkPolicyChange(app) }
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    serviceScope.launch { handleNetworkPolicyChange(app) }
                }

                override fun onLost(network: Network) {
                    serviceScope.launch { handleNetworkPolicyChange(app) }
                }
            }
            networkCallback = cb
            runCatching { cm.registerDefaultNetworkCallback(cb) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = ClientApp.from(this)
        val cfg = app.configStore.current()
        when (intent?.action) {
            ACTION_STOP -> {
                transientStopJob?.cancel()
                if (!app.callController.isUiForeground) {
                    app.callController.stopSignaling()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REEVALUATE -> {
                handleNetworkPolicyChange(app)
                return START_STICKY
            }
            ACTION_ANSWER_CALL -> {
                app.callController.answerActiveCall()
                return START_STICKY
            }
            ACTION_REJECT_CALL -> {
                app.callController.rejectOrHangupCall()
                return START_STICKY
            }
            ACTION_FCM_WAKE -> {
                transientStopJob?.cancel()
                transientWakeUntilMs = System.currentTimeMillis() + 45_000L
                app.callController.forceReconnect()
                if (!shouldKeepBackgroundWs(this, cfg)) {
                    scheduleTransientIdleStop(app, delayMs = 45_000L)
                }
                return START_STICKY
            }
            ACTION_FCM_SMS_WAKE -> {
                transientStopJob?.cancel()
                transientWakeUntilMs = System.currentTimeMillis() + 20_000L
                app.callController.forceReconnect()
                if (!shouldKeepBackgroundWs(this, cfg)) {
                    scheduleTransientIdleStop(app, delayMs = 20_000L)
                }
                return START_STICKY
            }
            ACTION_ENSURE_FOR_CALL -> {
                transientStopJob?.cancel()
                transientWakeUntilMs = System.currentTimeMillis() + 45_000L
                if (cfg.isPaired) {
                    app.callController.ensureSignalingStarted()
                }
                if (!shouldKeepBackgroundWs(this, cfg) && !inCallMode && app.callController.activeCall.value == null) {
                    scheduleTransientIdleStop(app, delayMs = 45_000L)
                }
                return START_STICKY
            }
            else -> {
                transientStopJob?.cancel()
                if (!cfg.isPaired) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (shouldKeepBackgroundWs(this, cfg)) {
                    app.callController.ensureSignalingStarted()
                } else if (inCallMode || app.callController.activeCall.value != null) {
                    app.callController.ensureSignalingStarted()
                } else {
                    if (!app.callController.isUiForeground) {
                        app.callController.stopSignaling()
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        val app = ClientApp.from(this)
        app.callController.onActiveCallChanged = null
        networkCallback?.let { cb -> runCatching { connectivityManager?.unregisterNetworkCallback(cb) } }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleNetworkPolicyChange(app: ClientApp) {
        val cfg = app.configStore.current()
        val keepBg = shouldKeepBackgroundWs(this, cfg)
        if (keepBg) {
            transientStopJob?.cancel()
            app.callController.forceReconnect()
            if (!inCallMode) {
                updateNotification(statusTextFor(app.callController.connectionState.value, cfg))
            }
            return
        }

        if (inCallMode || app.callController.activeCall.value != null) {
            app.callController.forceReconnect()
            return
        }

        val remainingWake = transientWakeUntilMs - System.currentTimeMillis()
        if (remainingWake > 0L) {
            app.callController.forceReconnect()
            scheduleTransientIdleStop(app, delayMs = remainingWake)
            return
        }

        // Left Wi-Fi while Wi-Fi-only background WS is enabled: stop persistent FGS to save 4G battery.
        // If UI is open in foreground, keep in-process WS connected until the user leaves the app.
        app.callController.logDiag("Pausing background WS (non-Wi-Fi; FCM wake active)")
        if (!app.callController.isUiForeground) {
            app.callController.stopSignaling()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun scheduleTransientIdleStop(app: ClientApp, delayMs: Long = 45_000L) {
        transientStopJob?.cancel()
        transientStopJob = serviceScope.launch {
            delay(delayMs)
            val cfg = app.configStore.current()
            if (app.callController.activeCall.value == null && !shouldKeepBackgroundWs(this@ClientWakeService, cfg)) {
                if (!app.callController.isUiForeground) {
                    app.callController.stopSignaling()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun promoteForeground(inCall: Boolean, statusText: String) {
        val notif = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (inCall) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            runCatching { startForeground(NOTIF_ID, notif, type) }.onFailure {
                runCatching {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
                }.onFailure {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val type = if (inCall) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            runCatching { startForeground(NOTIF_ID, notif, type) }.onFailure {
                startForeground(NOTIF_ID, notif, 0)
            }
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(statusText: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle("VoLTE Bridge")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Bridge Connection", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
    }

    private fun statusTextFor(st: ConnectionState, cfg: ClientConfig): String = when (st) {
        ConnectionState.CONNECTED -> {
            if (cfg.wsBackgroundWifiOnly) {
                "Connected (Wi-Fi) — ready for calls & SMS"
            } else {
                "Connected — ready for calls & SMS"
            }
        }
        ConnectionState.CONNECTING -> "Connecting to VPS..."
        ConnectionState.DISCONNECTED -> "Disconnected"
        ConnectionState.AUTH_FAILED -> "Auth failed — re-pair"
        ConnectionState.REVOKED -> "Device revoked — re-pair"
    }

    companion object {
        private const val CHANNEL_ID = "volte_client_wake_service"
        private const val NOTIF_ID = 2000
        const val ACTION_START = "dev.voltewebrtc.client.ACTION_START"
        const val ACTION_STOP = "dev.voltewebrtc.client.ACTION_STOP"
        const val ACTION_REEVALUATE = "dev.voltewebrtc.client.ACTION_REEVALUATE"
        const val ACTION_ENSURE_FOR_CALL = "dev.voltewebrtc.client.ACTION_ENSURE_FOR_CALL"
        const val ACTION_FCM_WAKE = "dev.voltewebrtc.client.ACTION_FCM_WAKE"
        const val ACTION_FCM_SMS_WAKE = "dev.voltewebrtc.client.ACTION_FCM_SMS_WAKE"
        const val ACTION_ANSWER_CALL = "dev.voltewebrtc.client.ACTION_ANSWER_CALL"
        const val ACTION_REJECT_CALL = "dev.voltewebrtc.client.ACTION_REJECT_CALL"
        const val EXTRA_CALL_ID = "call_id"
        const val EXTRA_EVENT_ID = "event_id"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun isWifiActive(context: Context): Boolean {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }

        fun shouldKeepBackgroundWs(context: Context, cfg: ClientConfig): Boolean {
            if (!cfg.isPaired || !cfg.wsBackgroundEnabled) return false
            if (!cfg.wsBackgroundWifiOnly) return true
            return isWifiActive(context)
        }

        fun start(context: Context): Boolean {
            return runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ClientWakeService::class.java).setAction(ACTION_START),
                )
                true
            }.getOrDefault(false)
        }

        fun ensureRunningForCall(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ClientWakeService::class.java).setAction(ACTION_ENSURE_FOR_CALL),
                )
            }
        }

        fun reevaluateIfRunning(context: Context) {
            if (!isRunning) return
            runCatching {
                context.startService(Intent(context, ClientWakeService::class.java).setAction(ACTION_REEVALUATE))
            }
        }

        fun stop(context: Context) {
            if (!isRunning) return
            runCatching {
                context.startService(Intent(context, ClientWakeService::class.java).setAction(ACTION_STOP))
            }
        }

        fun wakeForIncomingCall(context: Context, callId: String) {
            val intent = Intent(context, ClientWakeService::class.java)
                .setAction(ACTION_FCM_WAKE)
                .putExtra(EXTRA_CALL_ID, callId)
            ContextCompat.startForegroundService(context, intent)
        }

        fun wakeForIncomingSms(context: Context, eventId: String) {
            val intent = Intent(context, ClientWakeService::class.java)
                .setAction(ACTION_FCM_SMS_WAKE)
                .putExtra(EXTRA_EVENT_ID, eventId)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
