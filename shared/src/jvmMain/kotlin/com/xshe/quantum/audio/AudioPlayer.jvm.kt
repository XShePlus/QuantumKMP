package com.xshe.quantum.audio

import kotlinx.coroutines.*
import java.io.BufferedInputStream
import java.net.URL
import javax.sound.sampled.*

class JvmAudioPlayer : AudioPlayer {
    private var clip: Clip? = null
    private var audioFormat: AudioFormat? = null
    private var totalFrames: Long = 0
    private var isPausedState = false
    private var playingState = false
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override var onPrepared: (() -> Unit)? = null
    override var onCompletion: (() -> Unit)? = null
    override var onError: ((String) -> Unit)? = null

    override val isPlaying: Boolean
        get() = playingState && !isPausedState

    override val duration: Int
        get() {
            val format = audioFormat ?: return 0
            val frames = totalFrames
            if (frames <= 0 || format.frameRate <= 0f) return 0
            return ((frames / format.frameRate) * 1000).toInt()
        }

    override val currentPosition: Int
        get() {
            val c = clip ?: return 0
            return try {
                (c.microsecondPosition / 1000).toInt()
            } catch (e: Exception) { 0 }
        }

    override fun play(url: String) {
        scope.launch {
            try {
                releaseClip()

                val audioStream = AudioSystem.getAudioInputStream(BufferedInputStream(URL(url).openStream()))
                val baseFormat = audioStream.format
                val decodedFormat = AudioFormat(
                    AudioFormat.Encoding.PCM_SIGNED,
                    baseFormat.sampleRate,
                    16,
                    baseFormat.channels,
                    baseFormat.channels * 2,
                    baseFormat.sampleRate,
                    false
                )
                val decodedStream = AudioSystem.getAudioInputStream(decodedFormat, audioStream)

                val newClip = AudioSystem.getLine(DataLine.Info(Clip::class.java, decodedFormat)) as Clip
                newClip.open(decodedStream)
                totalFrames = newClip.frameLength.toLong()
                audioFormat = decodedFormat

                newClip.addLineListener { event ->
                    if (event.type == LineEvent.Type.STOP) {
                        val c = clip ?: return@addLineListener
                        if (!isPausedState && c.framePosition >= c.frameLength) {
                            c.framePosition = 0
                            isPausedState = false
                            playingState = false
                            onCompletion?.invoke()
                        }
                    }
                }

                clip = newClip
                isPausedState = false
                playingState = true
                newClip.start()

                withContext(Dispatchers.Main) {
                    onPrepared?.invoke()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onError?.invoke(e.message ?: "Unknown playback error")
                }
            }
        }
    }

    override fun pause() {
        try {
            clip?.stop()
            isPausedState = true
        } catch (e: Exception) {
            onError?.invoke(e.message ?: "Pause error")
        }
    }

    override fun stop() {
        try {
            clip?.let {
                it.stop()
                it.framePosition = 0
            }
            isPausedState = false
            playingState = false
        } catch (e: Exception) {
            onError?.invoke(e.message ?: "Stop error")
        }
    }

    override fun seekTo(positionMs: Int) {
        try {
            clip?.microsecondPosition = positionMs * 1000L
        } catch (e: Exception) {
            onError?.invoke(e.message ?: "Seek error")
        }
    }

    override fun release() {
        scope.cancel()
        releaseClip()
    }

    private fun releaseClip() {
        try {
            clip?.close()
            clip = null
            audioFormat = null
            totalFrames = 0
            isPausedState = false
        } catch (_: Exception) {}
    }
}

actual fun createAudioPlayer(): AudioPlayer = JvmAudioPlayer()
