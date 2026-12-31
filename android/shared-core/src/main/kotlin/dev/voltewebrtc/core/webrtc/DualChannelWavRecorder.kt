package dev.voltewebrtc.core.webrtc

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

data class WavRecordingResult(
    val file: File,
    val durationMs: Long,
    val dataBytes: Long,
)

/**
 * Dual-stream (near-end mic + far-end remote) 16 kHz mono 16-bit PCM WAV recorder.
 * WebRTC audio callbacks never block on disk I/O; a single background thread drains both
 * bounded ring buffers every 20 ms, mixes with saturation clamping, and finalizes the WAV header.
 */
class DualChannelWavRecorder(
    private val outputSampleRate: Int = OUTPUT_SAMPLE_RATE,
) : PcmAudioTap {
    private val recording = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val localRing = ShortRingBuffer(MAX_RING_SAMPLES)
    private val remoteRing = ShortRingBuffer(MAX_RING_SAMPLES)

    private var targetFile: File? = null
    private var outputStream: BufferedOutputStream? = null
    private var writerThread: Thread? = null
    private var totalSamplesWritten: Long = 0L

    val isRecording: Boolean
        get() = recording.get()

    fun start(outputFile: File) {
        synchronized(lifecycleLock) {
            if (recording.get()) return
            outputFile.parentFile?.mkdirs()
            val bos = BufferedOutputStream(FileOutputStream(outputFile), 16 * 1024)
            bos.write(buildWavHeader(sampleRate = outputSampleRate, channels = 1, dataBytes = 0L))
            bos.flush()

            localRing.clear()
            remoteRing.clear()
            totalSamplesWritten = 0L
            targetFile = outputFile
            outputStream = bos
            recording.set(true)

            val thread = Thread({ runMixLoop() }, "volte-wav-recorder").apply {
                isDaemon = true
                start()
            }
            writerThread = thread
        }
    }

    override fun onLocalPcm(pcm16Le: ByteArray, sampleRate: Int, channels: Int) {
        if (!recording.get()) return
        val mono = resampleToMono(pcm16Le, sampleRate, channels, outputSampleRate)
        if (mono.isNotEmpty()) {
            localRing.write(mono)
        }
    }

    override fun onRemotePcm(pcm16Le: ByteArray, sampleRate: Int, channels: Int) {
        if (!recording.get()) return
        val mono = resampleToMono(pcm16Le, sampleRate, channels, outputSampleRate)
        if (mono.isNotEmpty()) {
            remoteRing.write(mono)
        }
    }

    fun stop(): WavRecordingResult? {
        val threadToJoin: Thread?
        synchronized(lifecycleLock) {
            if (!recording.compareAndSet(true, false)) {
                return null
            }
            threadToJoin = writerThread
            writerThread = null
        }

        runCatching { threadToJoin?.join(2_000L) }

        synchronized(lifecycleLock) {
            val file = targetFile ?: return null
            val bos = outputStream
            targetFile = null
            outputStream = null

            // Drain any remaining queued samples before closing.
            if (bos != null) {
                runCatching {
                    drainAvailableLocked(bos, maxFrames = 64)
                    bos.flush()
                    bos.close()
                }
            }

            val dataBytes = totalSamplesWritten * 2L
            if (dataBytes <= 0L) {
                runCatching { file.delete() }
                return null
            }
            runCatching { patchWavHeader(file, dataBytes) }
            val durationMs = (totalSamplesWritten * 1000L) / outputSampleRate
            return WavRecordingResult(file = file, durationMs = durationMs, dataBytes = dataBytes)
        }
    }

    private fun runMixLoop() {
        val frameSamples = (outputSampleRate * FRAME_MS) / 1000
        val localBuf = ShortArray(frameSamples)
        val remoteBuf = ShortArray(frameSamples)
        val byteBuf = ByteArray(frameSamples * 2)

        while (recording.get()) {
            val startNs = System.nanoTime()
            val bos = outputStream ?: break

            val hasLocal = localRing.size() > 0
            val hasRemote = remoteRing.size() > 0
            if (hasLocal || hasRemote) {
                val nLocal = localRing.read(localBuf, frameSamples)
                val nRemote = remoteRing.read(remoteBuf, frameSamples)
                val count = maxOf(nLocal, nRemote)
                if (count > 0) {
                    mixAndWrite(bos, localBuf, nLocal, remoteBuf, nRemote, count, byteBuf)
                    totalSamplesWritten += count
                }
            }

            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val sleepMs = (FRAME_MS - elapsedMs).coerceAtLeast(2L)
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun drainAvailableLocked(bos: BufferedOutputStream, maxFrames: Int) {
        val frameSamples = (outputSampleRate * FRAME_MS) / 1000
        val localBuf = ShortArray(frameSamples)
        val remoteBuf = ShortArray(frameSamples)
        val byteBuf = ByteArray(frameSamples * 2)
        repeat(maxFrames) {
            val nLocal = localRing.read(localBuf, frameSamples)
            val nRemote = remoteRing.read(remoteBuf, frameSamples)
            val count = maxOf(nLocal, nRemote)
            if (count <= 0) return
            mixAndWrite(bos, localBuf, nLocal, remoteBuf, nRemote, count, byteBuf)
            totalSamplesWritten += count
        }
    }

    private fun mixAndWrite(
        bos: BufferedOutputStream,
        localBuf: ShortArray,
        nLocal: Int,
        remoteBuf: ShortArray,
        nRemote: Int,
        count: Int,
        outBytes: ByteArray,
    ) {
        for (i in 0 until count) {
            val l = if (i < nLocal) localBuf[i].toInt() else 0
            val r = if (i < nRemote) remoteBuf[i].toInt() else 0
            val mixed = (l + r).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            outBytes[i * 2] = (mixed and 0xFF).toByte()
            outBytes[i * 2 + 1] = ((mixed ushr 8) and 0xFF).toByte()
        }
        bos.write(outBytes, 0, count * 2)
    }

    private class ShortRingBuffer(private val capacity: Int) {
        private val buf = ShortArray(capacity)
        private var head = 0
        private var tail = 0
        private var count = 0

        @Synchronized
        fun clear() {
            head = 0
            tail = 0
            count = 0
        }

        @Synchronized
        fun size(): Int = count

        @Synchronized
        fun write(samples: ShortArray) {
            for (s in samples) {
                if (count == capacity) {
                    // Drop oldest sample on overflow so local and remote streams stay in sync.
                    head = (head + 1) % capacity
                    count--
                }
                buf[tail] = s
                tail = (tail + 1) % capacity
                count++
            }
        }

        @Synchronized
        fun read(dest: ShortArray, maxCount: Int): Int {
            val toRead = minOf(maxCount, count)
            for (i in 0 until toRead) {
                dest[i] = buf[head]
                head = (head + 1) % capacity
            }
            count -= toRead
            return toRead
        }
    }

    companion object {
        const val OUTPUT_SAMPLE_RATE = 16_000
        private const val FRAME_MS = 20
        private const val MAX_RING_SAMPLES = 4_800 // 300 ms at 16 kHz

        internal fun resampleToMono(
            pcm16Le: ByteArray,
            inSampleRate: Int,
            channels: Int,
            outSampleRate: Int,
        ): ShortArray {
            if (inSampleRate <= 0 || channels <= 0 || outSampleRate <= 0) return ShortArray(0)
            val bytesPerFrame = channels * 2
            val inFrames = pcm16Le.size / bytesPerFrame
            if (inFrames <= 0) return ShortArray(0)

            val monoIn = ShortArray(inFrames)
            for (f in 0 until inFrames) {
                var sum = 0
                val base = f * bytesPerFrame
                for (c in 0 until channels) {
                    val idx = base + c * 2
                    val lo = pcm16Le[idx].toInt() and 0xFF
                    val hi = pcm16Le[idx + 1].toInt()
                    sum += (hi shl 8) or lo
                }
                monoIn[f] = (sum / channels).toShort()
            }

            if (inSampleRate == outSampleRate) {
                return monoIn
            }

            val outFrames = ((inFrames.toLong() * outSampleRate) / inSampleRate).toInt().coerceAtLeast(1)
            val out = ShortArray(outFrames)
            val ratio = inSampleRate.toDouble() / outSampleRate.toDouble()
            for (i in 0 until outFrames) {
                val srcPos = i * ratio
                val idx0 = srcPos.toInt().coerceIn(0, inFrames - 1)
                val idx1 = (idx0 + 1).coerceIn(0, inFrames - 1)
                val frac = srcPos - idx0
                val sample = monoIn[idx0] * (1.0 - frac) + monoIn[idx1] * frac
                out[i] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return out
        }

        internal fun buildWavHeader(sampleRate: Int, channels: Int, dataBytes: Long): ByteArray {
            val byteRate = sampleRate * channels * 2
            val blockAlign = channels * 2
            val chunkSize = (36L + dataBytes).coerceAtMost(0xFFFFFFFFL).toInt()
            val subchunk2Size = dataBytes.coerceAtMost(0xFFFFFFFFL).toInt()

            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put('R'.code.toByte()); put('I'.code.toByte()); put('F'.code.toByte()); put('F'.code.toByte())
                putInt(chunkSize)
                put('W'.code.toByte()); put('A'.code.toByte()); put('V'.code.toByte()); put('E'.code.toByte())
                put('f'.code.toByte()); put('m'.code.toByte()); put('t'.code.toByte()); put(' '.code.toByte())
                putInt(16) // PCM fmt chunk size
                putShort(1) // AudioFormat = PCM
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign.toShort())
                putShort(16) // BitsPerSample
                put('d'.code.toByte()); put('a'.code.toByte()); put('t'.code.toByte()); put('a'.code.toByte())
                putInt(subchunk2Size)
            }.array()
        }

        private fun patchWavHeader(file: File, dataBytes: Long) {
            RandomAccessFile(file, "rw").use { raf ->
                val chunkSize = (36L + dataBytes).coerceAtMost(0xFFFFFFFFL).toInt()
                val subchunk2Size = dataBytes.coerceAtMost(0xFFFFFFFFL).toInt()
                val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)

                raf.seek(4L)
                buf.clear()
                buf.putInt(chunkSize)
                raf.write(buf.array())

                raf.seek(40L)
                buf.clear()
                buf.putInt(subchunk2Size)
                raf.write(buf.array())
            }
        }
    }
}
