package com.xshe.quantum.audio

import android.content.Context
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * ExoPlayer 包装 —— 暴露 [android.media.MediaPlayer] 风格的 API,
 * 让现有 MusicService 状态机(mediaPlayerInError / mediaPlayerInTransientState /
 * playerEverPrepared 等以 MediaPlayer 回调驱动的语义)可以渐进迁移,
 * 而不需要重写 1700+ 行的播放控制逻辑。
 *
 * 与原生 MediaPlayer 的关键差异:
 * - MediaPlayer 每次切歌需 release()+new()(native 分配 20-30ms)；
 *   ExoPlayer 用 [ExoPlayer.stop] + [ExoPlayer.clearMediaItems] 复用同一 C++ 对象,
 *   切歌开销降到 0。
 * - MediaPlayer 内部 [android.media.MediaHTTPConnection] 与项目 OkHttp 池不共享;
 *   此 wrapper 通过 [OkHttpDataSource] 复用 [okHttpClient],SSE / 封面 / 音频走同一池。
 * - ExoPlayer 自动使用 HTTP Range 头(配合服务端 _send_with_range,
 *   下几 MB 即可开播,无需下完整 MP3)。
 *
 * State machine 映射:
 * - 旧 `setOnPreparedListener` → ExoPlayer `Player.STATE_READY` 触发
 * - 旧 `setOnErrorListener` → ExoPlayer `onPlayerError(PlaybackException)`
 * - 旧 `setOnCompletionListener` → ExoPlayer `Player.STATE_ENDED` 触发
 *   (注意:与 MediaPlayer 不同,ExoPlayer 在 STATE_ENDED 后不会自动重播,
 *   行为对齐 — 本应用也从未依赖 MediaPlayer 的循环)
 *
 * 状态读取安全:`getDuration` / `getCurrentPosition` / `isPlaying` 在 ExoPlayer
 * 中通常安全(不会抛 IllegalStateException),但本 wrapper 仍提供 try-catch
 * 防御,避免 OnErrorListener 反馈死循环。
 */
