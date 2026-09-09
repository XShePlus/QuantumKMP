package com.xshe.quantum.audio

import org.w3c.dom.Audio

class JsAudioPlayer : AudioPlayer {
    private var audio: Audio? = null
    private var currentUrl: String? = null
    private var audioGeneration: Int = 0
    private var playbackEnabled: Boolean = true

    /**
     * 切歌守卫：与原 Android MusicService 的 isSwitchingTrack 对应。
     * play() 切换 URL 时置 true，canplay 事件触发后清除。
     * 期间 [play] 收到同 URL 调用会 no-op，避免 SSE 推送回流时打断正在加载的新曲。
     */
    private var isSwitchingTrack: Boolean = false

    /**
     * 切歌守卫的过期时间戳（ms）。HTML5 audio 没有 prepareAsync 之类的同步点，
     * 用一个时间窗口（约等于网络+解码缓冲）作为"应已就绪"的上界。
     */
    private var switchingDeadline: Double = 0.0
    private val SWITCH_GUARD_MS = 4000.0

    /**
     * 上一次触发 'error' 事件的时间戳。5s 内不再重试同一 URL，
     * 对应原 Android [lastErrorTime] + [ERROR_BACKOFF] 防 -38 反馈循环。
     */
    private var lastErrorTime: Double = 0.0
    private var lastErrorUrl: String? = null
    private val ERROR_BACKOFF_MS = 5000.0

    /**
     * 最近一次用户主动 seekTo 的目标时间戳（ms）。SSE 回显时若服务端位置
     * 与此差值很小则跳过同步，避免拖动期间被进度上报覆盖。
     */
    private var pendingSeekTargetMs: Int = -1
    private var pendingSeekDeadline: Double = 0.0
    // 同步 bug 修复：原 1500ms 吸收窗口太长,Web 用户拖动后 1.5s 内服务端 push
    // 回来的 sTime=95s 会被 shouldSuppressSync 挡掉,本机停留 30s 不跟随手机端。
    // 服务端 round-trip 通常 < 100ms,500ms 足够吸收本地 seek 自身的 SSE 回声,
    // 又不会把手机端 5s 上报的回流也吞掉。
    private val SEEK_ABSORB_MS = 500.0

    /**
     * 用户手势消费标志。浏览器 autoplay policy 要求 play() 必须由用户手势触发;
     * 首次进入房间(被服务端 SSE 推送触发 play)时,即便 audio 元素已加载,
     * .play() 也会被拒绝,UI 闪一下"播放中"后 onError 把 isPlaying 还原成 false。
     *
     * 修复:首次 SSE/play() 只 set src + load() 准备音频,不调 play();
     * 等 ViewModel.playTrack / requestRemotePlayback 调 markUserGestureConsumed()
     * 之后才真正 .play()。一旦消费过手势,后续所有 play() 都直接放行。
     */
    private var userGestureConsumed: Boolean = false

    /** 待播放 URL(首次 play 延后到 markUserGestureConsumed 后再响) */
    private var pendingPlayUrl: String? = null
    private var shouldPlayWhenReady: Boolean = false

    override var onRemoteMusicStatus: ((com.xshe.quantum.model.MusicStatus) -> Unit)? = null
    override var onPrepared: (() -> Unit)? = null
    override var onCompletion: (() -> Unit)? = null
    override var onError: ((String) -> Unit)? = null

    override val isPlaying: Boolean
        get() {
            val a = audio ?: return false
            return !a.paused && !a.ended
        }

    override val duration: Int
        get() {
            val a = audio ?: return 0
            val d = a.duration
            return if (js("isNaN(d) || !isFinite(d)") as Boolean) 0 else (d * 1000).toInt()
        }

    override val currentPosition: Int
        get() {
            val a = audio ?: return 0
            val t = a.currentTime
            return (t * 1000).toInt()
        }

    /**
     * 返回 true 当且仅当:本地已有目标 audio 元素 + 缓冲区里 pendingPlayUrl 还有
     * 待响的曲目 + 用户尚未消费手势。SSE 推来的"远端正在播某歌"就是这种情况,
     * UI 应显示"▶ 点击开始播放"按钮。
     */
    override val needsUserGestureToStart: Boolean
        get() = !userGestureConsumed && pendingPlayUrl != null

