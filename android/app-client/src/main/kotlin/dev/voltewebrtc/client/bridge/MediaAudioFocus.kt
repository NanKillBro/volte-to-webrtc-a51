package dev.voltewebrtc.client.bridge

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * Audio focus for Media Audio Channel calls, which bypass Telecom (and its implicit focus handling)
 * so playback stays on USAGE_MEDIA / MODE_NORMAL.
 */
class MediaAudioFocus(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private var request: AudioFocusRequest? = null

    @Synchronized
    fun acquire() {
        if (request != null || audioManager == null) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { }
            .build()
        runCatching { audioManager.requestAudioFocus(req) }
        request = req
    }

    @Synchronized
    fun release() {
        val req = request ?: return
        runCatching { audioManager?.abandonAudioFocusRequest(req) }
        request = null
    }
}
