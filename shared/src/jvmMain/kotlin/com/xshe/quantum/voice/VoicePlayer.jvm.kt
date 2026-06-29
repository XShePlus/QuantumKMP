package com.xshe.quantum.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.net.URL
import javax.sound.sampled.*

class JvmVoicePlayer : VoicePlayer {
    @Volatile private var clip: Clip? = null
    override val isPlaying: Boolean get() = clip?.isRunning == true

    override fun play(url: String, onDone: () -> Unit, onError: (String) -> Unit) {
        stop()
        Thread {
            try {
                val stream = AudioSystem.getAudioInputStream(BufferedInputStream(URL(url).openStream()))
                val fmt = AudioFormat(AudioFormat.Encoding.PCM_SIGNED, stream.format.sampleRate,
                    16, stream.format.channels, stream.format.channels * 2, stream.format.sampleRate, false)
                val decoded = AudioSystem.getAudioInputStream(fmt, stream)
                val c = AudioSystem.getLine(DataLine.Info(Clip::class.java, fmt)) as Clip
                c.open(decoded)
                c.addLineListener { e ->
                    if (e.type == LineEvent.Type.STOP && e.line === c && c.framePosition >= c.frameLength) {
                        clip = null; onDone()
                    }
                }
                clip = c
                c.start()
            } catch (e: Exception) {
                onError(e.message ?: "playback failed")
            }
        }.start()
    }

    override fun stop() {
        try { clip?.run { stop(); close() } } catch (_: Exception) {}
        clip = null
    }

    override fun release() = stop()
}

actual fun createVoicePlayer(): VoicePlayer = JvmVoicePlayer()
