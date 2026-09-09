package com.xshe.quantum.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.xshe.quantum.ApplicationContextHolder
import com.xshe.quantum.api.QuantumApi
import com.xshe.quantum.audio.ExoPlayerWrapper
import com.xshe.quantum.model.MusicStatus
import com.xshe.quantum.model.PlaybackMode
import com.xshe.quantum.model.PlaylistEntry
import com.xshe.quantum.shared.R
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * MusicService — 前台音乐播放服务（KMP 版）
 *
 * 完整移植自原 Quantum Android 端 MusicService.kt：
 * - MediaPlayer + MediaSessionCompat + MediaStyle 通知 + WakeLock + START_STICKY
 * - OkHttp SSE 长连接（指数退避）— 仅用于后台驱动 chat 通知，UI 状态由 ViewModel Ktor SSE 处理
 * - WorkManager 15min 兜底
 * - 专辑封面内存 LRU + 磁盘缓存
 * - 协程串行化 MediaPlayer 操作（lastPlayJob + cancelAndJoin 修复原 SupervisorJob 自杀 bug）
 *
 * `servicePlayer: ServiceAudioPlayer` 实现 commonMain 的 `AudioPlayer` 接口，
 * 由 `createAudioPlayer()` actual 实现优先返回，使 ViewModel 透明使用前台服务持有的 MediaPlayer。
 */
class MusicService : Service() {

    // ── 运行标志 ──────────────────────────────────────────────────────────────

    @Volatile
    private var isRunning = true

    // ── 播放器与会话 ──────────────────────────────────────────────────────────

    private val binder = MusicBinder()

    var mediaPlayer: ExoPlayerWrapper? = null
        private set

    /**
     * 播放操作协程作用域 —— 所有 ExoPlayer API 调用都在此串行。
     *
     * 历史:旧版用 Dispatchers.IO,因为 [android.media.MediaPlayer] 是线程无关的,
     * 在 IO 线程 setDataSource/prepareAsync 安全。
     * Step 2 迁到 ExoPlayer 后:[androidx.media3.exoplayer.ExoPlayer] 强校验
     * 访问线程(verifyApplicationThread),所有 API 必须主线程调用,否则抛
     * "Player is accessed on the wrong thread" IllegalStateException。
     * 改为 Dispatchers.Main(用 .immediate 避免不必要切换)。
     */
    private val playerScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    /** 主线程协程作用域，用于通知刷新和服务器回报 */
    private val mainScope = MainScope()

    /** 后台 API 调用作用域 */
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * 周期性进度上报任务（5s）。仅在已加入房间且正在播放时上报本地 currentPosition，
     * 对应 Web ViewModel.progressSyncJob 的行为。
     *
     * 同步 bug 修复：原 MusicService 只在 play/pause/seek/complete 时上报 + 15min WorkManager
     * 兜底，导致混合房间（Web + Android）中 Android 端播放过程中服务端 current_music_time
     * 长期停留在上次手动操作的时间点，新加入的客户端会被初始 SSE 推到陈旧时间。
     * 加上 5s 周期上报后，服务端始终持有最新时间，所有客户端 SSE 初始状态正确。
     */
    private var progressSyncJob: Job? = null
    private val PROGRESS_SYNC_INTERVAL_MS = 5_000L
    private var lastReportedPositionSec = -1

    /**
     * 最近一次播放任务，新任务先 cancelAndJoin 旧任务再执行，保证串行。
     * 修复原 bug: `playerScope.coroutineContext[Job]?.cancel()` 会取消整个 SupervisorJob
     * 导致后续 launch 全部失效。
     */
    @Volatile
    private var lastPlayJob: Job? = null

    /**
     * 追踪 prepareAsync 的 native 层生命周期。
     * cancelAndJoin 只能取消协程——prepareAsync 返回后 native 层仍在异步准备。
     * reset() 之前必须 join 此 Job，否则撞上 Preparing 状态 → IllegalStateException (-38)。
     */
    private var prepareJob: Job? = null

    private lateinit var mediaSession: MediaSessionCompat

    // ── 房间与播放状态 ────────────────────────────────────────────────────────

    private var hostName: String = ""
    private var roomName: String = ""
    private var userName: String = ""

    var currentPlayingTrack: String = ""
        private set

    private var isPlayingExample: Boolean = false

    private var lastManualActionTime: Long = 0L
    private val MANUAL_COOLDOWN = 3000L

    var playList: List<PlaylistEntry> = emptyList()
        private set
    var playbackMode: PlaybackMode = PlaybackMode.SEQUENTIAL
        private set

    @Volatile
    var isSwitchingTrack: Boolean = false

    private var lastUpdateMediaSessionTime: Long = 0L
    private val UPDATE_MEDIA_SESSION_THROTTLE = 200L
    private var lastMediaSessionPositionMs: Long = 0L
    private var lastMediaSessionDurationMs: Long = 0L
    private var lastMediaSessionIsPlaying: Boolean = false
    private var pendingLocalSeekTargetMs: Int = -1
    private var pendingLocalSeekTrack: String = ""
    private var pendingLocalSeekIsExample: Boolean = false
    private var pendingPlaybackPaused: Boolean? = null
    private var playbackInterrupted: Boolean = false

    /**
     * 冷启动自动播放抑制。
     *
     * bug 修复：登录后概率性自动播放上次退出时的音乐。冷启动时 onCreate 从 prefs 恢复
     * 上次房间并 startSSE，服务端初始 music_status 若为「playing」，applyMusicStatusInternal
     * 会 seekTo+start 自动开播——但此时 UI 侧 ViewModel 是全新的、用户根本没进任何房间
     * (isCanSelected=true)。Web 端没有后台服务，只有用户显式进房后才跟随播放，行为不一致。
     *
     * 置 true 时：SSE/兜底同步仍会「预 prepare」曲目（点 ▶ 秒开），但**不 auto-start**，
     * 等价于把远端「playing」当「paused」处理。任何显式用户意图
     * （进房 setHasJoinedRoom(true) / 点播放 / 通知栏播放 / seek）都会清除它，恢复跨端跟随。
     */
    @Volatile
    private var suppressAutoResume: Boolean = false

    /**
     * 「可疑零点」守卫状态 —— 与 Web 端 [QuantumViewModel.shouldIgnoreSuspectZeroMusicStatus]
     * 对齐。混合房间里服务端偶发把同一曲目的 current_music_time 短暂回退到 0
     * （某客户端刚进房尚未上报 / 竞态覆盖），若本机正在播且已过 3s，
     * applyMusicStatusInternal 的同曲目分支会据此 seekTo(0)，把正在听的歌拽回开头。
     * 记录最近一次「非零」状态，用来识别并忽略这种可疑回退。
     */
    private var lastNonZeroStatusTrack = ""
    private var lastNonZeroStatusIsExample = false
    private var lastNonZeroStatusTimeSec = 0
    private var lastNonZeroStatusWallTime = 0L
    private var lastAcceptedStatusUpdateTime = 0L
    private val SUSPECT_ZERO_STATUS_WINDOW_MS = 5_000L

    @Volatile
    private var lastApplyMusicStatusTime = 0L
    // 同步 bug 修复：原 2000ms 节流导致 Web→Android 路径下 Web 用户拖动进度条
    // (服务端 push sTime=30s) 后,2s 内 OkHttp SSE 反复 push 的同曲调节流被挡掉,
    // 第一次 apply 完成双向 seek 到 30s,后续 2s 内无法响应手机端继续播放的进度
    // 上报回流（如手机端在 100s 时 Web 拖到 30s,Web→Android 后 Android 跳到 30s
    // 继续播,5s 上报回流 35s 应立即应用而不是再等 2s）。
    private val APPLY_MUSIC_THROTTLE = 500L

    /** 最近一次 MediaPlayer 错误时间，错误后 5s 内不重试同一 URL（避免 1s 轮询反馈循环） */
    @Volatile
    private var lastErrorTime = 0L
    private val ERROR_BACKOFF = 5_000L

    /**
     * 标记 MediaPlayer 处于 Error 状态。
     * updateMediaSession 等读取型调用必须检查此标志并跳过 getDuration/getCurrentPosition，
     * 否则在 Error 状态上调用这些方法会再次触发 OnErrorListener（-38），
     * 引发 updateMediaSession → getDuration → OnErrorListener → updateMediaSession 的死循环。
     * 下一次 playTrack / applyMusicStatusInternal 走 reset 路径时会清除此标志。
     */
    @Volatile
    private var mediaPlayerInError: Boolean = false

    /**
     * 标记 MediaPlayer 处于"过渡态"：reset/setDataSource/prepareAsync 进行中，
     * 或 OnPrepared 尚未触发。任何读取型调用（getDuration/getCurrentPosition/isPlaying）
     * 在此期间都应跳过——状态机仅在 Prepared/Started/Paused/PlaybackCompleted 才允许读取。
     * 错误地在 Idle/Initialized 状态调用 getDuration 同样会触发 OnErrorListener（-38），
     * 引发与 mediaPlayerInError 相同的读→错误→读死循环。
     */
    @Volatile
    private var mediaPlayerInTransientState: Boolean = false

    /**
     * 追踪播放器是否曾经完成过 prepare（由 OnPreparedListener 置 true）。
     * Idle 状态下 getDuration/getCurrentPosition/isPlaying/start 均非法，
     * 会触发 -38——第一次 prepare 前必须跳过所有读取和 start() 操作。
     */
    @Volatile
    private var playerEverPrepared: Boolean = false

    /**
     * 综合判断：ExoPlayerWrapper 当前是否处于可安全读取状态。
     * 任意一个不安全标志为 true 都返回 false。
     */
    private fun canReadMediaPlayer(): Boolean =
        playerEverPrepared && !mediaPlayerInError && !mediaPlayerInTransientState && mediaPlayer != null

