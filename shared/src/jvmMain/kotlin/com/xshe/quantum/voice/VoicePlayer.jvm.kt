package com.xshe.quantum.voice

import java.io.BufferedInputStream
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.*

class JvmVoicePlayer : VoicePlayer {
    @Volatile private var clip: Clip? = null
    // 世代计数器：每次 play() 递增，background thread 用快照比对以检测是否已被抢占。
    // 解决 isStopped 布尔竞态：play(url2) 重置 isStopped=false 后 Thread1 仍可通过检测。
    private val generation = AtomicInteger(0)
    override val isPlaying: Boolean get() = clip?.isRunning == true

    override fun play(url: String, onDone: () -> Unit, onError: (String) -> Unit) {
        stop()
        val gen = generation.incrementAndGet()  // 本次播放的世代
        Thread {
            try {
                val stream = AudioSystem.getAudioInputStream(BufferedInputStream(URL(url).openStream()))
                val fmt = AudioFormat(AudioFormat.Encoding.PCM_SIGNED, stream.format.sampleRate,
                    16, stream.format.channels, stream.format.channels * 2, stream.format.sampleRate, false)
                val decoded = AudioSystem.getAudioInputStream(fmt, stream)
                val c = AudioSystem.getLine(DataLine.Info(Clip::class.java, fmt)) as Clip
                c.open(decoded)
                // 检查：openStream 阻塞期间是否有新 play() 或 stop() 调用
                if (generation.get() != gen) {
                    try { c.close() } catch (_: Exception) {}
                    return@Thread
                }
                c.addLineListener { e ->
                    if (e.type == LineEvent.Type.STOP && e.line === c && c.framePosition >= c.frameLength) {
                        clip = null; onDone()
                    }
                }
                clip = c
                // 赋值后再次检查，stop() 与 clip= 之间存在窗口
                if (generation.get() != gen) {
                    try { c.stop(); c.close() } catch (_: Exception) {}
                    return@Thread
                }
                c.start()
            } catch (e: Exception) {
                onError(e.message ?: "playback failed")
            }
        }.start()
    }

    override fun stop() {
        generation.incrementAndGet()  // 使所有进行中的 thread 世代检查失败
        try { clip?.run { stop(); close() } } catch (_: Exception) {}
        clip = null
    }

    override fun release() = stop()
}

actual fun createVoicePlayer(): VoicePlayer = JvmVoicePlayer()
