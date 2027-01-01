package dev.voltewebrtc.client.data

import android.content.Context
import dev.voltewebrtc.core.protocol.CallDirection
import dev.voltewebrtc.core.protocol.ProtocolJson
import dev.voltewebrtc.core.protocol.SmsDeliveryStatus
import dev.voltewebrtc.core.protocol.SmsHistoryItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.Locale

@Serializable
data class SmsMessageRecord(
    val smsId: String,
    val threadKey: String,
    val address: String,
    val direction: String,
    val body: String,
    val timestampMs: Long,
    val status: String,
    val unread: Boolean = false,
    val errorMessage: String? = null,
    val subId: Int = -1,
)

data class SmsThreadSummary(
    val threadKey: String,
    val address: String,
    val latestBody: String,
    val latestTimestampMs: Long,
    val unreadCount: Int,
    val messageCount: Int,
    val lastSubId: Int,
)

class SmsStore(context: Context) {
    private val storeFile = File(context.applicationContext.filesDir, FILE_NAME)
    private val lock = Any()
    private val _messages = MutableStateFlow(load())
    val messages: StateFlow<List<SmsMessageRecord>> = _messages.asStateFlow()

    fun recordIncoming(
        smsId: String,
        sender: String,
        body: String,
        receivedAtMs: Long,
        subId: Int,
        markAsRead: Boolean = false,
    ): SmsMessageRecord {
        val cleanAddr = sender.trim().ifBlank { "Unknown" }
        val key = normalizeThreadKey(cleanAddr)
        val rec = SmsMessageRecord(
            smsId = smsId,
            threadKey = key,
            address = cleanAddr,
            direction = CallDirection.INCOMING,
            body = body,
            timestampMs = receivedAtMs,
            status = SmsDeliveryStatus.RECEIVED,
            unread = !markAsRead,
            subId = subId,
        )
        synchronized(lock) {
            if (_messages.value.any { it.smsId == smsId }) {
                return _messages.value.first { it.smsId == smsId }
            }
            val updated = (_messages.value + rec)
                .sortedBy { it.timestampMs }
                .takeLast(MAX_MESSAGES)
            saveLocked(updated)
            _messages.value = updated
        }
        return rec
    }

    fun recordOutgoingPending(
        smsId: String,
        recipient: String,
        body: String,
        timestampMs: Long = System.currentTimeMillis(),
        subId: Int = -1,
    ): SmsMessageRecord {
        val cleanAddr = recipient.trim()
        val key = normalizeThreadKey(cleanAddr)
        val rec = SmsMessageRecord(
            smsId = smsId,
            threadKey = key,
            address = cleanAddr,
            direction = CallDirection.OUTGOING,
            body = body,
            timestampMs = timestampMs,
            status = SmsDeliveryStatus.SENDING,
            unread = false,
            subId = subId,
        )
        synchronized(lock) {
            val filtered = _messages.value.filterNot { it.smsId == smsId }
            val updated = (filtered + rec)
                .sortedBy { it.timestampMs }
                .takeLast(MAX_MESSAGES)
            saveLocked(updated)
            _messages.value = updated
        }
        return rec
    }

    fun updateStatus(smsId: String, status: String, errorMessage: String? = null) {
        synchronized(lock) {
            var changed = false
            val updated = _messages.value.map { msg ->
                if (msg.smsId == smsId) {
                    changed = true
                    // Do not downgrade DELIVERED back to SENT on out-of-order reports.
                    val nextStatus = if (msg.status == SmsDeliveryStatus.DELIVERED && status == SmsDeliveryStatus.SENT) {
                        msg.status
                    } else {
                        status
                    }
                    msg.copy(status = nextStatus, errorMessage = errorMessage)
                } else {
                    msg
                }
            }
            if (changed) {
                saveLocked(updated)
                _messages.value = updated
            }
        }
    }

    fun markThreadRead(threadKey: String) {
        synchronized(lock) {
            var changed = false
            val updated = _messages.value.map { msg ->
                if (msg.threadKey == threadKey && msg.unread) {
                    changed = true
                    msg.copy(unread = false)
                } else {
                    msg
                }
            }
            if (changed) {
                saveLocked(updated)
                _messages.value = updated
            }
        }
    }

