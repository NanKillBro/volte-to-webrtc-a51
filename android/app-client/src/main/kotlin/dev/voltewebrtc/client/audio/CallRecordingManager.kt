package dev.voltewebrtc.client.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RecordingPlaybackState(
    val activePath: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
)

class CallRecordingManager(private val appContext: Context) {
    private val recordingsDir = File(appContext.filesDir, "recordings")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _playback = MutableStateFlow(RecordingPlaybackState())
    val playback: StateFlow<RecordingPlaybackState> = _playback.asStateFlow()

    private var mediaPlayer: MediaPlayer? = null
    private var progressJob: Job? = null

    fun createOutputFile(remoteNumber: String?, startedAtMs: Long): File {
        recordingsDir.mkdirs()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startedAtMs))
        val safeNum = remoteNumber
            ?.filter { it.isDigit() || it == '+' }
            ?.take(16)
            ?.ifBlank { "unknown" }
            ?: "unknown"
        return File(recordingsDir, "call_${ts}_${safeNum}.wav")
    }

    fun exists(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        return File(path).let { it.isFile && it.length() > 44L }
    }

    fun listFiles(): List<File> {
        if (!recordingsDir.isDirectory) return emptyList()
        return recordingsDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("wav", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun totalSizeBytes(): Long = listFiles().sumOf { it.length() }

    fun deleteFile(path: String?) {
        if (path.isNullOrBlank()) return
        if (_playback.value.activePath == path) {
            stopPlayback()
        }
        runCatching { File(path).delete() }
    }

    fun deleteAll() {
        stopPlayback()
        listFiles().forEach { runCatching { it.delete() } }
    }

    fun togglePlay(path: String) {
        val current = _playback.value
        if (current.activePath == path && mediaPlayer != null) {
            if (current.isPlaying) {
                runCatching { mediaPlayer?.pause() }
                progressJob?.cancel()
                _playback.value = current.copy(isPlaying = false)
            } else {
                runCatching { mediaPlayer?.start() }
                _playback.value = current.copy(isPlaying = true)
                startProgressTicker()
            }
            return
        }

        stopPlayback()
        val file = File(path)
        if (!file.isFile) return

        runCatching {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    progressJob?.cancel()
                    _playback.value = RecordingPlaybackState()
                    releasePlayer()
                }
                prepare()
                start()
            }
            mediaPlayer = mp
            _playback.value = RecordingPlaybackState(
                activePath = path,
                isPlaying = true,
                positionMs = 0,
                durationMs = mp.duration.coerceAtLeast(0),
            )
            startProgressTicker()
        }.onFailure {
            stopPlayback()
        }
    }

    fun stopPlayback() {
        progressJob?.cancel()
        progressJob = null
        releasePlayer()
        _playback.value = RecordingPlaybackState()
    }

    fun buildShareIntent(path: String): Intent? {
        val file = File(path)
        if (!file.isFile) return null
        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            file,
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun startProgressTicker() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (true) {
                val mp = mediaPlayer ?: break
                val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                val pos = runCatching { mp.currentPosition }.getOrDefault(0)
                val dur = runCatching { mp.duration }.getOrDefault(_playback.value.durationMs)
                _playback.value = _playback.value.copy(
                    isPlaying = playing,
                    positionMs = pos,
                    durationMs = dur,
                )
                if (!playing) break
                delay(250L)
            }
        }
    }

    private fun releasePlayer() {
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
    }
}
