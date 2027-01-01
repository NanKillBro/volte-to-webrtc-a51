package dev.voltewebrtc.client.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.text.Normalizer
import java.util.Locale

data class LocalContact(
    val id: String,
    val displayName: String,
    val numbers: List<String>,
    val primaryNumber: String,
)

/**
 * Resolves and searches contacts strictly on-device when optional READ_CONTACTS is granted.
 * Contact data is never logged or transmitted off the Xiaomi 14T Pro.
 */
class LocalContactResolver(private val context: Context) {
    private val cacheLock = Any()
    private var cachedContacts: List<LocalContact>? = null
    private var normalizedNameMap: Map<String, String> = emptyMap()
    private var lastLoadedAtMs: Long = 0L

    fun hasPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun invalidateCache() {
        synchronized(cacheLock) {
            cachedContacts = null
            normalizedNameMap = emptyMap()
            lastLoadedAtMs = 0L
        }
    }

    fun loadAllContacts(forceRefresh: Boolean = false): List<LocalContact> {
        if (!hasPermission()) return emptyList()
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val existing = cachedContacts
            if (!forceRefresh && existing != null && now - lastLoadedAtMs < CACHE_TTL_MS) {
                return existing
            }
        }

        val grouped = LinkedHashMap<String, Pair<String, LinkedHashMap<String, String>>>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC",
            )?.use { cursor ->
                val idxId = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val idxName = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val idxNum = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val contactId = if (idxId >= 0) cursor.getString(idxId).orEmpty() else ""
                    val name = if (idxName >= 0) cursor.getString(idxName).orEmpty().trim() else ""
                    val rawNumber = if (idxNum >= 0) cursor.getString(idxNum).orEmpty().trim() else ""
                    if (contactId.isBlank() || rawNumber.isBlank()) continue
                    val normKey = SmsStore.normalizeThreadKey(rawNumber)
                    val entry = grouped.getOrPut(contactId) {
                        (name.ifBlank { rawNumber }) to LinkedHashMap()
                    }
                    entry.second.putIfAbsent(normKey, rawNumber)
                }
            }
        }

        val list = grouped.entries.mapNotNull { (id, pair) ->
            val numbers = pair.second.values.toList()
            val primary = numbers.firstOrNull() ?: return@mapNotNull null
            LocalContact(
                id = id,
                displayName = pair.first,
                numbers = numbers,
                primaryNumber = primary,
            )
        }

        val lookup = HashMap<String, String>(list.size * 2)
        for (c in list) {
            for (n in c.numbers) {
                val key = SmsStore.normalizeThreadKey(n)
                lookup.putIfAbsent(key, c.displayName)
            }
        }

        synchronized(cacheLock) {
            cachedContacts = list
            normalizedNameMap = lookup
            lastLoadedAtMs = now
        }
        return list
    }

    fun searchContacts(query: String, limit: Int = 25): List<LocalContact> {
        val contacts = loadAllContacts()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return contacts.take(limit)
        val normQuery = foldDiacritics(trimmed)
        val digitQuery = trimmed.filter { it.isDigit() }
        return contacts.asSequence()
            .filter { c ->
                val nameMatch = foldDiacritics(c.displayName).contains(normQuery)
                val numberMatch = digitQuery.isNotEmpty() && c.numbers.any { num ->
                    val normNum = SmsStore.normalizeThreadKey(num)
                    val rawDigits = num.filter { it.isDigit() }
                    normNum.contains(digitQuery) || rawDigits.contains(digitQuery)
                }
                nameMatch || numberMatch
            }
            .take(limit)
            .toList()
    }

    fun resolveDisplayName(phoneNumber: String?): String? {
        if (phoneNumber.isNullOrBlank() || !hasPermission()) return null
        val normKey = SmsStore.normalizeThreadKey(phoneNumber)
        synchronized(cacheLock) {
            if (cachedContacts != null) {
                normalizedNameMap[normKey]?.let { return it }
            }
        }
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(phoneNumber),
        )
        val projection = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME)
        return runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }

    companion object {
        private const val CACHE_TTL_MS = 120_000L

        fun foldDiacritics(input: String): String {
            val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
            val stripped = buildString(decomposed.length) {
                for (ch in decomposed) {
                    if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                        append(
                            when (ch) {
                                'đ' -> 'd'
                                'Đ' -> 'd'
                                else -> ch
                            },
                        )
                    }
                }
            }
            return stripped.lowercase(Locale.US)
        }
    }
}
