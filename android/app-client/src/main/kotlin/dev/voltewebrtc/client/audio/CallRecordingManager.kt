package dev.voltewebrtc.client.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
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
import java.io.FileInputStream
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

    /**
     * Transcodes a 16 kHz mono 16-bit PCM WAV recording into a compact 32 kbps AAC-LC M4A file
     * (~0.24 MB/min vs ~1.92 MB/min raw WAV — ~8x smaller). Deletes the source WAV only after the
     * M4A is finalized cleanly (unless the WAV is actively playing); falls back to the WAV on error.
     */
    fun compressWavToM4a(wavFile: File, sampleRate: Int = 16000, bitRate: Int = 32_000): File {
        if (!wavFile.isFile || wavFile.length() <= WAV_HEADER_BYTES) return wavFile
        val m4aFile = File(wavFile.parentFile, wavFile.nameWithoutExtension + ".m4a")
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        val ok = runCatching {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
            muxer = MediaMuxer(m4aFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val enc = codec!!
            val mx = muxer!!
            val bufferInfo = MediaCodec.BufferInfo()
            var trackIndex = -1
            var inputDone = false
            var outputDone = false
            var totalSamplesFed = 0L
            val readBuf = ByteArray(4096)

            FileInputStream(wavFile).use { fis ->
                var skipped = 0L
                while (skipped < WAV_HEADER_BYTES) {
                    val s = fis.skip(WAV_HEADER_BYTES - skipped)
                    if (s <= 0) break
                    skipped += s
                }

                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = enc.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = enc.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                val maxRead = minOf(readBuf.size, inBuf.remaining())
                                val bytesRead = fis.read(readBuf, 0, maxRead)
                                if (bytesRead <= 0) {
                                    val ptsUs = (totalSamplesFed * 1_000_000L) / sampleRate
                                    enc.queueInputBuffer(
                                        inIdx,
                                        0,
                                        0,
                                        ptsUs,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                    )
                                    inputDone = true
                                } else {
                                    val aligned = bytesRead and 1.inv()
                                    val ptsUs = (totalSamplesFed * 1_000_000L) / sampleRate
                                    inBuf.put(readBuf, 0, aligned)
                                    enc.queueInputBuffer(inIdx, 0, aligned, ptsUs, 0)
                                    totalSamplesFed += (aligned / 2)
                                }
                            }
                        }
                    }

                    var drainLoop = true
                    while (drainLoop) {
                        val outIdx = enc.dequeueOutputBuffer(bufferInfo, if (inputDone) 10_000L else 0L)
                        when {
                            outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> drainLoop = false
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                if (!muxerStarted) {
                                    trackIndex = mx.addTrack(enc.outputFormat)
                                    mx.start()
                                    muxerStarted = true
                                }
                            }
                            outIdx >= 0 -> {
                                val outBuf = enc.getOutputBuffer(outIdx)
                                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                if (!isConfig && bufferInfo.size > 0 && muxerStarted && outBuf != null) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    mx.writeSampleData(trackIndex, outBuf, bufferInfo)
                                }
                                enc.releaseOutputBuffer(outIdx, false)
                                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    outputDone = true
                                    drainLoop = false
                                }
                            }
                            else -> drainLoop = false
                        }
                    }
                }
            }
            muxerStarted && m4aFile.isFile && m4aFile.length() > 128L
        }.getOrDefault(false)

        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        if (muxerStarted) {
            runCatching { muxer?.stop() }
        }
        runCatching { muxer?.release() }

        return if (ok) {
            if (_playback.value.activePath != wavFile.absolutePath) {
                runCatching { wavFile.delete() }
            }
            m4aFile
        } else {
            runCatching { m4aFile.delete() }
            wavFile
        }
    }

    fun exists(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        return File(path).let { it.isFile && it.length() > WAV_HEADER_BYTES }
    }

    fun listFiles(): List<File> {
        if (!recordingsDir.isDirectory) return emptyList()
        return recordingsDir.listFiles()
            ?.filter {
                it.isFile && (
                    it.extension.equals("m4a", ignoreCase = true) ||
                        it.extension.equals("wav", ignoreCase = true)
                    )
            }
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
        val mime = if (file.extension.equals("m4a", ignoreCase = true)) "audio/mp4" else "audio/wav"
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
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

    companion object {
        private const val WAV_HEADER_BYTES = 44L
    }
}
