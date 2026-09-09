package com.xshe.quantum.service

import com.xshe.quantum.audio.AudioPlayer

/**
 * 桥接：将 commonMain 的 [AudioPlayer] 接口映射到 [MusicService] 持有的单例 MediaPlayer。
 *
 * 调用方传入的 url 形如：
 *   • 房间音乐：`{host}/api/stream/{encodedRoom}/{encodedFile}`
 *   • 示例音乐：`{host}/api/stream_example/{encodedFile}`
 *
 * 此处通过 URL 路径判断 isExample 并反解 fileName，再委托 [MusicService.playTrack]
 * 进入串行化的 playerScope。
 */
class ServiceAudioPlayer internal constructor(
    private val service: MusicService
) : AudioPlayer {
    override val handlesMusicSyncNatively: Boolean = true
    override var onRemoteMusicStatus: ((com.xshe.quantum.model.MusicStatus) -> Unit)? = null
    override var onPrepared: (() -> Unit)? = null
    override var onCompletion: (() -> Unit)? = null
    override var onError: ((String) -> Unit)? = null

    // Android 无浏览器 autoplay 限制,gesture 接口 no-op
    override val needsUserGestureToStart: Boolean get() = false
    override fun markUserGestureConsumed() {}

    override val isPlaying: Boolean
        get() = service.isEffectivelyPlaying()

    override val duration: Int
        get() = service.currentBestDurationMs()

    override val currentPosition: Int
        get() = service.currentBestPositionMs()

    override fun play(url: String) {
        val isExample = url.contains("/api/stream_example/")
        val raw = url.substringAfterLast("/")
        val fileName = try {
            java.net.URLDecoder.decode(raw, "UTF-8")
        } catch (_: Exception) {
            raw
        }
        if (fileName.isBlank()) {
            onError?.invoke("无法从 URL 解析文件名: $url")
            return
        }
        service.playTrack(fileName, isExample)
    }

    override fun pause() {
        service.pausePlayback()
    }

    override fun setTemporarilyInterrupted(interrupted: Boolean) {
        service.setPlaybackInterrupted(interrupted)
    }

    override fun resumePlayback() {
        service.resumePlaybackAfterVoice()
    }

    override fun stop() {
        service.stopMusic()
    }

    override fun seekTo(positionMs: Int) {
        // Service 会在 Error/Preparing 等不可读状态下缓存 pending seek，
        // 准备完成后再应用，避免拖动进度被直接丢弃或上报成 0。
        service.seekTo(positionMs)
    }

    override fun release() {
        // Service 持有 MediaPlayer 生命周期，无需在此释放
    }

    override fun syncRoom(host: String, room: String, user: String) {
        // 同步 bug 修复：原实现无论 join 还是 exit 都调用 setHasJoinedRoom(true)，
        // 导致 exitRoom("","","") 流程中 setRoomInfo 已经把 hasJoinedRoom=false 并 stop SSE/ProgressSync，
        // 紧接着 setHasJoinedRoom(true) 看见 sseCall==null 又 startSSE() + startProgressSync()，
        // 让退出的房间继续驱动本机播放并上报进度。当前 host/room 实际为 join 才置 true。
        val isJoin = host.isNotBlank() && room.isNotBlank() && room != "null"
        service.setRoomInfo(host, room, user)
        service.setHasJoinedRoom(isJoin)
    }

    override fun syncPlaylist(
        playlist: List<com.xshe.quantum.model.PlaylistEntry>,
        playbackMode: com.xshe.quantum.model.PlaybackMode
    ) {
        service.setPlaylistState(playlist, playbackMode)
    }
}
