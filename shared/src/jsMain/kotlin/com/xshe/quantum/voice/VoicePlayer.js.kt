package com.xshe.quantum.voice

import org.w3c.dom.Audio

class JsVoicePlayer : VoicePlayer {
    private var audio: Audio? = null
    override val isPlaying: Boolean get() = audio?.let { !it.paused && !it.ended } ?: false

    override fun play(url: String, onDone: () -> Unit, onError: (String) -> Unit) {
        stop()
        val a = Audio(url)
        audio = a
        // identity check：stop() 后 audio=null，旧 audio 的事件不会误触 onDone/onError
        a.addEventListener("ended", { if (audio === a) { audio = null; onDone() } })
        a.addEventListener("error", { if (audio === a) { audio = null; onError("playback error") } })
        a.play().catch { err -> if (audio === a) { audio = null; onError(err.asDynamic().message?.toString() ?: "error") } }
    }

    override fun stop() {
        audio?.pause()
        audio = null
    }

    override fun release() = stop()
}

actual fun createVoicePlayer(): VoicePlayer = JsVoicePlayer()
