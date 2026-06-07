package com.xshe.quantum.audio

interface AudioPlayer {
    val isPlaying: Boolean
    val duration: Int // milliseconds
    val currentPosition: Int // milliseconds

    fun play(url: String)
    fun pause()
    fun stop()
    fun seekTo(positionMs: Int)
    fun release()

    var onPrepared: (() -> Unit)?
    var onCompletion: (() -> Unit)?
    var onError: ((String) -> Unit)?
}

expect fun createAudioPlayer(): AudioPlayer
