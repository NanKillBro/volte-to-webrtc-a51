package dev.voltewebrtc.gateway.root

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter

enum class RootHelperState {
    NOT_STARTED,
    READY,
    UNAVAILABLE,
}

/**
 * Manages a persistent `su` child running [AudioParamDaemon] to toggle Samsung Exynos 9611
 * `g_call_forwarding_enable` without spawning a fresh root JVM per call.
 */
class RootAudioForwarder(
    private val context: Context,
    private val onDiagnostic: (String) -> Unit,
) {
    private val mutex = Mutex()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    private val _state = MutableStateFlow(RootHelperState.NOT_STARTED)
    val state: StateFlow<RootHelperState> = _state.asStateFlow()

    private val _forwardingEnabled = MutableStateFlow(false)
    val forwardingEnabled: StateFlow<Boolean> = _forwardingEnabled.asStateFlow()

    suspend fun ensureReady(): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            ensureStartedLocked()
        }
    }

    suspend fun setCallForwarding(enabled: Boolean): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (!ensureStartedLocked()) {
                return@withContext false
            }
            val cmd = if (enabled) "ENABLE" else "DISABLE"
            val reply = sendCommandLocked(cmd)
            if (reply == "OK") {
                _forwardingEnabled.value = enabled
                onDiagnostic("Root HAL: g_call_forwarding_enable=$enabled")
                true
            } else {
                onDiagnostic("Root HAL command $cmd failed (${reply ?: "eof"}), restarting daemon")
                stopLocked()
                if (!ensureStartedLocked()) {
                    false
                } else {
                    val retry = sendCommandLocked(cmd)
                    val ok = retry == "OK"
                    if (ok) _forwardingEnabled.value = enabled
                    ok
                }
            }
        }
    }

    suspend fun ping(): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (!ensureStartedLocked()) return@withContext false
            sendCommandLocked("PING") == "PONG"
        }
    }

    suspend fun shutdown() = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (_forwardingEnabled.value) {
                runCatching { sendCommandLocked("DISABLE") }
                _forwardingEnabled.value = false
            }
            runCatching { sendCommandLocked("QUIT") }
            stopLocked()
            _state.value = RootHelperState.NOT_STARTED
        }
    }

    private fun ensureStartedLocked(): Boolean {
        val existing = process
        if (existing != null && existing.isAlive && writer != null && reader != null) {
            return true
        }
        stopLocked()

        val apkPath = context.applicationInfo.sourceDir
        val escapedApk = apkPath.replace("'", "'\\''")
        val launchCmd = "CLASSPATH='$escapedApk' app_process /system/bin ${AudioParamDaemon::class.java.name}"

        return try {
            val proc = ProcessBuilder("su", "-c", launchCmd)
                .redirectErrorStream(false)
                .start()
            val w = BufferedWriter(OutputStreamWriter(proc.outputStream))
            val r = BufferedReader(InputStreamReader(proc.inputStream))
            val banner = r.readLine()
            if (banner == "READY") {
                process = proc
                writer = w
                reader = r
                _state.value = RootHelperState.READY
                onDiagnostic("Root AudioParamDaemon ready")
                true
            } else {
                onDiagnostic("Root AudioParamDaemon unexpected banner: ${banner ?: "eof"}")
                proc.destroyForcibly()
                _state.value = RootHelperState.UNAVAILABLE
                false
            }
        } catch (e: Exception) {
            onDiagnostic("Failed to start root AudioParamDaemon: ${e.javaClass.simpleName}")
            _state.value = RootHelperState.UNAVAILABLE
            false
        }
    }

    private fun sendCommandLocked(cmd: String): String? {
        val w = writer ?: return null
        val r = reader ?: return null
        return try {
            w.write(cmd)
            w.newLine()
            w.flush()
            r.readLine()
        } catch (_: Exception) {
            null
        }
    }

    private fun stopLocked() {
        runCatching { writer?.close() }
        runCatching { reader?.close() }
        runCatching { process?.destroy() }
        writer = null
        reader = null
        process = null
    }
}
