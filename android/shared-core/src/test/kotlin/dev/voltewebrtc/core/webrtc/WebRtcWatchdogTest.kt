package dev.voltewebrtc.core.webrtc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WebRtcWatchdogTest {
    @Test
    fun transientDisconnectRecoversWithoutRestartOrHangup() = runTest {
        var restarts = 0
        var hangups = 0
        val watchdog = WebRtcWatchdog(
            scope = this,
            iceRestartDelayMs = 2_000L,
            disconnectTimeoutMs = 15_000L,
            onRequestIceRestart = { restarts++ },
            onDisconnectTimeout = { hangups++ },
        )

        watchdog.onStateChanged(IceHealthState.CONNECTED)
        assertTrue(watchdog.isEverConnected())

        watchdog.onStateChanged(IceHealthState.DISCONNECTED)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(0, restarts)

        watchdog.onStateChanged(IceHealthState.CONNECTED)
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(0, restarts)
        assertEquals(0, hangups)
    }

    @Test
    fun persistentDisconnectTriggersIceRestartThenHangupAt15s() = runTest {
        var restarts = 0
        var hangups = 0
        val watchdog = WebRtcWatchdog(
            scope = this,
            iceRestartDelayMs = 2_000L,
            disconnectTimeoutMs = 15_000L,
            onRequestIceRestart = { restarts++ },
            onDisconnectTimeout = { hangups++ },
        )

        watchdog.onStateChanged(IceHealthState.CONNECTED)
        watchdog.onStateChanged(IceHealthState.DISCONNECTED)

        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(1, restarts)
        assertEquals(0, hangups)

        advanceTimeBy(12_999L)
        runCurrent()
        assertEquals(0, hangups)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, hangups)
    }

    @Test
    fun failedStateTriggersImmediateIceRestartAndRespectsRecovery() = runTest {
        var restarts = 0
        var hangups = 0
        val watchdog = WebRtcWatchdog(
            scope = this,
            iceRestartDelayMs = 2_000L,
            disconnectTimeoutMs = 15_000L,
            onRequestIceRestart = { restarts++ },
            onDisconnectTimeout = { hangups++ },
        )

        watchdog.onStateChanged(IceHealthState.FAILED)
        assertEquals(1, restarts)

        // Recovering before 15s cancels auto-hangup
        advanceTimeBy(5_000L)
        runCurrent()
        watchdog.onStateChanged(IceHealthState.CONNECTED)
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(0, hangups)
    }
}
