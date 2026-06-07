package com.xshe.quantum.audio

import org.w3c.dom.Audio

class JsAudioPlayer : AudioPlayer {
    private var audio: Audio? = null
    private var currentUrl: String? = null

    override var onPrepared: (() -> Unit)? = null
    override var onCompletion: (() -> Unit)? = null
    override var onError: ((String) -> Unit)? = null

    override val isPlaying: Boolean
        get() = audio?.let { !it.paused && !it.ended } ?: false

    override val duration: Int
        get() {
            val d = audio?.duration ?: return 0
            return if (d.isNaN() || d.isInfinite()) 0 else (d * 1000).toInt()
        }

    override val currentPosition: Int
        get() {
            val t = audio?.currentTime ?: return 0
            return (t * 1000).toInt()
        }

    override fun play(url: String) {
        val a = audio ?: run {
            val newAudio = Audio(url)
            newAudio.addEventListener("canplaythrough", { onPrepared?.invoke() })
            newAudio.addEventListener("ended", { onCompletion?.invoke() })
            newAudio.addEventListener("error", { onError?.invoke("Audio playback error") })
            audio = newAudio
            currentUrl = url
            newAudio
        }
        if (currentUrl != url) {
            currentUrl = url
            a.src = url
        }
        a.play().catch { onError?.invoke("Audio play failed") }
    }

    override fun pause() {
        audio?.pause()
    }

    override fun stop() {
        audio?.let {
            it.pause()
            it.currentTime = 0.0
        }
    }

    override fun seekTo(positionMs: Int) {
        audio?.currentTime = positionMs / 1000.0
    }

    override fun release() {
        audio?.pause()
        audio = null
        currentUrl = null
    }
}

actual fun createAudioPlayer(): AudioPlayer = JsAudioPlayer()
