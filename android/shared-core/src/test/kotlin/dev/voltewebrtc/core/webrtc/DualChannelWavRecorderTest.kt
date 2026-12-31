package dev.voltewebrtc.core.webrtc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory

class DualChannelWavRecorderTest {
    @Test
    fun `mixes 48kHz local and 16kHz remote streams into valid 16kHz mono wav`() {
        val dir = createTempDirectory("wav-recorder-test").toFile()
        val outFile = File(dir, "test-call.wav")
        try {
            val recorder = DualChannelWavRecorder(outputSampleRate = 16_000)
            recorder.start(outFile)

            // 100 ms of constant +5000 at 48 kHz mono -> downsampled to 1600 samples at 16 kHz.
            val localPcm = constantPcm16(sampleCount = 4800, value = 5000)
            // 100 ms of constant +7000 at 16 kHz mono -> 1600 samples at 16 kHz.
            val remotePcm = constantPcm16(sampleCount = 1600, value = 7000)

            recorder.onLocalPcm(localPcm, sampleRate = 48_000, channels = 1)
            recorder.onRemotePcm(remotePcm, sampleRate = 16_000, channels = 1)

            Thread.sleep(160L)
            val result = recorder.stop()
            assertNotNull(result)
            result!!
            assertTrue(result.file.exists())
            assertEquals(1600L * 2L, result.dataBytes)
            assertEquals(100L, result.durationMs)

            val allBytes = outFile.readBytes()
            assertEquals(44 + 3200, allBytes.size)
            assertEquals("RIFF", String(allBytes, 0, 4))
            assertEquals("WAVE", String(allBytes, 8, 4))

            val header = ByteBuffer.wrap(allBytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(36 + 3200, header.getInt(4))
            assertEquals(16_000, header.getInt(24))
            assertEquals(3200, header.getInt(40))

            // Verify mixed amplitude equals 5000 + 7000 = 12000.
            val sampleBuf = ByteBuffer.wrap(allBytes, 44, 3200).slice().order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(12000.toShort(), sampleBuf.getShort(0))
            assertEquals(12000.toShort(), sampleBuf.getShort(1000))
        } finally {
            outFile.delete()
            dir.delete()
        }
    }

    @Test
    fun `clamps mixed signal on saturation without integer wraparound`() {
        val dir = createTempDirectory("wav-clamp-test").toFile()
        val outFile = File(dir, "clamp.wav")
        try {
            val recorder = DualChannelWavRecorder(outputSampleRate = 16_000)
            recorder.start(outFile)

            val hot = constantPcm16(sampleCount = 320, value = 25_000)
            recorder.onLocalPcm(hot, sampleRate = 16_000, channels = 1)
            recorder.onRemotePcm(hot, sampleRate = 16_000, channels = 1)

            Thread.sleep(60L)
            val result = recorder.stop()
            assertNotNull(result)
            val allBytes = outFile.readBytes()
            val sampleBuf = ByteBuffer.wrap(allBytes, 44, allBytes.size - 44).slice().order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(Short.MAX_VALUE, sampleBuf.getShort(0))
        } finally {
            outFile.delete()
            dir.delete()
        }
    }

    private fun constantPcm16(sampleCount: Int, value: Short): ByteArray {
        val bb = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(sampleCount) { bb.putShort(value) }
        return bb.array()
    }
}
