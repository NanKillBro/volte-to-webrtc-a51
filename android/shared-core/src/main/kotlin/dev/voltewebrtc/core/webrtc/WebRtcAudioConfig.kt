package dev.voltewebrtc.core.webrtc

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import dev.voltewebrtc.core.protocol.IceCredentialsResponse
import org.webrtc.PeerConnection
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule

enum class AudioProfile {
    /**
     * Galaxy A51 Exynos 9611 gateway profile: captures echo-free ABOX downlink via MIC
     * and injects uplink via STREAM_VOICE_CALL with hardware/software AEC & NS disabled.
     */
    GATEWAY_A51_RAW,

    /** Standard handset/headset voice profile for Xiaomi 14T Pro client. */
    CLIENT_STANDARD,

    /**
     * Client high-quality profile: plays via USAGE_MEDIA (full-band speaker / Bluetooth A2DP)
     * and captures raw MIC with WebRTC software AEC/NS instead of the voice-call DSP path.
     */
    CLIENT_MEDIA,
}

enum class IceTransportMode {
    ALL,
    RELAY_ONLY,
}

interface PcmAudioTap {
    fun onLocalPcm(pcm16Le: ByteArray, sampleRate: Int, channels: Int)
    fun onRemotePcm(pcm16Le: ByteArray, sampleRate: Int, channels: Int)
}

data class WebRtcSessionConfig(
    val iceServers: List<PeerConnection.IceServer>,
    val transportMode: IceTransportMode = IceTransportMode.ALL,
    val audioProfile: AudioProfile = AudioProfile.CLIENT_STANDARD,
    val disconnectTimeoutMs: Long = WebRtcWatchdog.DEFAULT_DISCONNECT_TIMEOUT_MS,
    val iceRestartDelayMs: Long = WebRtcWatchdog.DEFAULT_ICE_RESTART_DELAY_MS,
    val remotePlaybackGain: Double = 1.0,
    val audioTap: PcmAudioTap? = null,
    val customAudioDeviceModuleFactory: ((Context) -> AudioDeviceModule)? = null,
)

object IceServerMapper {
    fun fromCredentials(creds: IceCredentialsResponse): List<PeerConnection.IceServer> {
        if (creds.urls.isEmpty()) return emptyList()
        val servers = mutableListOf<PeerConnection.IceServer>()
        val stunUrls = creds.urls.filter { it.startsWith("stun:", ignoreCase = true) }
        val turnUrls = creds.urls.filter { it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true) }

        if (stunUrls.isNotEmpty()) {
            servers += PeerConnection.IceServer.builder(stunUrls).createIceServer()
        }
        if (turnUrls.isNotEmpty() && !creds.username.isNullOrBlank() && !creds.credential.isNullOrBlank()) {
            servers += PeerConnection.IceServer.builder(turnUrls)
                .setUsername(creds.username)
                .setPassword(creds.credential)
                .createIceServer()
        }
        return servers
    }

    fun buildAudioDeviceModule(
        context: Context,
        profile: AudioProfile,
        audioTap: PcmAudioTap? = null,
    ): AudioDeviceModule {
        val builder = JavaAudioDeviceModule.builder(context)
        if (audioTap != null) {
            builder.setSamplesReadyCallback { samples ->
                val data = samples.data
                if (data.isNotEmpty()) {
                    audioTap.onLocalPcm(data, samples.sampleRate, samples.channelCount)
                }
            }
        }
        when (profile) {
            AudioProfile.GATEWAY_A51_RAW -> {
                @Suppress("DEPRECATION")
                val attrs = AudioAttributes.Builder()
                    .setLegacyStreamType(AudioManager.STREAM_VOICE_CALL)
                    .build()
                builder
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioAttributes(attrs)
                    .setUseHardwareAcousticEchoCanceler(false)
                    .setUseHardwareNoiseSuppressor(false)
            }
            AudioProfile.CLIENT_STANDARD -> {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                builder
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioAttributes(attrs)
                    .setUseHardwareAcousticEchoCanceler(true)
                    .setUseHardwareNoiseSuppressor(true)
            }
            AudioProfile.CLIENT_MEDIA -> {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                builder
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioAttributes(attrs)
                    .setUseHardwareAcousticEchoCanceler(false)
                    .setUseHardwareNoiseSuppressor(false)
            }
        }
        return builder.createAudioDeviceModule()
    }
}
