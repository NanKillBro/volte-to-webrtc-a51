package dev.voltewebrtc.client.sms

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import dev.voltewebrtc.client.data.LocalContactResolver
import dev.voltewebrtc.client.data.SmsMessageRecord
import dev.voltewebrtc.client.data.SmsStore
import dev.voltewebrtc.client.ui.MainActivity

class SmsNotificationHelper(
    private val appContext: Context,
    private val smsStore: SmsStore,
    private val contactResolver: LocalContactResolver,
) {
    init {
        ensureChannel()
    }

    fun showIncomingSmsNotification(record: SmsMessageRecord) {
        val displayName = contactResolver.resolveDisplayName(record.address) ?: record.address
        val senderPerson = Person.Builder()
            .setName(displayName)
            .setKey(record.threadKey)
            .build()
        val mePerson = Person.Builder().setName("Me").build()

        val style = NotificationCompat.MessagingStyle(mePerson)
        val unread = smsStore.unreadMessagesForThread(record.threadKey)
        val toShow = if (unread.isNotEmpty()) unread else listOf(record)
        for (msg in toShow) {
            style.addMessage(msg.body, msg.timestampMs, senderPerson)
        }

        val notifId = notifIdForThread(record.threadKey)
        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_OPEN_SMS_THREAD, record.threadKey)
            putExtra(MainActivity.EXTRA_OPEN_SMS_ADDRESS, record.address)
        }
        val openPi = PendingIntent.getActivity(
            appContext,
            notifId,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val remoteInput = RemoteInput.Builder(SmsNotificationReceiver.KEY_TEXT_REPLY)
            .setLabel("Reply via Galaxy A51")
            .build()
        val replyIntent = Intent(appContext, SmsNotificationReceiver::class.java).apply {
            action = SmsNotificationReceiver.ACTION_QUICK_REPLY
            putExtra(SmsNotificationReceiver.EXTRA_THREAD_KEY, record.threadKey)
            putExtra(SmsNotificationReceiver.EXTRA_ADDRESS, record.address)
            putExtra(SmsNotificationReceiver.EXTRA_SUB_ID, record.subId)
            putExtra(SmsNotificationReceiver.EXTRA_NOTIF_ID, notifId)
        }
        val replyPi = PendingIntent.getBroadcast(
            appContext,
            notifId + 10_000,
            replyIntent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Reply",
            replyPi,
        ).addRemoteInput(remoteInput).build()

        val markReadIntent = Intent(appContext, SmsNotificationReceiver::class.java).apply {
            action = SmsNotificationReceiver.ACTION_MARK_READ
            putExtra(SmsNotificationReceiver.EXTRA_THREAD_KEY, record.threadKey)
            putExtra(SmsNotificationReceiver.EXTRA_NOTIF_ID, notifId)
        }
        val markReadPi = PendingIntent.getBroadcast(
            appContext,
            notifId + 20_000,
            markReadIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = NotificationCompat.Builder(appContext, CHANNEL_SMS)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle(displayName)
            .setContentText(record.body)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .setStyle(style)
            .addAction(replyAction)
            .addAction(0, "Mark Read", markReadPi)

        val otp = OtpExtractor.extract(record.body)
        if (!otp.isNullOrBlank()) {
            val copyIntent = Intent(appContext, SmsNotificationReceiver::class.java).apply {
                action = SmsNotificationReceiver.ACTION_COPY_OTP
                putExtra(SmsNotificationReceiver.EXTRA_THREAD_KEY, record.threadKey)
                putExtra(SmsNotificationReceiver.EXTRA_OTP, otp)
                putExtra(SmsNotificationReceiver.EXTRA_NOTIF_ID, notifId)
            }
            val copyPi = PendingIntent.getBroadcast(
                appContext,
                notifId + 30_000,
                copyIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, "Copy $otp", copyPi)
        }

        val nm = appContext.getSystemService(NotificationManager::class.java)
        nm.notify(notifId, builder.build())
    }

    fun cancelThreadNotification(threadKey: String) {
        val nm = appContext.getSystemService(NotificationManager::class.java)
        nm.cancel(notifIdForThread(threadKey))
    }

    private fun ensureChannel() {
        val nm = appContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_SMS) == null) {
            val ch = NotificationChannel(
                CHANNEL_SMS,
                "SMS Messages",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "E2EE incoming SMS relayed from Galaxy A51"
            }
            nm.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val CHANNEL_SMS = "volte_client_sms_messages"

        fun notifIdForThread(threadKey: String): Int = 3000 + (threadKey.hashCode() and 0x3FFF)
    }
}
