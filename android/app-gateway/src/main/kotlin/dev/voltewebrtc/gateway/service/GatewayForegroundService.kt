package dev.voltewebrtc.gateway.service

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
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.voltewebrtc.core.signaling.ConnectionState
import dev.voltewebrtc.gateway.GatewayApp
import dev.voltewebrtc.gateway.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class GatewayForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var callWakeLock: PowerManager.WakeLock? = null
    private var inCallMode = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        val app = GatewayApp.from(this)
        promoteForeground(inCall = false, statusText = "Starting gateway...")

        app.bridge.onActiveCallChanged = { active ->
            serviceScope.launch {
                inCallMode = active
                updateCallWakeLock(active)
                val text = if (active) "Active VoLTE-WebRTC call" else statusTextFor(app.bridge.connectionState.value)
                promoteForeground(inCall = active, statusText = text)
            }
        }

        serviceScope.launch {
            app.bridge.connectionState.collect { st ->
                if (!inCallMode) {
                    updateNotification(statusTextFor(st))
                }
            }
        }

        registerNetworkWatcher(app)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = GatewayApp.from(this)
        when (intent?.action) {
            ACTION_STOP -> {
                app.bridge.stopSignaling()
                serviceScope.launch { app.rootAudio.shutdown() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (app.configStore.current().isConfigured) {
                    app.bridge.startSignaling()
                } else {
                    updateNotification("Not paired — open VoLTE Gateway to configure")
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        val app = GatewayApp.from(this)
        app.bridge.onActiveCallChanged = null
        app.bridge.stopSignaling()
        updateCallWakeLock(false)
        unregisterNetworkWatcher()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerNetworkWatcher(app: GatewayApp) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                app.bridge.forceReconnect()
            }
        }
        networkCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    private fun unregisterNetworkWatcher() {
        val cb = networkCallback ?: return
        runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        networkCallback = null
    }

    private fun updateCallWakeLock(active: Boolean) {
        if (active) {
            if (callWakeLock?.isHeld != true) {
                val pm = getSystemService(PowerManager::class.java)
                callWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voltegateway:incall").apply {
                    setReferenceCounted(false)
                    acquire(4 * 60 * 60 * 1000L)
                }
            }
        } else {
            runCatching {
                if (callWakeLock?.isHeld == true) callWakeLock?.release()
            }
            callWakeLock = null
        }
    }

    private fun promoteForeground(inCall: Boolean, statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (inCall) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            runCatching { startForeground(NOTIFICATION_ID, notification, type) }.onFailure {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val type = if (inCall) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            }
            runCatching { startForeground(NOTIFICATION_ID, notification, type) }.onFailure {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle("VoLTE Gateway")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Gateway Service",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Persistent cellular-to-WebRTC gateway signaling"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun statusTextFor(state: ConnectionState): String = when (state) {
        ConnectionState.CONNECTED -> "Connected to VPS — ready for calls"
        ConnectionState.CONNECTING -> "Connecting to VPS..."
        ConnectionState.DISCONNECTED -> "Disconnected — retrying"
        ConnectionState.AUTH_FAILED -> "Auth failed — re-pair gateway"
        ConnectionState.REVOKED -> "Device revoked — re-pair gateway"
    }

    companion object {
        private const val CHANNEL_ID = "volte_gateway_service"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "dev.voltewebrtc.gateway.ACTION_START"
        const val ACTION_STOP = "dev.voltewebrtc.gateway.ACTION_STOP"

        fun start(context: Context) {
            val intent = Intent(context, GatewayForegroundService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, GatewayForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
