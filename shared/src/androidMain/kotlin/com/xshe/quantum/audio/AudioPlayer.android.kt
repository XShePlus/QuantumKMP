package com.xshe.quantum.audio

import android.util.Log
import com.xshe.quantum.ApplicationContextHolder

/**
 * AudioPlayer Android actual 实现。
 *
 * 返回 [BridgeAudioPlayer]：每次操作动态检查 MusicService 是否就绪。
 * 避免 `initialize()` 期间 MusicService 尚未启动时的竞态条件——
 * 若 `createAudioPlayer()` 在 Service.onCreate 前执行，ViewModel 将永远使用
 * 独立的 AndroidAudioPlayer，与前台服务的 MediaSession 完全脱节。
 */
actual fun createAudioPlayer(): AudioPlayer = BridgeAudioPlayer()

/**
 * 动态桥接：每次调用检查 [ApplicationContextHolder.musicService]，
 * 优先走 [ServiceAudioPlayer]→MusicService 的单例 ExoPlayerWrapper，
 * 冷启动早期降级为 [AndroidAudioPlayer]。
 *
 * 切换回 ServiceAudioPlayer 时自动释放降级播放器，避免双音频叠加。
 */
internal class BridgeAudioPlayer : AudioPlayer {
    private val fallback by lazy { AndroidAudioPlayer() }

    private val delegate: AudioPlayer
        get() = ApplicationContextHolder.musicService?.servicePlayer ?: fallback

    /**
     * 缓存的 ViewModel 回调。setter 可能在 MusicService.onCreate 之前调用，
     * 此时 servicePlayer 不存在，回调只写到 fallback。MusicService.onCreate
     * 完成后 servicePlayer 的 onCompletion/onError 等仍为 null，导致 ExoPlayer
     * 完成或出错时回调不触发。这里缓存所有 setter 值，每次 delegate 实际使用时
     * 通过 [syncCallbacksToDelegate] 把缓存刷到 servicePlayer 上。
     */
    private var cachedOnRemoteMusicStatus: ((com.xshe.quantum.model.MusicStatus) -> Unit)? = null
    private var cachedOnPrepared: (() -> Unit)? = null
    private var cachedOnCompletion: (() -> Unit)? = null
    private var cachedOnError: ((String) -> Unit)? = null

    /**
     * 把缓存的回调刷到当前 delegate（servicePlayer 若可用），处理 setter 调用早于
     * MusicService.onCreate 的竞态。
     */
    private fun syncCallbacksToDelegate() {
        val target = ApplicationContextHolder.musicService?.servicePlayer ?: return
        if (target.onRemoteMusicStatus == null) target.onRemoteMusicStatus = cachedOnRemoteMusicStatus
        if (target.onPrepared == null) target.onPrepared = cachedOnPrepared
        if (target.onCompletion == null) target.onCompletion = cachedOnCompletion
        if (target.onError == null) target.onError = cachedOnError
    }

    override val handlesMusicSyncNatively: Boolean get() = delegate.handlesMusicSyncNatively
    override val isPlaying: Boolean get() = delegate.isPlaying
    override val duration: Int get() = delegate.duration
    override val currentPosition: Int get() = delegate.currentPosition

    override fun play(url: String) {
        val d = delegate
        if (d !== fallback) {
            syncCallbacksToDelegate()
            fallback.release()  // 切回 Service 时释放降级播放器
        }
        d.play(url)
    }

    override fun pause() = delegate.pause()
    override fun stop() = delegate.stop()
    override fun seekTo(positionMs: Int) = delegate.seekTo(positionMs)
    override fun release() { delegate.release(); fallback.release() }
    override fun syncRoom(host: String, room: String, user: String) {
        // 优先同步到 MusicService（即使冷启动时 delegate 还不是它）
        val service = ApplicationContextHolder.musicService
        if (service != null) {
            syncCallbacksToDelegate()
            service.servicePlayer.syncRoom(host, room, user)
        } else {
            fallback.syncRoom(host, room, user)
        }
    }