    /**
     * 用户手势消费:把 pendingPlayUrl 的 .play() 真的调起来。
     * 之后所有 play() 都直接放行(本机已经在响,手势的"信任"已建立)。
     */
    override fun markUserGestureConsumed() {
        if (!playbackEnabled) return
        // 用户明确要求播放时允许立即重试；错误退避只用于拦截 SSE 自动重试循环。
        lastErrorTime = 0.0
        lastErrorUrl = null
        if (userGestureConsumed) return
        userGestureConsumed = true
        val a = audio
        val url = pendingPlayUrl
        if (a != null && url != null) {
            shouldPlayWhenReady = true
            // playTrack/requestRemotePlayback 会在同一个用户事件中紧接着调用 play(url)。
            // 此处直接 play 会在切换 URL 时被随后的 pause/load 中断并产生 AbortError。
        }
        // 消费完即清空——pendingPlayUrl 只用于延后首播,一旦解锁就该让路,
        // 否则后续 play() 切到新曲目时如果 SSE 推 "新曲目+暂停" 触发 player.pause()
        // (见 ViewModel.applyMusicStatus 切歌+暂停分支),pendingPlayUrl 残留
        // 会让 needsUserGestureToStart 误判为 true,UI 卡在"点击开始播放"按钮上。
        pendingPlayUrl = null
    }

    override fun shouldSuppressSync(): Boolean {
        val now = js("Date.now()") as Double
        if (isSwitchingTrack && now < switchingDeadline) return true
        if (pendingSeekTargetMs >= 0 && now < pendingSeekDeadline) return true
        return false
    }

    override fun resumePlayback() {
        if (!playbackEnabled) return
        val a = audio ?: return
        if (!userGestureConsumed) {
            pendingPlayUrl = currentUrl
            shouldPlayWhenReady = false
            return
        }
        a.play().catch { onError?.invoke("resumePlayback failed: ${it.asDynamic().message ?: "unknown"}") }
    }

    override fun prefetch(url: String) {
        if (!playbackEnabled) return
        val now = js("Date.now()") as Double
        if (lastErrorUrl == url && now - lastErrorTime < ERROR_BACKOFF_MS) return
        val a = audio ?: run {
            val newAudio = Audio(url)
            val generation = ++audioGeneration
            registerListeners(newAudio, url, generation)
            audio = newAudio
            currentUrl = url
            return
        }
        if (currentUrl == url) return
        a.pause()
        currentUrl = url
        pendingSeekTargetMs = -1
        a.preload = "auto"
        a.src = url
        a.load()
    }

