package dev.voltewebrtc.client.telecom

import android.net.Uri
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import dev.voltewebrtc.client.ClientApp

enum class AudioRouteOption {
    EARPIECE,
    SPEAKER,
    BLUETOOTH,
}

data class TelecomAudioSnapshot(
    val activeRoute: AudioRouteOption = AudioRouteOption.EARPIECE,
    val bluetoothAvailable: Boolean = false,
    val isMuted: Boolean = false,
)

class BridgeCallConnection(
    val callId: String,
    private val app: ClientApp,
    isIncoming: Boolean,
    remoteNumber: String?,
    displayName: String?,
) : Connection() {
    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        connectionCapabilities = CAPABILITY_MUTE or CAPABILITY_SUPPORT_HOLD
        audioModeIsVoip = true
        if (!remoteNumber.isNullOrBlank()) {
            setAddress(Uri.fromParts("tel", remoteNumber, null), TelecomManager.PRESENTATION_ALLOWED)
        }
        if (!displayName.isNullOrBlank()) {
            setCallerDisplayName(displayName, TelecomManager.PRESENTATION_ALLOWED)
        }
        if (isIncoming) {
            setRinging()
        } else {
            setDialing()
        }
    }

    override fun onShowIncomingCallUi() {
        app.callController.onTelecomShowIncomingUi(callId)
    }

    override fun onCallAudioStateChanged(state: CallAudioState) {
        super.onCallAudioStateChanged(state)
        val active = when (state.route) {
            CallAudioState.ROUTE_SPEAKER -> AudioRouteOption.SPEAKER
            CallAudioState.ROUTE_BLUETOOTH -> AudioRouteOption.BLUETOOTH
            else -> AudioRouteOption.EARPIECE
        }
        val btAvail = (state.supportedRouteMask and CallAudioState.ROUTE_BLUETOOTH) != 0
        app.callController.onTelecomAudioChanged(
            TelecomAudioSnapshot(
                activeRoute = active,
                bluetoothAvailable = btAvail,
                isMuted = state.isMuted,
            ),
        )
    }

    override fun onAnswer() {
        app.callController.answerActiveCall()
    }

    override fun onReject() {
        app.callController.rejectOrHangupCall()
    }

    override fun onDisconnect() {
        app.callController.rejectOrHangupCall()
    }

    override fun onAbort() {
        app.callController.rejectOrHangupCall()
    }

    override fun onPlayDtmfTone(c: Char) {
        app.callController.startDtmf(c)
    }

    override fun onStopDtmfTone() {
        app.callController.stopDtmf()
    }

    fun selectRoute(option: AudioRouteOption) {
        @Suppress("DEPRECATION")
        val route = when (option) {
            AudioRouteOption.SPEAKER -> CallAudioState.ROUTE_SPEAKER
            AudioRouteOption.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
            AudioRouteOption.EARPIECE -> CallAudioState.ROUTE_WIRED_OR_EARPIECE
        }
        @Suppress("DEPRECATION")
        setAudioRoute(route)
    }

    fun markActive() {
        setActive()
    }

    fun finishWithCause(causeCode: Int = DisconnectCause.LOCAL) {
        setDisconnected(DisconnectCause(causeCode))
        destroy()
    }
}

class ClientConnectionService : ConnectionService() {
    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        val app = ClientApp.from(this)
        val extras = request.extras
        val callId = extras?.getString(TelecomAccountRegistrar.EXTRA_CALL_ID).orEmpty()
        val number = extras?.getString(TelecomAccountRegistrar.EXTRA_REMOTE_NUMBER)
        val name = extras?.getString(TelecomAccountRegistrar.EXTRA_DISPLAY_NAME)

        val conn = BridgeCallConnection(
            callId = callId,
            app = app,
            isIncoming = true,
            remoteNumber = number,
            displayName = name,
        )
        app.callController.attachTelecomConnection(conn)
        return conn
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ) {
        val callId = request.extras?.getString(TelecomAccountRegistrar.EXTRA_CALL_ID).orEmpty()
        ClientApp.from(this).callController.onTelecomShowIncomingUi(callId)
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        val app = ClientApp.from(this)
        val extras = request.extras
        val callId = extras?.getString(TelecomAccountRegistrar.EXTRA_CALL_ID).orEmpty()
        val number = extras?.getString(TelecomAccountRegistrar.EXTRA_REMOTE_NUMBER)
            ?: request.address?.schemeSpecificPart
        val name = extras?.getString(TelecomAccountRegistrar.EXTRA_DISPLAY_NAME)

        val conn = BridgeCallConnection(
            callId = callId,
            app = app,
            isIncoming = false,
            remoteNumber = number,
            displayName = name,
        )
        app.callController.attachTelecomConnection(conn)
        return conn
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ) {
        ClientApp.from(this).callController.logDiag("Telecom outgoing connection fallback to direct audio")
    }
}
