package dev.voltewebrtc.client.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.voltewebrtc.client.ClientApp
import dev.voltewebrtc.client.data.ClientConfig
import dev.voltewebrtc.client.data.LocalContact
import dev.voltewebrtc.client.data.SmsStore
import dev.voltewebrtc.client.service.ClientWakeService
import dev.voltewebrtc.client.service.FcmRegistrar
import dev.voltewebrtc.core.protocol.CallDirection
import dev.voltewebrtc.core.protocol.CallHistoryEntry
import dev.voltewebrtc.core.protocol.PairingQrPayload
import dev.voltewebrtc.core.protocol.ProtocolJson
import dev.voltewebrtc.core.protocol.UssdCodeHelper
import dev.voltewebrtc.core.signaling.ConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val deepLinkSmsThread = MutableStateFlow<Pair<String, String>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleSmsIntent(intent)
        val app = ClientApp.from(this)
        setContent {
            ClientTheme {
                MainClientScreen(
                    app = app,
                    deepLinkSmsThread = deepLinkSmsThread,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSmsIntent(intent)
    }

    private fun handleSmsIntent(intent: Intent?) {
        val threadKey = intent?.getStringExtra(EXTRA_OPEN_SMS_THREAD)?.takeIf { it.isNotBlank() } ?: return
        val address = intent.getStringExtra(EXTRA_OPEN_SMS_ADDRESS).orEmpty()
        intent.removeExtra(EXTRA_OPEN_SMS_THREAD)
        intent.removeExtra(EXTRA_OPEN_SMS_ADDRESS)
        deepLinkSmsThread.value = threadKey to address
    }

    companion object {
        const val EXTRA_OPEN_SMS_THREAD = "dev.voltewebrtc.extra.OPEN_SMS_THREAD"
        const val EXTRA_OPEN_SMS_ADDRESS = "dev.voltewebrtc.extra.OPEN_SMS_ADDRESS"
    }
}

@Composable
fun ClientTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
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
private fun MainClientScreen(
    app: ClientApp,
    deepLinkSmsThread: MutableStateFlow<Pair<String, String>?>,
) {
    val context = LocalContext.current
    val config by app.configStore.config.collectAsState()
    val wsState by app.callController.connectionState.collectAsState()
    val presence by app.callController.presence.collectAsState()
    val activeCall by app.callController.activeCall.collectAsState()
    val ussdState by app.callController.ussdState.collectAsState()
    val smsMessages by app.smsStore.messages.collectAsState()
    val pendingDeepLink by deepLinkSmsThread.collectAsState()

    val unreadSmsCount = remember(smsMessages) {
        smsMessages.count { it.unread && it.direction == CallDirection.INCOMING }
    }

    var selectedTab by remember { mutableIntStateOf(0) }
    var openSmsThreadKey by remember { mutableStateOf<String?>(null) }
    var openSmsThreadAddress by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(pendingDeepLink) {
        val target = pendingDeepLink ?: return@LaunchedEffect
        openSmsThreadKey = target.first
        openSmsThreadAddress = target.second
        selectedTab = 1
        deepLinkSmsThread.value = null
    }

    LaunchedEffect(config.isPaired, config.wsBackgroundEnabled, config.wsBackgroundWifiOnly) {
        if (config.isPaired) {
            app.evaluateNetworkPolicy()
        }
    }

    ussdState?.let { ussd ->
        AlertDialog(
            onDismissRequest = {
                if (!ussd.loading) {
                    app.callController.clearUssdState()
                }
            },
            title = {
                Text(if (ussd.loading) "Running USSD…" else "USSD (${ussd.code})")
            },
            text = {
                if (ussd.loading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                        Spacer(Modifier.width(16.dp))
                        Text("Sending ${ussd.code} via Galaxy A51…")
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        SelectionContainer {
                            Text(
                                text = ussd.message.orEmpty(),
                                color = if (ussd.success == false) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }
                }
            },
            dismissButton = {
                if (!ussd.loading && !ussd.message.isNullOrBlank()) {
                    TextButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("USSD", ussd.message))
                        },
                    ) {
                        Text("Copy")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { app.callController.clearUssdState() }) {
                    Text(if (ussd.loading) "Cancel" else "OK")
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("VoLTE Bridge") },
                actions = {
                    val gwOnline = presence?.gatewayOnline == true
                    val chipText = when {
                        !config.isPaired -> "Not Paired"
                        wsState != ConnectionState.CONNECTED -> wsState.name
                        gwOnline -> "A51 Online"
                        else -> "A51 Offline"
                    }
                    AssistChip(
                        onClick = { app.callController.forceReconnect() },
                        label = { Text(chipText) },
                        modifier = Modifier.padding(end = 8.dp),
                    )
                },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Dialpad, contentDescription = "Dialer") },
                    label = { Text("Dialer") },
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = {
                        BadgedBox(
                            badge = {
                                if (unreadSmsCount > 0) {
                                    Badge { Text(unreadSmsCount.coerceAtMost(99).toString()) }
                                }
                            },
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Messages")
                        }
                    },
                    label = { Text("Messages") },
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Contacts, contentDescription = "Contacts") },
                    label = { Text("Contacts") },
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.History, contentDescription = "Recents") },
                    label = { Text("Recents") },
                )
                NavigationBarItem(
                    selected = selectedTab == 4,
                    onClick = { selectedTab = 4 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                    label = { Text("Settings") },
                )
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (activeCall != null) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .clickable {
                            context.startActivity(Intent(context, CallActivity::class.java))
                        },
                ) {
                    Text(
                        text = "Active call (${activeCall!!.phase}) — tap to return",
                        modifier = Modifier.padding(12.dp),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            when (selectedTab) {
                0 -> DialerTab(
                    app = app,
                    isReady = config.isPaired && presence?.gatewayOnline == true,
                    onDial = { number -> app.callController.placeOutgoingCall(number) },
                )
                1 -> MessagesTab(
                    app = app,
                    openThreadKey = openSmsThreadKey,
                    openThreadAddress = openSmsThreadAddress,
                    onOpenThread = { key, addr ->
                        openSmsThreadKey = key
                        openSmsThreadAddress = addr
                    },
                    onCloseThread = {
                        openSmsThreadKey = null
                        openSmsThreadAddress = null
                    },
                    onDialNumber = { number -> app.callController.placeOutgoingCall(number) },
                )
                2 -> ContactsTab(
                    app = app,
                    onDialNumber = { number -> app.callController.placeOutgoingCall(number) },
                    onMessageNumber = { number ->
                        openSmsThreadKey = SmsStore.normalizeThreadKey(number)
                        openSmsThreadAddress = number
                        selectedTab = 1
                    },
                )
                3 -> HistoryTab(
                    app = app,
                    onDialNumber = { number -> app.callController.placeOutgoingCall(number) },
                    onMessageNumber = { number ->
                        openSmsThreadKey = SmsStore.normalizeThreadKey(number)
                        openSmsThreadAddress = number
                        selectedTab = 1
                    },
                )
                else -> SettingsTab(app = app)
            }
        }
    }
}

