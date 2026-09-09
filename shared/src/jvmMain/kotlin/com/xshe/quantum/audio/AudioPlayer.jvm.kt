package com.xshe.quantum.audio

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    // 同步 bug 修复：play() 原来用 scope.launch(Dispatchers.IO) 直接跑，
    // 快速连续两次切歌（user 双击 playNext）会并发跑两个 coroutine：
    // 两者都调 releaseClip()，都开 audio stream，最后互相覆盖 clip = newClip。
    // 旧 clip 没被 close() 仍在播音——user 同时听到两首叠加；旧 clip 的
    // addLineListener 还会被 fire，错误地拿新 clip 的 framePosition/frameLength
    // 比对，误报 onCompletion。用 Mutex 把整段 play body 串行化，新 play 排队
    // 等待旧 play 完全完成（包含 start()）再开始。
    private val playMutex = Mutex()

    // Desktop 没有浏览器 autoplay 限制，gesture 接口是 no-op
    override val needsUserGestureToStart: Boolean get() = false
    override fun markUserGestureConsumed() {}

    override var onRemoteMusicStatus: ((com.xshe.quantum.model.MusicStatus) -> Unit)? = null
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
            playMutex.withLock {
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
                            // 同步 bug 修复：listener 是针对 newClip 注册的，但暂停操作
                            // 也会触发 STOP 事件。原来用 `!isPausedState` 区分"自然结束
                            // vs 用户暂停"，但 listener 拿 `clip`（当前最新的 clip）做判断，
                            // 切歌后 listener 仍属于旧 clip，对比的状态却是新 clip 的——
                            // 当新 clip 暂停时（!isPausedState=false），listener 拿到
                            // false 不再 onCompletion，但旧 clip 的 LineListener 对象本身
                            // 仍挂在旧 clip 上，旧的 addLineListener 闭包用 event.line
                            // 即可识别自己是不是触发源。
                            if (event.line !== c) return@addLineListener
                            if (c.framePosition >= c.frameLength) {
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
    }

    override fun pause() {
        try {
            clip?.stop()
            isPausedState = true
        } catch (e: Exception) {
            onError?.invoke(e.message ?: "Pause error")
        }
    }

    override fun resumePlayback() {
        try {
            val current = clip ?: return
            isPausedState = false
            playingState = true
            current.start()
        } catch (e: Exception) {
            onError?.invoke(e.message ?: "Resume error")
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
