package dev.voltewebrtc.client

import android.app.Application
import android.content.Context
import dev.voltewebrtc.client.bridge.ClientCallController
import dev.voltewebrtc.client.data.CallHistoryStore
import dev.voltewebrtc.client.data.ClientConfigStore
import dev.voltewebrtc.client.data.LocalContactResolver
import dev.voltewebrtc.client.service.FcmRegistrar
import dev.voltewebrtc.client.telecom.TelecomAccountRegistrar
import dev.voltewebrtc.core.signaling.ApiClient

class ClientApp : Application() {
    lateinit var configStore: ClientConfigStore
        private set
    lateinit var historyStore: CallHistoryStore
        private set
    lateinit var contactResolver: LocalContactResolver
        private set
    lateinit var apiClient: ApiClient
        private set
    lateinit var callController: ClientCallController
        private set

    override fun onCreate() {
        super.onCreate()
        configStore = ClientConfigStore(this)
        historyStore = CallHistoryStore(this)
        contactResolver = LocalContactResolver(this)
        apiClient = ApiClient()
        FcmRegistrar.ensureInitialized(this, configStore)
        TelecomAccountRegistrar.ensureRegistered(this)
        callController = ClientCallController(
            appContext = this,
            configStore = configStore,
            historyStore = historyStore,
            contactResolver = contactResolver,
            apiClient = apiClient,
        )
    }

    companion object {
        fun from(context: Context): ClientApp = context.applicationContext as ClientApp
    }
}