    /**
     * 给 [ServiceAudioPlayer] 等同包调用方使用的安全读取守卫。
     * 比 [canReadMediaPlayer] 暴露更广——ServiceAudioPlayer 必须能在 Error/Idle 状态
     * 安全地"询问"当前状态（不能调 getDuration/getCurrentPosition/isPlaying，但
     * 可以直接走 service.playTrack/pausePlayback 等高层方法）。
     */
    internal fun isMediaPlayerReadable(): Boolean = canReadMediaPlayer()

    /** 安全读取 duration（毫秒），不可读时返回 0——不会触发 ExoPlayer 错误反馈。 */
    internal fun safeDurationMs(): Long {
        return try {
            if (!canReadMediaPlayer()) return 0L
            (mediaPlayer?.getDuration() ?: 0).toLong()
        } catch (e: Exception) {
            Log.e("MusicService", "safeDurationMs error: ${e.message}")
            mediaPlayerInError = true
            0L
        }
    }

    /** 安全读取 currentPosition（毫秒），不可读时返回 0——不会触发 ExoPlayer 错误反馈。 */
    internal fun safeCurrentPositionMs(): Int {
        return try {
            if (!canReadMediaPlayer()) return 0
            mediaPlayer?.getCurrentPosition() ?: 0
        } catch (e: Exception) {
            Log.e("MusicService", "safeCurrentPositionMs error: ${e.message}")
            mediaPlayerInError = true
            0
        }
    }

    /** 安全读取 isPlaying，不可读时返回 false——不会触发 ExoPlayer 错误反馈。 */
    internal fun safeIsPlaying(): Boolean {
        return try {
            if (!canReadMediaPlayer()) return false
            mediaPlayer?.isPlaying() == true
        } catch (e: Exception) {
            Log.e("MusicService", "safeIsPlaying error: ${e.message}")
            mediaPlayerInError = true
            false
        }
    }

    internal fun currentBestPositionMs(): Int {
        if (pendingSeekAppliesToCurrentTrack()) return pendingLocalSeekTargetMs
        if (canReadMediaPlayer()) return safeCurrentPositionMs()
        return lastMediaSessionPositionMs.toInt().coerceAtLeast(0)
    }

    internal fun currentBestDurationMs(): Int {
        if (canReadMediaPlayer()) return safeDurationMs().toInt()
        return lastMediaSessionDurationMs.toInt().coerceAtLeast(0)
    }

    private fun currentBestPositionSec(): Int = currentBestPositionMs() / 1000

    private fun rememberMediaSessionProgress(positionMs: Int, durationMs: Int = -1) {
        lastMediaSessionPositionMs = positionMs.coerceAtLeast(0).toLong()
        if (durationMs > 0) lastMediaSessionDurationMs = durationMs.toLong()
    }

    private fun rememberPendingSeek(positionMs: Int, isPlaying: Boolean = lastMediaSessionIsPlaying) {
        pendingLocalSeekTargetMs = positionMs.coerceAtLeast(0)
        pendingLocalSeekTrack = currentPlayingTrack
        pendingLocalSeekIsExample = isPlayingExample
        rememberMediaSessionProgress(pendingLocalSeekTargetMs)
        updateMediaSession(isPlaying, force = true)
    }

    private fun consumePendingSeek(defaultPositionMs: Int): Int {
        val target = if (pendingSeekAppliesToCurrentTrack()) pendingLocalSeekTargetMs else defaultPositionMs
        clearPendingSeek()
        rememberMediaSessionProgress(target)
        return target
    }

    private fun pendingSeekAppliesToCurrentTrack(): Boolean =
        pendingLocalSeekTargetMs >= 0 &&
                pendingLocalSeekTrack == currentPlayingTrack &&
                pendingLocalSeekIsExample == isPlayingExample

    private fun clearPendingSeek() {
        pendingLocalSeekTargetMs = -1
        pendingLocalSeekTrack = ""
        pendingLocalSeekIsExample = false
    }

    private fun resetMediaSessionProgress(positionMs: Int = 0) {
        lastMediaSessionPositionMs = positionMs.coerceAtLeast(0).toLong()
        lastMediaSessionDurationMs = 0L
        clearPendingSeek()
    }

    internal fun isEffectivelyPlaying(): Boolean {
        if (canReadMediaPlayer()) return safeIsPlaying()
        pendingPlaybackPaused?.let { return !it }
        return lastMediaSessionIsPlaying
    }

    private fun setPendingPlaybackPaused(paused: Boolean) {
        pendingPlaybackPaused = paused
        lastMediaSessionIsPlaying = !paused
    }

    private fun consumePendingPlaybackPaused(defaultPaused: Boolean): Boolean {
        val paused = pendingPlaybackPaused ?: defaultPaused
        pendingPlaybackPaused = null
        lastMediaSessionIsPlaying = !paused
        return paused
    }

    /** 曲目播放完毕的回调（由 ServiceAudioPlayer / ViewModel 注入） */
    var onTrackCompletedCallback: ((String) -> Unit)? = null

    // ── 系统资源 ──────────────────────────────────────────────────────────────

    private var wakeLock: PowerManager.WakeLock? = null
    private var currentAlbumArt: Bitmap? = null

    @Volatile
    private var hasJoinedRoom: Boolean = false

    // ── SSE ───────────────────────────────────────────────────────────────────

    @Volatile
    private var sseCall: okhttp3.Call? = null

    @Volatile
    private var sseReconnectDelay = 2000L

    private val sseHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var sseStopped = false

    /**
     * 共享 OkHttp 池 —— SSE / 音频 / 封面 走同一连接池,DNS+TCP+TLS 握手状态复用。
     *
     * 历史:旧版 MediaPlayer 内部用独立的 MediaHTTPConnection,与项目 OkHttp 池不共享,
     * 预热 HEAD 请求完全无效。Step 2 迁移到 ExoPlayer + OkHttpDataSource 后,音频字节
     * 走 sseHttpClient 池,预热改为通过 ExoPlayer 自动的预 prepare 完成(见
     * applyMusicStatusInternal 的 onPrepared 处理,Step 3)。
     *
     * 读超时差异化:
     * - sseHttpClient(0=infinite)用于长流(SSE + ExoPlayer 音频)
     * - coverHttpClient(30s)用于短请求(封面 GET,挂死时及时超时)
     *
     * 池共享:两个 client 显式共享同一 [okhttp3.Dispatcher] 实例,内部连接池
     * (ConnectionPool) 跨 client 复用,host 的 TCP+TLS 握手状态保留。
     */
    private val sharedDispatcher: okhttp3.Dispatcher by lazy { okhttp3.Dispatcher() }

    private val sseHttpClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .dispatcher(sharedDispatcher)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    private val coverHttpClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .dispatcher(sharedDispatcher)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    // ── AudioPlayer 桥接 ──────────────────────────────────────────────────────

    val servicePlayer: ServiceAudioPlayer by lazy { ServiceAudioPlayer(this) }

    private val json = Json { ignoreUnknownKeys = true }

    // ── 静态成员 ──────────────────────────────────────────────────────────────

    companion object {
        const val ACTION_NEXT = "com.xshe.quantum.NEXT"
        const val ACTION_PREVIOUS = "com.xshe.quantum.PREVIOUS"
        const val ACTION_PLAY = "com.xshe.quantum.PLAY"
        const val ACTION_PAUSE = "com.xshe.quantum.PAUSE"
        const val ACTION_PLAY_PAUSE = "com.xshe.quantum.PLAY_PAUSE"
        const val ACTION_STOP = "com.xshe.quantum.STOP"

        private const val NOTIFICATION_ID = 1
        private const val MUSIC_CHANNEL_ID = "MUSIC_CHANNEL"
        private const val MESSAGE_CHANNEL_ID = "MESSAGE_CHANNEL"
        private const val PREFS_NAME = "music_service"

        @Volatile
        private var instance: MusicService? = null

        @JvmStatic
        fun getInstance(): MusicService? = instance

        @Volatile
        var isActivityVisible: Boolean = false
    }

    // =========================================================================
    // 生命周期
    // =========================================================================

    override fun onCreate() {
        super.onCreate()
        instance = this
        ApplicationContextHolder.musicService = this

        // 同步 bug 修复：原版在此直接 getSharedPreferences().getString() —— 第一次
        // 读 prefs 是同步磁盘 I/O,弱机上 100-300ms,把 Activity 第一帧绘制往后推。
        // MusicService.onCreate 与 MainActivity.onCreate 共享主线程,startForegroundService
        // 触发 Service.onCreate → 阻塞 → Activity 后续 setContent 也排在该队列后面。
        // 拆分：onCreate 只做"启动必须同步"的轻量事(分配 ExoPlayerWrapper / 创建通知通道 /
        // 初始化 MediaSession),prefs 读取与条件性的 SSE 恢复放到 ioScope 后台跑。
        // 第一帧能立刻画出来,后台读完 prefs 再恢复房间状态,用户在 UI 上感知不到延迟。
        // 注:ExoPlayerWrapper 内部用 ExoPlayer.Builder 默认音频属性(USAGE_MEDIA + MUSIC),
        // 旧版 MediaPlayer 的 AudioAttributes 字段已不再需要。

        mediaPlayer = ExoPlayerWrapper(
            this,
            // 复用 sseHttpClient 池 —— ExoPlayer 通过 OkHttpDataSource 走同一 socket
            // 池,DNS+TCP+TLS 握手与 SSE 共享,告别 MediaPlayer 内部独立 MediaHTTPConnection。
            sseHttpClient
        )

        createNotificationChannel()
        createMessageNotificationChannel()
        initMediaSession()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "quantum:MusicSyncWakeLock"
        ).apply {
            setReferenceCounted(false)
        }

