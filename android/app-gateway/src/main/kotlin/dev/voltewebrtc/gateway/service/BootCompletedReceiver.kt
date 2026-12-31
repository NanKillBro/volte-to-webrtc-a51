package dev.voltewebrtc.gateway.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.voltewebrtc.gateway.GatewayApp

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val cfg = GatewayApp.from(context).configStore.current()
            if (cfg.isConfigured && cfg.autoStart) {
                GatewayForegroundService.start(context)
            }
        }
    }
}