    fun mergeSyncedMessages(items: List<SmsHistoryItem>): Int {
        if (items.isEmpty()) return 0
        var added = 0
        synchronized(lock) {
            val existing = _messages.value.toMutableList()
            for (item in items) {
                val cleanAddr = item.address.trim().ifBlank { "Unknown" }
                val key = normalizeThreadKey(cleanAddr)
                val syncSmsId = "gw_${item.gatewaySmsId}"
                val duplicate = existing.any { cur ->
                    cur.smsId == syncSmsId ||
                        (
                            cur.threadKey == key &&
                                cur.direction == item.direction &&
                                cur.body == item.body &&
                                kotlin.math.abs(cur.timestampMs - item.timestampMs) <= 15_000L
                            )
                }
                if (duplicate) continue
                existing.add(
                    SmsMessageRecord(
                        smsId = syncSmsId,
                        threadKey = key,
                        address = cleanAddr,
                        direction = item.direction,
                        body = item.body,
                        timestampMs = item.timestampMs,
                        status = if (item.direction == CallDirection.OUTGOING) {
                            SmsDeliveryStatus.SENT
                        } else {
                            SmsDeliveryStatus.RECEIVED
                        },
                        unread = false,
                        subId = item.subId,
                    ),
                )
                added++
            }
            if (added > 0) {
                val updated = existing
                    .sortedBy { it.timestampMs }
                    .takeLast(MAX_MESSAGES)
                saveLocked(updated)
                _messages.value = updated
            }
        }
        return added
    }

    fun deleteThread(threadKey: String) {
        synchronized(lock) {
            val updated = _messages.value.filterNot { it.threadKey == threadKey }
            if (updated.size != _messages.value.size) {
                saveLocked(updated)
                _messages.value = updated
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            saveLocked(emptyList())
            _messages.value = emptyList()
        }
    }

    fun unreadMessagesForThread(threadKey: String): List<SmsMessageRecord> {
        return _messages.value
            .filter { it.threadKey == threadKey && it.direction == CallDirection.INCOMING && it.unread }
            .takeLast(5)
    }

    private fun load(): List<SmsMessageRecord> {
        if (!storeFile.isFile) return emptyList()
        return runCatching {
            val raw = storeFile.readText(Charsets.UTF_8)
            ProtocolJson.decodeFromString(ListSerializer(SmsMessageRecord.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun saveLocked(list: List<SmsMessageRecord>) {
        runCatching {
            val raw = ProtocolJson.encodeToString(ListSerializer(SmsMessageRecord.serializer()), list)
            val tmp = File(storeFile.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(raw, Charsets.UTF_8)
            if (!tmp.renameTo(storeFile)) {
                storeFile.writeText(raw, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val FILE_NAME = "sms_messages.json"
        private const val MAX_MESSAGES = 2000

        /**
         * Groups equivalent phone formats (e.g. +84901234567 and 0901234567) into one thread
         * while preserving alphanumeric carrier/bank sender IDs (e.g. Vietcombank, MobiFone).
         */
        fun normalizeThreadKey(rawAddress: String): String {
            val trimmed = rawAddress.trim()
            if (trimmed.isEmpty()) return "unknown"
            if (trimmed.any { it.isLetter() }) {
                return trimmed.lowercase(Locale.US)
            }
            val cleaned = buildString {
                for (ch in trimmed) {
                    if (ch.isDigit() || (ch == '+' && isEmpty())) {
                        append(ch)
                    }
                }
            }
            if (cleaned.isEmpty()) return trimmed.lowercase(Locale.US)
            return when {
                cleaned.startsWith("+84") && cleaned.length >= 11 -> "0" + cleaned.substring(3)
                cleaned.startsWith("84") && cleaned.length >= 10 -> "0" + cleaned.substring(2)
                else -> cleaned
            }
        }

        fun buildThreads(messages: List<SmsMessageRecord>): List<SmsThreadSummary> {
            return messages
                .groupBy { it.threadKey }
                .map { (key, list) ->
                    val sorted = list.sortedBy { it.timestampMs }
                    val last = sorted.last()
                    val preferredAddr = sorted.lastOrNull { it.address.isNotBlank() }?.address ?: key
                    val lastSub = sorted.lastOrNull { it.subId > 0 }?.subId ?: -1
                    SmsThreadSummary(
                        threadKey = key,
                        address = preferredAddr,
                        latestBody = last.body,
                        latestTimestampMs = last.timestampMs,
                        unreadCount = sorted.count { it.unread && it.direction == CallDirection.INCOMING },
                        messageCount = sorted.size,
                        lastSubId = lastSub,
                    )
                }
                .sortedByDescending { it.latestTimestampMs }
        }
    }
}