        // 异步读取 prefs 后决定是否恢复房间
        ioScope.launch {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val restoredHost = prefs.getString("host", "") ?: ""
            val restoredRoom = prefs.getString("room", "") ?: ""
            val restoredUser = prefs.getString("user", "") ?: ""
            // 字段写入必须在主线程 —— startSSE / startProgressSync / warmupAudioSession
            // 全部依赖 hostName/roomName/userName,后续 UI 也会读这些字段。回主线程刷一次。
            mainScope.launch {
                hostName = restoredHost
                roomName = restoredRoom
                userName = restoredUser
                if (hostName.isNotBlank() && roomName.isNotBlank() && roomName != "null") {
                    hasJoinedRoom = true
                    // bug 修复：冷启动恢复的房间不得自动开播上次退出时的音乐。
                    // 抑制自动 resume——曲目仍会预 prepare（点 ▶ 秒开），但等用户显式操作
                    // (进房 / 点播放 / 通知栏) 才真正出声。见 [[suppressAutoResume]]。
                    suppressAutoResume = true
                    sseStopped = false
                    sseHandler.postDelayed({ startSSE() }, 500L)
                    Log.d("MusicService", "SSE restored (auto-resume suppressed): room=$roomName host=$hostName")
                    startProgressSync()
                    // 预热由 ExoPlayer 在 applyMusicStatusInternal 中完成
                    // (Step 3):SSE 推送首个 music_status 时 setDataSource + prepare,
                    // 音频字节走 sseHttpClient 池与 SSE 共享 DNS+TCP+TLS。
                    // 旧的 warmupAudioSession HEAD 请求已无必要,见 [[quick-play-optimization]]。
                }
            }
        }

        startWorkManagerSync()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 必须在 5s 内 startForeground，避免 ANR
        // 用 safeIsPlaying 替代直接读 isPlaying——onStartCommand 在 Service 刚启动时可能被调用，
        // 此时 mediaPlayer 可能在 reset 后的 Idle/Initialized 状态，读 isPlaying 会触发 -38
        startForeground(NOTIFICATION_ID, createNotification(isEffectivelyPlaying()))

        when (intent?.action) {
            ACTION_PLAY -> playPlayback()
            ACTION_PAUSE -> pausePlayback()
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_NEXT -> playNext()
            ACTION_PREVIOUS -> playPrevious()
            ACTION_STOP -> {
                stopMusic()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false

        sseStopped = true
        sseHandler.removeCallbacksAndMessages(null)
        sseCall?.cancel()
        sseCall = null

        mainScope.cancel()
        playerScope.cancel()
        ioScope.cancel()
        stopProgressSync()

        mediaPlayer?.release()
        mediaPlayer = null

        if (::mediaSession.isInitialized) {
            mediaSession.isActive = false
            mediaSession.release()
        }

        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }

        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .remove("host")
            .remove("room")
            .remove("user")
            .apply()

        instance = null
        if (ApplicationContextHolder.musicService === this) {
            ApplicationContextHolder.musicService = null
        }

        super.onDestroy()
    }

    /** MainActivity.onNewIntent 转发：处理通知 PendingIntent */
    fun handleNotificationIntent(intent: Intent) {
        when (intent.action) {
            ACTION_PLAY -> playPlayback()
            ACTION_PAUSE -> pausePlayback()
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_NEXT -> playNext()
            ACTION_PREVIOUS -> playPrevious()
        }
    }

    // =========================================================================
    // MediaSession
    // =========================================================================

