package com.xshe.quantum.voice

import org.w3c.dom.Audio

class JsVoicePlayer : VoicePlayer {
    private var audio: Audio? = null
    override val isPlaying: Boolean get() = audio?.let { !it.paused && !it.ended } ?: false

    override fun play(url: String, onDone: () -> Unit, onError: (String) -> Unit) {
        stop()
        val a = Audio(url)
        audio = a
        a.addEventListener("ended", { audio = null; onDone() })
        a.play().catch { err -> audio = null; onError(err.asDynamic().message?.toString() ?: "error") }
    }

    override fun stop() {
        audio?.pause()
        audio = null
    }

    override fun release() = stop()
}

actual fun createVoicePlayer(): VoicePlayer = JsVoicePlayer()
