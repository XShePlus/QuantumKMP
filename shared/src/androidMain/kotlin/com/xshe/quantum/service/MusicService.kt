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
import com.xshe.quantum.shared.R
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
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

    var playList: List<String> = emptyList()
    var playListIsExample: Boolean = false

    @Volatile
    var isSwitchingTrack: Boolean = false

    private var lastUpdateMediaSessionTime: Long = 0L
    private val UPDATE_MEDIA_SESSION_THROTTLE = 200L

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
            acquire(12 * 60 * 60 * 1000L)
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
                    sseStopped = false
                    sseHandler.postDelayed({ startSSE() }, 500L)
                    Log.d("MusicService", "SSE restored: room=$roomName host=$hostName")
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
        startForeground(NOTIFICATION_ID, createNotification(safeIsPlaying()))

        when (intent?.action) {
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
                override fun onPlay() { togglePlayPause() }
                override fun onPause() { togglePlayPause() }
                override fun onSkipToNext() { playNext() }
                override fun onSkipToPrevious() { playPrevious() }
                override fun onSeekTo(pos: Long) {
                    val player = mediaPlayer ?: return
                    val track = currentPlayingTrack
                    val isExample = isPlayingExample
                    // 同步 bug 修复：直接读 player.isPlaying 在过渡态（Preparing/Resetting）
                    // 会抛 IllegalStateException；OnErrorListener 在异常抛出之前触发，
                    // 把 mediaPlayerInError=true 设到正在准备中的 player 上，污染状态并让
                    // 后续 canReadMediaPlayer 误判。用 safeIsPlaying() 守卫，canReadMediaPlayer
                    // 返回 false 时 wantResume 也安全降为 false。
                    val wantResume = safeIsPlaying()

                    try {
                        if (mediaPlayerInError) {
                            // Error 状态下 player.seekTo() 会再触发 -38——走完整 reset+prepareAsync，
                            // OnPrepared 触发时再 seekTo 到目标位置，让用户拖动灵动岛进度条真正生效。
                            mediaPlayerInError = false
                            lastManualActionTime = System.currentTimeMillis()
                            lastErrorTime = 0L  // 主动 seek 应当不受 5s 退避限制
                            if (track.isBlank()) {
                                player.reset()
                                updateMediaSession(false)
                                return
                            }
                            val playUrl = if (isExample) {
                                QuantumApi.getExampleStreamUrl(hostName, track)
                            } else {
                                QuantumApi.getStreamUrl(hostName, roomName, track)
                            }
                            isSwitchingTrack = true
                            try { player.reset() } catch (_: Exception) {}
                            mediaPlayerInTransientState = true
                            player.setDataSource(playUrl)
                            // 用本地 val 持有 listener,既可拿到清晰标签 return@seekHandler,
                            // 又与同步 bug 修复的 identity check 语义兼容(标签 lambda 与
                            // 属性赋值 lambda 在功能上等价,这里仅为了 label 可见性)。
                            val seekHandler: (Any) -> Unit = handler@{ tag ->
                                // 同步 bug 修复：seek-to 错误恢复路径的 listener 之前没有 identity check，
                                // 与 [[android-listener-identity]] 记录的 doPlayTrack 同源问题——若 SSE
                                // 在 STATE_READY 触发前到达并启动 applyMusicStatusInternal 替换
                                // mediaPlayer，旧 wrapper 的回调会在新 wrapper 已建好后到达，调用
                                // mediaPlayer?.start() 等会污染新 player 状态并让 canReadMediaPlayer()
                                // 误判。identity check 用 wrapper 的 identityTag 把 stale 回调挡掉。
                                if (mediaPlayer?.identityTag() !== tag) return@handler
                                isSwitchingTrack = false
                                mediaPlayerInTransientState = false
                                mediaPlayerInError = false
                                mediaPlayer?.seekTo(pos.toInt())
                                if (wantResume) mediaPlayer?.start()
                                mainScope.launch {
                                    updateMediaSession(wantResume)
                                    updateMusicStatusToServer(
                                        isPause = !wantResume,
                                        time = pos.toInt() / 1000,
                                        musicName = track,
                                        isExample = isExample
                                    )
                                }
                            }
                            player.onPrepared = seekHandler
                            player.onError = errHandler@{ what, extra ->
                                if (mediaPlayer?.identityTag() !== player.identityTag()) return@errHandler true
                                Log.e("MusicService", "onSeekTo prepare error: what=$what extra=$extra")
                                isSwitchingTrack = false
                                lastErrorTime = System.currentTimeMillis()
                                mediaPlayerInError = true
                                mediaPlayerInTransientState = false
                                true
                            }
                            player.onCompletion = compHandler@{
                                if (mediaPlayer?.identityTag() !== player.identityTag()) return@compHandler
                                mainScope.launch {
                                    updateMusicStatusToServer(
                                        isPause = true, time = 0,
                                        musicName = currentPlayingTrack
                                    )
                                    onTrackCompletedCallback?.invoke(currentPlayingTrack)
                                    servicePlayer.onCompletion?.invoke()
                                }
                            }
                            player.prepareAsync()
                            // 立即刷新进度条到目标位置，让用户看到拖动有响应
                            val snapPos = pos.toInt()
                            val state = PlaybackStateCompat.Builder()
                                .setState(
                                    if (wantResume) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                                    snapPos.toLong(),
                                    if (wantResume) 1.0f else 0.0f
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
                            this@MusicService.mediaSession.setPlaybackState(state)
                            return
                        }

                        // 正常路径：player 在 Started/Paused/Prepared 等可 seek 状态
                        // 同样守 canReadMediaPlayer：SSE 在 onSeekTo 进入瞬间刚触发 applyMusicStatus
                        // 切到新 track，新 player 还在 Preparing，此时下面 player.seekTo 会 -38。
                        if (!canReadMediaPlayer()) return
                        val localIsPlaying = safeIsPlaying()
                        player.seekTo(pos.toInt())
                        // 同步 bug 修复：正常 seek 路径之前没有设置 lastManualActionTime，
                        // 导致 SSE 回显本机刚 seek 的位置时被 applyMusicStatusInternal / 节流挡不住，
                        // 用户拖动灵动岛进度条可能反复触发 seek 抖动。Error 恢复路径已在上面设置过。
                        lastManualActionTime = System.currentTimeMillis()
                        updateMediaSession(localIsPlaying)
                        if (currentPlayingTrack.isNotBlank()) {
                            updateMusicStatusToServer(
                                isPause = !localIsPlaying,
                                time = pos.toInt() / 1000,
                                musicName = currentPlayingTrack,
                                isExample = isPlayingExample
                            )
                        }
                    } catch (_: Exception) {}
                }
            })
            isActive = true
        }
    }

    private fun updateMediaSession(isPlaying: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastUpdateMediaSessionTime < UPDATE_MEDIA_SESSION_THROTTLE) return
        lastUpdateMediaSessionTime = now

        val readable = canReadMediaPlayer()

        val state = PlaybackStateCompat.Builder()
            .setState(
                if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                if (readable) try { (mediaPlayer?.getCurrentPosition() ?: 0).toLong() } catch (_: Exception) { 0L } else 0L,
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
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, if (readable) try { mediaPlayer?.getDuration()?.toLong() ?: 0L } catch (_: Exception) { 0L } else 0L)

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
        val baseUrl = if (hostName.startsWith("http")) hostName else "https://$hostName"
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
            updateMediaSession(safeIsPlaying())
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
        }
    }

    fun setHasJoinedRoom(joined: Boolean) {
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
        if (playList.isEmpty() || currentPlayingTrack.isBlank()) return
        val index = playList.indexOf(currentPlayingTrack)
        if (index == -1 || index >= playList.size - 1) return
        playTrack(playList[index + 1], playListIsExample)
    }

    fun playPrevious() {
        if (playList.isEmpty() || currentPlayingTrack.isBlank()) return
        val index = playList.indexOf(currentPlayingTrack)
        if (index == -1 || index <= 0) return
        playTrack(playList[index - 1], playListIsExample)
    }

    fun togglePlayPause(): Boolean {
        return mediaPlayer?.let { player ->
            if (mediaPlayerInError) {
                // Error 状态下 pause/start/currentPosition 都会触发 OnErrorListener（-38）并死循环
                // 静默返回当前名义状态：用户点的就是已暂停，让用户再点一次触发重新 prepare
                return@let mediaPlayer?.let { mp ->
                    // 仍然把"预期"状态同步给服务器，但不去碰 player
                    // 用 safeIsPlaying 替代直接读 isPlaying
                    val wantPlaying = !safeIsPlaying()
                    updateMusicStatusToServer(
                        isPause = !wantPlaying,
                        time = 0,
                        musicName = currentPlayingTrack
                    )
                    !wantPlaying
                } ?: false
            }
            // 过渡态下 player.pause()/start() 也会触发 -38，直接同步"预期"状态给服务器
            if (mediaPlayerInTransientState) {
                val wantPlaying = !safeIsPlaying()
                updateMusicStatusToServer(
                    isPause = !wantPlaying,
                    time = 0,
                    musicName = currentPlayingTrack
                )
                return@let wantPlaying
            }
            val isP = safeIsPlaying()
            if (isP) {
                player.pause()
                lastManualActionTime = System.currentTimeMillis()
                updateMusicStatusToServer(isPause = true, time = safeCurrentPositionMs() / 1000)
                updateNotification(false)
                false
            } else {
                player.start()
                lastManualActionTime = System.currentTimeMillis()
                updateMusicStatusToServer(isPause = false, time = safeCurrentPositionMs() / 1000)
                updateNotification(true)
                true
            }
        } ?: false
    }

    fun stopMusic() {
        // 串行：等待上一个 playTrack/applyMusicStatus 完成，避免 stop/reset 撞上 Preparing 状态
        val prev = lastPlayJob
        lastPlayJob = playerScope.launch {
            prev?.cancelAndJoin()
            try {
                // 等待 native prepareAsync 完成，避免 reset() 撞上 Preparing 状态 (-38)
                // 加超时防止死锁：若上一次 prepare 因异常未 complete/cancel，15s 后强行继续
                withTimeoutOrNull(15_000L) { prepareJob?.join() }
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
                updateNotification(false)
            }
        }
    }

    fun pausePlayback() {
        try {
            // 守卫：Error/过渡态上 pause()/isPlaying/currentPosition 都会触发 -38
            if (!canReadMediaPlayer()) {
                updateMusicStatusToServer(isPause = true, time = 0, musicName = currentPlayingTrack)
                return
            }
            mediaPlayer?.let { player ->
                player.pause()
                lastManualActionTime = System.currentTimeMillis()
                updateMusicStatusToServer(isPause = true, time = safeCurrentPositionMs() / 1000)
                updateNotification(false)
            }
        } catch (_: Exception) {}
    }

    fun seekTo(positionMs: Int) {
        // Error/过渡态下 seekTo 会触发 -38。ServiceAudioPlayer.seekTo 已经先做过守卫，
        // 但这里还是加一道防御。
        if (!canReadMediaPlayer()) return
        val player = mediaPlayer ?: return
        try {
            player.seekTo(positionMs)
            // 同步 bug 修复：原版 seekTo 不更新 lastManualActionTime，留下竞态窗口——
            // Android 用户在 t=0 seek 到 60s，另一端（Web）在 t≈-1s 也 seek 过到 30s
            // 但 SSE 还在路上；t≈100ms Web 的旧 SSE 到达 Android 时，cooldown 已过期，
            // applyMusicStatusInternal 的 else 分支看到 diff=30s 把 Android 弹回 30s，
            // 撤销刚刚 Android 用户的 seek 操作。pausePlayback/playTrackInternal/
            // togglePlayPause 都更新此时间戳，seekTo 缺失是不一致——补齐。
            lastManualActionTime = System.currentTimeMillis()
            updateMediaSession(safeIsPlaying())
        } catch (_: Exception) {}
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
        lastManualActionTime = System.currentTimeMillis()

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
            // 注意：doPlayTrack 开头会 withTimeoutOrNull(15s) { prepareJob?.join() }，
            // 保证 reset() 不会撞上正在进行的 native prepareAsync，无需此处额外防重入。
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

        // 10s 超时
        val timeoutJob = playerScope.launch {
            delay(10_000L)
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
                withTimeoutOrNull(15_000L) { prepareJob?.join() }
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
                mediaPlayer?.start()
                mainScope.launch {
                    forceUpdateNotification(true)
                    updateMusicStatusToServer(isPause = false, time = 0, musicName = fileName, isExample = isExample)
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
                    updateNotification(false)
                    updateMusicStatusToServer(
                        isPause = true, time = 0,
                        musicName = currentPlayingTrack
                    )
                    onTrackCompletedCallback?.invoke(currentPlayingTrack)
                    servicePlayer.onCompletion?.invoke()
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
        val sPause = json["is_music_pause"]?.jsonPrimitive?.booleanOrNull ?: true
        val sTime = json["current_music_time"]?.jsonPrimitive?.intOrNull ?: 0
        val sMusic = json["current_music"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val sExampleMode = json["is_playing_example"]?.jsonPrimitive?.booleanOrNull ?: false
        val applied = applyMusicStatusInternal(sPause, sTime, sMusic, sExampleMode)
        if (applied) {
            servicePlayer.onRemoteMusicStatus?.invoke(
                MusicStatus(
                    is_music_pause = sPause,
                    current_music_time = sTime,
                    current_music = sMusic,
                    is_playing_example = sExampleMode
                )
            )
        }
    }

    fun applyMusicStatus(status: MusicStatus) {
        val applied = applyMusicStatusInternal(
            sPause = status.is_music_pause,
            sTime = status.current_music_time,
            sMusic = status.current_music,
            sExampleMode = status.is_playing_example
        )
        if (applied) {
            servicePlayer.onRemoteMusicStatus?.invoke(status)
        }
    }

    /** @return true 如果状态被实际应用（未被节流/冷却/守卫拦截） */
    private fun applyMusicStatusInternal(
        sPause: Boolean, sTime: Int, sMusic: String, sExampleMode: Boolean
    ): Boolean {
        if (sMusic.isBlank()) return false
        if (isSwitchingTrack) return false
        if (!hasJoinedRoom) return false

        val trackChanged = sMusic != currentPlayingTrack || sExampleMode != isPlayingExample
        val now = System.currentTimeMillis()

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
                // 双保险:playerScope 排队期间 lastManualActionTime 可能再次被刷新
                // (用户在切歌处理中又拖动了一下进度条)。即便进了切歌分支也再校一次,
                // 否则 cooldown 期间被本机手动操作把 SSE 切歌请求再次覆盖。
                if (System.currentTimeMillis() - lastManualActionTime < MANUAL_COOLDOWN) return@launch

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

                loadAlbumArtAsync(sMusic, sExampleMode)

                val playUrl = if (sExampleMode) {
                    QuantumApi.getExampleStreamUrl(hostName, sMusic)
                } else {
                    QuantumApi.getStreamUrl(hostName, roomName, sMusic)
                }

                try {
                    if (playerEverPrepared) {
                        withTimeoutOrNull(5_000L) { prepareJob?.join() }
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

                    // 15s 超时：防止 prepareAsync 因网络/服务端问题永久卡住，
                    // 导致 isSwitchingTrack / mediaPlayerInTransientState 无法清除，
                    // 阻塞 ViewModel 和 MusicService SSE 的所有后续同步。
                    // 同步 bug 修复：超时必须回滚 ViewModel 的 isPlaying / currentPlayingTrack
                    // 状态——否则 Web→Android 路径下,applyMusicStatus 已通过 onRemoteMusicStatus
                    // 把 UI 置为"播放中",但 MediaPlayer 实际卡死在 Preparing,UI 永远不还原。
                    val statusTimeoutJob = playerScope.launch {
                        delay(15_000L)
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
                        mediaPlayer?.seekTo(sTime * 1000)
                        if (!sPause) mediaPlayer?.start()
                        mainScope.launch { forceUpdateNotification(!sPause) }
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
                            updateNotification(false)
                            updateMusicStatusToServer(isPause = true, time = 0, musicName = currentPlayingTrack)
                            onTrackCompletedCallback?.invoke(currentPlayingTrack)
                            servicePlayer.onCompletion?.invoke()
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
                if (isCompleted) return@launch

                withContext(Dispatchers.Main) {
                    if (mediaPlayerInError || mediaPlayerInTransientState || !playerEverPrepared) return@withContext
                    if (!sPause != safeIsPlaying()) {
                        if (sPause) player.pause() else player.start()
                        updateNotification(!sPause)
                    }
                    val localSec = safeCurrentPositionMs() / 1000
                    if (sPause) {
                        if (abs(localSec - sTime) > 2) player.seekTo(sTime * 1000)
                    } else {
                        // 同步 bug 修复：原版仅向前 seek（sTime > localSec + 3），
                        // Web→Android 路径下 Web 用户往后拖进度条时 Android 不会跟随。
                        // 改为双向同步：阈值 3s 覆盖 5s 周期 sync 的最大漂移；
                        // OkHttp SSE push 即时投递，seek 是单次跳跃而非循环。
                        // 与 QuantumViewModel.applyMusicStatus 对齐，保持两端一致行为。
                        val diff = sTime - localSec
                        if (diff > 3 || diff < -3) {
                            player.seekTo(sTime * 1000)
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
                    forceUpdateNotification(safeIsPlaying())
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
                            forceUpdateNotification(safeIsPlaying())
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MusicService", "loadAlbumArtAsync exception: ${e.message}", e)
            }
        }
    }

    private fun forceUpdateNotification(isPlaying: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.cancel(NOTIFICATION_ID)
        updateMediaSession(isPlaying)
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
        updateMediaSession(isPlaying)
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, createNotification(isPlaying))
    }

    private fun createNotification(isPlaying: Boolean): Notification {
        val pkg = packageName
        val mainIntent = packageManager.getLaunchIntentForPackage(pkg)?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
        val playPauseIntent = PendingIntent.getService(
            this, 1,
            Intent(this, MusicService::class.java).setAction(ACTION_PLAY_PAUSE),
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
