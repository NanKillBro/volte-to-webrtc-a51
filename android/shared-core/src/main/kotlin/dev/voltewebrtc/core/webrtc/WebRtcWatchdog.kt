package dev.voltewebrtc.core.webrtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class IceHealthState {
    NEW,
    CHECKING,
    CONNECTED,
    DISCONNECTED,
    FAILED,
    CLOSED,
}

/**
 * Guards against zombie cellular calls when WebRTC media drops mid-call:
 * requests an ICE restart after [iceRestartDelayMs] (immediately on FAILED)
 * and invokes [onDisconnectTimeout] if ICE does not recover within [disconnectTimeoutMs].
 */
class WebRtcWatchdog(
    private val scope: CoroutineScope,
    private val iceRestartDelayMs: Long = DEFAULT_ICE_RESTART_DELAY_MS,
    private val disconnectTimeoutMs: Long = DEFAULT_DISCONNECT_TIMEOUT_MS,
    private val onRequestIceRestart: () -> Unit,
    private val onDisconnectTimeout: () -> Unit,
) {
    private val lock = Any()
    private var restartJob: Job? = null
    private var hangupJob: Job? = null
    private var restartRequested = false
    private var timedOut = false
    private var closed = false
    private var everConnected = false

    fun onStateChanged(state: IceHealthState) {
        var triggerImmediateRestart = false
        synchronized(lock) {
            if (closed || timedOut) return
            when (state) {
                IceHealthState.CONNECTED -> {
                    everConnected = true
                    restartRequested = false
                    cancelTimersLocked()
                }
                IceHealthState.DISCONNECTED -> {
                    startDisconnectCountdownLocked(immediateRestart = false)
                }
                IceHealthState.FAILED -> {
                    triggerImmediateRestart = !restartRequested
                    startDisconnectCountdownLocked(immediateRestart = true)
                }
                IceHealthState.CLOSED -> {
                    closed = true
                    cancelTimersLocked()
                }
                IceHealthState.NEW, IceHealthState.CHECKING -> Unit
            }
        }
        if (triggerImmediateRestart) {
            onRequestIceRestart()
        }
    }

    fun isEverConnected(): Boolean = synchronized(lock) { everConnected }

    fun stop() {
        synchronized(lock) {
            closed = true
            cancelTimersLocked()
        }
    }

    private fun startDisconnectCountdownLocked(immediateRestart: Boolean) {
        if (immediateRestart) {
            restartJob?.cancel()
            restartJob = null
            restartRequested = true
        } else if (!restartRequested && restartJob == null) {
            restartJob = scope.launch {
                delay(iceRestartDelayMs)
                val shouldTrigger = synchronized(lock) {
                    if (closed || timedOut || restartRequested) {
                        false
                    } else {
                        restartRequested = true
                        true
                    }
                }
                if (shouldTrigger) {
                    onRequestIceRestart()
                }
            }
        }

        if (hangupJob == null) {
            hangupJob = scope.launch {
                delay(disconnectTimeoutMs)
                val shouldHangup = synchronized(lock) {
                    if (closed || timedOut) {
                        false
                    } else {
                        timedOut = true
                        restartJob?.cancel()
                        restartJob = null
                        true
                    }
                }
                if (shouldHangup) {
                    onDisconnectTimeout()
                }
            }
        }
    }

    private fun cancelTimersLocked() {
        restartJob?.cancel()
        restartJob = null
        hangupJob?.cancel()
        hangupJob = null
    }

    companion object {
        const val DEFAULT_ICE_RESTART_DELAY_MS = 2_000L
        const val DEFAULT_DISCONNECT_TIMEOUT_MS = 15_000L
    }
}
