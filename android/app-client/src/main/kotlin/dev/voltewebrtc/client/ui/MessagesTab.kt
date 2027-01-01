package dev.voltewebrtc.client.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.voltewebrtc.client.ClientApp
import dev.voltewebrtc.client.data.LocalContact
import dev.voltewebrtc.client.data.SmsMessageRecord
import dev.voltewebrtc.client.data.SmsStore
import dev.voltewebrtc.client.data.SmsThreadSummary
import dev.voltewebrtc.client.sms.OtpExtractor
import dev.voltewebrtc.core.protocol.CallDirection
import dev.voltewebrtc.core.protocol.SmsDeliveryStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MessagesTab(
    app: ClientApp,
    openThreadKey: String?,
    openThreadAddress: String?,
    onOpenThread: (threadKey: String, address: String) -> Unit,
    onCloseThread: () -> Unit,
    onDialNumber: (String) -> Unit,
) {
    val messages by app.smsStore.messages.collectAsState()
    val threads = remember(messages) { SmsStore.buildThreads(messages) }
    var showComposeDialog by remember { mutableStateOf(false) }

    if (showComposeDialog) {
        NewSmsDialog(
            app = app,
            onDismiss = { showComposeDialog = false },
            onSend = { recipient, body ->
                showComposeDialog = false
                val clean = recipient.trim()
                if (clean.isNotBlank()) {
                    val key = SmsStore.normalizeThreadKey(clean)
                    if (body.isNotBlank()) {
                        app.callController.sendSms(recipient = clean, body = body.trim())
                    }
                    onOpenThread(key, clean)
                }
            },
        )
    }

    if (openThreadKey != null) {
        val threadSummary = threads.firstOrNull { it.threadKey == openThreadKey }
        val resolvedAddress = openThreadAddress?.takeIf { it.isNotBlank() }
            ?: threadSummary?.address
            ?: openThreadKey
        val threadMessages = remember(messages, openThreadKey) {
            messages.filter { it.threadKey == openThreadKey }
        }
        SmsThreadScreen(
            app = app,
            threadKey = openThreadKey,
            address = resolvedAddress,
            subId = threadSummary?.lastSubId ?: -1,
            messages = threadMessages,
            onBack = onCloseThread,
            onDial = { onDialNumber(resolvedAddress) },
            onDeleteThread = {
                app.smsStore.deleteThread(openThreadKey)
                app.smsNotifications.cancelThreadNotification(openThreadKey)
                onCloseThread()
            },
        )
    } else {
        SmsThreadListScreen(
            app = app,
            threads = threads,
            onSelectThread = { onOpenThread(it.threadKey, it.address) },
            onNewMessage = { showComposeDialog = true },
        )
    }
}

