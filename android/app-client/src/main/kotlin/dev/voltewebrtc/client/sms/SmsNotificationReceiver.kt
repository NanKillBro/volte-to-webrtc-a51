package dev.voltewebrtc.client.sms

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.RemoteInput
import dev.voltewebrtc.client.ClientApp

class SmsNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = ClientApp.from(context)
        val threadKey = intent.getStringExtra(EXTRA_THREAD_KEY).orEmpty()
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)

        when (action) {
            ACTION_QUICK_REPLY -> {
                val replyText = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_TEXT_REPLY)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                val address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty()
                val subId = intent.getIntExtra(EXTRA_SUB_ID, -1)
                if (replyText.isNotEmpty() && address.isNotBlank()) {
                    if (threadKey.isNotBlank()) {
                        app.smsStore.markThreadRead(threadKey)
                    }
                    app.callController.sendSms(recipient = address, body = replyText, subId = subId)
                }
                cancelNotif(context, notifId)
            }
            ACTION_COPY_OTP -> {
                val otp = intent.getStringExtra(EXTRA_OTP).orEmpty()
                if (otp.isNotBlank()) {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("OTP Code", otp))
                    Toast.makeText(context, "Copied OTP: $otp", Toast.LENGTH_SHORT).show()
                }
                if (threadKey.isNotBlank()) {
                    app.smsStore.markThreadRead(threadKey)
                }
                cancelNotif(context, notifId)
            }
            ACTION_MARK_READ -> {
                if (threadKey.isNotBlank()) {
                    app.smsStore.markThreadRead(threadKey)
                }
                cancelNotif(context, notifId)
            }
        }
    }

    private fun cancelNotif(context: Context, notifId: Int) {
        if (notifId > 0) {
            context.getSystemService(NotificationManager::class.java)?.cancel(notifId)
        }
    }

    companion object {
        const val ACTION_QUICK_REPLY = "dev.voltewebrtc.client.ACTION_SMS_QUICK_REPLY"
        const val ACTION_COPY_OTP = "dev.voltewebrtc.client.ACTION_SMS_COPY_OTP"
        const val ACTION_MARK_READ = "dev.voltewebrtc.client.ACTION_SMS_MARK_READ"

        const val KEY_TEXT_REPLY = "key_sms_reply"
        const val EXTRA_THREAD_KEY = "extra_thread_key"
        const val EXTRA_ADDRESS = "extra_address"
        const val EXTRA_SUB_ID = "extra_sub_id"
        const val EXTRA_OTP = "extra_otp"
        const val EXTRA_NOTIF_ID = "extra_notif_id"
    }
}
