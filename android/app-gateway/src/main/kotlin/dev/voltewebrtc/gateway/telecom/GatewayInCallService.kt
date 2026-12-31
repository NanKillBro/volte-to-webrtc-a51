package dev.voltewebrtc.gateway.telecom

import android.telecom.Call
import android.telecom.InCallService
import dev.voltewebrtc.gateway.GatewayApp

/**
 * Silent Default Dialer InCallService on Galaxy A51.
 * Suppresses local ringing/UI and hands full cellular call control to [GatewayApp.bridge].
 */
class GatewayInCallService : InCallService() {
    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        GatewayApp.from(this).bridge.onTelecomCallAdded(call)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        GatewayApp.from(this).bridge.onTelecomCallRemoved(call)
    }
}
