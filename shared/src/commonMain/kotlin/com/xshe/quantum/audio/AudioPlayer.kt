package com.xshe.quantum.audio

interface AudioPlayer {
    val isPlaying: Boolean
    val duration: Int // milliseconds
    val currentPosition: Int // milliseconds

    fun play(url: String)
    fun pause()
    fun stop()

    /**
     * Stop local playback and discard the current media source.
     *
     * Use this when leaving a room: keeping a browser Audio element with the old
     * src loaded can let late media events or browser controls restart the track.
     * Platforms without a retained media source can fall back to [stop].
     */
    fun stopAndClear() {
        stop()
    }

    /**
     * Enable or disable local playback commands for the current room lifecycle.
     * Web implementations use this to reject late async media events after exit.
     */
    fun setPlaybackEnabled(enabled: Boolean) {}

    /**
     * 暂时禁止背景音乐启动，但保留当前媒体与位置。Android Service 用它把语音打断
     * 意图带过异步 prepare；其他平台由 ViewModel 守卫 SSE，默认无需额外处理。
     */
    fun setTemporarilyInterrupted(interrupted: Boolean) {}

    fun seekTo(positionMs: Int)
    fun release()

    /**
     * 后台预热音频源(不开始播放)。
     *
     * 首播延迟优化 Step 4:WasmJs 端进入房间后,SSE 推送首个 music_status 时
     * ViewModel 调本方法预热。Audio 元素 src + load() 后浏览器开始后台流式
     * 缓冲,等用户点 ▶ 时 readyState 已是 HAVE_FUTURE_DATA,点播 < 100ms。
     *
     * 不会触发 autoplay policy 拦截(没有 .play() 调用)。
     *
     * Android 端 no-op(ExoPlayer + Step 3 applyMusicStatusInternal 已预 prepare)。
     * Desktop(JVM) 端 no-op(mp3spi 同步打开 clip,无后台缓冲概念)。
     */
    fun prefetch(url: String) {}

    /**
     * 把当前房间信息同步到后端播放服务，避免 Service 从 prefs 恢复出陈旧房间。
     * Service 不可用时（冷启动）应为空操作。
     */
    fun syncRoom(host: String, room: String, user: String) {}

    /** Keep platform-native controls aligned with the room's shared playback queue. */
    fun syncPlaylist(
        playlist: List<com.xshe.quantum.model.PlaylistEntry>,
        playbackMode: com.xshe.quantum.model.PlaybackMode
    ) {}

    /**
     * 平台是否原生负责音乐同步（有独立的后台 Service 处理 SSE 和 MediaPlayer）。
     * Android: true  (MusicService OkHttp SSE 控制播放)
     * Web/iOS: false (ViewModel Ktor SSE 控制一切)
     */
    val handlesMusicSyncNatively: Boolean get() = false

    /**
     * 是否还需要用户手势才能开始播放。
     *
     * Web 端：浏览器 autoplay policy 拦截无用户交互的 `Audio.play()`。
     * Web 用户首次进入房间（被服务端 SSE 推送触发播放）时,即使 Audio 元素能
     * 加载完成,.play() 也会被拒绝并触发 onError,UI 闪一下"播放中"后回退成
     * "未播放"。返回 true 时,UI 应显示"▶ 点击开始播放"按钮,等用户主动
     * 点击后才真正响。
     *
     * 语义：true = 本地播放已就绪但等用户手势才响;false = 可自由播放。
     * Android 端始终返回 false（无 autoplay 限制）。
     */
    val needsUserGestureToStart: Boolean get() = false

    /**
     * 标记用户手势已被消费,清除 autoplay 限制。
     * ViewModel 在用户主动调 playTrack / togglePlayPause / requestRemotePlayback 时调用;
     * SSE 触发的 applyMusicStatus 不调。
     */
    fun markUserGestureConsumed() {}

    /**
     * SSE 回显抑制守卫：用于 ViewModel applyMusicStatus 时跳过本地正在进行的操作。
     *
     * Web 端：isSwitchingTrack 切歌期间、用户主动 seekTo 吸收窗口内返回 true，
     *        防止 SSE 推送把本地刚切/刚 seek 的位置覆盖回原值。
     * Android：始终 false —— MusicService 自己的 SSE 已经做过相同守卫,ViewModel 不再插手。
     * Desktop：始终 false —— mp3spi 没有异步缓冲概念,不需要此守卫。
     */
    fun shouldSuppressSync(): Boolean = false

    /**
     * 恢复当前曲目的本地播放（不重新 prepare，不切歌）。
     * 用于语音消息/录音打断音乐后的快速恢复：
     * - Android：调 MediaPlayer.start() + 通知服务器 isPlaying=true（MusicService.playPlayback）。
     * - WasmJs：直接调 HTML5 Audio.play()，不重新 load，不经过服务器。
     * - Desktop(JVM)：恢复当前 Clip，不重新下载音频。
     *
     * 注意：ViewModel.resumeMusicAfterVoice 会在 getMusicStatus 失败时调用本方法作为
     * 降级路径，因此非 Android 实现不应假设服务器会主动推送恢复事件。
     */
    fun resumePlayback() {}

    /** 服务端 SSE 推送音乐状态时回调（Android: MusicService SSE → ViewModel UI） */
    var onRemoteMusicStatus: ((com.xshe.quantum.model.MusicStatus) -> Unit)?

    var onPrepared: (() -> Unit)?
    var onCompletion: (() -> Unit)?
    var onError: ((String) -> Unit)?
}

expect fun createAudioPlayer(): AudioPlayer
