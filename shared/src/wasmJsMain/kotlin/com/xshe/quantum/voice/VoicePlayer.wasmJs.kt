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
        voiceAudioAddEventListener(a, "ended") { if (audio === a) { audio = null; onDone() } }
        // 'error' 事件处理网络中断/解码失败——play() promise reject 只覆盖立即失败
        voiceAudioAddEventListener(a, "error") { if (audio === a) { audio = null; onError("playback error") } }
        // identity guard 防止 stop() 后异步 catch 回调触发误恢复音乐
        voiceAudioPlay(a) { err -> if (audio === a) { audio = null; onError(err) } }
    }

    override fun stop() {
        audio?.let { voiceAudioPause(it) }
        audio = null
    }

    override fun release() = stop()
}

actual fun createVoicePlayer(): VoicePlayer = WasmJsVoicePlayer()
