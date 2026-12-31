package dev.voltewebrtc.gateway.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SubscriptionManager
import dev.voltewebrtc.gateway.GatewayApp
import dev.voltewebrtc.gateway.service.GatewayForegroundService

/**
 * Receives incoming SMS broadcasts on Galaxy A51 without needing Default SMS App role.
 * Reassembles multipart PDU segments per sender and relays them E2EE to the paired client.
 */
class SmsIncomingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        val subId = intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val grouped = LinkedHashMap<String, StringBuilder>()
        val timestamps = LinkedHashMap<String, Long>()

        for (sms in messages) {
            val sender = sms.displayOriginatingAddress?.takeIf { it.isNotBlank() }
                ?: sms.originatingAddress?.takeIf { it.isNotBlank() }
                ?: "Unknown"
            val part = sms.displayMessageBody ?: sms.messageBody ?: ""
            grouped.getOrPut(sender) { StringBuilder() }.append(part)
            val ts = sms.timestampMillis
            if (ts > 0L) {
                timestamps.putIfAbsent(sender, ts)
            }
        }

        val app = GatewayApp.from(context)
        if (app.configStore.current().isConfigured && !app.bridge.serviceRunning.value) {
            runCatching { GatewayForegroundService.start(context) }
        }

        val now = System.currentTimeMillis()
        for ((sender, bodyBuilder) in grouped) {
            val body = bodyBuilder.toString()
            val ts = timestamps[sender] ?: now
            app.bridge.onIncomingSms(
                sender = sender,
                body = body,
                receivedAtMs = ts,
                subId = subId,
            )
        }
    }
}