    private fun initMediaSession() {
        mediaSession = MediaSessionCompat(this, "QuantumMusicSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { playPlayback() }
                override fun onPause() { pausePlayback() }
                override fun onSkipToNext() { playNext() }
                override fun onSkipToPrevious() { playPrevious() }
                override fun onSeekTo(pos: Long) {
                    val target = pos.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                    seekTo(target)
                }
            })
            isActive = true
        }
    }

    private fun updateMediaSession(isPlaying: Boolean, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastUpdateMediaSessionTime < UPDATE_MEDIA_SESSION_THROTTLE) return
        lastUpdateMediaSessionTime = now

        val readable = canReadMediaPlayer()
        val positionMs: Long
        val durationMs: Long

        if (readable) {
            val safePosition = if (pendingSeekAppliesToCurrentTrack()) {
                pendingLocalSeekTargetMs
            } else {
                safeCurrentPositionMs().coerceAtLeast(0)
            }
            val safeDuration = safeDurationMs()
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
            rememberMediaSessionProgress(safePosition, safeDuration)
            positionMs = safePosition.toLong()
            durationMs = if (safeDuration > 0) safeDuration.toLong() else lastMediaSessionDurationMs
        } else {
            positionMs = currentBestPositionMs().toLong()
            durationMs = currentBestDurationMs().toLong()
        }
        lastMediaSessionIsPlaying = isPlaying

        val state = PlaybackStateCompat.Builder()
            .setState(
                if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                positionMs,
                if (isPlaying) 1.0f else 0.0f
            )
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackStateCompat.ACTION_SEEK_TO
            )
            .build()
        mediaSession.setPlaybackState(state)

        val metadataBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentPlayingTrack.ifBlank { "Quantum 一起听" })
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, roomName.ifBlank { "未知房间" })
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)

        currentAlbumArt?.let {
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it)
        }

        mediaSession.setMetadata(metadataBuilder.build())
    }

    // =========================================================================
    // SSE 长连接
    // =========================================================================

    fun startSSE() {
        if (sseStopped || hostName.isBlank() || roomName.isBlank()) return
        sseCall?.cancel()

        val encodedRoom = android.net.Uri.encode(roomName)
        val encodedUser = android.net.Uri.encode(userName)
        val baseUrl = QuantumApi.formatUrl(hostName)
        val url = "$baseUrl/api/sse?room=$encodedRoom&user=$encodedUser"

        val request = okhttp3.Request.Builder().url(url).get().build()
        val call = sseHttpClient.newCall(request)
        sseCall = call

        thread(name = "SSEReaderThread") {
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.e("SSE", "Connection failed: ${response.code}")
                        scheduleReconnect()
                        return@use
                    }
                    Log.d("SSE", "Connected: $url")
                    sseReconnectDelay = 2000L

                    val source = response.body?.source() ?: run {
                        scheduleReconnect(); return@use
                    }

                    var eventType = "message"
                    val dataBuffer = StringBuilder()

                    while (!call.isCanceled() && isRunning) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.startsWith("event:") -> {
                                eventType = line.removePrefix("event:").trim()
                            }
                            line.startsWith("data:") -> {
                                dataBuffer.append(line.removePrefix("data:").trim())
                            }
                            line.startsWith(":") -> {
                                // heartbeat
                            }
                            line.isEmpty() -> {
                                val data = dataBuffer.toString()
                                if (data.isNotEmpty()) {
                                    val type = eventType
                                    Handler(Looper.getMainLooper()).post {
                                        handleSSEEvent(type, data)
                                    }
                                }
                                dataBuffer.clear()
                                eventType = "message"
                            }
                        }
                    }
                }
                if (!sseStopped) scheduleReconnect()
            } catch (e: Exception) {
                if (!call.isCanceled() && !sseStopped) {
                    Log.e("SSE", "Error: ${e.message}")
                    scheduleReconnect()
                }
            }
        }
    }

    private fun scheduleReconnect() {
        if (sseStopped) return
        sseHandler.postDelayed({ startSSE() }, sseReconnectDelay)
        sseReconnectDelay = minOf(sseReconnectDelay * 2, 30_000L)
    }

    private fun handleSSEEvent(type: String, data: String) {
        val obj = try {
            json.parseToJsonElement(data) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return

        when (type) {
            "music_status" -> {
                // UI 状态由 ViewModel 自己的 Ktor SSE 处理；
                // Service 也接收一份，仅用于后台时维持 MediaPlayer 与服务端同步。
                // 同步 bug 修复：原版外层有「无差别 MANUAL_COOLDOWN(3s) 守卫」——A 在 t=0
                // 切歌刷新 lastManualActionTime,B 在 t=200ms 切歌的服务端 push 在 ~t=300ms
                // 到达 A 时被 3s 冷却挡掉,A 永远卡在 B 的前一首歌。
                // applyMusicStatusInternal 内层已经有「!trackChanged 才冷却」的守卫（与 Web
                // 端 applyMusicStatus 对齐,[[web-mobile-bidi-sync]]),外层不要重复拦截。
                if (!hasJoinedRoom) return
                applyMusicStatus(obj)
            }
            "chat_message" -> {
                val sender = obj["sender"]?.jsonPrimitive?.contentOrNull ?: "未知用户"
                val content = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (content.isNotBlank() && hasJoinedRoom && !isActivityVisible) {
                    showMessageNotification(sender, content)
                }
            }
            "room_update" -> {
                Log.d("SSE", "Room update: $data")
            }
        }
    }

    // =========================================================================
    // 房间状态管理
    // =========================================================================

    fun setRoomInfo(host: String, room: String, user: String) {
        val changed = host != hostName || room != roomName
        hostName = host
        roomName = room
        userName = user

        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString("host", host)
            .putString("room", room)
            .putString("user", user)
            .apply()

        if (changed) {
            // 房间变化时立即刷新 MediaSession 元数据（灵动岛 / 锁屏），否则会沿用旧房间名
            updateMediaSession(isEffectivelyPlaying(), force = true)
        }

        if (host.isNotBlank() && room.isNotBlank() && room != "null") {
            hasJoinedRoom = true
            if (changed) {
                sseStopped = false
                sseReconnectDelay = 2000L
                startSSE()
            }
            // 周期性进度上报：只在已加入房间时跑，避免退房后空转打 server。
            // 同步 bug 修复：原版 setRoomInfo 仅在 join 分支调用 startProgressSync()，
            // exit 分支没有 stopProgressSync()，导致 ioScope 上的 5s 上报协程持续运行，
            // 即使 hasJoinedRoom=false 让 reportLocalStatusIfMoved 早退，
            // 协程本身仍每 5s 调度一次——退房后产生无效唤醒和微小 CPU 开销。
            startProgressSync()
        } else {
            // 退出房间：同步取消 SSE 并清空 hasJoinedRoom，否则旧房间的 music_status
            // 推送会让 Service 持续处理（hasJoinedRoom=true 时 applyMusicStatus 不会被守卫拦截），
            // 错误地驱动本机播放/切歌。
            hasJoinedRoom = false
            sseCall?.cancel()
            sseCall = null
            stopProgressSync()
            resetSuspectZeroGuard()
        }
    }

    /** 退房时清空可疑零点守卫状态，避免旧房间进度参照污染下一个房间的判定。 */
    private fun resetSuspectZeroGuard() {
        lastNonZeroStatusTrack = ""
        lastNonZeroStatusIsExample = false
        lastNonZeroStatusTimeSec = 0
        lastNonZeroStatusWallTime = 0L
        lastAcceptedStatusUpdateTime = 0L
    }

    /**
     * 清除冷启动自动播放抑制。任何显式用户意图都调用它，之后恢复正常跨端跟随。
     * 见 [[suppressAutoResume]]。
     */
    private fun clearAutoResumeSuppression() {
        suppressAutoResume = false
    }

    fun setHasJoinedRoom(joined: Boolean) {
        // 用户显式进房是明确意图——解除冷启动自动播放抑制。
        if (joined) clearAutoResumeSuppression()
        hasJoinedRoom = joined
        if (joined && hostName.isNotBlank() && roomName.isNotBlank() && sseCall == null) {
            sseStopped = false
            startSSE()
            // join 路径补 startProgressSync——原先仅 onCreate START_STICKY 恢复时启动，
            // 正常 join 漏掉会让 SSE 服务端 current_music_time 长期滞后于本机。
            startProgressSync()
        } else if (!joined) {
            sseCall?.cancel()
            sseCall = null
            stopProgressSync()
        }
    }

    fun getHostName(): String = hostName
    fun getRoomName(): String = roomName

    fun setPlaylistState(playlist: List<PlaylistEntry>, mode: PlaybackMode) {
        playList = playlist
        playbackMode = mode
    }

    // =========================================================================
    // Audio session 预热(已删除)
    // =========================================================================
    //
    // 原 warmupAudioSession() 在 enterRoom 后后台发 HEAD /api/version 复用
    // sseHttpClient 池,试图预热 MediaPlayer 内部 MediaHTTPConnection 的
    // DNS+TCP 状态。Step 2 迁移到 ExoPlayer + OkHttpDataSource 后:
    //   1) ExoPlayer 字节直接走 sseHttpClient.OkHttpDataSource(与 SSE 共享池)
    //   2) Step 3 applyMusicStatusInternal 在 SSE 推送时立即 setMediaItem + prepare
    //   3) Step 1 服务端 Range 支持让缓冲在下几 MB 后即可开播
    // 三者叠加后,首次 playTrack 已是 STATE_READY + 缓冲完成,warmup HEAD
    // 请求完全冗余。函数已删除,onCreate 调用点改注释说明。

    // =========================================================================
    // Binder
    // =========================================================================

    inner class MusicBinder : Binder() {
        fun getService(): MusicService = this@MusicService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // =========================================================================
    // 播放控制
    // =========================================================================

    fun playNext() {
        advanceSharedPlaylist("next")
    }

    fun playPrevious() {
        advanceSharedPlaylist("previous")
    }

    private fun advanceSharedPlaylist(action: String) {
        if (hostName.isBlank() || roomName.isBlank() || currentPlayingTrack.isBlank()) return
        val expectedTrack = currentPlayingTrack
        val expectedExample = isPlayingExample
        ioScope.launch {
            QuantumApi.advancePlaylist(
                hostName,
                roomName,
                userName,
                action,
                expectedTrack,
                expectedExample
            ).onSuccess { status ->
                withContext(Dispatchers.Main) {
                    lastManualActionTime = 0L
                    lastApplyMusicStatusTime = 0L
                    applyMusicStatus(status)
                }
            }.onFailure { error ->
                Log.e("MusicService", "Advance playlist failed: ${error.message}")
            }
        }
    }

    fun togglePlayPause(): Boolean {
        return if (isEffectivelyPlaying()) {
            pausePlayback()
            false
        } else {
            playPlayback()
        }
    }

    fun stopMusic() {
        // 串行：等待上一个 playTrack/applyMusicStatus 完成，避免 stop/reset 撞上 Preparing 状态
        val prev = lastPlayJob
        lastPlayJob = playerScope.launch {
            prev?.cancelAndJoin()
            try {
                // ExoPlayer 修复：不再 join，直接 cancel。
                // ExoPlayer stop()+clearMediaItems() 在任意状态安全，无 MediaPlayer -38 问题。
                prepareJob?.cancel()
                prepareJob = null
                mediaPlayer?.let { player ->
                    // 用 safeIsPlaying 探测，避免在 Error/过渡态上读 isPlaying 触发 -38
                    if (safeIsPlaying()) player.stop()
                    player.reset()
                }
            } catch (e: Exception) {
                Log.w("MusicService", "stopMusic exception: ${e.message}")
            }
            withContext(Dispatchers.Main) {
                isSwitchingTrack = false
                setPendingPlaybackPaused(true)
                resetMediaSessionProgress(0)
                lastReportedPositionSec = -1
                updateNotification(false)
            }
        }
    }

    fun playPlayback(): Boolean {
        if (currentPlayingTrack.isBlank()) return false
        if (playbackInterrupted) return false
        // 用户显式点播放（UI 或通知栏）——解除冷启动自动播放抑制。
        clearAutoResumeSuppression()
        lastManualActionTime = System.currentTimeMillis()
        setPendingPlaybackPaused(false)

        if (!canReadMediaPlayer()) {
            updateMusicStatusToServer(
                isPause = false,
                time = currentBestPositionSec(),
                musicName = currentPlayingTrack,
                isExample = isPlayingExample
            )
            forceUpdateNotification(true)
            return true
        }

        val player = mediaPlayer ?: return false
        return try {
            if (!safeIsPlaying()) player.start()
            rememberMediaSessionProgress(
                safeCurrentPositionMs(),
                safeDurationMs().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            )
            updateMusicStatusToServer(
                isPause = false,
                time = currentBestPositionSec(),
                musicName = currentPlayingTrack,
                isExample = isPlayingExample
            )
            forceUpdateNotification(true)
            true
        } catch (e: Exception) {
            Log.w("MusicService", "playPlayback exception: ${e.message}")
            false
        }
    }

    /**
     * 语音消息结束后恢复播放——与 playPlayback() 相同，但**不**刷新 lastManualActionTime，
     * 避免触发3s 手动操作冷却，使同伴在语音结束后的 SSE pause/seek 事件能正常生效。
     */
    fun resumePlaybackAfterVoice(): Boolean {
        if (currentPlayingTrack.isBlank()) return false
        if (playbackInterrupted) return false
        // 排在正在进行的远端切歌之后，确保本次 pending=false 是 prepared 前的最后意图。
        // 若直接同步执行，切歌协程稍后写入 sPause=true 会再次覆盖恢复请求。
        val previous = lastPlayJob
        lastPlayJob = playerScope.launch {
            previous?.join()
            if (playbackInterrupted) return@launch
            setPendingPlaybackPaused(false)
            if (!canReadMediaPlayer()) {
                updateMusicStatusToServer(
                    isPause = false,
                    time = currentBestPositionSec(),
                    musicName = currentPlayingTrack,
                    isExample = isPlayingExample
                )
                forceUpdateNotification(true)
                return@launch
            }
            val player = mediaPlayer ?: return@launch
            try {
                if (!safeIsPlaying()) player.start()
                rememberMediaSessionProgress(
                    safeCurrentPositionMs(),
                    safeDurationMs().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                )
                updateMusicStatusToServer(
                    isPause = false,
                    time = currentBestPositionSec(),
                    musicName = currentPlayingTrack,
                    isExample = isPlayingExample
                )
                forceUpdateNotification(true)
            } catch (e: Exception) {
                Log.w("MusicService", "resumePlaybackAfterVoice exception: ${e.message}")
            }
        }
        return true
    }

    fun pausePlayback(): Boolean {
        if (currentPlayingTrack.isBlank()) return false
        lastManualActionTime = System.currentTimeMillis()
        setPendingPlaybackPaused(true)

        if (!canReadMediaPlayer()) {
            updateMusicStatusToServer(
                isPause = true,
                time = currentBestPositionSec(),
                musicName = currentPlayingTrack,
                isExample = isPlayingExample
            )
            forceUpdateNotification(false)
            return false
        }

        try {
            mediaPlayer?.let { player ->
                if (safeIsPlaying()) player.pause()
                rememberMediaSessionProgress(
                    safeCurrentPositionMs(),
                    safeDurationMs().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                )
                updateMusicStatusToServer(
                    isPause = true,
                    time = currentBestPositionSec(),
                    musicName = currentPlayingTrack,
                    isExample = isPlayingExample
                )
                forceUpdateNotification(false)
            }
        } catch (e: Exception) {
            Log.w("MusicService", "pausePlayback exception: ${e.message}")
        }
        return false
    }

    fun setPlaybackInterrupted(interrupted: Boolean) {
        playbackInterrupted = interrupted
        if (interrupted) setPendingPlaybackPaused(true)
    }

    fun seekTo(positionMs: Int) {
        if (currentPlayingTrack.isBlank()) return
        // 用户显式拖动进度条——解除冷启动自动播放抑制。
        clearAutoResumeSuppression()
        val targetMs = positionMs.coerceAtLeast(0)
        val wasPlaying = isEffectivelyPlaying()
        lastManualActionTime = System.currentTimeMillis()
        rememberPendingSeek(targetMs, wasPlaying)

        if (!canReadMediaPlayer()) {
            updateMusicStatusToServer(
                isPause = !wasPlaying,
                time = targetMs / 1000,
                musicName = currentPlayingTrack,
                isExample = isPlayingExample
            )
            forceUpdateNotification(wasPlaying)
            return
        }

        val player = mediaPlayer ?: return
        try {
            player.seekTo(targetMs)
            rememberMediaSessionProgress(
                targetMs,
                safeDurationMs().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            )
            updateMusicStatusToServer(
                isPause = !wasPlaying,
                time = targetMs / 1000,
                musicName = currentPlayingTrack,
                isExample = isPlayingExample
            )
            forceUpdateNotification(wasPlaying)
            clearPendingSeek()
        } catch (e: Exception) {
            Log.w("MusicService", "seekTo exception: ${e.message}")
        }
    }

    fun playTrack(fileName: String, isExample: Boolean) {
        playTrackInternal(fileName, isExample, null)
    }

    fun playTrack(fileName: String, isExample: Boolean, callback: (Boolean) -> Unit) {
        playTrackInternal(fileName, isExample, callback)
    }

    private fun playTrackInternal(
        fileName: String,
        isExample: Boolean,
        callback: ((Boolean) -> Unit)?
    ) {
        // 用户显式选歌——解除冷启动自动播放抑制。
        clearAutoResumeSuppression()
        lastManualActionTime = System.currentTimeMillis()
        setPendingPlaybackPaused(playbackInterrupted)

        val playUrl = if (isExample) {
            QuantumApi.getExampleStreamUrl(hostName, fileName)
        } else {
            QuantumApi.getStreamUrl(hostName, roomName, fileName)
        }

        // KMP 1s 轮询 + 原版"所有 playTrack 都 reset+prepareAsync"模式会撞车：
        // 轮询期间上一首还在 Preparing，调 play() 会触发 reset 状态机错误 (-38)。
        // 同一曲目重复 play 视为 resume：若正在播放或已准备好则直接 start(),
        // 否则在 doPlayTrack 串行队列里等待上一次 prepare 完成再 start()。
        val player = mediaPlayer
        if (player != null && fileName == currentPlayingTrack && isExample == isPlayingExample) {
            // 已经在播放：直接 no-op
            if (!mediaPlayerInError && safeIsPlaying()) {
                callback?.invoke(true)
                return
            }
            // 检查玩家状态：Error/Idle/Preparing 状态时 start() 会失败，需要重新 prepare
            // MediaPlayer 状态机：0=Idle, 1=Initialized, 2-4=Preparing, 4=Prepared, 5=Started, 6=Paused, 7=Stopped, 8=Error
            // getCurrentPosition 在 Prepared/Started/Paused/Stopped 才合法；
            // 关键：safeCurrentPositionMs() 走 canReadMediaPlayer() 守卫——不在
            // Error / 过渡态 (reset+prepareAsync 进行中) 上调用，否则会再触发 -38。
            // 注意：doPlayTrack 开头会 prepareJob?.cancel() 后立即 reset()，
            // ExoPlayer 无 MediaPlayer -38 问题，cancel 即可，无需此处额外防重入。
            val isPrepared = canReadMediaPlayer() && safeCurrentPositionMs() >= 0
            if (!isPrepared) {
                // 过渡态（prepareAsync 进行中）：不创建竞争协程，让已有的
                // OnPreparedListener/OnErrorListener 自然完成，避免重新 prepare
                // 造成 re-entrant loop（每次 SSE 事件都重启 prepareAsync）。
                if (mediaPlayerInTransientState) {
                    callback?.invoke(true)
                    return
                }
                // 错误退避：5s 内不重试同一 URL，避免反馈循环反复触发 reset+prepare
                if (System.currentTimeMillis() - lastErrorTime < ERROR_BACKOFF) {
                    callback?.invoke(false)
                    return
                }
                // 玩家在 Error/Idle 状态——走完整 reset+prepareAsync 恢复
                isSwitchingTrack = true
                val prev = lastPlayJob
                lastPlayJob = playerScope.launch {
                    prev?.cancelAndJoin()
                    doPlayTrack(fileName, isExample, playUrl, callback)
                }
                return
            }
            // 已在 Prepared/Paused 状态：直接 start() 恢复
            val prev = lastPlayJob
            lastPlayJob = playerScope.launch {
                prev?.cancelAndJoin()
                if (isSwitchingTrack) {
                    // 上一次 prepare 还在进行，OnPreparedListener 触发时会自动 start()
                    callback?.invoke(true)
                    return@launch
                }
                try { player.start() } catch (_: Exception) {}
                mainScope.launch {
                    updateMusicStatusToServer(isPause = false, time = safeCurrentPositionMs() / 1000)
                    updateNotification(true)
                }
                callback?.invoke(true)
            }
            return
        }

        currentPlayingTrack = fileName
        isPlayingExample = isExample
        isSwitchingTrack = true
        resetMediaSessionProgress(0)

        // 立即从缓存取封面以避免通知图标闪烁
        currentAlbumArt = getCachedAlbumArt(fileName, isExample)
        loadAlbumArtAsync(fileName, isExample)

        val prev = lastPlayJob
        lastPlayJob = playerScope.launch {
            // 修复原 bug：等待上一次切歌真正完成（cancelAndJoin），不要取消整个 SupervisorJob
            prev?.cancelAndJoin()
            doPlayTrack(fileName, isExample, playUrl, callback)
        }
    }

    private suspend fun doPlayTrack(
        fileName: String,
        isExample: Boolean,
        playUrl: String,
        callback: ((Boolean) -> Unit)?
    ) {
        val player = mediaPlayer
        if (player == null) {
            withContext(Dispatchers.Main) {
                isSwitchingTrack = false
                callback?.invoke(false)
            }
            return
        }

        // 25s 超时。首播延迟诊断发现：弱网下 prepareAsync→STATE_READY 可达 ~13.7s，
        // 原 10s 会在音频实际就绪前把本次播放判失败(onError→ViewModel 重置 isPlaying/track)，
        // 之后 STATE_READY 才姗姗来迟，产生「点了没反应、状态还被清空」的最差体感。
        // 放宽到 25s：真正的网络故障仍会超时，但慢速成功加载不再被误杀。
        val timeoutJob = playerScope.launch {
            delay(25_000L)
            if (currentPlayingTrack == fileName && isSwitchingTrack) {
                Log.e("MusicService", "Prepare timeout: $fileName")
                isSwitchingTrack = false
                mediaPlayerInTransientState = false
                lastErrorTime = System.currentTimeMillis()
                mediaPlayerInError = true
                withContext(Dispatchers.Main) {
                    updateNotification(false)
                    callback?.invoke(false)
                    // 同步 bug 修复:与 applyMusicStatusInternal 错误路径对齐
                    // ——doPlayTrack 超时也要走 servicePlayer.onError 让 ViewModel
                    // 还原 isPlaying/currentPlayingTrack。但用户主动 playTrack
                    // (QuantumViewModel.kt:591) 在调用 audioPlayer.play() 前已
                    // 把 isPlaying=true 设上,ViewModel.onError 会回滚成 false
                    // + 旧 track,语义一致。
                    servicePlayer.onError?.invoke("doPlayTrack prepare timeout: $fileName")
                }
            }
        }

        try {
            if (playerEverPrepared) {
                // ExoPlayer 修复：旧版 withTimeoutOrNull(15s) { prepareJob?.join() } 是为
                // MediaPlayer -38 设计的——reset() 撞上 native Preparing 状态会崩溃，必须等
                // prepareAsync 完成。ExoPlayer 不存在此问题：stop()+clearMediaItems() 在任意
                // 状态（包括 BUFFERING）均安全，无需等待。直接 cancel 即可，消除最长 15s 的
                // 额外延迟。
                prepareJob?.cancel()
                prepareJob = null

                // 性能修复：原 release()+new MediaPlayer() 路径在弱网切歌时
                // _release native 调用耗时 20-30ms,且每次都要重新 new 一个 MediaPlayer
                // (重新走 audio focus 协商、C++ 对象分配),首切歌体感明显拖到 1-2s。
                // 改为 reset():MediaPlayer 状态机回到 Idle,setDataSource/prepareAsync
                // 在同一 C++ 对象上重新跑,避免 native 重新分配的开销。AudioAttributes /
                // wakeMode / listeners 都跨 reset() 保留,语义不变。
                //
                // 同步 bug 修复：必须在 stop()+reset() 之前先把 transient / playerEverPrepared
                // 标志置位。原版顺序 release() → mediaPlayerInError=false →
                // mediaPlayerInTransientState=true 留下 canReadMediaPlayer()=true 的
                // 窗口,主线程 updateMediaSession/updateNotification 调
                // safeDurationMs() → mediaPlayer.duration → End 状态抛
                // IllegalStateException(message=null) → safeDurationMs 把
                // mediaPlayerInError 误置 true,污染后续状态机。把守卫提到 stop/reset 之前
                // 即可让窗口期的读取直接走 canReadMediaPlayer()=false 早退路径。
                mediaPlayerInTransientState = true
                mediaPlayerInError = false
                playerEverPrepared = false

                try { player.stop() } catch (_: Exception) {}
                try { player.reset() } catch (_: Exception) {}
            }
            mediaPlayerInError = false
            mediaPlayerInTransientState = true
            playerEverPrepared = false
            val player = mediaPlayer!!
            player.setDataSource(playUrl)

            val trackJob = Job()
            prepareJob = trackJob

            val playHandler: (Any) -> Unit = playHandler@{ tag ->
                // 防止 stale 回调：若 SSE 在 STATE_READY 触发前到达并启动
                // applyMusicStatusInternal 替换 mediaPlayer，旧 wrapper 的回调会在新 wrapper
                // 已建好后到达，调用 mediaPlayer?.start() 等会污染新 player 状态并让
                // canReadMediaPlayer() 误判。identity check 用 wrapper 的 identityTag
                // 把 stale 回调直接挡掉。
                if (mediaPlayer?.identityTag() !== tag) return@playHandler
                trackJob.cancel()
                timeoutJob.cancel()
                isSwitchingTrack = false
                mediaPlayerInTransientState = false
                mediaPlayerInError = false
                playerEverPrepared = true
                val targetMs = consumePendingSeek(0)
                if (targetMs > 0) mediaPlayer?.seekTo(targetMs)
                val paused = consumePendingPlaybackPaused(playbackInterrupted)
                if (!paused) mediaPlayer?.start()
                val durationMs = safeDurationMs().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                rememberMediaSessionProgress(targetMs, durationMs)
                mainScope.launch {
                    forceUpdateNotification(!paused)
                    updateMusicStatusToServer(
                        isPause = paused,
                        time = targetMs / 1000,
                        musicName = fileName,
                        isExample = isExample
                    )
                    callback?.invoke(true)
                    servicePlayer.onPrepared?.invoke()
                }
            }
            player.onPrepared = playHandler

            player.onError = playErrHandler@{ what, extra ->
                if (mediaPlayer?.identityTag() !== player.identityTag()) return@playErrHandler true
                trackJob.cancel()
                timeoutJob.cancel()
                Log.e("MusicService", "ExoPlayer error: what=$what extra=$extra")
                isSwitchingTrack = false
                lastErrorTime = System.currentTimeMillis()
                mediaPlayerInError = true
                mediaPlayerInTransientState = false
                mainScope.launch {
                    // updateMediaSession 已通过 canReadMediaPlayer() 安全防护——Error 状态下
                    // 不会读 getDuration/getCurrentPosition，避免反馈循环。
                    // 此处必须刷新通知/灵动岛，否则灵动岛会一直显示旧曲目信息并最终消失。
                    updateNotification(false)
                    callback?.invoke(false)
                    servicePlayer.onError?.invoke("ExoPlayer error: what=$what extra=$extra")
                }
                true
            }

            player.onCompletion = playCompHandler@{
                if (mediaPlayer?.identityTag() !== player.identityTag()) return@playCompHandler
                mainScope.launch {
                    lastManualActionTime = System.currentTimeMillis()
                    setPendingPlaybackPaused(true)
                    resetMediaSessionProgress(0)
                    lastReportedPositionSec = -1
                    updateNotification(false)
                    onTrackCompletedCallback?.invoke(currentPlayingTrack)
                    advanceSharedPlaylist("completed")
                }
            }

            player.prepareAsync()
        } catch (e: Exception) {
            prepareJob?.cancel()
            timeoutJob.cancel()
            Log.e("MusicService", "playTrack exception: ${e.message}", e)
            isSwitchingTrack = false
            mediaPlayerInTransientState = false
            withContext(Dispatchers.Main) {
                updateNotification(false)
                callback?.invoke(false)
                servicePlayer.onError?.invoke(e.message ?: "Unknown error")
            }
        }
    }

    // =========================================================================
    // 服务端状态同步
    // =========================================================================

    fun applyMusicStatus(json: JsonObject) {
        val status = runCatching {
            this.json.decodeFromJsonElement<MusicStatus>(json)
        }.getOrElse {
            MusicStatus(
                is_music_pause = json["is_music_pause"]?.jsonPrimitive?.booleanOrNull ?: true,
                current_music_time = json["current_music_time"]?.jsonPrimitive?.intOrNull ?: 0,
                current_music = json["current_music"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                is_playing_example = json["is_playing_example"]?.jsonPrimitive?.booleanOrNull ?: false,
                update_time = json["update_time"]?.jsonPrimitive?.longOrNull ?: 0L
            )
        }
        setPlaylistState(status.playlist, status.playback_mode)
        val applied = applyMusicStatusInternal(
            status.is_music_pause,
            status.current_music_time,
            status.current_music,
            status.is_playing_example,
            status.update_time
        )
        if (applied) {
            servicePlayer.onRemoteMusicStatus?.invoke(status)
        }
    }

    fun applyMusicStatus(status: MusicStatus) {
        setPlaylistState(status.playlist, status.playback_mode)
        val applied = applyMusicStatusInternal(
            sPause = status.is_music_pause,
            sTime = status.current_music_time,
            sMusic = status.current_music,
            sExampleMode = status.is_playing_example,
            sUpdateTime = status.update_time
        )
        if (applied) {
            servicePlayer.onRemoteMusicStatus?.invoke(status)
        }
    }

    /**
     * 记录「已见」的状态。任何非零时间戳都刷新可疑零点守卫的参照，
     * 与 Web [QuantumViewModel.rememberSeenMusicStatus] 对齐。
     */
    private fun rememberSeenStatus(
        sMusic: String, sExampleMode: Boolean, sTime: Int, sUpdateTime: Long, now: Long
    ) {
        if (sUpdateTime > 0) {
            lastAcceptedStatusUpdateTime = maxOf(lastAcceptedStatusUpdateTime, sUpdateTime)
        }
        if (sTime > 0) {
            lastNonZeroStatusTrack = sMusic
            lastNonZeroStatusIsExample = sExampleMode
            lastNonZeroStatusTimeSec = sTime
            lastNonZeroStatusWallTime = now
        }
    }

    /**
     * 判断本次推送是否为「可疑零点」——同曲目、正在播放、时间戳=0，但本机确实
     * 已经播到 3s 之后，且不久前刚见过该曲目的非零进度。这种回退通常是服务端
     * 竞态（新进房成员的初始状态覆盖），不该据此把正在听的歌拽回开头。
     * 逻辑与 Web [QuantumViewModel.shouldIgnoreSuspectZeroMusicStatus] 一致。
     */
    private fun isSuspectZeroStatus(
        sPause: Boolean, sTime: Int, sMusic: String, sExampleMode: Boolean,
        sUpdateTime: Long, trackChanged: Boolean, now: Long, previousAcceptedUpdateTime: Long
    ): Boolean {
        if (trackChanged || sPause || sTime != 0) return false
        if (lastNonZeroStatusTrack != sMusic || lastNonZeroStatusIsExample != sExampleMode) return false
        if (lastNonZeroStatusTimeSec <= 3) return false
        if (now - lastNonZeroStatusWallTime > SUSPECT_ZERO_STATUS_WINDOW_MS) return false
        // 只在本机确实已播过 3s 时才拦截——本机若也在 0 附近，说明真的该在开头。
        if (currentBestPositionMs() / 1000 <= 3) return false

        val updateDelta = if (sUpdateTime > 0 && previousAcceptedUpdateTime > 0) {
            sUpdateTime - previousAcceptedUpdateTime
        } else {
            0L
        }
        return sUpdateTime == 0L || updateDelta in 0L..1_500L
    }

    /** @return true 如果状态被实际应用（未被节流/冷却/守卫拦截） */
    private fun applyMusicStatusInternal(
        sPause: Boolean, sTime: Int, sMusic: String, sExampleMode: Boolean, sUpdateTime: Long = 0L
    ): Boolean {
        if (sMusic.isBlank()) return false
        if (!hasJoinedRoom) return false

        val trackChanged = sMusic != currentPlayingTrack || sExampleMode != isPlayingExample
        val now = System.currentTimeMillis()

        // 「可疑零点」守卫（与 Web [QuantumViewModel.shouldIgnoreSuspectZeroMusicStatus] 对齐）：
        // 先判断本次推送是否为可疑的「同曲目 + 正在播放 + 时间戳=0」回退，再把本次
        // 「已见」状态记入历史（无论后续守卫是否拦截，都要更新，守卫才有可信参照），
        // 最后忽略可疑回退。放在所有节流/冷却守卫之前，与 Web 顺序一致。
        val previousAcceptedUpdateTime = lastAcceptedStatusUpdateTime
        val ignoreSuspectZero = isSuspectZeroStatus(
            sPause, sTime, sMusic, sExampleMode, sUpdateTime, trackChanged, now, previousAcceptedUpdateTime
        )
        rememberSeenStatus(sMusic, sExampleMode, sTime, sUpdateTime, now)
        if (ignoreSuspectZero) return false

        // 当前曲目的重复状态等准备完成后再处理；不同曲目必须允许抢占正在进行的
        // prepare，否则快速 A -> B 切歌会永久丢掉 B，只能等下一次完整状态刷新。
        if (isSwitchingTrack && !trackChanged) return false

        // 同步 bug 修复：原顺序是「先校 MANUAL_COOLDOWN(3s) 再判 trackChanged」——
        // 房间内 A 在 t=0 切歌 X(本机 cooldown 启动),B 在 t=200ms 切歌 Y,服务端的 push
        // 先后到达 A: pushY 在 t≈400ms 进 applyMusicStatusInternal 时,A 的 cooldown 还剩
        // 2.6s,无差别冷却直接挡掉,A 永远卡在 X 而 B 已经在 Y——两端进度永久漂移。
        // 修复:把 cooldown 守卫移到 trackChanged 检查之后,只对同曲目 (非切歌) 的状态
        // 推送生效。SSE echo 的"playing at X"/"paused at X" 是同曲目事件,仍被冷却吸收;
        // 跨用户/跨设备的真切歌事件绕过冷却,及时切换。同步 bug 修复：与 Web 端
        // ViewModel.applyMusicStatus 守卫顺序对齐,保持两端一致行为。
        if (!trackChanged && now - lastManualActionTime < MANUAL_COOLDOWN) return false

        // 同步 bug 修复：原节流无差别生效，5s 内两个用户连续切不同曲目时，
        // 第二次切歌的 SSE 推送会被节流掉，本机错过跟随切换（Web 端已修复此问题）。
        // 切歌是显著状态变更，必须立即处理；仅对同曲调节流防止频繁的 seek/pause 抖动。
        if (!trackChanged && now - lastApplyMusicStatusTime < APPLY_MUSIC_THROTTLE) return false
        lastApplyMusicStatusTime = now

        // 串行：SSE 触发的状态变更与 playTrack 互斥，防止 setDataSource/prepareAsync 撞上 Preparing → what=-38
        val prev = lastPlayJob
        lastPlayJob = playerScope.launch {
            prev?.cancelAndJoin()
            val player = mediaPlayer ?: return@launch

            if (trackChanged) {
                // 预 prepare(首播延迟优化 Step 3):
                // SSE 推送 trackChanged → 立即 setDataSource + prepareAsync,
                // 不等用户点 ▶。ExoPlayer 在 STATE_READY 时已完成 HTTP Range
                // 缓冲(配合服务端 _send_with_range,通常下几 MB 即可),
                // 用户点 ▶ 时只需 mediaPlayer?.start()(已是 STATE_READY,10ms 内开播)。
                //
                // 双路径:
                // 1) sPause=true  → onPrepared: seekTo + 不 start
                //    玩家停在 sTime 位置,等用户点 ▶ 立即开播
                // 2) sPause=false → onPrepared: seekTo + start
                //    跨设备自动跟随(其他客户端 ▶ 立即同步,无需本机手动)

                currentAlbumArt = null
                currentPlayingTrack = sMusic
                isPlayingExample = sExampleMode
                isSwitchingTrack = true
                resetMediaSessionProgress(sTime * 1000)
                // suppressAutoResume：冷启动恢复期把远端「playing」当「paused」，只 prepare 不 start。
                setPendingPlaybackPaused(sPause || playbackInterrupted || suppressAutoResume)

                loadAlbumArtAsync(sMusic, sExampleMode)

                val playUrl = if (sExampleMode) {
                    QuantumApi.getExampleStreamUrl(hostName, sMusic)
                } else {
                    QuantumApi.getStreamUrl(hostName, roomName, sMusic)
                }

                try {
                    if (playerEverPrepared) {
                        // ExoPlayer 修复（同 doPlayTrack）：不再 join，直接 cancel。
                        // ExoPlayer stop()+clearMediaItems() 在 BUFFERING 等任意状态安全，
                        // 无需等待 prepareJob 完成。
                        prepareJob?.cancel()
                        prepareJob = null

                        // 性能修复（同 doPlayTrack）：用 reset() 替代 release()+new。
                        // SSE 触发的切歌路径在房间内高频出现,每次 20-30ms 的 native release
                        // 累积成明显的卡顿。
                        mediaPlayerInTransientState = true
                        mediaPlayerInError = false
                        playerEverPrepared = false

                        try { player.stop() } catch (_: Exception) {}
                        try { player.reset() } catch (_: Exception) {}
                    }
                    mediaPlayerInError = false
                    mediaPlayerInTransientState = true
                    playerEverPrepared = false
                    val player = mediaPlayer!!
                    player.setDataSource(playUrl)

                    val statusJob = Job()
                    prepareJob = statusJob

                    // 25s 超时：防止 prepareAsync 因网络/服务端问题永久卡住，
                    // 导致 isSwitchingTrack / mediaPlayerInTransientState 无法清除，
                    // 阻塞 ViewModel 和 MusicService SSE 的所有后续同步。
                    // 与 doPlayTrack 一致放宽到 25s：弱网 ~13.7s 的慢速成功加载不再被误杀。
                    // 同步 bug 修复：超时必须回滚 ViewModel 的 isPlaying / currentPlayingTrack
                    // 状态——否则 Web→Android 路径下,applyMusicStatus 已通过 onRemoteMusicStatus
                    // 把 UI 置为"播放中",但 MediaPlayer 实际卡死在 Preparing,UI 永远不还原。
                    val statusTimeoutJob = playerScope.launch {
                        delay(25_000L)
                        if (isSwitchingTrack && currentPlayingTrack == sMusic) {
                            Log.e("MusicService", "applyMusicStatus prepare timeout: $sMusic")
                            statusJob.cancel()
                            isSwitchingTrack = false
                            mediaPlayerInTransientState = false
                            lastErrorTime = System.currentTimeMillis()
                            mediaPlayerInError = true
                            withContext(Dispatchers.Main) {
                                updateNotification(false)
                                servicePlayer.onError?.invoke("applyMusicStatus prepare timeout: $sMusic")
                            }
                        }
                    }

                    val statusHandler: (Any) -> Unit = statusHandler@{ tag ->
                        if (mediaPlayer?.identityTag() !== tag) return@statusHandler
                        statusTimeoutJob.cancel()
                        statusJob.cancel()
                        isSwitchingTrack = false
                        mediaPlayerInTransientState = false
                        mediaPlayerInError = false
                        playerEverPrepared = true
                        val targetMs = consumePendingSeek(sTime * 1000)
                        if (targetMs > 0) mediaPlayer?.seekTo(targetMs)
                        // suppressAutoResume：冷启动恢复期已 prepare 到位（点 ▶ 秒开），但不 auto-start。
                        val paused = consumePendingPlaybackPaused(sPause || playbackInterrupted || suppressAutoResume)
                        if (!paused) mediaPlayer?.start()
                        val durationMs = safeDurationMs().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                        rememberMediaSessionProgress(targetMs, durationMs)
                        mainScope.launch { forceUpdateNotification(!paused) }
                    }
                    player.onPrepared = statusHandler
                    player.onError = statusErrHandler@{ what, extra ->
                        if (mediaPlayer?.identityTag() !== player.identityTag()) return@statusErrHandler true
                        statusTimeoutJob.cancel()
                        statusJob.cancel()
                        Log.e("MusicService", "applyMusicStatus error: what=$what extra=$extra")
                        isSwitchingTrack = false
                        lastErrorTime = System.currentTimeMillis()
                        mediaPlayerInError = true
                        mediaPlayerInTransientState = false
                        mainScope.launch {
                            updateNotification(false)
                            // 同步 bug 修复：原版只 updateNotification(false) 但不通知 ViewModel,
                            // Web→Android 路径下 ViewModel.applyMusicStatus 已经把 isPlaying
                            // 置 true、currentPlayingTrack 置新歌名,ExoPlayer 实际 Error 时
                            // UI 永远卡在"播放中"+ 旧歌名。补 onError 让 ViewModel.onError 回调
                            // 把 isPlaying / currentPlayingTrack 还原成实际状态(对 doPlayTrack:1051 的对齐)。
                            servicePlayer.onError?.invoke("applyMusicStatus ExoPlayer error: what=$what extra=$extra")
                        }
                        true
                    }
                    player.onCompletion = statusCompHandler@{
                        if (mediaPlayer?.identityTag() !== player.identityTag()) return@statusCompHandler
                        mainScope.launch {
                            lastManualActionTime = System.currentTimeMillis()
                            setPendingPlaybackPaused(true)
                            resetMediaSessionProgress(0)
                            lastReportedPositionSec = -1
                            updateNotification(false)
                            onTrackCompletedCallback?.invoke(currentPlayingTrack)
                            advanceSharedPlaylist("completed")
                        }
                    }
                    player.prepareAsync()
                } catch (e: Exception) {
                    prepareJob?.cancel()
                    Log.e("MusicService", "applyMusicStatus setDataSource failed: ${e.message}")
                    isSwitchingTrack = false
                    mediaPlayerInTransientState = false
                    lastErrorTime = System.currentTimeMillis()
                    mediaPlayerInError = true
                    mainScope.launch {
                        updateNotification(false)
                        // 同步 bug 修复：setDataSource 抛异常(URL 404/网络立即失败)时
                        // 同样要把错误上抛到 ViewModel,避免 UI 永远显示"播放中"但 Service 静默 Error。
                        servicePlayer.onError?.invoke("applyMusicStatus setDataSource failed: ${e.message}")
                    }
                }
            } else {
                // 已知 MediaPlayer 处于 Error 状态：duration/currentPosition/isPlaying/pause/start/seekTo
                // 全部会再次触发 OnErrorListener（-38），进而调 updateNotification(false) → updateMediaSession → 再次读 player → 死循环。
                // 此处直接跳过：等待 playTrack 重新 prepare 成功后再恢复同步。
                if (mediaPlayerInError) return@launch
                // 过渡态（reset+setDataSource+prepareAsync 进行中）下读取同样会触发 -38——
                // 关键：不要用 try { player.X } catch 的伪防御，OnErrorListener 在异常抛出之前就会触发。
                if (mediaPlayerInTransientState) return@launch

                val durationMs = safeDurationMs().toInt()
                val positionMs = safeCurrentPositionMs()
                val isCompleted = !safeIsPlaying() && durationMs > 0 && positionMs >= durationMs - 500
                val shouldRestartCompletedTrack = isCompleted && !sPause && sTime == 0
                if (isCompleted && !shouldRestartCompletedTrack) return@launch

                withContext(Dispatchers.Main) {
                    if (mediaPlayerInError || mediaPlayerInTransientState || !playerEverPrepared) return@withContext
                    // suppressAutoResume：冷启动恢复期，同曲目的远端「playing」也当「paused」，不自动开播。
                    val effectivelyPaused = sPause || playbackInterrupted || suppressAutoResume
                    if (shouldRestartCompletedTrack) {
                        player.seekTo(0)
                        rememberMediaSessionProgress(0, durationMs)
                        if (!effectivelyPaused) player.start()
                        updateNotification(!effectivelyPaused)
                        updateMediaSession(!effectivelyPaused, force = true)
                        return@withContext
                    }
                    if (!effectivelyPaused != safeIsPlaying()) {
                        if (effectivelyPaused) player.pause() else player.start()
                        updateNotification(!effectivelyPaused)
                    }
                    val localSec = safeCurrentPositionMs() / 1000
                    if (effectivelyPaused) {
                        if (abs(localSec - sTime) > 2) {
                            player.seekTo(sTime * 1000)
                            rememberMediaSessionProgress(sTime * 1000, durationMs)
                            updateMediaSession(false, force = true)
                        }
                    } else {
                        // 同步 bug 修复：原版仅向前 seek（sTime > localSec + 3），
                        // Web→Android 路径下 Web 用户往后拖进度条时 Android 不会跟随。
                        // 改为双向同步：阈值 3s 覆盖 5s 周期 sync 的最大漂移；
                        // OkHttp SSE push 即时投递，seek 是单次跳跃而非循环。
                        // 与 QuantumViewModel.applyMusicStatus 对齐，保持两端一致行为。
                        val diff = sTime - localSec
                        if (diff > 3 || diff < -3) {
                            player.seekTo(sTime * 1000)
                            rememberMediaSessionProgress(sTime * 1000, durationMs)
                            updateMediaSession(true, force = true)
                        }
                    }
                }
            }
        }
        return true  // 通过了所有守卫检查，已投递到 playerScope
    }

    fun updateMusicStatusToServer(
        isPause: Boolean,
        time: Int,
        musicName: String = currentPlayingTrack,
        isExample: Boolean = isPlayingExample,
        updateTime: Long = System.currentTimeMillis()
    ) {
        if (hostName.isBlank() || roomName.isBlank() || musicName.isBlank()) return
        ioScope.launch {
            try {
                QuantumApi.updateMusicStatus(
                    hostName, roomName, userName,
                    isPause, time, musicName, isExample, updateTime
                )
            } catch (e: Exception) {
                Log.e("MusicService", "Update status failed: ${e.message}")
            }
        }
    }

    fun reportLocalStatus() {
        if (System.currentTimeMillis() - lastManualActionTime < MANUAL_COOLDOWN) return
        if (currentPlayingTrack.isBlank()) return
        if (!canReadMediaPlayer()) return
        try {
            updateMusicStatusToServer(
                isPause = !safeIsPlaying(),
                time = safeCurrentPositionMs() / 1000,
                musicName = currentPlayingTrack,
                isExample = isPlayingExample,
                updateTime = System.currentTimeMillis()
            )
            lastReportedPositionSec = safeCurrentPositionMs() / 1000
        } catch (_: Exception) {}
    }

    /**
     * 启动 5s 周期性进度上报。重复启动会先取消旧 job（KTV 切歌/退房场景）。
     * 实际是否上报由 [reportLocalStatusIfMoved] 在每轮根据 cooldown / 状态 / 位移阈值判定，
     * 故空转不会产生网络请求。
     */
    private fun startProgressSync() {
        progressSyncJob?.cancel()
        progressSyncJob = ioScope.launch {
            while (isActive) {
                delay(PROGRESS_SYNC_INTERVAL_MS)
                // ExoPlayer 的 currentPosition / isPlaying 等读取也要主线程,
                // 切到 Main 读 + 立刻切回 IO 写网络,两段都很短不阻塞。
                reportLocalStatusIfMoved()
            }
        }
    }

    private fun stopProgressSync() {
        progressSyncJob?.cancel()
        progressSyncJob = null
        lastReportedPositionSec = -1
    }

    /**
     * 周期性进度上报的实际判定：与 [reportLocalStatus] 共用 cooldown / hasTrack /
     * canReadMediaPlayer 守卫，额外加 2 秒位移阈值避免无变化时仍上报。
     * 暂停期间不上报（pause 状态变化已由手动 togglePlayPause 立即同步）。
     *
     * 线程:被 [startProgressSync] 在 ioScope 上调用,但本函数读取 ExoPlayer
     * 状态(canReadMediaPlayer / safeIsPlaying / safeCurrentPositionMs)需要
     * 主线程(ExoPlayer 强校验)。用 withContext(Dispatchers.Main) 切换。
     */
    private suspend fun reportLocalStatusIfMoved() {
        if (!hasJoinedRoom) return
        if (currentPlayingTrack.isBlank()) return
        if (System.currentTimeMillis() - lastManualActionTime < MANUAL_COOLDOWN) return
        val (isPlaying, pos) = withContext(Dispatchers.Main) {
            if (!canReadMediaPlayer()) return@withContext false to 0
            if (!safeIsPlaying()) return@withContext false to 0
            true to (safeCurrentPositionMs() / 1000)
        }
        if (!isPlaying || pos <= 0) return
        if (kotlin.math.abs(pos - lastReportedPositionSec) < 2) return
        try {
            updateMusicStatusToServer(
                isPause = false,
                time = pos,
                musicName = currentPlayingTrack,
                isExample = isPlayingExample,
                updateTime = System.currentTimeMillis()
            )
            lastReportedPositionSec = pos
        } catch (_: Exception) {}
    }

    // =========================================================================
    // WorkManager 兜底
    // =========================================================================

    private fun startWorkManagerSync() {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val workRequest = PeriodicWorkRequestBuilder<MusicSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                MusicSyncWorker.WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest
            )
        } catch (e: Exception) {
            Log.e("MusicService", "WorkManager schedule failed: ${e.message}")
        }
    }

    // =========================================================================
    // 封面加载
    // =========================================================================

    private fun loadAlbumArtAsync(trackName: String, isExample: Boolean) {
        val coverUrl = if (isExample) {
            QuantumApi.getExampleCoverUrl(hostName, trackName)
        } else {
            QuantumApi.getRoomCoverUrl(hostName, roomName, trackName)
        }

        ImageCache.get(coverUrl)?.let { cached ->
            if (currentPlayingTrack == trackName) {
                currentAlbumArt = cached
                Handler(Looper.getMainLooper()).post {
                    forceUpdateNotification(isEffectivelyPlaying())
                }
            }
            return
        }

        thread(name = "AlbumArtLoader") {
            try {
                val cacheFile = File(cacheDir, "covers/${coverUrl.md5()}.jpg")
                val bitmap: Bitmap? = if (cacheFile.exists()) {
                    BitmapFactory.decodeFile(cacheFile.absolutePath)
                } else {
                    val response = coverHttpClient.newCall(
                        okhttp3.Request.Builder().url(coverUrl).build()
                    ).execute()
                    if (response.isSuccessful) {
                        val bytes = response.body?.bytes()
                        if (bytes != null) {
                            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (decoded != null) {
                                try {
                                    val dir = File(cacheDir, "covers").also { it.mkdirs() }
                                    FileOutputStream(File(dir, "${coverUrl.md5()}.jpg")).use {
                                        decoded.compress(Bitmap.CompressFormat.JPEG, 90, it)
                                    }
                                } catch (e: Exception) {
                                    Log.w("MusicService", "Disk cache write failed: ${e.message}")
                                }
                            }
                            decoded
                        } else null
                    } else null
                }

                if (bitmap != null) {
                    ImageCache.put(coverUrl, bitmap)
                    Handler(Looper.getMainLooper()).post {
                        if (currentPlayingTrack == trackName) {
                            currentAlbumArt = bitmap
                            forceUpdateNotification(isEffectivelyPlaying())
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MusicService", "loadAlbumArtAsync exception: ${e.message}", e)
            }
        }
    }

    private fun forceUpdateNotification(isPlaying: Boolean) {
        updatePlaybackWakeLock(isPlaying)
        val nm = getSystemService(NotificationManager::class.java)
        nm?.cancel(NOTIFICATION_ID)
        updateMediaSession(isPlaying, force = true)
        nm?.notify(NOTIFICATION_ID, createNotification(isPlaying))
    }

    private fun getCachedAlbumArt(trackName: String, isExample: Boolean): Bitmap? {
        val coverUrl = if (isExample) {
            QuantumApi.getExampleCoverUrl(hostName, trackName)
        } else {
            QuantumApi.getRoomCoverUrl(hostName, roomName, trackName)
        }

        ImageCache.get(coverUrl)?.let { return it }

        val cacheFile = File(cacheDir, "covers/${coverUrl.md5()}.jpg")
        return if (cacheFile.exists()) {
            BitmapFactory.decodeFile(cacheFile.absolutePath)?.also {
                ImageCache.put(coverUrl, it)
            }
        } else null
    }

    // =========================================================================
    // 通知
    // =========================================================================

    internal fun updateNotification(isPlaying: Boolean) {
        updatePlaybackWakeLock(isPlaying)
        updateMediaSession(isPlaying)
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, createNotification(isPlaying))
    }

    /** Keep the CPU awake only while audio is expected to be playing. */
    private fun updatePlaybackWakeLock(isPlaying: Boolean) {
        val lock = wakeLock ?: return
        if (isPlaying) {
            if (!lock.isHeld) lock.acquire()
        } else if (lock.isHeld) {
            lock.release()
        }
    }

    private fun createNotification(isPlaying: Boolean): Notification {
        val pkg = packageName
        val mainIntent = packageManager.getLaunchIntentForPackage(pkg)?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
        val playPauseAction = if (isPlaying) ACTION_PAUSE else ACTION_PLAY
        val playPauseIntent = PendingIntent.getService(
            this, 1,
            Intent(this, MusicService::class.java).setAction(playPauseAction),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val nextIntent = PendingIntent.getService(
            this, 2,
            Intent(this, MusicService::class.java).setAction(ACTION_NEXT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val previousIntent = PendingIntent.getService(
            this, 3,
            Intent(this, MusicService::class.java).setAction(ACTION_PREVIOUS),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, MUSIC_CHANNEL_ID)
            .setContentTitle(currentPlayingTrack.ifBlank { "Quantum 一起听" })
            .setContentText(if (isPlaying) "正在播放" else "已暂停")
            .setSmallIcon(R.drawable.quantum_icon)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_media_previous, "上一首", previousIntent)
            .addAction(
                if (isPlaying) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play,
                if (isPlaying) "暂停" else "播放",
                playPauseIntent
            )
            .addAction(android.R.drawable.ic_media_next, "下一首", nextIntent)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
                    .setShowCancelButton(false)
            )

        mainIntent?.let { builder.setContentIntent(it) }

        val largeIcon = currentAlbumArt
            ?: BitmapFactory.decodeResource(resources, android.R.drawable.ic_media_play)
        builder.setLargeIcon(largeIcon)

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                MUSIC_CHANNEL_ID, "音乐播放服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "显示当前播放曲目和媒体控制按钮"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun createMessageNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                MESSAGE_CHANNEL_ID, "房间消息通知",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "显示房间内的聊天消息通知"
                setShowBadge(true)
                enableVibration(true)
                vibrationPattern = longArrayOf(100, 200, 100, 200)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun showMessageNotification(sender: String, message: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        } ?: return
        val notifId = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        val pendingIntent = PendingIntent.getActivity(
            this, notifId, launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, MESSAGE_CHANNEL_ID)
            .setSmallIcon(R.drawable.quantum_icon)
            .setContentTitle(sender)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .build()

        getSystemService(NotificationManager::class.java)?.notify(notifId, notification)
    }
}
