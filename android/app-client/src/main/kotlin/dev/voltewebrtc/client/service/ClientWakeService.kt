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
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.voltewebrtc.client.ClientApp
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
    private var inCallMode = false

    override fun onCreate() {
        super.onCreate()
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
                    promoteForeground(inCall = false, statusText = statusTextFor(app.callController.connectionState.value))
                    if (!app.configStore.current().wsBackgroundEnabled) {
                        scheduleTransientIdleStop(app)
                    }
                }
            }
        }

        serviceScope.launch {
            app.callController.connectionState.collect { st ->
                if (!inCallMode) {
                    updateNotification(statusTextFor(st))
                }
            }
        }

        val cm = getSystemService(ConnectivityManager::class.java)
        if (cm != null) {
            connectivityManager = cm
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    app.callController.forceReconnect()
                }
            }
            networkCallback = cb
            runCatching { cm.registerDefaultNetworkCallback(cb) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = ClientApp.from(this)
        when (intent?.action) {
            ACTION_STOP -> {
                app.callController.stopSignaling()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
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
                app.callController.forceReconnect()
                if (!app.configStore.current().wsBackgroundEnabled) {
                    scheduleTransientIdleStop(app, delayMs = 45_000L)
                }
                return START_STICKY
            }
            ACTION_FCM_SMS_WAKE -> {
                transientStopJob?.cancel()
                app.callController.forceReconnect()
                if (!app.configStore.current().wsBackgroundEnabled) {
                    scheduleTransientIdleStop(app, delayMs = 20_000L)
                }
                return START_STICKY
            }
            else -> {
                transientStopJob?.cancel()
                if (app.configStore.current().isPaired) {
                    app.callController.ensureSignalingStarted()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        val app = ClientApp.from(this)
        app.callController.onActiveCallChanged = null
        networkCallback?.let { cb -> runCatching { connectivityManager?.unregisterNetworkCallback(cb) } }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleTransientIdleStop(app: ClientApp, delayMs: Long = 45_000L) {
        transientStopJob?.cancel()
        transientStopJob = serviceScope.launch {
            delay(delayMs)
            if (app.callController.activeCall.value == null && !app.configStore.current().wsBackgroundEnabled) {
                app.callController.stopSignaling()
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

    private fun statusTextFor(st: ConnectionState): String = when (st) {
        ConnectionState.CONNECTED -> "Connected — ready for calls"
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
        const val ACTION_FCM_WAKE = "dev.voltewebrtc.client.ACTION_FCM_WAKE"
        const val ACTION_FCM_SMS_WAKE = "dev.voltewebrtc.client.ACTION_FCM_SMS_WAKE"
        const val ACTION_ANSWER_CALL = "dev.voltewebrtc.client.ACTION_ANSWER_CALL"
        const val ACTION_REJECT_CALL = "dev.voltewebrtc.client.ACTION_REJECT_CALL"
        const val EXTRA_CALL_ID = "call_id"
        const val EXTRA_EVENT_ID = "event_id"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ClientWakeService::class.java).setAction(ACTION_START),
            )
        }

        fun ensureRunningForCall(context: Context) {
            start(context)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ClientWakeService::class.java).setAction(ACTION_STOP))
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