    override var onRemoteMusicStatus: ((com.xshe.quantum.model.MusicStatus) -> Unit)?
        get() = delegate.onRemoteMusicStatus ?: fallback.onRemoteMusicStatus
        set(value) {
            cachedOnRemoteMusicStatus = value
            fallback.onRemoteMusicStatus = value
            ApplicationContextHolder.musicService?.servicePlayer?.onRemoteMusicStatus = value
        }
    override var onPrepared: (() -> Unit)?
        get() = delegate.onPrepared ?: fallback.onPrepared
        set(value) {
            cachedOnPrepared = value
            fallback.onPrepared = value
            ApplicationContextHolder.musicService?.servicePlayer?.onPrepared = value
        }
    override var onCompletion: (() -> Unit)?
        get() = delegate.onCompletion ?: fallback.onCompletion
        set(value) {
            cachedOnCompletion = value
            fallback.onCompletion = value
            ApplicationContextHolder.musicService?.servicePlayer?.onCompletion = value
        }
    override var onError: ((String) -> Unit)?
        get() = delegate.onError ?: fallback.onError
        set(value) {
            cachedOnError = value
            fallback.onError = value
            ApplicationContextHolder.musicService?.servicePlayer?.onError = value
        }
}

/**
 * 冷启动降级实现：自己持有 ExoPlayerWrapper，不接入 MediaSession / 通知 / WakeLock。
 * 仅在 [MusicService] 还未就绪时使用。
 */
internal class AndroidAudioPlayer : AudioPlayer {
    private var exoPlayer: ExoPlayerWrapper? = null

    override var onRemoteMusicStatus: ((com.xshe.quantum.model.MusicStatus) -> Unit)? = null
    override var onPrepared: (() -> Unit)? = null
    override var onCompletion: (() -> Unit)? = null
    override var onError: ((String) -> Unit)? = null

    // Android 无浏览器 autoplay 限制,gesture 接口 no-op
    override val needsUserGestureToStart: Boolean get() = false
    override fun markUserGestureConsumed() {}

    override val isPlaying: Boolean
        get() = exoPlayer?.isPlaying() ?: false

    override val duration: Int
        get() = exoPlayer?.getDuration() ?: 0

    override val currentPosition: Int
        get() = exoPlayer?.getCurrentPosition() ?: 0

    @Synchronized
    override fun play(url: String) {
        try {
            exoPlayer?.release()
            val player = ExoPlayerWrapper(ApplicationContextHolder.context)
            exoPlayer = player
            player.onPrepared = {
                player.start()
                onPrepared?.invoke()
            }
            player.onCompletion = { onCompletion?.invoke() }
            player.onError = { what, extra ->
                onError?.invoke("ExoPlayer error: what=$what extra=$extra")
                true
            }
            player.setDataSource(url)
            player.prepareAsync()
        } catch (e: Exception) {
            Log.e("AudioPlayer", "play error: ${e.message}")
            onError?.invoke(e.message ?: "Unknown error")
        }
    }

    override fun pause() {
        try { exoPlayer?.pause() } catch (e: Exception) { Log.e("AudioPlayer", "pause error", e) }
    }

    override fun stop() {
        try {
            exoPlayer?.let {
                if (it.isPlaying()) it.stop()
                it.reset()
            }
        } catch (e: Exception) { Log.e("AudioPlayer", "stop error", e) }
    }

    override fun seekTo(positionMs: Int) {
        try { exoPlayer?.seekTo(positionMs) } catch (e: Exception) { Log.e("AudioPlayer", "seek error", e) }
    }

    override fun release() {
        try {
            exoPlayer?.release()
            exoPlayer = null
        } catch (e: Exception) { Log.e("AudioPlayer", "release error", e) }
    }

    override fun syncRoom(host: String, room: String, user: String) {
        // 冷启动降级：未接入 MusicService，无可同步目标
    }
}