    override fun play(url: String) {
        if (!playbackEnabled) return
        val a = audio ?: run {
            // 首次创建：注册事件、进入切歌守卫、按需 play()
            val newAudio = Audio(url)
            val generation = ++audioGeneration
            registerListeners(newAudio, url, generation)
            audio = newAudio
            currentUrl = url
            armSwitchGuard()
            // 同步 bug 修复：原版直接 newAudio.play()——SSE 推送触发首次 play 时,
            // 浏览器 autoplay policy 拒绝(无用户手势),promise reject 走到 onError
            // 把 isPlaying 重置为 false,Web UI 闪一下"播放中"后立刻回退。
            // 改为:记下 pendingPlayUrl,等 markUserGestureConsumed() 被调
            // (用户点击了播放按钮)再 .play()。hasUserGestureConsumed=true 时
            // (用户已主动点过歌)直接 play,行为不变。
            if (userGestureConsumed) {
                shouldPlayWhenReady = true
                newAudio.play().catch { onError?.invoke("Audio play failed: ${it.asDynamic().message ?: "unknown"}") }
            } else {
                pendingPlayUrl = url
                shouldPlayWhenReady = false
            }
            return
        }

        // 同一 URL 重复 play()：先看是否在切歌守卫期内（同 URL 不会触发新加载，应 no-op）
        if (currentUrl == url) {
            if (!userGestureConsumed) {
                pendingPlayUrl = url
                shouldPlayWhenReady = false
                return
            }
            shouldPlayWhenReady = true
            if (isSwitchingTrack) {
                // 守卫期内同 URL：什么都不做，等 canplay 事件自然 start
                return
            }
            a.play().catch { onError?.invoke("Audio play failed: ${it.asDynamic().message ?: "unknown"}") }
            return
        }

        // 不同 URL：先做错误退避检查，避免 1s 轮询反馈循环反复 reset+play
        val now = js("Date.now()") as Double
        if (lastErrorUrl == url && now - lastErrorTime < ERROR_BACKOFF_MS) {
            return
        }

        currentUrl = url
        armSwitchGuard()
        shouldPlayWhenReady = userGestureConsumed
        // 清掉旧曲目的 pendingSeekTargetMs——它属于上一首歌的 currentTime 域，
        // 应用到新曲目（canplay 时）会跳到错误位置。新曲目自己的 seekTo 调用
        // 会重新置位。
        pendingSeekTargetMs = -1
        // 关键：必须先 pause 再 src 再 play。
        // 直接设 src 不会自动暂停旧流的解码，旧 src 的 'ended' 事件会触发 onCompletion，
        // 误报"曲目结束"，产生双触发 playNext / progress sync 抖动。
        a.pause()
        a.src = url
        // 首次用户交互前也可能收到远端再次切歌。保留最新 URL，确保 UI 继续显示
        // “点击开始播放”，而不是静默停在已预加载但未获 autoplay 授权的新曲目。
        pendingPlayUrl = if (userGestureConsumed) null else url
        a.load()  // 显式 load() 触发新一轮缓冲；canplay 事件回调内再 play()
    }

    private fun registerListeners(a: Audio, url: String, generation: Int) {
        a.addEventListener("canplay", {
            if (generation != audioGeneration) return@addEventListener
            if (lastErrorUrl == currentUrl) {
                lastErrorTime = 0.0
                lastErrorUrl = null
            }
            // 同步 bug 修复：原版用 `if (currentUrl != url) return` 跳过早先的 canplay。
            // 实际行为:audio 元素**复用**(只在首次 play() 创建一次),切歌只是设 src + load()
            // + 触发新一轮缓冲;切到新曲后 canplay 触发的是**新 src** 的就绪事件,但 listener
            // 闭包里的 url 是第一次创建时的旧 url,`currentUrl (=新) != url (=旧)` 命中,
            // 整个 canplay 体被 return。后果:用户在弱网下快速切歌 A→B, B 永远不响——
            // isSwitchingTrack 一直 true,B 的 8s 切歌守卫过期后下一次 SSE push 走同曲目
            // 分支,但 localSec=0, serverTime>0 触发 seek,也只是跳到目标位置不会自动 start。
            // 修复:不再用 url 比较,音频元素是单例复用,canplay 永远是当前 src 的就绪信号
            // (旧 src 的事件不会跨 src change 续命——重新 load() 后旧事件通道已断),
            // isSwitchingTrack/pendingSeekTargetMs 自身已经足够防止误触发。
            isSwitchingTrack = false
            // 同步 bug 修复：切歌守卫期内的 seekTo 把目标放进 pendingSeekTargetMs 但延后执行，
            // 原 canplay 直接 play() 从 0 开始；服务端推 "新曲目 at 30s" 时本机会先播 0~30s
            // 再听到 SSE 进度上报触发 seek，UX 上是错位的两段播放。此处先 seek 再 play。
            // (Android MusicService.OnPreparedListener 已有 seekTo(sTime*1000) 等价处理)
            if (pendingSeekTargetMs >= 0) {
                a.currentTime = pendingSeekTargetMs / 1000.0
                pendingSeekTargetMs = -1
            }
            // 同步 bug 修复:首次 canplay 若 userGestureConsumed=false(浏览器
            // autoplay policy 还没解锁),不能直接 a.play()——会被拒绝并触发
            // onError 把 isPlaying 还原成 false。等 markUserGestureConsumed
            // 调过来后再响。pendingPlayUrl 已经在 play() 首分支里存了。
            if (shouldPlayWhenReady) {
                if (!playbackEnabled) return@addEventListener
                a.play().catch { onError?.invoke("Audio play failed: ${it.asDynamic().message ?: "unknown"}") }
            }
            onPrepared?.invoke()
        })
        a.addEventListener("canplaythrough", { /* 兼容旧路径 */ })
        a.addEventListener("ended", {
            if (generation != audioGeneration) return@addEventListener
            isSwitchingTrack = false
            shouldPlayWhenReady = false
            onCompletion?.invoke()
        })
        a.addEventListener("error", {
            if (generation != audioGeneration) return@addEventListener
            // HTML5 audio 在 src=""、网络错误、解码失败时均触发 error。
            // 之前 memory 提过：直接设 src="" 也会触发 spurious "no supported source"。
            // 我们这里没有显式设 src=""，但 SSE 切歌时偶发流 404 / 网络中断会触发。
            // 关键：把 lastErrorTime 推后，5s 内不再 retry 同一 URL，防止 feedback loop。
            lastErrorTime = js("Date.now()") as Double
            lastErrorUrl = currentUrl
            // 保留 audio 元素但清除逻辑 URL；退避到期或用户主动重试后会重新设置 src/load。
            currentUrl = null
            isSwitchingTrack = false
            shouldPlayWhenReady = false
            // 错误时清掉 pendingPlayUrl——该 URL 没法播,留着会让 markUserGestureConsumed
            // 触发一个不会响的 .play(),UI 会显示"已点击"但实际无声。
            pendingPlayUrl = null
            onError?.invoke("Audio playback error")
        })
        a.addEventListener("seeked", {
            if (generation != audioGeneration) return@addEventListener
            pendingSeekTargetMs = -1
        })
    }

