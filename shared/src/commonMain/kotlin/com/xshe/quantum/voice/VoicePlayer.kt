package com.xshe.quantum.voice

interface VoicePlayer {
    val isPlaying: Boolean
    fun play(url: String, onDone: () -> Unit, onError: (String) -> Unit = {})
    fun stop()
    fun release()
}

expect fun createVoicePlayer(): VoicePlayer