@Composable
private fun SmsThreadListScreen(
    app: ClientApp,
    threads: List<SmsThreadSummary>,
    onSelectThread: (SmsThreadSummary) -> Unit,
    onNewMessage: () -> Unit,
) {
    val fmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
    val syncState by app.callController.smsSyncState.collectAsState()

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("SMS Messages (${threads.size})", style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (syncState.syncing) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(20.dp)
                                .padding(end = 4.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        IconButton(onClick = { app.callController.requestSmsHistorySync() }) {
                            Icon(Icons.Default.Sync, contentDescription = "Sync SMS history from A51")
                        }
                    }
                    if (threads.isNotEmpty()) {
                        TextButton(onClick = { app.smsStore.clearAll() }) {
                            Text("Clear")
                        }
                    }
                }
            }

            if (syncState.statusText.isNotBlank()) {
                Text(
                    text = syncState.statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
            }

            if (threads.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("No SMS messages yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Incoming SMS on Galaxy A51 will appear here E2EE.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = { app.callController.requestSmsHistorySync() },
                        enabled = !syncState.syncing,
                    ) {
                        Text(if (syncState.syncing) "Syncing..." else "Sync SMS History from A51")
                    }
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(threads, key = { it.threadKey }) { thread ->
                        val displayName = remember(thread.address) {
                            app.contactResolver.resolveDisplayName(thread.address) ?: thread.address
                        }
                        ListItem(
                            modifier = Modifier.clickable { onSelectThread(thread) },
                            headlineContent = {
                                Text(
                                    text = displayName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            supportingContent = {
                                Text(
                                    text = thread.latestBody,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingContent = {
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = fmt.format(Date(thread.latestTimestampMs)),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                    if (thread.unreadCount > 0) {
                                        Spacer(Modifier.height(4.dp))
                                        Badge { Text(thread.unreadCount.toString()) }
                                    }
                                }
                            },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = onNewMessage,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
        ) {
            Icon(Icons.Default.Add, contentDescription = "New SMS")
        }
    }
}

@Composable
private fun SmsThreadScreen(
    app: ClientApp,
    threadKey: String,
    address: String,
    subId: Int,
    messages: List<SmsMessageRecord>,
    onBack: () -> Unit,
    onDial: () -> Unit,
    onDeleteThread: () -> Unit,
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val displayName = remember(address) { app.contactResolver.resolveDisplayName(address) }
    val fmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
    var draft by remember { mutableStateOf("") }

    DisposableEffect(threadKey) {
        app.callController.activeSmsThreadKey = threadKey
        app.smsStore.markThreadRead(threadKey)
        app.smsNotifications.cancelThreadNotification(threadKey)
        onDispose {
            if (app.callController.activeSmsThreadKey == threadKey) {
                app.callController.activeSmsThreadKey = null
            }
        }
    }

    LaunchedEffect(messages.size) {
        app.smsStore.markThreadRead(threadKey)
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Thread Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayName ?: address,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!displayName.isNullOrBlank()) {
                    Text(
                        text = address,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val canDial = address.any { it.isDigit() }
            if (canDial) {
                IconButton(onClick = onDial) {
                    Icon(Icons.Default.Call, contentDescription = "Call")
                }
            }
            IconButton(onClick = onDeleteThread) {
                Icon(Icons.Default.Delete, contentDescription = "Delete Thread")
            }
        }
        HorizontalDivider()

        // Message List
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(messages, key = { it.smsId }) { msg ->
                val isOutgoing = msg.direction == CallDirection.OUTGOING
                val otp = remember(msg.smsId, msg.body) {
                    if (!isOutgoing) OtpExtractor.extract(msg.body) else null
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = if (isOutgoing) Alignment.End else Alignment.Start,
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isOutgoing) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        modifier = Modifier.widthIn(max = 300.dp),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(
                                text = msg.body,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isOutgoing) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            Spacer(Modifier.height(4.dp))
                            val meta = buildString {
                                append(fmt.format(Date(msg.timestampMs)))
                                if (isOutgoing) {
                                    append(" · ")
                                    append(
                                        when (msg.status) {
                                            SmsDeliveryStatus.SENDING -> "Sending..."
                                            SmsDeliveryStatus.SENT -> "Sent"
                                            SmsDeliveryStatus.DELIVERED -> "Delivered"
                                            SmsDeliveryStatus.FAILED -> "Failed"
                                            else -> msg.status
                                        },
                                    )
                                }
                            }
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (msg.status == SmsDeliveryStatus.FAILED) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            if (msg.status == SmsDeliveryStatus.FAILED && !msg.errorMessage.isNullOrBlank()) {
                                Text(
                                    text = msg.errorMessage,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }

                    if (!otp.isNullOrBlank()) {
                        AssistChip(
                            onClick = {
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("OTP Code", otp))
                                Toast.makeText(context, "Copied OTP: $otp", Toast.LENGTH_SHORT).show()
                            },
                            label = { Text("Copy $otp") },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.ContentCopy,
                                    contentDescription = "Copy OTP",
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                        )
                    }

                    if (isOutgoing && msg.status == SmsDeliveryStatus.FAILED) {
                        TextButton(
                            onClick = {
                                app.callController.sendSms(
                                    recipient = msg.address,
                                    body = msg.body,
                                    subId = msg.subId,
                                    retrySmsId = msg.smsId,
                                )
                            },
                        ) {
                            Text("Retry")
                        }
                    }
                }
            }
        }

        // Composer Bar
        HorizontalDivider()
        val segmentHint = remember(draft) { formatSmsSegmentHint(draft) }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            if (draft.isNotEmpty()) {
                Text(
                    text = segmentHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text("SMS via Galaxy A51...") },
                    maxLines = 4,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        val text = draft.trim()
                        if (text.isNotEmpty()) {
                            app.callController.sendSms(recipient = address, body = text, subId = subId)
                            draft = ""
                        }
                    },
                    enabled = draft.isNotBlank(),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send SMS")
                }
            }
        }
    }
}

@Composable
private fun NewSmsDialog(
    app: ClientApp,
    onDismiss: () -> Unit,
    onSend: (recipient: String, body: String) -> Unit,
) {
    var recipient by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var suggestions by remember { mutableStateOf<List<LocalContact>>(emptyList()) }

    LaunchedEffect(recipient) {
        val q = recipient.trim()
        suggestions = if (q.isNotEmpty() && app.contactResolver.hasPermission()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                app.contactResolver.searchContacts(q, limit = 4)
            }
        } else {
            emptyList()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New SMS") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = recipient,
                    onValueChange = { recipient = it },
                    label = { Text("Name or phone number") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (suggestions.isNotEmpty()) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        suggestions.forEach { contact ->
                            ListItem(
                                modifier = Modifier.clickable {
                                    recipient = contact.primaryNumber
                                    suggestions = emptyList()
                                },
                                headlineContent = {
                                    Text(contact.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                                supportingContent = {
                                    Text(contact.primaryNumber, style = MaterialTheme.typography.bodySmall)
                                },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text("Message (optional)") },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSend(recipient, body) },
                enabled = recipient.isNotBlank(),
            ) {
                Text(if (body.isBlank()) "Open" else "Send")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

private fun formatSmsSegmentHint(text: String): String {
    val isUnicode = text.any { it.code > 0x7F }
    val singleLimit = if (isUnicode) 70 else 160
    val multiLimit = if (isUnicode) 67 else 153
    val parts = if (text.length <= singleLimit) {
        1
    } else {
        (text.length + multiLimit - 1) / multiLimit
    }
    val charset = if (isUnicode) "Unicode" else "GSM"
    return "${text.length} chars · $charset · $parts part(s)"
}
