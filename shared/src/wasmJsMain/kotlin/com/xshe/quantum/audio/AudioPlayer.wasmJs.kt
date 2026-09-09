@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum.audio

@JsName("Audio")
private external class AudioConstructor(url: String) : JsAny

@JsFun("(audio) => !audio.paused && !audio.ended")
private external fun audioIsPlaying(audio: JsAny): Boolean

@JsFun("(audio) => { const d = audio.duration; return (isNaN(d) || !isFinite(d)) ? 0 : d * 1000; }")
private external fun audioGetDurationMs(audio: JsAny): Int

@JsFun("(audio) => audio.currentTime * 1000")
private external fun audioGetCurrentPosMs(audio: JsAny): Int

@JsFun("(audio, time) => { audio.currentTime = time; }")
private external fun audioSetCurrentTime(audio: JsAny, time: Double)

@JsFun("(audio) => audio.play().catch(() => {})")
private external fun audioPlay(audio: JsAny): JsAny

/**
 * play() 失败时回调。原 audioPlay 用 `.catch(() => {})` 默默吞掉 promise 错误，
 * 用户完全无感知——autoplay policy 拒绝、媒体格式不支持都会静默失败。
 * 此函数把错误信息抛回 onError，让用户看到 toast / 错误状态。
 */
@JsFun("(audio, errCb) => { audio.play().catch((e) => { try { if (errCb) errCb(String(e && e.message || e)); } catch (_) {} }); }")
private external fun audioPlayWithError(audio: JsAny, errCb: ((String) -> Unit)?)

@JsFun("(audio) => audio.pause()")
private external fun audioPause(audio: JsAny)

@JsFun("(audio, src) => { audio.src = src; }")
private external fun audioSetSrc(audio: JsAny, src: String)

@JsFun("(audio) => { audio.pause(); audio.removeAttribute('src'); audio.load(); }")
private external fun audioClearSource(audio: JsAny)

/**
 * 后台预加载音频:src 赋值 + load() 触发浏览器后台流式缓冲。
 * 不调 .play(),不触发 autoplay 拦截。readyState 提升到 HAVE_FUTURE_DATA 后,
 * 用户点 ▶ 时只需 .play()(< 100ms 开播,无需再等缓冲)。
 */
@JsFun("(audio, src) => { audio.src = src; audio.preload = 'auto'; audio.load(); }")
private external fun audioPrefetch(audio: JsAny, src: String)

@JsFun("(audio) => { audio.pause(); audio.load(); }")
private external fun audioPauseAndLoad(audio: JsAny)

@JsFun("(audio, event, handler) => audio.addEventListener(event, handler)")
private external fun audioAddEventListener(audio: JsAny, event: String, handler: () -> Unit)

@JsFun("() => Date.now()")
private external fun jsDateNow(): Double

class WasmJsAudioPlayer : AudioPlayer {
    private var audio: JsAny? = null
    private var currentUrl: String? = null
    private var audioGeneration: Int = 0
    private var playbackEnabled: Boolean = true

    private var isSwitchingTrack: Boolean = false
    private var switchingDeadline: Double = 0.0
    /**
     * 同步 bug 修复：原 8000ms 切歌守卫窗口太长。HTML5 audio 通常 1-2s 完成 canplay,
     * 弱网 3-4s 也能就绪;8s 期间所有 SSE 事件都被 shouldSuppressSync 挡掉,导致:
     * - 切歌缓冲未完成时其他客户端的 seek 推送被吞,缓冲结束后 Web 仍在错误位置
     *   继续播,直到下次 5s 周期 sync 才被纠正(最长 8s 滞后)
     * - 切歌期间其他客户端的 track 切换也会被吞(虽然 trackChanged 守卫会绕过
     *   applyMusicStatus 的节流,但 shouldSuppressSync 仍然挡),可能错过跨用户切歌
     *
     * 改为 4000ms:仍能覆盖弱网 canplay 延迟,又不会让 Web 在切歌缓冲期变成"同步死区"。
     * canplay 监听器本身会立即把 isSwitchingTrack 置回 false,这是更早的解封路径。
     */
    private val SWITCH_GUARD_MS = 4000.0