@Composable
private fun DialerTab(
    app: ClientApp,
    isReady: Boolean,
    onDial: (String) -> Unit,
) {
    var number by remember { mutableStateOf("") }
    var matchingContacts by remember { mutableStateOf<List<LocalContact>>(emptyList()) }
    val isUssd = remember(number) { UssdCodeHelper.isUssdCode(number) }

    LaunchedEffect(number) {
        matchingContacts = if (
            number.length >= 2 &&
            !number.startsWith("*") &&
            !number.startsWith("#") &&
            app.contactResolver.hasPermission()
        ) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                app.contactResolver.searchContacts(number, limit = 4)
            }
        } else {
            emptyList()
        }
    }

    // Keep the entered number row, keypad, and Call FAB pinned to the bottom with fixed heights
    // so live contact suggestions in the top weight(1f) region never shift the numpad.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (matchingContacts.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.Bottom),
                ) {
                    items(matchingContacts, key = { it.id }) { contact ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onDial(contact.primaryNumber) },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        contact.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        contact.primaryNumber,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Icon(Icons.Default.Call, contentDescription = "Call contact")
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.size(48.dp))
            val numberStyle = when {
                number.length <= 12 -> MaterialTheme.typography.headlineLarge
                number.length <= 16 -> MaterialTheme.typography.headlineMedium
                else -> MaterialTheme.typography.headlineSmall
            }
            Text(
                text = number.ifEmpty { "Enter number" },
                style = numberStyle,
                color = if (number.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (number.isNotEmpty()) {
                    IconButton(onClick = { number = number.dropLast(1) }) {
                        Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Backspace")
                    }
                }
            }
        }

        Box(
            modifier = Modifier.height(20.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (isUssd) {
                Text(
                    text = "USSD code — tap Call to query carrier",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        DtmfKeypadGrid(onDigitPress = { ch ->
            if (number.length < 24) number += ch
        })

        Spacer(Modifier.height(16.dp))

        FloatingActionButton(
            onClick = {
                if (number.isNotBlank()) {
                    val toDial = number
                    if (isUssd || isReady) {
                        number = ""
                    }
                    onDial(toDial)
                }
            },
            shape = CircleShape,
            containerColor = if (isReady && number.isNotBlank()) Color(0xFF2E7D32) else MaterialTheme.colorScheme.surfaceVariant,
            contentColor = if (isReady && number.isNotBlank()) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(68.dp),
        ) {
            Icon(Icons.Default.Call, contentDescription = if (isUssd) "Run USSD" else "Call", modifier = Modifier.size(30.dp))
        }
    }
}

@Composable
private fun HistoryTab(
    app: ClientApp,
    onDialNumber: (String) -> Unit,
    onMessageNumber: (String) -> Unit,
) {
    val context = LocalContext.current
    val entries by app.historyStore.entries.collectAsState()
    val playback by app.recordingManager.playback.collectAsState()
    val fmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Recent Calls (${entries.size})", style = MaterialTheme.typography.titleMedium)
            if (entries.isNotEmpty()) {
                TextButton(onClick = { app.historyStore.clear() }) {
                    Text("Clear")
                }
            }
        }
        if (entries.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("No calls yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(entries, key = { it.callId }) { item: CallHistoryEntry ->
                    val displayName = remember(item.remoteNumber) {
                        app.contactResolver.resolveDisplayName(item.remoteNumber)
                    }
                    val recPath = item.recordingPath?.takeIf { app.recordingManager.exists(it) }
                    val isThisPlaying = recPath != null && playback.activePath == recPath && playback.isPlaying
                    val isThisActive = recPath != null && playback.activePath == recPath
                    val icon = when {
                        item.outcome == "missed" -> Icons.AutoMirrored.Filled.CallMissed
                        item.direction == CallDirection.OUTGOING -> Icons.AutoMirrored.Filled.CallMade
                        else -> Icons.AutoMirrored.Filled.CallReceived
                    }
                    val iconTint = if (item.outcome == "missed") Color(0xFFD32F2F) else MaterialTheme.colorScheme.primary
                    Column {
                        ListItem(
                            modifier = Modifier.clickable(enabled = !item.remoteNumber.isNullOrBlank()) {
                                item.remoteNumber?.let(onDialNumber)
                            },
                            leadingContent = { Icon(icon, contentDescription = item.outcome, tint = iconTint) },
                            headlineContent = { Text(displayName ?: item.remoteNumber ?: "Unknown") },
                            supportingContent = {
                                val dur = if (item.durationMs > 0) " • ${item.durationMs / 1000}s" else ""
                                val recTag = if (recPath != null) " • Recorded" else ""
                                Text("${fmt.format(Date(item.startedAtMs))} • ${item.outcome}$dur$recTag")
                            },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (recPath != null) {
                                        IconButton(onClick = { app.recordingManager.togglePlay(recPath) }) {
                                            Icon(
                                                if (isThisPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                                contentDescription = if (isThisPlaying) "Pause recording" else "Play recording",
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                app.recordingManager.buildShareIntent(recPath)?.let { share ->
                                                    context.startActivity(Intent.createChooser(share, "Share Call Recording"))
                                                }
                                            },
                                        ) {
                                            Icon(Icons.Default.Share, contentDescription = "Share recording")
                                        }
                                        IconButton(
                                            onClick = { app.callController.deleteRecordingForCall(item.callId, recPath) },
                                        ) {
                                            Icon(Icons.Default.Delete, contentDescription = "Delete recording")
                                        }
                                    }
                                    if (!item.remoteNumber.isNullOrBlank()) {
                                        IconButton(onClick = { onMessageNumber(item.remoteNumber!!) }) {
                                            Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Send SMS")
                                        }
                                    }
                                }
                            },
                        )
                        if (isThisActive && playback.durationMs > 0) {
                            val progress = (playback.positionMs.toFloat() / playback.durationMs.toFloat()).coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp),
                            )
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(app: ClientApp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val config by app.configStore.config.collectAsState()
    val wsState by app.callController.connectionState.collectAsState()
    val fcmStatus by FcmRegistrar.status.collectAsState()
    val diagnostics by app.callController.diagnostics.collectAsState()

    var showPairDialog by remember { mutableStateOf(false) }
    var banner by remember { mutableStateOf("") }
    var permRefresh by remember { mutableIntStateOf(0) }

    val corePerms = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    val hasCorePerms = remember(permRefresh) {
        corePerms.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    }
    val hasContactsPerm = remember(permRefresh) { app.contactResolver.hasPermission() }

    val corePermsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { permRefresh++ }

    val contactsPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { permRefresh++ }

    val googleServicesPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val raw = runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
                if (raw.isNullOrBlank()) {
                    banner = "Could not read selected file"
                } else {
                    val res = FcmRegistrar.importGoogleServicesJson(context, app.configStore, raw)
                    banner = res.fold(
                        onSuccess = { proj -> "Imported Firebase project: $proj" },
                        onFailure = { err -> "Import failed: ${err.message}" },
                    )
                }
            }
        }
    }

    if (showPairDialog) {
        PairGatewayDialog(
            onDismiss = { showPairDialog = false },
            onPayloadCaptured = { raw ->
                showPairDialog = false
                scope.launch {
                    runCatching {
                        val qr = ProtocolJson.decodeFromString(PairingQrPayload.serializer(), raw.trim())
                        val res = app.apiClient.redeemPair(
                            serverUrl = qr.wsUrl,
                            pairCode = qr.pairCode,
                            label = "Xiaomi 14T Pro",
                        )
                        app.configStore.update {
                            it.copy(
                                wsUrl = res.wsUrl ?: qr.wsUrl,
                                deviceId = res.deviceId.orEmpty(),
                                bearerToken = res.token.orEmpty(),
                                e2eeKeyB64 = qr.e2eeKey,
                                gatewayDeviceId = qr.gatewayDeviceId.orEmpty(),
                            )
                        }
                        app.evaluateNetworkPolicy()
                        app.callController.ensureSignalingStarted()
                        if (FcmRegistrar.ensureInitialized(context, app.configStore)) {
                            FcmRegistrar.syncRegistration(context, app.configStore, app.apiClient)
                        }
                    }.onSuccess {
                        banner = "Paired with Galaxy A51 and connected!"
                    }.onFailure { err ->
                        banner = "Pairing failed: ${err.message}"
                    }
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (banner.isNotBlank()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(banner, modifier = Modifier.padding(12.dp))
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Pairing & Security", style = MaterialTheme.typography.titleMedium)
                Text("VPS Connection: $wsState")
                Text("Device ID: ${config.deviceId.ifBlank { "not paired" }}")
                Text("E2EE Key FP: ${config.e2eeFingerprint().ifBlank { "none" }}")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { showPairDialog = true }) {
                        Text(if (config.isPaired) "Re-Pair via QR" else "Scan Pairing QR")
                    }
                    if (config.isPaired) {
                        OutlinedButton(
                            onClick = {
                                ClientWakeService.stop(context)
                                app.configStore.clearPairing()
                                banner = "Cleared local pairing credentials"
                            },
                        ) {
                            Text("Unpair")
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Hybrid Wake & Media", style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Keep WS Connected in Background")
                    Switch(
                        checked = config.wsBackgroundEnabled,
                        onCheckedChange = { enabled ->
                            app.configStore.update { it.copy(wsBackgroundEnabled = enabled) }
                            if (enabled && config.isPaired) {
                                app.evaluateNetworkPolicy()
                            } else if (!enabled) {
                                ClientWakeService.stop(context)
                                app.callController.onBackgroundPolicyChanged()
                            }
                        },
                    )
                }
                if (config.wsBackgroundEnabled) {
                    val onWifi = remember(wsState, config.wsBackgroundWifiOnly) {
                        ClientWakeService.isWifiActive(context)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Wi-Fi Only Background WS")
                            Text(
                                "Pause background WS on 4G/5G to save battery (uses FCM wake on cellular). Current: ${if (onWifi) "Wi-Fi" else "Cellular / Other"}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(
                            checked = config.wsBackgroundWifiOnly,
                            onCheckedChange = { wifiOnly ->
                                app.configStore.update { it.copy(wsBackgroundWifiOnly = wifiOnly) }
                                app.evaluateNetworkPolicy()
                            },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Force TURN Relay-Only")
                    Switch(
                        checked = config.relayOnly,
                        onCheckedChange = { checked ->
                            app.configStore.update { it.copy(relayOnly = checked) }
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Media Audio Channel (HQ)")
                        Text(
                            "Full-quality speaker / Bluetooth A2DP via media volume. Uses phone mic, no earpiece. Applies to next call.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        checked = config.mediaAudioMode,
                        onCheckedChange = { checked ->
                            app.configStore.update { it.copy(mediaAudioMode = checked) }
                        },
                    )
                }
                var uplinkGainSlider by remember(config.uplinkGain) { mutableStateOf(config.uplinkGain) }
                val gainPct = (uplinkGainSlider * 100f).roundToInt()
                val gainDb = (20.0 * log10(uplinkGainSlider.toDouble())).roundToInt()
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text("Mic Uplink Gain (A51 Modem TX): $gainPct% (${gainDb} dB)")
                    Text(
                        "Controls your voice loudness fed into Galaxy A51's cellular modem. Default 25% (-12 dB) avoids clipping; adjusts live mid-call.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Slider(
                        value = uplinkGainSlider,
                        onValueChange = { uplinkGainSlider = it },
                        onValueChangeFinished = { app.callController.setUplinkGain(uplinkGainSlider) },
                        valueRange = ClientConfig.MIN_UPLINK_GAIN..ClientConfig.MAX_UPLINK_GAIN,
                        steps = 18,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-Record Calls")
                        Text(
                            "Automatically record both sides locally (16 kHz M4A, ~0.24 MB/min) when a call connects. Play or share from Recents.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        checked = config.autoRecordCalls,
                        onCheckedChange = { checked ->
                            app.configStore.update { it.copy(autoRecordCalls = checked) }
                        },
                    )
                }
                val historyEntries by app.historyStore.entries.collectAsState()
                val recCount = remember(historyEntries) { app.recordingManager.listFiles().size }
                val recSizeMb = remember(historyEntries) { app.recordingManager.totalSizeBytes() / (1024.0 * 1024.0) }
                if (recCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Saved Recordings: $recCount (%.1f MB)".format(recSizeMb),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(
                            onClick = {
                                app.callController.deleteAllRecordings()
                                banner = "Deleted all local call recordings"
                            },
                        ) {
                            Text("Delete All")
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("FCM High-Priority Wake")
                    Switch(
                        checked = config.fcmEnabled,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                if (enabled) {
                                    val res = FcmRegistrar.syncRegistration(context, app.configStore, app.apiClient)
                                    banner = res.fold(
                                        onSuccess = { "FCM wake registered with VPS" },
                                        onFailure = { "FCM enable failed: ${it.message}" },
                                    )
                                } else {
                                    FcmRegistrar.unregister(app.configStore, app.apiClient)
                                    banner = "FCM wake disabled"
                                }
                            }
                        },
                    )
                }
                Text("FCM Status: $fcmStatus", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { googleServicesPicker.launch(arrayOf("application/json", "*/*")) }) {
                    Text("Import google-services.json")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Permissions & Local Privacy", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { corePermsLauncher.launch(corePerms.toTypedArray()) },
                        enabled = !hasCorePerms,
                    ) {
                        Text(if (hasCorePerms) "Audio/BT/Notif OK" else "Grant Core Perms")
                    }
                    OutlinedButton(
                        onClick = { contactsPermLauncher.launch(Manifest.permission.READ_CONTACTS) },
                        enabled = !hasContactsPerm,
                    ) {
                        Text(if (hasContactsPerm) "Contacts OK (Local)" else "Optional Contacts")
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                        Uri.parse("package:${context.packageName}"),
                                    ),
                                )
                            }
                        },
                    ) {
                        Text("Allow Lock-Screen Full-Screen Calls")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Diagnostics (Sanitized)", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = if (diagnostics.isEmpty()) "(no events yet)" else diagnostics.takeLast(25).joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
            }
        }
    }
}
