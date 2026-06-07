@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum.audio

@JsName("Audio")
private external class AudioConstructor(url: String) : JsAny

@JsFun("(audio) => !audio.paused && !audio.ended")
private external fun audioIsPlaying(audio: JsAny): Boolean

@JsFun("(audio) => { const d = audio.duration; return (isNaN(d) || !isFinite(d)) ? 0 : d * 1000; }")
private external fun audioGetDurationMs(audio: JsAny): Int

@JsFun("(audio) => audio.currentTime * 1000")
private external fun audioGetCurrentPosMs(audio: JsAny): Int

@JsFun("(audio, time) => { audio.currentTime = time; }")
private external fun audioSetCurrentTime(audio: JsAny, time: Double)

@JsFun("(audio) => audio.play().catch(() => {})")
private external fun audioPlay(audio: JsAny): JsAny

@JsFun("(audio) => audio.pause()")
private external fun audioPause(audio: JsAny)

@JsFun("(audio, src) => { audio.src = src; }")
private external fun audioSetSrc(audio: JsAny, src: String)

@JsFun("(audio, event, handler) => audio.addEventListener(event, handler)")
private external fun audioAddEventListener(audio: JsAny, event: String, handler: () -> Unit)

class WasmJsAudioPlayer : AudioPlayer {
    private var audio: JsAny? = null
    private var currentUrl: String? = null

    override var onPrepared: (() -> Unit)? = null
    override var onCompletion: (() -> Unit)? = null
    override var onError: ((String) -> Unit)? = null

    override val isPlaying: Boolean
        get() = audio?.let { audioIsPlaying(it) } ?: false

    override val duration: Int
        get() = audio?.let { audioGetDurationMs(it) } ?: 0

    override val currentPosition: Int
        get() = audio?.let { audioGetCurrentPosMs(it) } ?: 0

    override fun play(url: String) {
        val a = audio ?: run {
            val newAudio = AudioConstructor(url)
            audioAddEventListener(newAudio, "canplaythrough") { onPrepared?.invoke() }
            audioAddEventListener(newAudio, "ended") { onCompletion?.invoke() }
            audioAddEventListener(newAudio, "error") { onError?.invoke("Audio playback error") }
            audio = newAudio
            currentUrl = url
            newAudio
        }
        if (currentUrl != url) {
            currentUrl = url
            audioSetSrc(a, url)
        }
        audioPlay(a)
    }

    override fun pause() {
        audio?.let { audioPause(it) }
    }

    override fun stop() {
        audio?.let {
            audioPause(it)
            audioSetCurrentTime(it, 0.0)
        }
    }

    override fun seekTo(positionMs: Int) {
        audio?.let { audioSetCurrentTime(it, positionMs / 1000.0) }
    }

    override fun release() {
        audio?.let { audioPause(it) }
        audio = null
        currentUrl = null
    }
}

actual fun createAudioPlayer(): AudioPlayer = WasmJsAudioPlayer()