class ExoPlayerWrapper(
    context: Context,
    private val okHttpClient: OkHttpClient = defaultOkHttpClient(),
    wakeMode: Int = 0  // 0 = 不持 WakeLock;ExoPlayer 通过 ExoPlayer.Builder.handleAudioBecomingNoisy() 管理
) {
    companion object {
        private const val TAG = "ExoPlayerWrapper"

        /**
         * 默认 OkHttp 客户端。ExoPlayer 通过 OkHttpDataSource 走这个池,
         * 与 MusicService.sseHttpClient / coverHttpClient 复用 DNS + TCP + TLS 状态。
         *
         * 这里给一个保守默认值(由调用方在构造时传入项目内共享的 client);
         * 默认 fallback 仅在调用方未传 client 时使用,连接池不跨 wrapper 实例共享,
         * 失去迁移收益。
         */
        private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)  // 0 = infinite,与原 sseHttpClient 一致,长流不退
            .build()
    }

    // ── ExoPlayer 构造 ──────────────────────────────────────────────────────

    // 字段顺序至关重要:Kotlin 按声明顺序初始化属性。
    // 必须在 exoPlayer 之前声明 internalListener,因为 exoPlayer 的
    // .also { it.addListener(internalListener) } 立即引用它(同一次构造中)。
    // 之前 internalListener 声明在 exoPlayer 之后,触发 NullPointerException
    // at androidx.media3.exoplayer.ExoPlayerImpl.addListener。

    /**
     * 当前 wrapper 实例的"身份句柄",用于 listener identity check。
     * 模拟原 MediaPlayer `mediaPlayer === mp` 检查 — 旧 player 的 stale
     * 回调必须被挡掉,避免污染新 player 状态。
     */
    private val tag: Any = Any()

    /**
     * MediaPlayer 风格 prepared 回调:onPrepared 接收 player 实例(模拟 MediaPlayer.OnPreparedListener)。
     * ExoPlayer 在 STATE_READY 触发,等价于 MediaPlayer.prepareAsync 完成后 onPrepared。
     */
    var onPrepared: ((Any) -> Unit)? = null

    /**
     * MediaPlayer 风格 error 回调:接收 what(Int)/extra(Int) — 模拟 MediaPlayer.OnErrorListener。
     * 真实 ExoPlayer 错误在 [PlaybackException.errorCode] 中,我们用负数约定:
     *   what = -errorCode (e.g. -10001 = ERROR_CODE_IO_BAD_HTTP_STATUS)
     *   extra = 0(占位)
     * 这样上层 MediaPlayer 风格的错误码日志(what=-10001 等)不需要修改。
     */
    var onError: ((Int, Int) -> Boolean)? = null

    /**
     * MediaPlayer 风格 completion 回调:无参数,模拟 MediaPlayer.OnCompletionListener。
     * ExoPlayer 在 STATE_ENDED 触发。
     */
    var onCompletion: (() -> Unit)? = null

    /** MediaPlayer 的 onPrepared 每次 prepareAsync 只触发一次。ExoPlayer 在 seek
     * 后可能从 BUFFERING 再次进入 READY，必须过滤这些重复状态转换。 */
    private var prepareCallbackPending: Boolean = false

    /** 首播延迟诊断：记录 prepareAsync 调用时刻，STATE_BUFFERING/READY 时打印相对耗时，
     *  定位 13s 究竟花在建连/首字节/缓冲/解码哪一段。 */
    private var prepareStartMs: Long = 0L
    private var sawBuffering: Boolean = false

    // ── 内部 listener 路由(必须在 exoPlayer 之前)──────────────────────

    private val internalListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    // 首播诊断：进入缓冲 = 已开始加载。与 prepareAsync 的间隔≈调度延迟。
                    if (prepareStartMs > 0 && !sawBuffering) {
                        sawBuffering = true
                        Log.d(TAG, "load: BUFFERING @ +${System.currentTimeMillis() - prepareStartMs}ms")
                    }
                }
                Player.STATE_READY -> {
                    // ExoPlayer 视 prepare 完成为 STATE_READY;调用方可能在
                    // setDataSource + prepare() 后立即 setOnPreparedListener,
                    // 监听器要确认 tag 仍指向当前实例(防止 stale 回调)。
                    if (prepareCallbackPending) {
                        prepareCallbackPending = false
                        // 首播诊断：READY 相对 prepareAsync 的总耗时 = 建连+首字节+缓冲到
                        // bufferForPlaybackMs 的总和。对比 BUFFERING 时间戳可拆分网络 vs 缓冲。
                        if (prepareStartMs > 0) {
                            Log.d(TAG, "load: READY @ +${System.currentTimeMillis() - prepareStartMs}ms")
                        }
                        onPrepared?.invoke(tag)
                    }
                }
                Player.STATE_ENDED -> {
                    onCompletion?.invoke()
                }
                // STATE_IDLE 不触发任何回调
                // — 模拟 MediaPlayer 的"过渡态不主动通知"语义
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (prepareStartMs > 0) {
                Log.e(TAG, "load: ERROR @ +${System.currentTimeMillis() - prepareStartMs}ms code=${error.errorCodeName}")
            }
            prepareCallbackPending = false
            // errorCode 是 PlaybackException 的字段,模拟 MediaPlayer what/extra 风格
            val what = -error.errorCode  // 负数避免与 MediaPlayer 真实 what 码撞车
            val extra = 0
            // onError 返回 Boolean 表示是否"消费"(MediaPlayer 语义)。
            // ExoPlayer 不消费,固定返回 true;调用方拿不到 false。
            onError?.invoke(what, extra)
        }
    }

    private val exoPlayer: ExoPlayer = run {
        val upstream = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent("QuantumKMP/1.0")
        val factory = DefaultDataSource.Factory(context, upstream)

        // 首播延迟修复：MP3 大多不带 Xing/VBRI seek 头，Mp3Extractor 默认在 prepare
        // 阶段会多读数据来推断时长/建立 seek 表，拖慢首个可播帧就绪。开启 CBR seeking
        // 后按恒定比特率估算，prepare 立即用文件头几帧即可就绪，seek 仍可用。
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
        val mediaSourceFactory = DefaultMediaSourceFactory(factory, extractorsFactory)

        // 首播延迟修复（核心）：DefaultLoadControl 默认 bufferForPlaybackMs=2500，
        // 即使数据已到，ExoPlayer 也要先缓冲满 2.5s 才进 STATE_READY→start，
        // 与 Web 端 HTML5 audio(HAVE_FUTURE_DATA 几百 ms 即播) 差距明显，这是
        // 「点 ▶ 到出声」超长延迟的主因。把开播/重缓冲后开播门槛降到 250ms/500ms，
        // minBuffer 保持较低、maxBuffer 保留默认让稳态仍有充足预缓冲抗抖动。
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                /* bufferForPlaybackMs = */ 250,
                /* bufferForPlaybackAfterRebufferMs = */ 500
            )
            .build()

        ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()
            .also { it.addListener(internalListener) }  // internalListener 必须先初始化
    }

    // ── MediaPlayer 风格 API ────────────────────────────────────────────────

    /**
     * 设置音频源。等价于 MediaPlayer.setDataSource(String)。
     * ExoPlayer 通过 [ExoPlayer.setMediaItem] 异步缓冲,不立即开始网络请求
     * 直到 [prepareAsync] 被调用。
     */
    fun setDataSource(url: String) {
        exoPlayer.setMediaItem(MediaItem.fromUri(url))
    }

    /**
     * 异步准备。等价于 MediaPlayer.prepareAsync()。
     * ExoPlayer 实际是 [ExoPlayer.prepare] —— 是同步 API 但内部异步加载,
     * STATE_READY 通过 listener 回调,与 MediaPlayer 行为一致。
     */
    fun prepareAsync() {
        prepareCallbackPending = true
        prepareStartMs = System.currentTimeMillis()
        sawBuffering = false
        exoPlayer.prepare()
    }

    /** 开始/恢复播放。等价于 MediaPlayer.start()。 */
    fun start() {
        exoPlayer.playWhenReady = true
    }

    /** 暂停。等价于 MediaPlayer.pause()。 */
    fun pause() {
        exoPlayer.playWhenReady = false
    }

    /**
     * 跳转到指定毫秒位置。等价于 MediaPlayer.seekTo(int)。
     * ExoPlayer.seekTo 是异步的,完成后通过 onPlaybackStateChanged 维持状态;
     * 调用方不需要额外等 onSeekComplete(原 MediaPlayer 也通常不监听)。
     */
    fun seekTo(positionMs: Int) {
        exoPlayer.seekTo(positionMs.toLong())
    }

    /**
     * 停止。等价于 MediaPlayer.stop()(进入 Stopped 状态)。
     * ExoPlayer 没有等价的 "stopped" 状态 — 用 [ExoPlayer.stop] 进入
     * 但仍保留 media items,语义上可读可写;为模拟 MediaPlayer 行为,
     * 切歌路径应该用 [reset] 而非 [stop]。
     */
    fun stop() {
        prepareCallbackPending = false
        exoPlayer.stop()
    }

    /**
     * 重置。等价于 MediaPlayer.reset()。
     * 切歌主路径:stop + clearMediaItems,复用同一 ExoPlayer 实例(避免
     * native 重新分配)。这与原 MediaPlayer.reset 行为对齐(状态机回到 Idle
     * 但 listeners / audio attributes 保留)。
     */
    fun reset() {
        prepareCallbackPending = false
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
    }

    /**
     * 释放。等价于 MediaPlayer.release()。
     * 之后本 wrapper 不可再用 — 调用方负责把字段置 null 防止误用。
     */
    fun release() {
        try {
            prepareCallbackPending = false
            exoPlayer.removeListener(internalListener)
            exoPlayer.release()
        } catch (e: Exception) {
            Log.w(TAG, "release error: ${e.message}")
        }
    }

    // ── 状态查询(模拟 MediaPlayer getter)──────────────────────────────

    /**
     * 当前播放位置(毫秒)。ExoPlayer 在 IDLE 状态返回 0,不会抛异常。
     * 包 try-catch 防御 OnErrorListener 反馈死循环 — 即便在 Buffering 中
     * 也不应触发 error。
     */
    fun getCurrentPosition(): Int = try {
        exoPlayer.currentPosition.toInt()
    } catch (e: Exception) {
        Log.w(TAG, "getCurrentPosition error: ${e.message}")
        0
    }

    /**
     * 媒体总时长(毫秒)。ExoPlayer.duration 在未准备好时返回 C.TIME_UNSET(=-9223372036854775807L),
     * 转 Int 会溢出;上层在 canReadMediaPlayer 守卫下才调用,这里转 0。
     */
    fun getDuration(): Int = try {
        val d = exoPlayer.duration
        if (d <= 0L || d == Long.MAX_VALUE || d == Long.MIN_VALUE) 0
        else d.toInt()
    } catch (e: Exception) {
        Log.w(TAG, "getDuration error: ${e.message}")
        0
    }

    /** 是否正在播放。ExoPlayer.isPlaying 在 IDLE/ENDED 都返回 false,不会抛异常。 */
    fun isPlaying(): Boolean = try {
        exoPlayer.isPlaying
    } catch (e: Exception) {
        false
    }

    // ── 内部辅助:用于 listener identity check ─────────────────────────

    /**
     * 暴露 tag 给调用方做 identity check:旧 wrapper 的 stale listener
     * 回调时,调用方应验证 "tag === wrapper.tag" 再做状态翻转。
     * 模拟原 MediaPlayer 的 "mediaPlayer === mp" 检查。
     */
    fun identityTag(): Any = tag
}
