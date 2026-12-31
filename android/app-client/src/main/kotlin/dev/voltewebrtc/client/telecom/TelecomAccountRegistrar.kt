package dev.voltewebrtc.client.telecom

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager

object TelecomAccountRegistrar {
    private const val ACCOUNT_ID = "volte_webrtc_bridge_self_managed"

    fun phoneAccountHandle(context: Context): PhoneAccountHandle {
        return PhoneAccountHandle(
            ComponentName(context.applicationContext, ClientConnectionService::class.java),
            ACCOUNT_ID,
        )
    }

    fun ensureRegistered(context: Context): PhoneAccountHandle {
        val handle = phoneAccountHandle(context)
        val telecom = context.getSystemService(TelecomManager::class.java)
        val account = PhoneAccount.builder(handle, "VoLTE Bridge")
            .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
            .addSupportedUriScheme(PhoneAccount.SCHEME_TEL)
            .build()
        runCatching { telecom.registerPhoneAccount(account) }
        return handle
    }

    fun notifyIncomingCall(
        context: Context,
        callId: String,
        remoteNumber: String?,
        displayName: String?,
    ): Boolean {
        val handle = ensureRegistered(context)
        val telecom = context.getSystemService(TelecomManager::class.java)
        val extras = Bundle().apply {
            putString(EXTRA_CALL_ID, callId)
            putString(EXTRA_REMOTE_NUMBER, remoteNumber.orEmpty())
            putString(EXTRA_DISPLAY_NAME, displayName.orEmpty())
            if (!remoteNumber.isNullOrBlank()) {
                putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.fromParts("tel", remoteNumber, null))
            }
        }
        return runCatching {
            telecom.addNewIncomingCall(handle, extras)
            true
        }.getOrDefault(false)
    }

    fun placeOutgoingCall(
        context: Context,
        callId: String,
        remoteNumber: String,
        displayName: String?,
    ): Boolean {
        val handle = ensureRegistered(context)
        val telecom = context.getSystemService(TelecomManager::class.java)
        val callExtras = Bundle().apply {
            putString(EXTRA_CALL_ID, callId)
            putString(EXTRA_REMOTE_NUMBER, remoteNumber)
            putString(EXTRA_DISPLAY_NAME, displayName.orEmpty())
        }
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, callExtras)
        }
        return runCatching {
            telecom.placeCall(Uri.fromParts("tel", remoteNumber, null), extras)
            true
        }.getOrDefault(false)
    }

    const val EXTRA_CALL_ID = "dev.voltewebrtc.extra.CALL_ID"
    const val EXTRA_REMOTE_NUMBER = "dev.voltewebrtc.extra.REMOTE_NUMBER"
    const val EXTRA_DISPLAY_NAME = "dev.voltewebrtc.extra.DISPLAY_NAME"
}
