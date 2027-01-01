package dev.voltewebrtc.gateway.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import kotlin.math.log10
import kotlin.math.roundToInt
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.voltewebrtc.core.protocol.PairingQrPayload
import dev.voltewebrtc.core.protocol.ProtocolJson
import dev.voltewebrtc.gateway.GatewayApp
import dev.voltewebrtc.gateway.config.GatewayConfig
import dev.voltewebrtc.gateway.service.GatewayForegroundService
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = GatewayApp.from(this)
        setContent {
            GatewayTheme {
                GatewayScreen(app = app)
            }
        }
    }
}

@Composable
private fun GatewayTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dark -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GatewayScreen(app: GatewayApp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val config by app.configStore.config.collectAsState()
    val wsState by app.bridge.connectionState.collectAsState()
    val presence by app.bridge.presence.collectAsState()
    val activeCall by app.bridge.activeCall.collectAsState()
    val serviceRunning by app.bridge.serviceRunning.collectAsState()
    val rootState by app.rootAudio.state.collectAsState()
    val forwardingActive by app.rootAudio.forwardingEnabled.collectAsState()
    val diagnostics by app.bridge.diagnostics.collectAsState()

    var wsUrlInput by remember(config.wsUrl) { mutableStateOf(config.wsUrl) }
    var gatewayPairCode by remember { mutableStateOf("") }
    var clientPairCode by remember { mutableStateOf("") }
    var statusBanner by remember { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }

    val roleManager = remember { context.getSystemService(RoleManager::class.java) }
    val isDefaultDialer = remember(refreshTick) {
        roleManager?.isRoleHeld(RoleManager.ROLE_DIALER) == true
    }

    val requiredPerms = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.CALL_PHONE)
            add(Manifest.permission.ANSWER_PHONE_CALLS)
            add(Manifest.permission.READ_PHONE_STATE)
            add(Manifest.permission.RECEIVE_SMS)
            add(Manifest.permission.SEND_SMS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    val smsReady = remember(refreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
    }
    val allPermsGranted = remember(refreshTick) {
        requiredPerms.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }
    val isBatteryExempt = remember(refreshTick) {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    val dialerRoleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { refreshTick++ }

    val permsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshTick++ }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("VoLTE Gateway (A51)") })
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (statusBanner.isNotBlank()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = statusBanner,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            // 1. Live Status Card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Live Status", style = MaterialTheme.typography.titleMedium)
                    Text("VPS Signaling: $wsState")
                    Text("Connected Clients: ${presence?.clientsOnline ?: 0}")
                    Text("Root HAL Daemon: $rootState (forwarding=$forwardingActive)")
                    Text("SMS Relay: ${if (smsReady) "Ready (Receive + Send)" else "Grant RECEIVE_SMS / SEND_SMS"}")
                    Text(
                        text = activeCall?.let {
                            "Active Call: ${it.direction} / ${it.telecomState} / ICE=${it.iceState}"
                        } ?: "Active Call: Idle",
                    )
                    Text("E2EE Key FP: ${config.e2eeFingerprint().ifBlank { "not generated" }}")
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { GatewayForegroundService.start(context) },
                            enabled = config.isConfigured,
                        ) {
                            Text(if (serviceRunning) "Restart Service" else "Start Gateway")
                        }
                        OutlinedButton(
                            onClick = { GatewayForegroundService.stop(context) },
                            enabled = serviceRunning,
                        ) {
                            Text("Stop")
                        }
                    }
                }
            }

            // 2. Galaxy A51 Readiness Checklist
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Galaxy A51 Setup", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Keep VoWiFi OFF on the active SIM so calls stay on Exynos Modem CP.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                                    dialerRoleLauncher.launch(roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER))
                                }
                            },
                            enabled = !isDefaultDialer,
                        ) {
                            Text(if (isDefaultDialer) "Default Dialer OK" else "Set Default Dialer")
                        }
                        Button(
                            onClick = { permsLauncher.launch(requiredPerms.toTypedArray()) },
                            enabled = !allPermsGranted,
                        ) {
                            Text(if (allPermsGranted) "Permissions OK" else "Grant Perms")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}"),
                                )
                                context.startActivity(intent)
                                refreshTick++
                            },
                            enabled = !isBatteryExempt,
                        ) {
                            Text(if (isBatteryExempt) "Battery Unrestr. OK" else "Disable Doze")
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val ok = app.rootAudio.ping()
                                    statusBanner = if (ok) "Root AudioParamDaemon PONG OK" else "Root su helper unavailable"
                                }
                            },
                        ) {
                            Text("Test Root su")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Force TURN Relay-Only")
                        Switch(
                            checked = config.relayOnly,
                            onCheckedChange = { checked ->
                                app.configStore.update { it.copy(relayOnly = checked) }
                            },
                        )
                    }
                    var uplinkGainSlider by remember(config.uplinkGain) { mutableStateOf(config.uplinkGain) }
                    val gainPct = (uplinkGainSlider * 100f).roundToInt()
                    val gainDb = (20.0 * log10(uplinkGainSlider.toDouble())).roundToInt()
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text("Uplink TX Gain (Modem): $gainPct% (${gainDb} dB)")
                        Text(
                            "Attenuates remote client mic before ABOX Modem TX to prevent clipping (default 25%).",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Slider(
                            value = uplinkGainSlider,
                            onValueChange = { uplinkGainSlider = it },
                            onValueChangeFinished = { app.bridge.setUplinkGain(uplinkGainSlider) },
                            valueRange = GatewayConfig.MIN_UPLINK_GAIN..GatewayConfig.MAX_UPLINK_GAIN,
                            steps = 18,
                        )
                    }
                }
            }

            // 3. Pair Gateway to VPS
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Pair Gateway to VPS", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = wsUrlInput,
                        onValueChange = { wsUrlInput = it },
                        label = { Text("VPS WebSocket URL (wss://.../ws)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = gatewayPairCode,
                        onValueChange = { gatewayPairCode = it },
                        label = { Text("One-Time Gateway Pair Code") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                scope.launch {
                                    runCatching {
                                        val res = app.apiClient.redeemPair(
                                            serverUrl = wsUrlInput,
                                            pairCode = gatewayPairCode.trim(),
                                            label = "Galaxy A51",
                                        )
                                        val key = app.configStore.ensureE2eeKey()
                                        app.configStore.update {
                                            it.copy(
                                                wsUrl = res.wsUrl ?: wsUrlInput.trim(),
                                                deviceId = res.deviceId.orEmpty(),
                                                bearerToken = res.token.orEmpty(),
                                                e2eeKeyB64 = key,
                                            )
                                        }
                                        gatewayPairCode = ""
                                        GatewayForegroundService.start(context)
                                    }.onSuccess {
                                        statusBanner = "Gateway paired and service started"
                                    }.onFailure { err ->
                                        statusBanner = "Pairing failed: ${err.message}"
                                    }
                                }
                            },
                            enabled = wsUrlInput.isNotBlank() && gatewayPairCode.isNotBlank(),
                        ) {
                            Text("Redeem & Pair")
                        }
                        OutlinedButton(
                            onClick = {
                                app.configStore.rotateE2eeKey()
                                statusBanner = "Rotated E2EE key — re-scan QR on 14T Pro"
                            },
                        ) {
                            Text("Rotate E2EE Key")
                        }
                    }
                }
            }

            // 4. Pair Xiaomi 14T Pro Client via QR (transfers E2EE key out-of-band)
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Pair Client (Xiaomi 14T Pro)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Paste a client pairCode from VPS to render a QR carrying the E2EE key directly to 14T Pro.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = clientPairCode,
                        onValueChange = { clientPairCode = it },
                        label = { Text("One-Time Client Pair Code") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val qrBitmap = remember(config.wsUrl, config.e2eeKeyB64, config.deviceId, clientPairCode) {
                        if (config.wsUrl.isNotBlank() && config.e2eeKeyB64.isNotBlank() && clientPairCode.trim().length >= 16) {
                            val qrPayload = PairingQrPayload(
                                wsUrl = config.wsUrl,
                                pairCode = clientPairCode.trim(),
                                e2eeKey = config.e2eeKeyB64,
                                gatewayDeviceId = config.deviceId.ifBlank { null },
                            )
                            val json = ProtocolJson.encodeToString(PairingQrPayload.serializer(), qrPayload)
                            QrCodeGenerator.generate(json, sizePx = 512)
                        } else {
                            null
                        }
                    }
                    if (qrBitmap != null) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "Client Pairing QR",
                            modifier = Modifier
                                .size(240.dp)
                                .align(Alignment.CenterHorizontally),
                        )
                    }
                }
            }

            // 5. Diagnostics Log
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("Diagnostics (Sanitized)", style = MaterialTheme.typography.titleMedium)
                    val text = if (diagnostics.isEmpty()) "(no events yet)" else diagnostics.takeLast(25).joinToString("\n")
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
        }
    }
}
