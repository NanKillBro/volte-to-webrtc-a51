package dev.voltewebrtc.core.crypto

import dev.voltewebrtc.core.protocol.SignalEvents
import kotlin.math.abs

/**
 * Rejects replayed or expired E2EE envelopes using timestamp bounds + bounded nonce cache.
 */
class ReplayGuard(
    private val maxLiveSkewMs: Long = DEFAULT_LIVE_SKEW_MS,
    private val maxOfflineAgeMs: Long = DEFAULT_OFFLINE_AGE_MS,
    private val maxTrackedNonces: Int = DEFAULT_MAX_NONCES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val seen = LinkedHashMap<String, Long>(128, 0.75f, false)

    fun accept(senderRole: String, event: String, nonceB64: String, tsMs: Long): Boolean {
        if (nonceB64.isBlank()) return false
        val now = clockMs()

        val isOfflineEvent = event in SignalEvents.OFFLINE_REPLAYABLE_EVENTS
        if (isOfflineEvent) {
            // Allow historical queued records up to maxOfflineAgeMs, while still capping future skew.
            if (tsMs > now + maxLiveSkewMs) return false
            if (now - tsMs > maxOfflineAgeMs) return false
        } else {
            if (abs(now - tsMs) > maxLiveSkewMs) return false
        }

        val key = "$senderRole|$nonceB64"
        val retentionMs = if (isOfflineEvent) maxOfflineAgeMs else maxLiveSkewMs * 2

        synchronized(lock) {
            pruneExpiredLocked(now)
            if (seen.containsKey(key)) {
                return false
            }
            seen[key] = now + retentionMs
            while (seen.size > maxTrackedNonces) {
                val oldestKey = seen.entries.firstOrNull()?.key ?: break
                seen.remove(oldestKey)
            }
            return true
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value <= nowMs) {
                it.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_LIVE_SKEW_MS = 5 * 60_000L
        const val DEFAULT_OFFLINE_AGE_MS = 7 * 24 * 60 * 60_000L
        const val DEFAULT_MAX_NONCES = 4096
    }
}