    private var lastErrorTime: Double = 0.0
    private var lastErrorUrl: String? = null
    private val ERROR_BACKOFF_MS = 5000.0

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
     *
     * wasmJs 此前缺失此守卫 — 唯一的 dist 目标是 wasmJs,所以 Web 端首次进入
     * 房间时 autoplay 拒绝会让 isPlaying 回滚,UI 闪一下后静止。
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
        get() = audio?.let { audioIsPlaying(it) } ?: false

    override val duration: Int
        get() = audio?.let { audioGetDurationMs(it) } ?: 0

    override val currentPosition: Int
        get() = audio?.let { audioGetCurrentPosMs(it) } ?: 0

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
            // 修复 AbortError bug：原版此处直接调 audioPlayWithError(a)，但
            // ViewModel.playTrack 紧接着会调 play(newUrl)：
            //   markUserGestureConsumed() → audioPlayWithError(pendingPlayUrl)  ← promise 启动
            //   play(newUrl)             → audioPause(a)                        ← 中断上面 promise
            //   → AbortError → onError → UI 报"播放错误"
            // 修复：不在此直接触发 .play()，只设 shouldPlayWhenReady=true。
            // 调用方（playTrack/requestRemotePlayback）紧随其后会调 play(url)，
            //   - 同 URL：same-URL 快路径直接 audioPlayWithError ✓
            //   - 新 URL：armSwitchGuard + canplay 触发 audioPlayWithError ✓
            // 两条路径都能正确播放，且不会产生 AbortError。
        }
        // 消费完即清空——pendingPlayUrl 只用于延后首播,一旦解锁就该让路,
        // 否则后续 play() 切到新曲目时如果 SSE 推 "新曲目+暂停" 触发 player.pause()
        // (见 ViewModel.applyMusicStatus 切歌+暂停分支),pendingPlayUrl 残留
        // 会让 needsUserGestureToStart 误判为 true,UI 卡在"点击开始播放"按钮上。
        pendingPlayUrl = null
    }

    override fun shouldSuppressSync(): Boolean {
        val now = jsDateNow()
        if (isSwitchingTrack && now < switchingDeadline) return true
        if (pendingSeekTargetMs >= 0 && now < pendingSeekDeadline) return true
        return false
    }

    /**
     * 恢复 HTML5 Audio 元素的本地播放（不切歌、不重新 load）。
     * 用于语音消息/录音结束后的快速恢复：Audio 元素已加载、位置已保持，
     * 直接 .play() 即可，无需重新经过 SSE/服务器。
     * 仅在 userGestureConsumed == true 时有效（autoplay 已解锁）；
     * 若还未消费手势，play() 会被浏览器拒绝，错误通过 onError 上报。
     */
    override fun resumePlayback() {
        if (!playbackEnabled) return
        val a = audio ?: return
        if (!userGestureConsumed) {
            pendingPlayUrl = currentUrl
            shouldPlayWhenReady = false
            return
        }
        audioPlayWithError(a) { err -> onError?.invoke("resumePlayback failed: $err") }
    }

    /**
     * 后台预热音频源(SSE 推送首个 music_status 时由 ViewModel 调用)。
     *
     * 不调 .play(),不触发 autoplay policy 拦截。Audio 元素 src 赋值 + load()
     * 后浏览器开始后台流式缓冲。点 ▶ 时 readyState 通常已是 HAVE_FUTURE_DATA,
     * .play() < 100ms 开播。
     *
     * 与 play() 的差异:
     * - play() 会触发 autoplay policy 拦截(首次),需 markUserGestureConsumed 解锁
     * - prefetch() 不会拦截,可在任何时机(SSE 推送、进入房间)安全调用
     *
     * 重复调用:src 相同时不重置缓冲(浏览器行为);src 不同时重新 load 加载新流。
     */
    override fun prefetch(url: String) {
        if (!playbackEnabled) return
        val now = jsDateNow()
        if (lastErrorUrl == url && now - lastErrorTime < ERROR_BACKOFF_MS) return
        val a = audio ?: run {
            // 与 play() 首分支类似:首次 prefetch 时创建 audio 元素 + 注册 listeners,
            // 但不调 .play()。后续 userGestureConsumed 前的 play() 会把 url 当
            // 作 pendingPlayUrl 缓存,直到 markUserGestureConsumed 解锁。
            val newAudio = AudioConstructor(url)
            val generation = ++audioGeneration
            registerListeners(newAudio, url, generation)
            audio = newAudio
            currentUrl = url
            return
        }
        // 已存在 audio 元素:只换 src + 触发后台 load,不调 .play()
        if (currentUrl == url) {
            // 已在预热同一首歌,无需重置缓冲
            return
        }
        currentUrl = url
        audioPrefetch(a, url)
    }

    override fun play(url: String) {
        if (!playbackEnabled) return
        val a = audio ?: run {
            val newAudio = AudioConstructor(url)
            val generation = ++audioGeneration
            registerListeners(newAudio, url, generation)
            audio = newAudio
            currentUrl = url
            armSwitchGuard()
            if (userGestureConsumed) {
                shouldPlayWhenReady = true
                audioPlayWithError(newAudio) { err -> onError?.invoke("Play failed: $err") }
            } else {
                // 首次 play 是 SSE 推送触发,浏览器 autoplay policy 会拒绝;
                // 记录 pendingPlayUrl,等 markUserGestureConsumed() 后再响。
                pendingPlayUrl = url
                shouldPlayWhenReady = false
            }
            return
        }

        if (currentUrl == url) {
            if (!userGestureConsumed) {
                pendingPlayUrl = url
                shouldPlayWhenReady = false
                return
            }
            shouldPlayWhenReady = true
            if (isSwitchingTrack) return
            audioPlayWithError(a) { err -> onError?.invoke("Play failed: $err") }
            return
        }

        val now = jsDateNow()
        if (lastErrorUrl == url && now - lastErrorTime < ERROR_BACKOFF_MS) return

        currentUrl = url
        armSwitchGuard()
        shouldPlayWhenReady = userGestureConsumed
        // 清掉旧曲目的 pendingSeekTargetMs——它属于上一首歌的 currentTime 域，
        // 应用到新曲目（canplay 时）会跳到错误位置。新曲目自己的 seekTo 调用
        // 会重新置位。
        pendingSeekTargetMs = -1
        // 关键：先 pause 再换 src 再 load()，避免旧流 ended 事件误报双触发
        audioPause(a)
        audioPrefetch(a, url)
        // 首次用户交互前也可能收到远端再次切歌。保留最新 URL，确保 UI 继续显示
        // “点击开始播放”，而不是静默停在已预加载但未获 autoplay 授权的新曲目。
        pendingPlayUrl = if (userGestureConsumed) null else url
    }

    private fun registerListeners(a: JsAny, url: String, generation: Int) {
        audioAddEventListener(a, "canplay") {
            if (generation != audioGeneration) return@audioAddEventListener
            if (lastErrorUrl == currentUrl) {
                lastErrorTime = 0.0
                lastErrorUrl = null
            }
            // 同步 bug 修复：原版用 `if (currentUrl != url) return@audioAddEventListener`
            // 跳过早先的 canplay,但 audio 元素**复用**——切歌是设 src + load() + 触发新
            // 一轮缓冲,canplay 触发的是**新 src** 的就绪事件,而 listener 闭包里的 url
            // 是第一次创建时的旧 url,`currentUrl (=新) != url (=旧)` 命中,canplay 体
            // 被 return。后果:快速切歌 A→B, B 永远不响(isSwitchingTrack 一直 true 直到
            // 8s 守卫过期,过期后 SSE 推同曲目也只 seek 不 start)。
            // 修复:不再用 url 比较,音频元素单例复用,canplay 永远是当前 src 的就绪信号
            // (旧 src 的事件不会跨 src change 续命——重新 load() 后旧事件通道已断),
            // isSwitchingTrack/pendingSeekTargetMs 自身已经足够防止误触发。
            isSwitchingTrack = false
            // 同步 bug 修复：切歌守卫期内的 seekTo 把目标放进 pendingSeekTargetMs 但延后执行，
            // 原 canplay 直接 play() 从 0 开始；服务端推 "新曲目 at 30s" 时本机会先播 0~30s
            // 再听到 SSE 进度上报触发 seek，UX 上是错位的两段播放。此处先 seek 再 play。
            if (pendingSeekTargetMs >= 0) {
                audioSetCurrentTime(a, pendingSeekTargetMs / 1000.0)
                pendingSeekTargetMs = -1
            }
            // 同步 bug 修复:首次 canplay 若 userGestureConsumed=false(浏览器
            // autoplay policy 还没解锁),不能直接 a.play()——会被拒绝并触发
            // onError 把 isPlaying 还原成 false。等 markUserGestureConsumed
            // 调过来后再响。pendingPlayUrl 已经在 play() 首分支里存了。
            if (shouldPlayWhenReady) {
                if (!playbackEnabled) return@audioAddEventListener
                audioPlayWithError(a) { err -> onError?.invoke("Play failed: $err") }
            }
            onPrepared?.invoke()
        }
        audioAddEventListener(a, "canplaythrough") { /* no-op, kept for compat */ }
        audioAddEventListener(a, "ended") {
            if (generation != audioGeneration) return@audioAddEventListener
            isSwitchingTrack = false
            shouldPlayWhenReady = false
            onCompletion?.invoke()
        }
        audioAddEventListener(a, "error") {
            if (generation != audioGeneration) return@audioAddEventListener
            lastErrorTime = jsDateNow()
            lastErrorUrl = currentUrl
            // 保留 audio 元素但清除逻辑 URL；退避到期或用户主动重试后会重新设置 src/load。
            currentUrl = null
            isSwitchingTrack = false
            shouldPlayWhenReady = false
            // 错误时清掉 pendingPlayUrl——该 URL 没法播,留着会让 markUserGestureConsumed
            // 触发一个不会响的 .play(),UI 会显示"已点击"但实际无声。
            pendingPlayUrl = null
            onError?.invoke("Audio playback error")
        }
        audioAddEventListener(a, "seeked") {
            if (generation != audioGeneration) return@audioAddEventListener
            pendingSeekTargetMs = -1
        }
    }

    private fun armSwitchGuard() {
        isSwitchingTrack = true
        switchingDeadline = jsDateNow() + SWITCH_GUARD_MS
    }

    override fun pause() {
        shouldPlayWhenReady = false
        pendingPlayUrl = null
        audio?.let { audioPause(it) }
    }

    override fun stop() {
        audio?.let {
            audioPause(it)
            audioSetCurrentTime(it, 0.0)
        }
        isSwitchingTrack = false
        pendingSeekTargetMs = -1
        pendingPlayUrl = null
        shouldPlayWhenReady = false
    }

    override fun stopAndClear() {
        ++audioGeneration
        audio?.let {
            audioClearSource(it)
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
        if (isSwitchingTrack) {
            pendingSeekTargetMs = positionMs
            pendingSeekDeadline = jsDateNow() + SEEK_ABSORB_MS
            return
        }
        audioSetCurrentTime(a, positionMs / 1000.0)
        pendingSeekTargetMs = positionMs
        pendingSeekDeadline = jsDateNow() + SEEK_ABSORB_MS
    }

    override fun release() {
        stopAndClear()
        // 不重置 userGestureConsumed——释放是 ViewModel.onCleared 场景,之后不再用
    }
}

actual fun createAudioPlayer(): AudioPlayer = WasmJsAudioPlayer()
