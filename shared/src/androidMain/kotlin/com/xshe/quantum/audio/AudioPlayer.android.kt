package com.xshe.quantum.audio

import android.media.MediaPlayer
import android.util.Log

class AndroidAudioPlayer : AudioPlayer {
    private var mediaPlayer: MediaPlayer? = null

    override var onPrepared: (() -> Unit)? = null
    override var onCompletion: (() -> Unit)? = null
    override var onError: ((String) -> Unit)? = null

    override val isPlaying: Boolean
        get() = try { mediaPlayer?.isPlaying ?: false } catch (e: Exception) { false }

    override val duration: Int
        get() = try { mediaPlayer?.duration ?: 0 } catch (e: Exception) { 0 }

    override val currentPosition: Int
        get() = try { mediaPlayer?.currentPosition ?: 0 } catch (e: Exception) { 0 }

    override fun play(url: String) {
        try {
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(url)
                setOnPreparedListener {
                    it.start()
                    onPrepared?.invoke()
                }
                setOnCompletionListener {
                    onCompletion?.invoke()
                }
                setOnErrorListener { _, what, extra ->
                    onError?.invoke("Error: what=$what extra=$extra")
                    true
                }
                prepareAsync()
            }
        } catch (e: Exception) {
            Log.e("AudioPlayer", "play error: ${e.message}")
            onError?.invoke(e.message ?: "Unknown error")
        }
    }

    override fun pause() {
        try { mediaPlayer?.pause() } catch (e: Exception) { Log.e("AudioPlayer", "pause error", e) }
    }

    override fun stop() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.reset()
            }
        } catch (e: Exception) { Log.e("AudioPlayer", "stop error", e) }
    }

    override fun seekTo(positionMs: Int) {
        try { mediaPlayer?.seekTo(positionMs) } catch (e: Exception) { Log.e("AudioPlayer", "seek error", e) }
    }

    override fun release() {
        try {
            mediaPlayer?.release()
            mediaPlayer = null
        } catch (e: Exception) { Log.e("AudioPlayer", "release error", e) }
    }
}

actual fun createAudioPlayer(): AudioPlayer = AndroidAudioPlayer()
