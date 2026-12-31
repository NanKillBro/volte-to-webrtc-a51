package dev.voltewebrtc.gateway.sms

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import dev.voltewebrtc.core.protocol.SmsDeliveryStatus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sends plain & Unicode/Vietnamese multipart SMS through Galaxy A51's cellular modem and reports
 * per-message SENT / DELIVERED / FAILED statuses back to the controller.
 */
class GatewaySmsSender(
    private val appContext: Context,
    private val onStatusUpdate: (smsId: String, status: String, errorCode: Int?, errorMessage: String?) -> Unit,
    private val onDiag: (String) -> Unit,
) {
    private data class PendingSms(
        val totalParts: Int,
        var sentOkParts: Int = 0,
        var deliveredParts: Int = 0,
        var failed: Boolean = false,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val pending = ConcurrentHashMap<String, PendingSms>()
    private val requestSeq = AtomicInteger(1)
    private var registered = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            val smsId = intent.getStringExtra(EXTRA_SMS_ID) ?: return
            val state = pending[smsId] ?: return

            synchronized(state) {
                when (action) {
                    ACTION_SMS_SENT -> {
                        if (resultCode == Activity.RESULT_OK) {
                            state.sentOkParts++
                            if (!state.failed && state.sentOkParts >= state.totalParts) {
                                onStatusUpdate(smsId, SmsDeliveryStatus.SENT, null, null)
                                onDiag("SMS sent (${state.totalParts} part(s))")
                            }
                        } else if (!state.failed) {
                            state.failed = true
                            pending.remove(smsId)
                            val errReason = mapSmsError(resultCode)
                            onStatusUpdate(smsId, SmsDeliveryStatus.FAILED, resultCode, errReason)
                            onDiag("SMS send failed ($errReason)")
                        }
                    }
                    ACTION_SMS_DELIVERED -> {
                        if (resultCode == Activity.RESULT_OK && !state.failed) {
                            state.deliveredParts++
                            if (state.deliveredParts >= state.totalParts) {
                                pending.remove(smsId)
                                onStatusUpdate(smsId, SmsDeliveryStatus.DELIVERED, null, null)
                                onDiag("SMS delivery confirmed")
                            }
                        }
                    }
                }
            }
        }
    }

    fun ensureRegistered() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_SMS_SENT)
            addAction(ACTION_SMS_DELIVERED)
        }
        ContextCompat.registerReceiver(
            appContext,
            statusReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered = true
    }

    fun sendSms(smsId: String, recipient: String, body: String, subId: Int = -1) {
        ensureRegistered()
        pruneStalePending()

        val dest = recipient.trim()
        if (dest.isEmpty() || body.isEmpty()) {
            onStatusUpdate(smsId, SmsDeliveryStatus.FAILED, -1, "Empty recipient or message")
            return
        }

        runCatching {
            val smsManager = resolveSmsManager(subId)
            val parts = smsManager.divideMessage(body)
            if (parts.isNullOrEmpty()) {
                onStatusUpdate(smsId, SmsDeliveryStatus.FAILED, -1, "Empty message parts")
                return
            }

            pending[smsId] = PendingSms(totalParts = parts.size)

            val sentIntents = ArrayList<PendingIntent>(parts.size)
            val deliveryIntents = ArrayList<PendingIntent>(parts.size)
            val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT

            for (idx in parts.indices) {
                val sentReq = requestSeq.getAndIncrement()
                val sentIntent = Intent(ACTION_SMS_SENT)
                    .setPackage(appContext.packageName)
                    .putExtra(EXTRA_SMS_ID, smsId)
                    .putExtra(EXTRA_PART_INDEX, idx)
                sentIntents.add(PendingIntent.getBroadcast(appContext, sentReq, sentIntent, piFlags))

                val delivReq = requestSeq.getAndIncrement()
                val delivIntent = Intent(ACTION_SMS_DELIVERED)
                    .setPackage(appContext.packageName)
                    .putExtra(EXTRA_SMS_ID, smsId)
                    .putExtra(EXTRA_PART_INDEX, idx)
                deliveryIntents.add(PendingIntent.getBroadcast(appContext, delivReq, delivIntent, piFlags))
            }

            smsManager.sendMultipartTextMessage(dest, null, parts, sentIntents, deliveryIntents)
            onDiag("Queued outgoing SMS (${parts.size} part(s)) via cellular modem")
        }.onFailure { err ->
            pending.remove(smsId)
            onStatusUpdate(
                smsId,
                SmsDeliveryStatus.FAILED,
                -1,
                err.message ?: err.javaClass.simpleName,
            )
            onDiag("SMS send exception: ${err.javaClass.simpleName}")
        }
    }

    private fun resolveSmsManager(requestedSubId: Int): SmsManager {
        val targetSubId = when {
            requestedSubId > 0 -> requestedSubId
            else -> SubscriptionManager.getDefaultSmsSubscriptionId()
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = appContext.getSystemService(SmsManager::class.java)
            if (targetSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID && targetSubId > 0) {
                base.createForSubscriptionId(targetSubId)
            } else {
                base
            }
        } else {
            @Suppress("DEPRECATION")
            if (targetSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID && targetSubId > 0) {
                SmsManager.getSmsManagerForSubscriptionId(targetSubId)
            } else {
                SmsManager.getDefault()
            }
        }
    }

    private fun pruneStalePending() {
        val cutoff = System.currentTimeMillis() - 120_000L
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.createdAtMs < cutoff) {
                it.remove()
            }
        }
    }

    private fun mapSmsError(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "GENERIC_FAILURE"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "NO_SERVICE"
        SmsManager.RESULT_ERROR_NULL_PDU -> "NULL_PDU"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "RADIO_OFF"
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "LIMIT_EXCEEDED"
        SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED -> "SHORT_CODE_NOT_ALLOWED"
        SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED -> "SHORT_CODE_NEVER_ALLOWED"
        else -> "ERROR_$code"
    }

    companion object {
        private const val ACTION_SMS_SENT = "dev.voltewebrtc.gateway.ACTION_SMS_SENT"
        private const val ACTION_SMS_DELIVERED = "dev.voltewebrtc.gateway.ACTION_SMS_DELIVERED"
        private const val EXTRA_SMS_ID = "sms_id"
        private const val EXTRA_PART_INDEX = "part_index"
    }
}
