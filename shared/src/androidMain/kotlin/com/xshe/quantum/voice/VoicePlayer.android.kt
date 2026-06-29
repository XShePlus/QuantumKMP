package com.xshe.quantum.voice

import android.media.MediaPlayer

class AndroidVoicePlayer : VoicePlayer {
    private var player: MediaPlayer? = null
    private var _isPlaying = false

    override val isPlaying: Boolean get() = _isPlaying

    override fun play(url: String, onDone: () -> Unit, onError: (String) -> Unit) {
        stop()
        val mp = MediaPlayer()
        player = mp
        // identity check 防止 stop() 后释放的旧 player 回调污染新状态
        mp.setOnCompletionListener { completed -> if (completed === mp) { _isPlaying = false; onDone() } }
        mp.setOnErrorListener { failed, what, extra ->
            if (failed === mp) { _isPlaying = false; onError("error what=$what extra=$extra") }
            true
        }
        try {
            mp.setDataSource(url)
            mp.setOnPreparedListener { it.start(); _isPlaying = true }
            mp.prepareAsync()
        } catch (e: Exception) {
            player = null
            try { mp.release() } catch (_: Exception) {}
            onError(e.message ?: "prepare failed")
        }
    }

    override fun stop() {
        val mp = player
        player = null
        _isPlaying = false
        // reset()+release() 在任意非 End 状态均安全，避免用 isPlaying() 触发 ISE
        try { mp?.reset(); mp?.release() } catch (_: Exception) {}
    }

    override fun release() = stop()
}

actual fun createVoicePlayer(): VoicePlayer = AndroidVoicePlayer()