    private fun armSwitchGuard() {
        isSwitchingTrack = true
        switchingDeadline = js("Date.now()") as Double + SWITCH_GUARD_MS
    }

    override fun pause() {
        shouldPlayWhenReady = false
        pendingPlayUrl = null
        audio?.pause()
    }

    override fun stop() {
        audio?.let {
            it.pause()
            it.currentTime = 0.0
        }
        isSwitchingTrack = false
        pendingSeekTargetMs = -1
        pendingPlayUrl = null
        shouldPlayWhenReady = false
    }

    override fun stopAndClear() {
        ++audioGeneration
        audio?.let {
            it.pause()
            try {
                it.removeAttribute("src")
                it.load()
            } catch (_: Throwable) {
            }
        }
        audio = null
        currentUrl = null
        isSwitchingTrack = false
        pendingSeekTargetMs = -1
        pendingPlayUrl = null
        shouldPlayWhenReady = false
    }

    override fun setPlaybackEnabled(enabled: Boolean) {
        playbackEnabled = enabled
        if (enabled) {
            lastErrorTime = 0.0
            lastErrorUrl = null
        }
        if (!enabled) {
            stopAndClear()
        }
    }

    override fun seekTo(positionMs: Int) {
        val a = audio ?: return
        // 关键：setter 当前播放位置时若仍在切歌守卫期内，新的 src 缓冲可能尚未就绪，
        // 此时设 currentTime 会被新缓冲 reset 覆盖。延后到 canplay 后再 seek。
        if (isSwitchingTrack) {
            pendingSeekTargetMs = positionMs
            pendingSeekDeadline = js("Date.now()") as Double + SEEK_ABSORB_MS
            return
        }
        a.currentTime = positionMs / 1000.0
        // 标记 pendingSeek，让 SSE 回显此期间跳过同步
        pendingSeekTargetMs = positionMs
        pendingSeekDeadline = js("Date.now()") as Double + SEEK_ABSORB_MS
    }

    override fun release() {
        stopAndClear()
        // 不重置 userGestureConsumed——释放是 ViewModel.onCleared 场景,之后不再用
    }
}

actual fun createAudioPlayer(): AudioPlayer = JsAudioPlayer()
