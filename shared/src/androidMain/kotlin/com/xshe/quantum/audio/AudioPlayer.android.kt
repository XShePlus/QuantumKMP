package com.xshe.quantum.audio

import android.util.Log
import com.xshe.quantum.ApplicationContextHolder
import com.xshe.quantum.service.MusicService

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
    private var fallbackPlayer: AndroidAudioPlayer? = null
    private var lastSyncedService: MusicService? = null
    private var cachedHost: String = ""
    private var cachedRoom: String = ""
    private var cachedUser: String = ""
    private var hasCachedRoomState: Boolean = false
    private var cachedPlaylist: List<com.xshe.quantum.model.PlaylistEntry> = emptyList()
    private var cachedPlaybackMode = com.xshe.quantum.model.PlaybackMode.SEQUENTIAL
    private var hasCachedPlaylistState: Boolean = false

    /**
     * 缓存的 ViewModel 回调。setter 可能在 MusicService.onCreate 之前调用，
     * 此时 servicePlayer 不存在，回调只写到 fallback。MusicService.onCreate
     * 完成后 servicePlayer 的 onCompletion/onError 等仍为 null，导致 ExoPlayer
     * 完成或出错时回调不触发。这里缓存所有 setter 值，每次 delegate 实际使用时
     * 通过 [syncCallbacksTo] 把缓存刷到 servicePlayer 上。
     */
    private var cachedOnRemoteMusicStatus: ((com.xshe.quantum.model.MusicStatus) -> Unit)? = null
    private var cachedOnPrepared: (() -> Unit)? = null
    private var cachedOnCompletion: (() -> Unit)? = null
    private var cachedOnError: ((String) -> Unit)? = null

    /**
     * 把缓存的回调刷到当前 delegate（servicePlayer 若可用），处理 setter 调用早于
     * MusicService.onCreate 的竞态。
     */
    private fun syncCallbacksTo(target: AudioPlayer) {
        target.onRemoteMusicStatus = cachedOnRemoteMusicStatus
        target.onPrepared = cachedOnPrepared
        target.onCompletion = cachedOnCompletion
        target.onError = cachedOnError
    }

    private fun fallback(): AndroidAudioPlayer {
        return fallbackPlayer ?: AndroidAudioPlayer().also {
            syncCallbacksTo(it)
            fallbackPlayer = it
        }
    }

    /**
     * Service 可能晚于 ViewModel 创建。首次发现新 Service 时补发已经缓存的房间信息，
     * 再释放冷启动播放器，后续所有控制命令都落到同一个 Service 播放器上。
     */
    private fun serviceDelegate(): AudioPlayer? {
        val service = ApplicationContextHolder.musicService ?: return null
        val target = service.servicePlayer
        syncCallbacksTo(target)
        if (lastSyncedService !== service) {
            if (hasCachedRoomState) {
                target.syncRoom(cachedHost, cachedRoom, cachedUser)
            }
            if (hasCachedPlaylistState) {
                target.syncPlaylist(cachedPlaylist, cachedPlaybackMode)
            }
            lastSyncedService = service
        }
        fallbackPlayer?.release()
        fallbackPlayer = null
        return target
    }

    private fun delegate(): AudioPlayer = serviceDelegate() ?: fallback()

    override val handlesMusicSyncNatively: Boolean get() = delegate().handlesMusicSyncNatively
    override val isPlaying: Boolean get() = delegate().isPlaying
    override val duration: Int get() = delegate().duration
    override val currentPosition: Int get() = delegate().currentPosition

    override fun play(url: String) {
        delegate().play(url)
    }

    override fun pause() = delegate().pause()
    override fun setTemporarilyInterrupted(interrupted: Boolean) =
        delegate().setTemporarilyInterrupted(interrupted)
    override fun resumePlayback() = delegate().resumePlayback()
    override fun stop() = delegate().stop()
    override fun seekTo(positionMs: Int) = delegate().seekTo(positionMs)
    override fun release() {
        serviceDelegate()?.release()
        fallbackPlayer?.release()
        fallbackPlayer = null
    }

    override fun syncRoom(host: String, room: String, user: String) {
        cachedHost = host
        cachedRoom = room
        cachedUser = user
        hasCachedRoomState = true
        val service = ApplicationContextHolder.musicService
        if (service != null) {
            val target = service.servicePlayer
            syncCallbacksTo(target)
            target.syncRoom(host, room, user)
            lastSyncedService = service
            fallbackPlayer?.release()
            fallbackPlayer = null
        } else {
            fallback().syncRoom(host, room, user)
        }
    }

    override fun syncPlaylist(
        playlist: List<com.xshe.quantum.model.PlaylistEntry>,
        playbackMode: com.xshe.quantum.model.PlaybackMode
    ) {
        cachedPlaylist = playlist
        cachedPlaybackMode = playbackMode
        hasCachedPlaylistState = true
        delegate().syncPlaylist(playlist, playbackMode)
    }

    override var onRemoteMusicStatus: ((com.xshe.quantum.model.MusicStatus) -> Unit)?
        get() = ApplicationContextHolder.musicService?.servicePlayer?.onRemoteMusicStatus
            ?: fallbackPlayer?.onRemoteMusicStatus
            ?: cachedOnRemoteMusicStatus
        set(value) {
            cachedOnRemoteMusicStatus = value
            fallbackPlayer?.onRemoteMusicStatus = value
            ApplicationContextHolder.musicService?.servicePlayer?.onRemoteMusicStatus = value
        }
    override var onPrepared: (() -> Unit)?
        get() = ApplicationContextHolder.musicService?.servicePlayer?.onPrepared
            ?: fallbackPlayer?.onPrepared
            ?: cachedOnPrepared
        set(value) {
            cachedOnPrepared = value
            fallbackPlayer?.onPrepared = value
            ApplicationContextHolder.musicService?.servicePlayer?.onPrepared = value
        }
    override var onCompletion: (() -> Unit)?
        get() = ApplicationContextHolder.musicService?.servicePlayer?.onCompletion
            ?: fallbackPlayer?.onCompletion
            ?: cachedOnCompletion
        set(value) {
            cachedOnCompletion = value
            fallbackPlayer?.onCompletion = value
            ApplicationContextHolder.musicService?.servicePlayer?.onCompletion = value
        }
    override var onError: ((String) -> Unit)?
        get() = ApplicationContextHolder.musicService?.servicePlayer?.onError
            ?: fallbackPlayer?.onError
            ?: cachedOnError
        set(value) {
            cachedOnError = value
            fallbackPlayer?.onError = value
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

    override fun resumePlayback() {
        try { exoPlayer?.start() } catch (e: Exception) { Log.e("AudioPlayer", "resume error", e) }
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
