package com.xshe.quantum.voice

import android.media.MediaPlayer
import com.xshe.quantum.ApplicationContextHolder

class AndroidVoicePlayer : VoicePlayer {
    private var player: MediaPlayer? = null
    private var _isPlaying = false

    override val isPlaying: Boolean get() = _isPlaying

    override fun play(url: String, onDone: () -> Unit, onError: (String) -> Unit) {
        stop()
        val mp = MediaPlayer()
        player = mp
        mp.setOnCompletionListener { _isPlaying = false; onDone() }
        mp.setOnErrorListener { _, what, extra -> _isPlaying = false; onError("error what=$what extra=$extra"); true }
        try {
            mp.setDataSource(url)
            mp.setOnPreparedListener { it.start(); _isPlaying = true }
            mp.prepareAsync()
        } catch (e: Exception) {
            onError(e.message ?: "prepare failed")
        }
    }

    override fun stop() {
        try { player?.run { if (isPlaying) stop(); reset(); release() } } catch (_: Exception) {}
        player = null
        _isPlaying = false
    }

    override fun release() = stop()
}

actual fun createVoicePlayer(): VoicePlayer = AndroidVoicePlayer()
