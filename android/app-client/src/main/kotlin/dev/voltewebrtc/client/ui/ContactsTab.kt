package dev.voltewebrtc.client.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.voltewebrtc.client.ClientApp
import dev.voltewebrtc.client.data.LocalContact
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun ContactsTab(
    app: ClientApp,
    onDialNumber: (String) -> Unit,
    onMessageNumber: (String) -> Unit,
) {
    var permTick by remember { mutableIntStateOf(0) }
    var refreshTick by remember { mutableIntStateOf(0) }
    val hasPerm = remember(permTick) { app.contactResolver.hasPermission() }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        permTick++
        refreshTick++
    }

    var query by remember { mutableStateOf("") }
    var contacts by remember { mutableStateOf<List<LocalContact>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var pickerTarget by remember { mutableStateOf<Pair<LocalContact, Boolean>?>(null) } // Boolean: true=call, false=sms

    LaunchedEffect(hasPerm, refreshTick) {
        if (!hasPerm) {
            contacts = emptyList()
            return@LaunchedEffect
        }
        loading = true
        contacts = withContext(Dispatchers.IO) {
            app.contactResolver.loadAllContacts(forceRefresh = refreshTick > 0)
        }
        loading = false
    }

    val filtered = remember(contacts, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            contacts
        } else {
            app.contactResolver.searchContacts(q, limit = 200)
        }
    }

    pickerTarget?.let { (contact, isCall) ->
        AlertDialog(
            onDismissRequest = { pickerTarget = null },
            title = { Text(if (isCall) "Call ${contact.displayName}" else "SMS ${contact.displayName}") },
            text = {
                Column {
                    contact.numbers.forEach { num ->
                        ListItem(
                            modifier = Modifier.clickable {
                                pickerTarget = null
                                if (isCall) onDialNumber(num) else onMessageNumber(num)
                            },
                            headlineContent = { Text(num) },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickerTarget = null }) { Text("Cancel") }
            },
        )
    }

    if (!hasPerm) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Local Contacts", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))
            Text(
                "Grant Contacts permission to search, dial, and message your phone contacts. Contacts stay strictly on-device and are never sent to the VPS.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = { permLauncher.launch(Manifest.permission.READ_CONTACTS) }) {
                Text("Allow Local Contacts")
            }
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search ${contacts.size} contacts...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = "Search") },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear search")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { refreshTick++ }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh contacts")
            }
        }

        if (loading && contacts.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Loading contacts...", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else if (filtered.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (query.isBlank()) "No contacts with phone numbers found" else "No matching contacts",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(filtered, key = { it.id }) { contact ->
                    val initial = contact.displayName.firstOrNull()?.uppercaseChar()?.toString() ?: "#"
                    ListItem(
                        modifier = Modifier.clickable {
                            if (contact.numbers.size == 1) {
                                onDialNumber(contact.primaryNumber)
                            } else {
                                pickerTarget = contact to true
                            }
                        },
                        leadingContent = {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = initial,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        },
                        headlineContent = {
                            Text(
                                text = contact.displayName,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        supportingContent = {
                            val extra = if (contact.numbers.size > 1) " (+${contact.numbers.size - 1} more)" else ""
                            Text(
                                text = contact.primaryNumber + extra,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        if (contact.numbers.size == 1) {
                                            onDialNumber(contact.primaryNumber)
                                        } else {
                                            pickerTarget = contact to true
                                        }
                                    },
                                ) {
                                    Icon(Icons.Default.Call, contentDescription = "Call")
                                }
                                IconButton(
                                    onClick = {
                                        if (contact.numbers.size == 1) {
                                            onMessageNumber(contact.primaryNumber)
                                        } else {
                                            pickerTarget = contact to false
                                        }
                                    },
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Send SMS")
                                }
                            }
                        },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}
