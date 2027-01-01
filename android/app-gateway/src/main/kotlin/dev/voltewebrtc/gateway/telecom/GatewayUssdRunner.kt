package dev.voltewebrtc.gateway.telecom

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import dev.voltewebrtc.core.protocol.UssdCodeHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Executes single-shot carrier USSD requests (e.g. *101#, *102#, *100*PIN#) on Galaxy A51 via
 * TelephonyManager.sendUssdRequest without starting a Telecom voice call or touching audio routing.
 */
class GatewayUssdRunner(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val onResult: (
        requestId: String,
        code: String,
        success: Boolean,
        message: String?,
        failureCode: Int?,
    ) -> Unit,
    private val onDiag: (String) -> Unit,
) {
    @SuppressLint("MissingPermission")
    fun execute(requestId: String, rawCode: String, subId: Int = -1) {
        val code = rawCode.trim()
        if (!UssdCodeHelper.isUssdCode(code)) {
            onDiag("Rejected invalid USSD code format")
            onResult(requestId, code, false, "Invalid USSD code format", -1)
            return
        }
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            onDiag("CALL_PHONE permission missing; cannot run USSD")
            onResult(requestId, code, false, "CALL_PHONE permission missing on Galaxy A51", -1)
            return
        }

        val completed = AtomicBoolean(false)
        val finish: (Boolean, String?, Int?) -> Unit = { ok, msg, failCode ->
            if (completed.compareAndSet(false, true)) {
                onResult(requestId, code, ok, msg, failCode)
            }
        }

        val timeoutJob = scope.launch {
            delay(USSD_TIMEOUT_MS)
            if (completed.compareAndSet(false, true)) {
                onDiag("USSD request timed out after ${USSD_TIMEOUT_MS / 1000}s")
                onResult(requestId, code, false, "Carrier USSD timed out on Galaxy A51", -1)
            }
        }

        val callback = object : TelephonyManager.UssdResponseCallback() {
            override fun onReceiveUssdResponse(
                telephonyManager: TelephonyManager,
                request: String,
                response: CharSequence,
            ) {
                timeoutJob.cancel()
                onDiag("USSD response received from carrier")
                finish(true, response.toString(), null)
            }

            override fun onReceiveUssdResponseFailed(
                telephonyManager: TelephonyManager,
                request: String,
                failureCode: Int,
            ) {
                timeoutJob.cancel()
                onDiag("USSD request failed (code=$failureCode)")
                finish(false, mapFailureCode(failureCode), failureCode)
            }
        }

        try {
            val tm = resolveTelephonyManager(subId)
            onDiag("Sending USSD request via cellular modem")
            tm.sendUssdRequest(code, callback, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            timeoutJob.cancel()
            onDiag("USSD exception: ${e.javaClass.simpleName}")
            finish(false, e.message ?: e.javaClass.simpleName, -1)
        }
    }

    private fun resolveTelephonyManager(requestedSubId: Int): TelephonyManager {
        val base = appContext.getSystemService(TelephonyManager::class.java)
        val targetSubId = when {
            requestedSubId > 0 -> requestedSubId
            else -> SubscriptionManager.getDefaultVoiceSubscriptionId()
        }
        return if (targetSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID && targetSubId > 0) {
            base.createForSubscriptionId(targetSubId)
        } else {
            base
        }
    }

    companion object {
        private const val USSD_TIMEOUT_MS = 30_000L

        fun mapFailureCode(code: Int): String = when (code) {
            TelephonyManager.USSD_RETURN_FAILURE ->
                "Carrier rejected USSD or code is unsupported (local MMI codes like *#06# and interactive multi-step menus are not supported by Android's USSD API)"
            TelephonyManager.USSD_ERROR_SERVICE_UNAVAIL ->
                "USSD service unavailable (check SIM / cellular signal on Galaxy A51)"
            else -> "USSD failed (error code $code)"
        }
    }
}
