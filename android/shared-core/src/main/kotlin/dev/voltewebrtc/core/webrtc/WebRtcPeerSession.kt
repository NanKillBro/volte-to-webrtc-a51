package dev.voltewebrtc.core.webrtc

import android.content.Context
import dev.voltewebrtc.core.protocol.CallPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

interface WebRtcSessionListener {
    fun onLocalIceCandidate(candidate: CallPayload.IceCandidate)
    fun onIceStateChanged(state: IceHealthState)
    fun onRequestIceRestart()
    fun onDisconnectTimeout()
}

class WebRtcPeerSession(
    context: Context,
    private val config: WebRtcSessionConfig,
    scope: CoroutineScope,
    private val listener: WebRtcSessionListener,
) {
    private val appContext = context.applicationContext
    private val disposed = AtomicBoolean(false)
    private val iceLock = Any()
    private val pendingRemoteIce = mutableListOf<IceCandidate>()
    private var remoteDescriptionSet = false

    private val audioDeviceModule: AudioDeviceModule
    private val factory: PeerConnectionFactory
    private val peerConnection: PeerConnection
    private val audioSource: AudioSource
    private val localAudioTrack: AudioTrack

    private val watchdog = WebRtcWatchdog(
        scope = scope,
        iceRestartDelayMs = config.iceRestartDelayMs,
        disconnectTimeoutMs = config.disconnectTimeoutMs,
        onRequestIceRestart = { listener.onRequestIceRestart() },
        onDisconnectTimeout = { listener.onDisconnectTimeout() },
    )

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            if (disposed.get()) return
            listener.onLocalIceCandidate(
                CallPayload.IceCandidate(
                    sdpMid = candidate.sdpMid,
                    sdpMLineIndex = candidate.sdpMLineIndex,
                    sdp = candidate.sdp,
                ),
            )
        }

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
            if (disposed.get()) return
            val mapped = mapIceState(newState)
            watchdog.onStateChanged(mapped)
            listener.onIceStateChanged(mapped)
        }

        override fun onSignalingChange(newState: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(dataChannel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) = Unit
        override fun onTrack(transceiver: RtpTransceiver) = Unit
    }

    init {
        ensureWebRtcInitialized(appContext)
        audioDeviceModule = config.customAudioDeviceModuleFactory?.invoke(appContext)
            ?: IceServerMapper.buildAudioDeviceModule(appContext, config.audioProfile)

        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .createPeerConnectionFactory()

        val rtcConfig = PeerConnection.RTCConfiguration(config.iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceTransportsType = when (config.transportMode) {
                IceTransportMode.ALL -> PeerConnection.IceTransportsType.ALL
                IceTransportMode.RELAY_ONLY -> PeerConnection.IceTransportsType.RELAY
            }
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        peerConnection = factory.createPeerConnection(rtcConfig, observer)
            ?: run {
                factory.dispose()
                audioDeviceModule.release()
                throw IllegalStateException("Failed to create WebRTC PeerConnection")
            }

        audioSource = factory.createAudioSource(buildAudioConstraints(config.audioProfile))
        localAudioTrack = factory.createAudioTrack(AUDIO_TRACK_ID, audioSource).apply {
            setEnabled(true)
        }
        peerConnection.addTrack(localAudioTrack, listOf(MEDIA_STREAM_ID))
    }

    suspend fun createOffer(iceRestart: Boolean = false): String {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            if (iceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }
        val sdp = awaitCreateSdp { observer -> peerConnection.createOffer(observer, constraints) }
        awaitSetSdp { observer -> peerConnection.setLocalDescription(observer, sdp) }
        return sdp.description
    }

    suspend fun createAnswer(remoteOfferSdp: String): String {
        setRemoteDescription(SessionDescription(SessionDescription.Type.OFFER, remoteOfferSdp))
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }
        val answer = awaitCreateSdp { observer -> peerConnection.createAnswer(observer, constraints) }
        awaitSetSdp { observer -> peerConnection.setLocalDescription(observer, answer) }
        return answer.description
    }

    suspend fun setRemoteAnswer(remoteAnswerSdp: String) {
        setRemoteDescription(SessionDescription(SessionDescription.Type.ANSWER, remoteAnswerSdp))
    }

    fun addRemoteIceCandidate(payload: CallPayload.IceCandidate) {
        if (disposed.get()) return
        val candidate = IceCandidate(payload.sdpMid, payload.sdpMLineIndex, payload.sdp)
        val applyNow = synchronized(iceLock) {
            if (!remoteDescriptionSet) {
                pendingRemoteIce.add(candidate)
                false
            } else {
                true
            }
        }
        if (applyNow) {
            peerConnection.addIceCandidate(candidate)
        }
    }

    fun setMicrophoneMuted(muted: Boolean) {
        if (disposed.get()) return
        localAudioTrack.setEnabled(!muted)
        audioDeviceModule.setMicrophoneMute(muted)
    }

    fun setSpeakerMuted(muted: Boolean) {
        if (disposed.get()) return
        audioDeviceModule.setSpeakerMute(muted)
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        watchdog.stop()
        synchronized(iceLock) {
            pendingRemoteIce.clear()
        }
        runCatching { localAudioTrack.setEnabled(false) }
        runCatching { peerConnection.close() }
        runCatching { peerConnection.dispose() }
        runCatching { localAudioTrack.dispose() }
        runCatching { audioSource.dispose() }
        runCatching { factory.dispose() }
        runCatching { audioDeviceModule.release() }
    }

    private suspend fun setRemoteDescription(desc: SessionDescription) {
        awaitSetSdp { observer -> peerConnection.setRemoteDescription(observer, desc) }
        val toFlush = synchronized(iceLock) {
            remoteDescriptionSet = true
            val copy = pendingRemoteIce.toList()
            pendingRemoteIce.clear()
            copy
        }
        for (c in toFlush) {
            peerConnection.addIceCandidate(c)
        }
    }

    private suspend fun awaitCreateSdp(action: (SdpObserver) -> Unit): SessionDescription =
        suspendCancellableCoroutine { cont ->
            action(
                object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription) {
                        if (cont.isActive) cont.resume(sdp)
                    }

                    override fun onCreateFailure(error: String?) {
                        if (cont.isActive) {
                            cont.resumeWithException(IllegalStateException("SDP create failed: $error"))
                        }
                    }

                    override fun onSetSuccess() = Unit
                    override fun onSetFailure(error: String?) = Unit
                },
            )
        }

    private suspend fun awaitSetSdp(action: (SdpObserver) -> Unit) =
        suspendCancellableCoroutine<Unit> { cont ->
            action(
                object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription) = Unit
                    override fun onCreateFailure(error: String?) = Unit

                    override fun onSetSuccess() {
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onSetFailure(error: String?) {
                        if (cont.isActive) {
                            cont.resumeWithException(IllegalStateException("SDP set failed: $error"))
                        }
                    }
                },
            )
        }

    companion object {
        private const val AUDIO_TRACK_ID = "volte-audio-0"
        private const val MEDIA_STREAM_ID = "volte-stream-0"
        private val webrtcInitialized = AtomicBoolean(false)

        fun ensureWebRtcInitialized(context: Context) {
            if (webrtcInitialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .createInitializationOptions(),
                )
            }
        }

        fun mapIceState(state: PeerConnection.IceConnectionState): IceHealthState = when (state) {
            PeerConnection.IceConnectionState.NEW -> IceHealthState.NEW
            PeerConnection.IceConnectionState.CHECKING -> IceHealthState.CHECKING
            PeerConnection.IceConnectionState.CONNECTED,
            PeerConnection.IceConnectionState.COMPLETED,
            -> IceHealthState.CONNECTED
            PeerConnection.IceConnectionState.DISCONNECTED -> IceHealthState.DISCONNECTED
            PeerConnection.IceConnectionState.FAILED -> IceHealthState.FAILED
            PeerConnection.IceConnectionState.CLOSED -> IceHealthState.CLOSED
        }

        private fun buildAudioConstraints(profile: AudioProfile): MediaConstraints {
            val enableSwDsp = if (profile == AudioProfile.GATEWAY_A51_RAW) "false" else "true"
            return MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", enableSwDsp))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", enableSwDsp))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", enableSwDsp))
                mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", enableSwDsp))
            }
        }
    }
}
