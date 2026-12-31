package dev.voltewebrtc.client.data

import android.content.Context
import dev.voltewebrtc.core.protocol.CallHistoryEntry
import dev.voltewebrtc.core.protocol.ProtocolJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer

class CallHistoryStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val _entries = MutableStateFlow(load())
    val entries: StateFlow<List<CallHistoryEntry>> = _entries.asStateFlow()

    fun record(entry: CallHistoryEntry) {
        synchronized(lock) {
            val filtered = _entries.value.filterNot { it.callId == entry.callId }
            val updated = (listOf(entry) + filtered)
                .sortedByDescending { it.startedAtMs }
                .take(MAX_ENTRIES)
            saveLocked(updated)
            _entries.value = updated
        }
    }

    fun clear() {
        synchronized(lock) {
            saveLocked(emptyList())
            _entries.value = emptyList()
        }
    }

    private fun load(): List<CallHistoryEntry> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return runCatching {
            ProtocolJson.decodeFromString(ListSerializer(CallHistoryEntry.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun saveLocked(list: List<CallHistoryEntry>) {
        val raw = ProtocolJson.encodeToString(ListSerializer(CallHistoryEntry.serializer()), list)
        prefs.edit().putString(KEY_HISTORY, raw).apply()
    }

    companion object {
        private const val PREFS_NAME = "volte_client_history"
        private const val KEY_HISTORY = "entries_json"
        private const val MAX_ENTRIES = 200
    }
}
