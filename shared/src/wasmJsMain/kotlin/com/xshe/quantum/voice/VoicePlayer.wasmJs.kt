@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum.voice

@JsName("Audio")
private external class AudioConstructor(url: String) : JsAny

@JsFun("(audio) => !audio.paused && !audio.ended")
private external fun voiceAudioIsPlaying(audio: JsAny): Boolean

@JsFun("(audio, errCb) => { audio.play().catch((e) => { try { if (errCb) errCb(String(e && e.message || e)); } catch (_) {} }); }")
private external fun voiceAudioPlay(audio: JsAny, errCb: ((String) -> Unit)?)

@JsFun("(audio) => audio.pause()")
private external fun voiceAudioPause(audio: JsAny)

@JsFun("(audio, event, handler) => audio.addEventListener(event, handler)")
private external fun voiceAudioAddEventListener(audio: JsAny, event: String, handler: () -> Unit)

class WasmJsVoicePlayer : VoicePlayer {
    private var audio: JsAny? = null
    override val isPlaying: Boolean get() = audio?.let { voiceAudioIsPlaying(it) } ?: false

    override fun play(url: String, onDone: () -> Unit, onError: (String) -> Unit) {
        stop()
        val a = AudioConstructor(url)
        audio = a
        voiceAudioAddEventListener(a, "ended") { audio = null; onDone() }
        voiceAudioPlay(a) { err -> audio = null; onError(err) }
    }

    override fun stop() {
        audio?.let { voiceAudioPause(it) }
        audio = null
    }

    override fun release() = stop()
}

actual fun createVoicePlayer(): VoicePlayer = WasmJsVoicePlayer()
