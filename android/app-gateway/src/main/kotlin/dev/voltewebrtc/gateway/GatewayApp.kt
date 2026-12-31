package dev.voltewebrtc.gateway

import android.app.Application
import android.content.Context
import dev.voltewebrtc.core.signaling.ApiClient
import dev.voltewebrtc.gateway.bridge.GatewayBridgeController
import dev.voltewebrtc.gateway.config.GatewayConfigStore
import dev.voltewebrtc.gateway.root.RootAudioForwarder

class GatewayApp : Application() {
    lateinit var configStore: GatewayConfigStore
        private set
    lateinit var apiClient: ApiClient
        private set
    lateinit var rootAudio: RootAudioForwarder
        private set
    lateinit var bridge: GatewayBridgeController
        private set

    override fun onCreate() {
        super.onCreate()
        configStore = GatewayConfigStore(this)
        apiClient = ApiClient()
        // Late-bound callback avoids circular init before bridge exists.
        var bridgeRef: GatewayBridgeController? = null
        rootAudio = RootAudioForwarder(this) { msg -> bridgeRef?.logDiag(msg) }
        bridge = GatewayBridgeController(
            appContext = this,
            configStore = configStore,
            rootAudio = rootAudio,
            apiClient = apiClient,
        )
        bridgeRef = bridge
    }

    companion object {
        fun from(context: Context): GatewayApp = context.applicationContext as GatewayApp
    }
}
