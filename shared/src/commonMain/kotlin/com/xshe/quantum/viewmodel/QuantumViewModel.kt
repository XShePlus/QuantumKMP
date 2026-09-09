package com.xshe.quantum.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xshe.quantum.api.QuantumApi
import com.xshe.quantum.api.SseClient
import com.xshe.quantum.api.SseConnectionState
import com.xshe.quantum.api.currentTimeMillis
import com.xshe.quantum.audio.AudioPlayer
import com.xshe.quantum.audio.createAudioPlayer
import com.xshe.quantum.filepicker.FilePicker
import com.xshe.quantum.filepicker.PickedFile
import com.xshe.quantum.filepicker.createFilePicker
import com.xshe.quantum.voice.AudioPermissionException
import com.xshe.quantum.voice.VoicePlayer
import com.xshe.quantum.voice.VoiceRecorder
import com.xshe.quantum.voice.createVoicePlayer
import com.xshe.quantum.voice.createVoiceRecorder
import com.xshe.quantum.voice.requestAudioPermission
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xshe.quantum.model.*
import com.xshe.quantum.settings.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.Json

class QuantumViewModel(
    private val settings: Settings
) : ViewModel() {
    private val coroutineScope: CoroutineScope = viewModelScope
    // --- Connection state ---
    var hostName by mutableStateOf("")
        private set
    var savedHost by mutableStateOf("")
        private set
    val roomList = mutableStateListOf<ListItem>()
    var isConnecting by mutableStateOf(false)
        private set
    val hostHistory = mutableStateListOf<String>()

    // --- Official server status ---
    var officialServerStatus by mutableStateOf(OfficialServerStatus.UNKNOWN)
        private set

    // --- Room state ---
    var roomName by mutableStateOf("")
        private set
    var isCanSelected by mutableStateOf(true)
        private set
    val isInRoom: Boolean get() = !isCanSelected
    var roomNumbers by mutableStateOf(RoomNumbers())
        private set

    // --- Chat state ---
    val messageList = mutableStateListOf<String>()
    var isSendingMessage by mutableStateOf(false)
        private set

    // --- Voice state ---
    var isRecordingVoice by mutableStateOf(false)
        private set
    var playingVoiceId by mutableStateOf<String?>(null)
        private set
    private var voiceRecorder: VoiceRecorder? = null
    private var voicePlayer: VoicePlayer? = null
    private var isStartingVoiceRecording = false
    // 语音打断音乐前是否正在播放，用于语音结束后决定是否恢复
    private var wasPlayingBeforeVoice = false

    // --- Music state ---
    var isPlaying by mutableStateOf(false)
        private set
    var currentPlayingTrack by mutableStateOf("")
        private set
    var isPlayingExample by mutableStateOf(false)
        private set
    var lyricLines by mutableStateOf<List<LyricLine>>(emptyList())
        private set
    var isLyricsLoading by mutableStateOf(false)
        private set
    var lyricsMessage by mutableStateOf("选择一首歌查看歌词")
        private set
    var lyricsSource by mutableStateOf("")
        private set
    /**
     * Web 端 autoplay policy 守卫标志（Compose 可观察）。
     * WasmJsAudioPlayer.needsUserGestureToStart 是普通属性，变化时 Compose 不重组；
     * 此处把它镜像为 mutableStateOf，保证"点击播放按钮开始"提示及时出现/消失。
     * 在以下时机更新：
     *  - applyMusicStatus 调 player.play() 后（SSE 推送触发，可能被 autoplay 挡住）
     *  - playTrack / requestRemotePlayback / exitRoom（手势已消费或退房）
     */
    var needsUserGestureToStart by mutableStateOf(false)
        private set
    val roomMusicList = mutableStateListOf<String>()
    val exampleMusicList = mutableStateListOf<String>()
    val searchResultList = mutableStateListOf<String>()
    val playQueue = mutableStateListOf<PlaylistEntry>()
    var playbackMode by mutableStateOf(PlaybackMode.SEQUENTIAL)
        private set
    var playNextEntry by mutableStateOf<PlaylistEntry?>(null)
        private set
    var isQueueUpdating by mutableStateOf(false)
        private set
    var isAdvancingPlayback by mutableStateOf(false)
        private set
    var isExampleMode by mutableStateOf(false)
    var isLoadingMusic by mutableStateOf(false)
        private set
    var exampleCurrentPage by mutableStateOf(1)
        private set
    var exampleHasMore by mutableStateOf(true)
        private set
    var searchQuery by mutableStateOf("")
    var isSearching by mutableStateOf(false)
        private set
    var searchPage by mutableStateOf(1)
        private set
    var searchHasMore by mutableStateOf(false)
        private set
    var searchIsLoading by mutableStateOf(false)
        private set
    var isUploading by mutableStateOf(false)
        private set

    // --- User ---
    var userName by mutableStateOf("")
    var isFirstLaunch by mutableStateOf(true)
        private set

    // --- Version update ---
    var updateVersionName by mutableStateOf("")
        private set
    var updateUrl by mutableStateOf("")
        private set

    // --- Navigation ---
    var selectedTab by mutableStateOf(0)
        private set

    // --- Toast messages ---
    private val _toastMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastMessages: SharedFlow<String> = _toastMessages

    // --- Platform components ---
    var audioPlayer: AudioPlayer? = null
        private set
    private var sseClient: SseClient? = null
    private var sseEventsJob: Job? = null
    private var sseStateJob: Job? = null
    private var lyricsJob: Job? = null
    private var playlistSyncJob: Job? = null
    private var playlistLocalVersion = 0L
    private var lastPlaylistUpdateTime = 0L
    private var deferredPlaylistState: PlaylistState? = null
    private val json = Json { ignoreUnknownKeys = true }
    val filePicker: FilePicker = createFilePicker()

    // --- SSE connection state ---
    var sseConnectionState by mutableStateOf(SseConnectionState.DISCONNECTED)
        private set

    // --- Manual action cooldown ---
    private var lastManualActionTime = 0L
    private val manualCooldownMs: Long
        get() = if (audioPlayer?.handlesMusicSyncNatively == true) 0L else 1000L

    /**
     * applyMusicStatus 节流：防止高频 SSE 推送时本地 player 状态机被反复触发。
     * 对应原 Android MusicService 的 [APPLY_MUSIC_THROTTLE] (2s)。
     * 仅 Web/Desktop 路径生效，Android 走 Service 的 OkHttp SSE 已有自身节流。
     *
     * 同步 bug 修复：原 1000ms 节流导致 Web→Web 路径下用户拖动进度条后,
     * 手机端 5s 上报回流的 SSE push 被节流挡掉,本机滑动条卡在拖到的位置不跟随
     * 手机端继续推进。改为 200ms 后,既能挡住同一 seek 操作的双重 apply
     * （auto play 后的 isPlaying=true 与 SSE 推送几乎同帧），又能在下一个
     * 200ms 内响应手机端的上报回流。
     */
    private var lastApplyMusicStatusTime = 0L
    private val applyMusicStatusThrottleMs: Long
        get() = if (audioPlayer?.handlesMusicSyncNatively == true) 0L else 200L

    private var lastAcceptedMusicStatusUpdateTime = 0L
    private var lastNonZeroMusicStatusTrack = ""
    private var lastNonZeroMusicStatusIsExample = false
    private var lastNonZeroMusicStatusTimeSec = 0
    private var lastNonZeroMusicStatusWallTime = 0L
    private var lastRemoteMusicStatusTrack = ""
    private var lastRemoteMusicStatusIsExample = false
    private var lastRemoteMusicStatusTimeSec = 0

    // --- Upload progress ---
    var uploadProgress by mutableStateOf(0f)
        private set
    var uploadFileName by mutableStateOf("")
        private set

    companion object {
        private const val SETTINGS_NAME = "com.xshe.quantum"
        private const val KEY_USER = "User"
        private const val KEY_FIRST = "FIRST"
        private const val KEY_HISTORY_HOST = "history_host"
        private const val KEY_HOST_HISTORY_LIST = "host_history_list"
        private const val KEY_EXAMPLE_MUSIC_CACHE = "example_music_cache"
        private const val CACHE_EXPIRY_MS = 24 * 60 * 60 * 1000L // 24 hours
        private const val OFFICIAL_HOST = "quantum.xshenas.icu:61320"
        private const val SUSPECT_ZERO_STATUS_WINDOW_MS = 5_000L
    }

    enum class OfficialServerStatus {
        UNKNOWN, CHECKING, REACHABLE, UNREACHABLE
    }

    fun checkOfficialServerReachability() {
        officialServerStatus = OfficialServerStatus.CHECKING
        coroutineScope.launch {
            val result = QuantumApi.verifyConnect(OFFICIAL_HOST)
            officialServerStatus = if (result.isSuccess) {
                OfficialServerStatus.REACHABLE
            } else {
                OfficialServerStatus.UNREACHABLE
            }
        }
    }

    fun initialize() {
        userName = settings.getString(KEY_USER, "")
        isFirstLaunch = settings.getBoolean(KEY_FIRST, true)
        val history = settings.getString(KEY_HISTORY_HOST, "")
        if (history.isNotBlank()) {
            savedHost = history
        }

        // Load host history
        val historyList = settings.getString(KEY_HOST_HISTORY_LIST, "")
        if (historyList.isNotBlank()) {
            hostHistory.clear()
            hostHistory.addAll(historyList.split(",").filter { it.isNotBlank() })
        }

        audioPlayer = createAudioPlayer()
        audioPlayer?.onRemoteMusicStatus = { status ->
            applyMusicStatus(status)
        }
        audioPlayer?.onCompletion = {
            onTrackCompleted()
        }
        audioPlayer?.onError = { error ->
            // play() 失败时回滚 UI 状态。playTrack 中 isPlaying = true / currentPlayingTrack = fileName
            // 是在 player.play() 返回前就设置的；autoplay policy 拒绝、媒体格式不支持、404 都会让
            // 音频实际未播放但 UI 仍显示"正在播放"，按暂停会调到 togglePlayPause 试图 pause 一个
            // 实际没在播的 player，从而出现 UI 与音频实际状态错位。
            isPlaying = false
            setPlayingTrack("", false)
            coroutineScope.launch { _toastMessages.emit("播放错误: $error") }
        }
    }

    fun saveUserName(name: String) {
        userName = name
        settings.putString(KEY_USER, name)
        settings.putString(KEY_HISTORY_HOST, "")
        isFirstLaunch = false
        settings.putBoolean(KEY_FIRST, false)
    }

    fun checkVersion(localVersionCode: Int) {
        coroutineScope.launch {
            val result = QuantumApi.getServerVersion("https://quantum.xshenas.icu:61320")
            result.fold(
                onSuccess = { info ->
                    if (info.versionCode > localVersionCode && info.versionName.isNotBlank() && info.updateURL.isNotBlank()) {
                        updateVersionName = info.versionName
                        updateUrl = info.updateURL
                    } else {
                        updateVersionName = ""
                        updateUrl = ""
                    }
                },
                onFailure = {}
            )
        }
    }

    private fun saveExampleMusicCache(cache: MusicListCache) {
        val jsonStr = json.encodeToString(MusicListCache.serializer(), cache)
        settings.putString(KEY_EXAMPLE_MUSIC_CACHE, jsonStr)
    }

    private fun loadExampleMusicCache(): MusicListCache? {
        val jsonStr = settings.getString(KEY_EXAMPLE_MUSIC_CACHE, "")
        if (jsonStr.isBlank()) return null
        return try {
            val cache = json.decodeFromString<MusicListCache>(jsonStr)
            val now = currentTimeMillis()
            if (now - cache.lastUpdated > CACHE_EXPIRY_MS) {
                settings.putString(KEY_EXAMPLE_MUSIC_CACHE, "")
                null
            } else {
                cache
            }
        } catch (_: Exception) {
            null
        }
    }

    fun selectTab(index: Int) {
        if (index in 1..3 && isCanSelected) {
            coroutineScope.launch { _toastMessages.emit("请先进入一个房间") }
            return
        }
        selectedTab = index
    }

    // --- Connection ---

    fun connect(hostInput: String) {
        if (hostInput.isBlank()) {
            coroutineScope.launch { _toastMessages.emit("请输入正确URL!") }
            return
        }
        // 同步 bug 修复：在房间内时切到不同主机会留下脏状态——savedHost 切到新主机，
        // 但 roomName / SSE / audioPlayer 仍指向旧主机的房间。后续 applyMusicStatus
        // 用新 host + 旧 roomName 构 URL → 服务器 404；SSE 仍在旧房间挂着，
        // 旧房间 push 还会驱动本机播放。先 exit 当前房间再重连。
        // 注意：同主机重连（refresh 模拟）放行，避免冲走当前房间状态。
        if (!isCanSelected && roomName.isNotBlank() && hostInput != savedHost) {
            exitRoom()
        }
        isConnecting = true
        coroutineScope.launch {
            val result = QuantumApi.verifyConnect(hostInput)
            result.fold(
                onSuccess = { serverInfo ->
                    if (serverInfo.code == 900) {
                        roomList.clear()
                    } else {
                        updateRoomList(serverInfo)
                    }
                    savedHost = hostInput
                    hostName = ""
                    settings.putString(KEY_HISTORY_HOST, hostInput)
                    addToHostHistory(hostInput)
                    _toastMessages.emit("已加入主机: $hostInput")
                    isConnecting = false
                },
                onFailure = { e ->
                    val msg = e.message?.take(120) ?: e::class.simpleName ?: "未知错误"
                    _toastMessages.emit("连接失败: $msg")
                    isConnecting = false
                }
            )
        }
    }

    private fun addToHostHistory(host: String) {
        val cleanHost = host.trim()
        if (cleanHost.isBlank()) return
        hostHistory.remove(cleanHost)
        hostHistory.add(0, cleanHost)
        if (hostHistory.size > 10) {
            hostHistory.removeRange(10, hostHistory.size)
        }
        settings.putString(KEY_HOST_HISTORY_LIST, hostHistory.joinToString(","))
    }

    fun connectOfficial() {
        connect(OFFICIAL_HOST)
    }

    fun refreshRooms() {
        if (savedHost.isBlank()) return
        coroutineScope.launch {
            val result = QuantumApi.verifyConnect(savedHost)
            result.fold(
                onSuccess = { serverInfo ->
                    if (serverInfo.code == 900) {
                        roomList.clear()
                    } else {
                        updateRoomList(serverInfo)
                    }
                },
                onFailure = { e ->
                    val msg = e.message?.take(120) ?: e::class.simpleName ?: "未知错误"
                    _toastMessages.emit("刷新失败: $msg")
                }
            )
        }
    }

    private fun updateRoomList(serverInfo: ServerInfo) {
        val names = serverInfo.room_name_list
        val statuses = serverInfo.room_status_list

        val latestMap = names.mapIndexed { idx, name ->
            name to (if (statuses.getOrNull(idx) == true) "√" else "×")
        }.toMap()

        roomList.removeAll { it.itemHost !in latestMap }

        for ((name, statusText) in latestMap) {
            val existingIdx = roomList.indexOfFirst { it.itemHost == name }
            val isCurrentSelected = name == roomName && !isCanSelected
            if (existingIdx != -1) {
                val old = roomList[existingIdx]
                if (old.itemStatus != statusText || old.isSelected != isCurrentSelected) {
                    roomList[existingIdx] = old.copy(itemStatus = statusText, isSelected = isCurrentSelected)
                }
            } else {
                roomList.add(ListItem(name, statusText, isCurrentSelected))
            }
        }
    }

    fun setHostNameInput(value: String) {
        hostName = value
    }

    // --- Room management ---

    fun roomNameExists(roomName: String): Boolean {
        val cleanRoomName = roomName.trim()
        return cleanRoomName.isNotBlank() && roomList.any { it.itemHost.trim() == cleanRoomName }
    }

    fun createRoom(roomName: String, maxNumber: Int, cancelTime: Int, password: String): Boolean {
        val cleanRoomName = roomName.trim()
        if (cleanRoomName.isBlank() || savedHost.isBlank()) {
            coroutineScope.launch { _toastMessages.emit("信息不能为空") }
            return false
        }
        if (roomNameExists(cleanRoomName)) {
            coroutineScope.launch { _toastMessages.emit("已存在同名房间") }
            return false
        }
        coroutineScope.launch {
            val result = QuantumApi.createRoom(savedHost, cleanRoomName, maxNumber, cancelTime, password)
            result.fold(
                onSuccess = {
                    _toastMessages.emit("创建成功")
                    refreshRooms()
                },
                onFailure = { e ->
                    _toastMessages.emit(e.message ?: "创建失败")
                }
            )
        }
        return true
    }

    fun enterRoom(roomName: String, password: String) {
        if (savedHost.isBlank()) return
        coroutineScope.launch {
            val result = QuantumApi.enterRoom(savedHost, roomName, password, userName)
            result.fold(
                onSuccess = {
                    this@QuantumViewModel.roomName = roomName
                    isCanSelected = false
                    resetMusicStatusSyncGuards()
                    settings.putString("room_password_$roomName", password)
                    selectedTab = 2
                    refreshRooms()
                    // 先同步房间信息到 MusicService，确保 playTrackInternal 能构建正确 URL
                    audioPlayer?.setPlaybackEnabled(true)
                    audioPlayer?.syncRoom(savedHost, roomName, userName)
                    startSse()
                    startRoomPolling()
                },
                onFailure = { e ->
                    when (e) {
                        is com.xshe.quantum.api.RoomFullException -> _toastMessages.emit("房间已满")
                        is com.xshe.quantum.api.WrongPasswordException -> _toastMessages.emit("密码错误")
                        else -> _toastMessages.emit("加入失败")
                    }
                }
            )
        }
    }

    fun exitRoom() {
        if (savedHost.isBlank() || roomName.isBlank()) return
        val exitingHost = savedHost
        val exitingRoom = roomName
        val exitingUser = userName

        clearActiveRoomState(exitingHost)

        coroutineScope.launch {
            val result = QuantumApi.exitRoom(exitingHost, exitingRoom, exitingUser)
            result.onFailure {
                _toastMessages.emit("退出请求失败，已停止本地播放")
            }
            refreshRooms()
        }
    }

    private fun clearActiveRoomState(exitingHost: String) {
        roomName = ""
        isCanSelected = true
        selectedTab = 0
        messageList.clear()
        playQueue.clear()
        playbackMode = PlaybackMode.SEQUENTIAL
        playNextEntry = null
        playlistLocalVersion = 0L
        lastPlaylistUpdateTime = 0L
        deferredPlaylistState = null
        isQueueUpdating = false
        isAdvancingPlayback = false
        playlistSyncJob?.cancel()
        playlistSyncJob = null
        stopPolling()
        stopSse()
        isPlaying = false
        setPlayingTrack("", false)
        needsUserGestureToStart = false
        resetMusicStatusSyncGuards()
        wasPlayingBeforeVoice = false
        audioPlayer?.setTemporarilyInterrupted(false)
        stopVoicePlayback()
        cancelVoiceRecording()

        // 同步空 roomInfo 到 MusicService，触发其取消 SSE + 清 hasJoinedRoom。
        // Web 端还必须卸载旧 audio src，否则退房后浏览器可能从 0 秒恢复旧曲目。
        audioPlayer?.setPlaybackEnabled(false)
        audioPlayer?.syncRoom(exitingHost, "", "")
        audioPlayer?.stopAndClear()
    }

    private fun handleRoomUnavailable() {
        if (!isInRoom) return
        val exitingHost = savedHost
        clearActiveRoomState(exitingHost)
        coroutineScope.launch {
            _toastMessages.emit("房间已关闭或你已离开，已自动退出")
            refreshRooms()
        }
    }

    // --- SSE ---

    private fun startSse() {
        stopSse()
        sseClient = SseClient().also { client ->
            client.start(savedHost, roomName, userName, coroutineScope)
            sseEventsJob = coroutineScope.launch {
                client.events.collect { event ->
                    if (sseClient === client) handleSseEvent(event)
                }
            }
            sseStateJob = coroutineScope.launch {
                var needsReconcile = false
                client.connectionState.collect { state ->
                    if (sseClient !== client) return@collect
                    sseConnectionState = state
                    if (state == SseConnectionState.RECONNECTING) needsReconcile = true
                    if (state == SseConnectionState.CONNECTED && needsReconcile) {
                        needsReconcile = false
                        reconcileRoomAfterReconnect()
                    }
                }
            }
        }
    }

    private fun reconcileRoomAfterReconnect() {
        val host = savedHost
        val room = roomName
        val user = userName
        if (!isInRoom || host.isBlank() || room.isBlank()) return
        coroutineScope.launch {
            QuantumApi.getPAMNumber(host, room).onSuccess { numbers ->
                if (savedHost == host && roomName == room) roomNumbers = numbers
            }
            if (audioPlayer?.handlesMusicSyncNatively != true) {
                QuantumApi.getMusicStatus(host, room, user).onSuccess { status ->
                    if (savedHost == host && roomName == room) applyMusicStatus(status)
                }
            }
        }
    }

    private fun stopSse() {
        // 必须 release() 而不是 stop()：stop() 只取消协程，HttpClient 永不关闭，
        // 直到 ViewModel 整体被 GC 才释放 native 连接。startSse() 每次都新建一个
        // SseClient，所以这里可以安全调用 release() 关闭旧 HttpClient。
        sseEventsJob?.cancel()
        sseEventsJob = null
        sseStateJob?.cancel()
        sseStateJob = null
        sseClient?.release()
        sseClient = null
        sseConnectionState = SseConnectionState.DISCONNECTED
    }

    private fun handleSseEvent(event: SseEvent) {
        // 同步 bug 修复：SseClient 的 events flow 有 64 容量缓冲，stopSse() 调用后已缓冲
        // 但未被 collect 处理的旧房间事件仍会被 collect 处理一遍。exitRoom() 中状态重置
        // (roomName="", messageList.clear()) 与 stopSse() 之间存在竞态——缓冲中的
        // music_status 会重启旧曲目，chat_message 会重新加回已清空的消息列表。
        // 用 !isInRoom 守卫挡掉所有退房后的残留事件。
        if (isCanSelected) return
        when (event.type) {
            "music_status" -> {
                // Android: MusicService 的 OkHttp SSE 独立处理 music_status 并通过
                // onRemoteMusicStatus 回调更新 UI；ViewModel 的 Ktor SSE 仅处理聊天和房间更新
                if (audioPlayer?.handlesMusicSyncNatively == true) return
                try {
                    val status = json.decodeFromString<MusicStatus>(event.data)
                    applyMusicStatus(status)
                } catch (e: Exception) {
                    println("[ViewModel] SSE music_status parse error: ${e.message}, data=${event.data}")
                }
            }
            "playlist_update" -> {
                try {
                    applyPlaylistState(json.decodeFromString<PlaylistState>(event.data))
                } catch (e: Exception) {
                    println("[ViewModel] SSE playlist_update parse error: ${e.message}, data=${event.data}")
                }
            }
            "chat_message" -> {
                try {
                    val msg = json.decodeFromString<ChatMessage>(event.data)
                    val formatted = if (msg.sender.isNotEmpty()) "${msg.sender}:${msg.content}" else msg.content
                    if (formatted !in messageList) {
                        messageList.add(formatted)
                    }
                } catch (_: Exception) {}
            }
            "room_update" -> {
                // 服务端在成员进出时推送 room_update，包含最新的 present_number 与 users_list。
                // 同步 bug 修复：原实现直接调用 refreshRooms() → /api/connect 全量刷新，
                // 丢弃了推送中的 present_number，导致音乐标签页依赖的 roomNumbers 只能等
                // 20s 轮询更新。现在直接用推送数据更新 roomNumbers，仍调 refreshRooms 以同步
                // 房间列表（max_number 等信息不在推送中）。
                try {
                    val update = json.decodeFromString<RoomUpdate>(event.data)
                    roomNumbers = roomNumbers.copy(present_number = update.present_number)
                } catch (_: Exception) {
                    // 解析失败回退到全量刷新，保证至少不会丢更新
                }
                refreshRooms()
            }
        }
    }

    // --- Music ---

    private fun setPlayingTrack(trackName: String, isExample: Boolean) {
        val changed = trackName != currentPlayingTrack || isExample != isPlayingExample
        currentPlayingTrack = trackName
        isPlayingExample = isExample
        if (!changed) return

        lyricsJob?.cancel()
        lyricLines = emptyList()
        lyricsSource = ""
        if (trackName.isBlank()) {
            isLyricsLoading = false
            lyricsMessage = "选择一首歌查看歌词"
        } else {
            loadLyrics(trackName, isExample)
        }
    }

    private fun applyPlaylistState(state: PlaylistState) {
        if (isQueueUpdating &&
            (state.playlist != playQueue || state.playback_mode != playbackMode ||
                state.play_next != playNextEntry)
        ) {
            val deferred = deferredPlaylistState
            if (deferred == null ||
                deferred.update_time == 0L ||
                (state.update_time > 0L && state.update_time >= deferred.update_time)
            ) {
                deferredPlaylistState = state
            }
            return
        }
        if (state.update_time == 0L && lastPlaylistUpdateTime > 0L) return
        if (state.update_time > 0 && lastPlaylistUpdateTime > 0 &&
            state.update_time < lastPlaylistUpdateTime
        ) return
        if (state.update_time > 0) lastPlaylistUpdateTime = state.update_time
        if (playQueue != state.playlist) {
            playQueue.clear()
            playQueue.addAll(state.playlist)
        }
        playbackMode = state.playback_mode
        playNextEntry = state.play_next
        audioPlayer?.syncPlaylist(playQueue.toList(), playbackMode)
    }

    private fun applyDeferredPlaylistState() {
        val state = deferredPlaylistState ?: return
        deferredPlaylistState = null
        applyPlaylistState(state)
    }

    private fun loadLyrics(trackName: String, isExample: Boolean) {
        val host = savedHost
        val room = roomName
        if (host.isBlank() || room.isBlank() || trackName.isBlank()) return
        lyricsJob?.cancel()
        isLyricsLoading = true
        lyricsMessage = ""
        lyricsJob = coroutineScope.launch {
            val result = QuantumApi.getLyrics(host, room, trackName, isExample)
            if (currentPlayingTrack != trackName || isPlayingExample != isExample ||
                savedHost != host || roomName != room
            ) return@launch

            result.fold(
                onSuccess = { response ->
                    lyricLines = parseLyrics(response.synced_lyrics, response.plain_lyrics)
                    lyricsSource = response.source
                    lyricsMessage = if (lyricLines.isEmpty()) "暂未找到这首歌的歌词" else ""
                },
                onFailure = {
                    lyricLines = emptyList()
                    lyricsSource = ""
                    lyricsMessage = "歌词加载失败，点击重试"
                }
            )
            isLyricsLoading = false
        }
    }

    fun retryLyrics() {
        if (currentPlayingTrack.isNotBlank()) {
            loadLyrics(currentPlayingTrack, isPlayingExample)
        }
    }

    private fun applyMusicStatus(status: MusicStatus) {
        // 同步 bug 修复：Android MusicService 的 OkHttp SSE 调用 audioPlayer.onRemoteMusicStatus
        // 回调到本函数。OkHttp cancel() 是异步的，exitRoom() 调 syncRoom("","","") → 取消 SSE
        // 期间，已在 OkHttp callback 队列里的音乐状态事件仍会触发本函数，把 isPlaying 重置为
        // true、currentPlayingTrack 重新填上旧曲目，撤销 exitRoom 的状态清理。
        // handleSseEvent 已有 isCanSelected 守卫；本入口是另一条路径，需要同样的守卫。
        if (isCanSelected) return
        val player = audioPlayer ?: return
        applyPlaylistState(
            PlaylistState(
                playlist = status.playlist,
                playback_mode = status.playback_mode,
                update_time = status.playlist_update_time,
                play_next = status.play_next
            )
        )
        val trackName = status.current_music
        val isPaused = status.is_music_pause
        val serverTime = status.current_music_time
        val incomingUpdateTime = status.update_time

        if (trackName.isBlank()) return
        if (incomingUpdateTime > 0 &&
            lastAcceptedMusicStatusUpdateTime > 0 &&
            incomingUpdateTime < lastAcceptedMusicStatusUpdateTime
        ) {
            return
        }

        // 同步 bug 修复：与 Android MusicService.applyMusicStatusInternal 对齐。
        // 原版只看 trackName,isExampleMode 翻转但曲目名相同时被当作"同曲目"——
        // 但 example mode 与 room mode 的 URL 完全不同
        // (/api/stream_example/X vs /api/stream/room/X),不切音频就会用错 URL 继续播。
        // Android 端 sMusic != currentPlayingTrack || sExampleMode != isPlayingExample
        // 是显式把 mode 翻转也算 trackChanged,Web 端补齐。
        val trackChanged = trackName != currentPlayingTrack || isPlayingExample != status.is_playing_example
        val now = currentTimeMillis()
        val previousAcceptedUpdateTime = lastAcceptedMusicStatusUpdateTime
        val ignoreSuspectZero = shouldIgnoreSuspectZeroMusicStatus(
            status = status,
            trackChanged = trackChanged,
            player = player,
            now = now,
            previousAcceptedUpdateTime = previousAcceptedUpdateTime
        )
        rememberSeenMusicStatus(status, now)
        if (ignoreSuspectZero) return
        rememberAcceptedRemoteMusicStatus(status)
        val voiceIsInterruptingMusic = playingVoiceId != null || isRecordingVoice

        // Android: MusicService 原生管理播放同步，ViewModel 只更新 UI
        if (player.handlesMusicSyncNatively) {
            setPlayingTrack(trackName, status.is_playing_example)
            if (voiceIsInterruptingMusic && !isPaused) {
                // Service 的临时打断标志会约束 preparing/onPrepared；此处只更新 UI，
                // 避免再次向服务器回写旧曲目的 pause 状态。
                isPlaying = false
            } else {
                isPlaying = !isPaused
            }
            return
        }

        // 同步 bug 修复：原逻辑在所有守卫前先 `currentPlayingTrack = trackName`。
        // 若切歌事件被手动冷却挡住（lastManualActionTime 刚被本机 playTrack/pause 刷新）,
        // currentPlayingTrack 已被更新成新曲目,但实际音频没切。冷却过期后下一条 SSE push
        // 是同曲目(trackChanged=false),走"同曲目"分支——误以为本机已经在播新歌,不会切。
        // 结果:UI 显示新歌名 + 实际听旧歌。
        // 修复:先过守卫,真正要切歌的代码路径才更新 currentPlayingTrack。

        // 守卫 1: 节流 (1s) —— **仅对同曲调节流**，切歌必须立即处理。
        // 历史 bug: 节流无差别生效时，5s 内若两个不同用户连续切歌，
        // 第二次切歌的 SSE 推送会被节流掉，本机错过跟随切换。
        if (!trackChanged && now - lastApplyMusicStatusTime < applyMusicStatusThrottleMs) return
        lastApplyMusicStatusTime = now

        // 守卫 2: 手动操作冷却期内跳过 —— **仅对同曲目**。
        // 用户在本机切歌 / 暂停 / 拖动进度条后,SSE 会回显自己的操作
        // (本机 playTrack → notifyServer → SSE echo "playing at X" 100ms 内回弹),
        // 冷却期让回声被吞掉不会反弹 UI/音频。但跨用户的真切换不能被冷却挡——
        // 否则房间内 A 切歌后 B 立即切另一首, B 的本机手动冷却会让 A 的切歌请求被
        // 丢弃,B 永远卡在 A 的前一首歌。原版无差别冷却是混合房间进度漂移的主因之一。
        if (!trackChanged && now - lastManualActionTime < manualCooldownMs) return

        // 守卫 3: 平台 player 内部守卫（Web 切歌/Seek 吸收窗口）——
        // AudioPlayer 知道何时是 "用户主动操作" 期间，由它告诉 ViewModel 是否该抑制同步。
        // 同步 bug 修复：原版 shouldSuppressSync 无差别挡掉所有 SSE 事件,包括
        // trackChanged 的真切歌——A 端缓冲 B 时,服务端 push 切到 C 的事件被吞,
        // canplay 触发后 A 还在播 B,直到下一次 5s sync 进度上报时 server 推 C 的
        // 状态才会被纠正(最长 4s 滞后)。改为:仅对同曲目 (非 trackChanged) 抑制,
        // 切歌事件应立即切换,player.play(newUrl) 会中断当前缓冲并开始新缓冲。
        if (!trackChanged && player.shouldSuppressSync()) return

        // 通过所有守卫,正式更新 currentPlayingTrack
        setPlayingTrack(trackName, status.is_playing_example)

        // Web/iOS/Desktop: ViewModel 的 SSE 是唯一的同步通道，控制本地播放器
        val url = if (status.is_playing_example)
            QuantumApi.getExampleStreamUrl(savedHost, trackName)
        else
            QuantumApi.getStreamUrl(savedHost, roomName, trackName)

        if (voiceIsInterruptingMusic) {
            // Web 的 pause() 只影响本机，服务器仍会持续推“播放中”。语音/录音结束前
            // 不得让这些 SSE 再启动音乐；新曲目可以预热，结束后按最新状态恢复。
            player.pause()
            if (trackChanged) player.prefetch(url)
            needsUserGestureToStart = false
            isPlaying = false
            return
        }

        if (trackChanged) {
            if (!isPaused) {
                player.play(url)
                // 同步 autoplay 守卫 state：SSE 触发的 play() 可能被 autoplay policy 挡住，
                // 此时 player.needsUserGestureToStart=true，Compose 需要重组以显示提示。
                needsUserGestureToStart = player.needsUserGestureToStart
                if (serverTime > 0) player.seekTo(serverTime * 1000)
            } else {
                // 同步 bug 修复：SSE 说"切到新曲目 + 暂停"时，旧音频仍在响，
                // 而 currentPlayingTrack 已更新为新曲目、isPlaying 已置 false。
                // 显式暂停旧音频让 UI 与实际播放状态对齐；新曲目等用户主动点播放再加载。
                player.pause()
                // 首播延迟优化 Step 4:即便当前是暂停状态,也后台预热新曲目 URL。
                // Web 端 Audio 元素 src + load() 后浏览器开始后台流式缓冲,
                // 用户点 ▶ 时 readyState 已是 HAVE_FUTURE_DATA,< 100ms 开播。
                // 不调 .play() 不会触发 autoplay 拦截,可在任何时机安全调用。
                // Android 端 prefetch 是 no-op(MusicService.applyMusicStatusInternal
                // 已在 Step 3 完成预 prepare)。
                player.prefetch(url)
            }
        } else {
            if (isPaused && player.isPlaying) {
                player.pause()
            } else if (!isPaused && !player.isPlaying) {
                // 同 URL 重复 play：仅在 player 真的停了 (ended / error) 时启动，
                // 不要在暂停期间因 SSE 回声触发 "用户已点播放" 的假性 restart —— 那是
                // 之前 memory 中 music_loop_sse 修复要避免的回归。
                val isStopped = !player.isPlaying
                if (isStopped) {
                    player.play(url)
                }
            }

            val localSec = player.currentPosition / 1000
            if (isPaused) {
                // 暂停时双向同步，阈值 2 秒
                if (kotlin.math.abs(serverTime - localSec) > 2) player.seekTo(serverTime * 1000)
            } else {
                // 同步 bug 修复：原版仅向前 seek（serverTime > localSec + 3），
                // 导致手机端往前拖 Web 端能跟随，但 Web 端往后拖或手机端往后拖时
                // 另一端都不会跟随，两端进度永久偏离。
                // 改为双向同步：阈值 3s，覆盖 5s 周期 sync 的最大漂移。SSE push
                // 即时投递（无 1s 轮询），seek 是一次性跳跃而非循环。
                // 对应原 Android MusicService 的单向设计——KMP Web/Desktop 改为双向
                // 以解决混合房间进度同步问题。
                val diff = serverTime - localSec
                if (diff > 3 || diff < -3) {
                    player.seekTo(serverTime * 1000)
                }
            }
        }

        // 同曲目从暂停变为播放时也可能是首次 autoplay 尝试（例如先 prefetch，
        // 随后收到远端 resume）。每次应用状态后都镜像播放器门控，避免 UI 显示
        // “正在播放”但浏览器仍在等待用户手势。
        needsUserGestureToStart = player.needsUserGestureToStart
        isPlaying = !isPaused
    }

    private fun rememberSeenMusicStatus(status: MusicStatus, now: Long) {
        if (status.update_time > 0) {
            lastAcceptedMusicStatusUpdateTime = maxOf(lastAcceptedMusicStatusUpdateTime, status.update_time)
        }
        if (status.current_music_time > 0) {
            lastNonZeroMusicStatusTrack = status.current_music
            lastNonZeroMusicStatusIsExample = status.is_playing_example
            lastNonZeroMusicStatusTimeSec = status.current_music_time
            lastNonZeroMusicStatusWallTime = now
        }
    }

    private fun rememberAcceptedRemoteMusicStatus(status: MusicStatus) {
        lastRemoteMusicStatusTrack = status.current_music
        lastRemoteMusicStatusIsExample = status.is_playing_example
        lastRemoteMusicStatusTimeSec = status.current_music_time
    }

    private fun shouldIgnoreSuspectZeroMusicStatus(
        status: MusicStatus,
        trackChanged: Boolean,
        player: AudioPlayer,
        now: Long,
        previousAcceptedUpdateTime: Long
    ): Boolean {
        if (trackChanged || status.is_music_pause || status.current_music_time != 0) return false
        if (lastNonZeroMusicStatusTrack != status.current_music ||
            lastNonZeroMusicStatusIsExample != status.is_playing_example
        ) {
            return false
        }
        if (lastNonZeroMusicStatusTimeSec <= 3) return false
        if (now - lastNonZeroMusicStatusWallTime > SUSPECT_ZERO_STATUS_WINDOW_MS) return false
        if (player.currentPosition / 1000 <= 3) return false

        val updateDelta = if (status.update_time > 0 && previousAcceptedUpdateTime > 0) {
            status.update_time - previousAcceptedUpdateTime
        } else {
            0L
        }
        return status.update_time == 0L || updateDelta in 0L..1_500L
    }

    private fun resetMusicStatusSyncGuards() {
        lastAcceptedMusicStatusUpdateTime = 0L
        lastNonZeroMusicStatusTrack = ""
        lastNonZeroMusicStatusIsExample = false
        lastNonZeroMusicStatusTimeSec = 0
        lastNonZeroMusicStatusWallTime = 0L
        lastRemoteMusicStatusTrack = ""
        lastRemoteMusicStatusIsExample = false
        lastRemoteMusicStatusTimeSec = 0
    }

    private fun notifyServerMusicStatus(isPause: Boolean, time: Int, musicName: String = currentPlayingTrack, isExample: Boolean = isPlayingExample) {
        coroutineScope.launch {
            QuantumApi.updateMusicStatus(savedHost, roomName, userName, isPause, time, musicName, isExample)
                .onFailure { _toastMessages.tryEmit("updateMusicStatus failed: ${it.message}") }
        }
    }

    private fun currentQueueEntry(): PlaylistEntry? = currentPlayingTrack
        .takeIf(String::isNotBlank)
        ?.let { PlaylistEntry(it, isPlayingExample) }

    fun isInPlaylist(fileName: String, isExample: Boolean): Boolean =
        PlaylistEntry(fileName, isExample) in playQueue

    fun addToPlaylist(fileName: String, isExample: Boolean) {
        val entry = PlaylistEntry(fileName, isExample)
        val updated = addPlaylistEntry(playQueue, entry)
        if (updated == playQueue) {
            toast("歌曲已在歌单中")
            return
        }
        replaceLocalPlaylist(updated, "已加入歌单")
    }

    fun playNextLater(fileName: String, isExample: Boolean) {
        val entry = PlaylistEntry(fileName, isExample)
        if (entry == currentQueueEntry()) {
            toast("当前歌曲已在播放")
            return
        }
        replaceLocalPlaylist(
            insertPlaylistEntryNext(playQueue, currentQueueEntry(), entry),
            "已设为下一首播放",
            entry
        )
    }

    fun removeFromPlaylist(entry: PlaylistEntry) {
        if (entry == currentQueueEntry()) {
            toast("正在播放的歌曲不能移除")
            return
        }
        replaceLocalPlaylist(playQueue.filterNot { it == entry }, "已从歌单移除")
    }

    fun clearPlaylist() {
        replaceLocalPlaylist(currentQueueEntry()?.let(::listOf) ?: emptyList(), "已清空待播歌曲")
    }

    fun changePlaybackMode(mode: PlaybackMode) {
        if (playbackMode == mode) return
        playbackMode = mode
        audioPlayer?.syncPlaylist(playQueue.toList(), playbackMode)
        publishPlaylistState()
    }

    fun cyclePlaybackMode() {
        changePlaybackMode(
            when (playbackMode) {
                PlaybackMode.SEQUENTIAL -> PlaybackMode.REPEAT_ONE
                PlaybackMode.REPEAT_ONE -> PlaybackMode.SHUFFLE
                PlaybackMode.SHUFFLE -> PlaybackMode.SEQUENTIAL
            }
        )
    }

    private fun replaceLocalPlaylist(
        entries: List<PlaylistEntry>,
        message: String? = null,
        requestedPlayNext: PlaylistEntry? = playNextEntry
    ) {
        val normalized = entries.distinct().take(500)
        val normalizedPlayNext = requestedPlayNext?.takeIf {
            it in normalized && it != currentQueueEntry()
        }
        if (playQueue == normalized && playNextEntry == normalizedPlayNext) return
        if (playQueue != normalized) {
            playQueue.clear()
            playQueue.addAll(normalized)
        }
        playNextEntry = normalizedPlayNext
        audioPlayer?.syncPlaylist(playQueue.toList(), playbackMode)
        publishPlaylistState(message)
    }

    private fun publishPlaylistState(message: String? = null) {
        if (!isInRoom || savedHost.isBlank() || roomName.isBlank()) return
        val host = savedHost
        val room = roomName
        val user = userName
        val queueSnapshot = playQueue.toList()
        val modeSnapshot = playbackMode
        val playNextSnapshot = playNextEntry
        val version = ++playlistLocalVersion
        val previousJob = playlistSyncJob
        isQueueUpdating = true
        playlistSyncJob = coroutineScope.launch {
            previousJob?.join()
            if (savedHost != host || roomName != room || !isInRoom) return@launch
            QuantumApi.updatePlaylist(
                host,
                room,
                user,
                queueSnapshot,
                modeSnapshot,
                playNextSnapshot
            ).fold(
                onSuccess = { state ->
                    if (version == playlistLocalVersion) {
                        isQueueUpdating = false
                        applyPlaylistState(state)
                        applyDeferredPlaylistState()
                        message?.let { _toastMessages.emit(it) }
                    } else if (state.update_time > 0) {
                        lastPlaylistUpdateTime = maxOf(lastPlaylistUpdateTime, state.update_time)
                    }
                },
                onFailure = { error ->
                    if (version == playlistLocalVersion) {
                        isQueueUpdating = false
                        applyDeferredPlaylistState()
                        _toastMessages.emit("歌单同步失败: ${error.message ?: "网络错误"}")
                        QuantumApi.getMusicStatus(host, room, user).onSuccess { status ->
                            applyPlaylistState(
                                PlaylistState(
                                    playlist = status.playlist,
                                    playback_mode = status.playback_mode,
                                    update_time = status.playlist_update_time,
                                    play_next = status.play_next
                                )
                            )
                        }
                    }
                }
            )
        }
    }

    private fun ensurePlaylistForManualPlay(fileName: String, isExample: Boolean) {
        val selected = PlaylistEntry(fileName, isExample)
        val updated = if (playQueue.isEmpty()) {
            currentDisplayList().map { PlaylistEntry(it, isExampleMode) }
                .let { addPlaylistEntry(it, selected) }
        } else {
            addPlaylistEntry(playQueue, selected)
        }
        if (updated != playQueue) replaceLocalPlaylist(updated)
    }

    fun playTrack(fileName: String, isExample: Boolean) {
        if (!isInRoom) return
        if (fileName.isBlank()) return
        ensurePlaylistForManualPlay(fileName, isExample)
        lastManualActionTime = currentTimeMillis()
        setPlayingTrack(fileName, isExample)

        val streamUrl = if (isExample) {
            QuantumApi.getExampleStreamUrl(savedHost, fileName)
        } else {
            QuantumApi.getStreamUrl(savedHost, roomName, fileName)
        }

        // 用户主动选歌:先消费手势(解锁 Web 端 autoplay policy),再播放
        audioPlayer?.markUserGestureConsumed()
        audioPlayer?.play(streamUrl)
        needsUserGestureToStart = false  // 用户已主动点歌，手势已消费
        isPlaying = true
        notifyServerMusicStatus(false, 0, fileName, isExample)
    }

    fun togglePlayPause(): Boolean {
        if (!isInRoom) return false
        val player = audioPlayer ?: return isPlaying
        lastManualActionTime = currentTimeMillis()
        // 用户主动点播放/暂停:消费手势
        player.markUserGestureConsumed()

        return if (player.isPlaying) {
            player.pause()
            isPlaying = false
            notifyServerMusicStatus(true, player.currentPosition / 1000)
            false
        } else {
            if (currentPlayingTrack.isNotBlank()) {
                val url = if (isPlayingExample) QuantumApi.getExampleStreamUrl(savedHost, currentPlayingTrack)
                else QuantumApi.getStreamUrl(savedHost, roomName, currentPlayingTrack)
                // 同步 bug 修复：原实现先 player.play(url) 再 seekTo(resumePosition)。
                // 同一 URL（用户暂停后恢复）情况下 player.play() 自然从暂停位置继续，
                // seekTo 是 no-op；但 SSE 已经把 currentPlayingTrack 切到新曲目、player.play 加载新 URL 后，
                // currentPosition 已被重置为 0，再 seekTo 到旧 trackA 的位置会把新 trackB
                // 跳到 trackA 的播放位置，notifyServerMusicStatus 还会把这个错位上报给 server。
                // 移除 seekTo：player 自己处理 resume（HTML5 audio paused→play 继续 / MediaPlayer 同理）。
                // 保留 lastManualActionTime 由 togglePlayPause 入口已设置，让后续 SSE 回显
                // 被冷却期挡掉，不影响本地状态。
                player.play(url)
                isPlaying = true
                notifyServerMusicStatus(false, player.currentPosition / 1000)
                // 恢复播放后立即拉服务端最新进度 seek，避免暂停期间进度落后。
                // 协程异步执行，不阻塞 UI 手势响应。
                coroutineScope.launch {
                    val statusResult = QuantumApi.getMusicStatus(savedHost, roomName, userName)
                    statusResult.onSuccess { status ->
                        if (!status.is_music_pause && status.current_music == currentPlayingTrack) {
                            val serverMs = status.current_music_time * 1000
                            val localMs = player.currentPosition
                            // 服务端进度比本地超前2秒以上才 seek，避免因网络往返时间导致小幅振荡
                            if (serverMs - localMs > 2000) {
                                player.seekTo(serverMs)
                            }
                        }
                    }
                }
            }
            isPlaying
        }
    }

    /**
     * 处理 Web 端"▶ 点击开始播放"按钮(SSE 推送了远端正在播放的歌曲,
     * 但 Web 用户首次进入房间时浏览器 autoplay policy 还没解锁,UI 显示点击提示)。
     * 内部消费手势 + 调 audioPlayer.play() 让 canplay 监听器里的 .play() 真正响。
     */
    fun requestRemotePlayback() {
        if (!isInRoom) return
        val player = audioPlayer ?: return
        if (currentPlayingTrack.isBlank()) return
        if (savedHost.isBlank() || roomName.isBlank()) return
        lastManualActionTime = currentTimeMillis()
        player.markUserGestureConsumed()
        val url = if (isPlayingExample) QuantumApi.getExampleStreamUrl(savedHost, currentPlayingTrack)
        else QuantumApi.getStreamUrl(savedHost, roomName, currentPlayingTrack)
        // 主动 play 而不是依赖 JsAudioPlayer 内部 pending——避免 SSE 把 isPlaying=true
        // 但 markUserGestureConsumed 之前的 pendingPlayUrl.play() 时机不可控。
        player.play(url)
        val remoteTime = resumeTimeFromLastRemoteStatus()
        if (remoteTime > 0) {
            player.seekTo(remoteTime * 1000)
        }
        needsUserGestureToStart = false  // 手势已消费，清除提示
        isPlaying = true
        // 这里只是解锁浏览器 autoplay 限制并恢复本机播放，不是新的房间播放指令。
        // 立即上报 0 秒会把服务端进度拉回开头；播放中进度由 5s progressSyncJob 上报。
    }

    private fun resumeTimeFromLastRemoteStatus(): Int {
        if (lastRemoteMusicStatusTrack != currentPlayingTrack) return 0
        if (lastRemoteMusicStatusIsExample != isPlayingExample) return 0
        return lastRemoteMusicStatusTimeSec.coerceAtLeast(0)
    }

    fun seekTo(positionMs: Int) {
        if (!isInRoom) return
        val player = audioPlayer
        // Web 媒体事件与 Compose 状态更新不在同一帧。歌词点击跳转时若只读取
        // isPlaying，可能在音频仍播放的瞬间误上报 pause=true。先用 UI 与播放器
        // 两侧状态固定快照，seek 前后始终保持用户原来的播放/暂停意图。
        val shouldKeepPlaying = isPlaying || player?.isPlaying == true
        lastManualActionTime = currentTimeMillis()
        player?.seekTo(positionMs)
        if (shouldKeepPlaying) isPlaying = true
        notifyServerMusicStatus(!shouldKeepPlaying, positionMs / 1000)
    }

    /**
     * MediaSession "stop" 动作的同步入口（锁屏/灵动岛 stop 按钮）。
     * 同步 bug 修复：原 WebMediaSession 直接调 audioPlayer.stop()——
     * 音频本地停了，但服务端 last_update_time 上的 status 仍是"playing at X"。
     * 任何其他客户端的 SSE 推送或新进入者的 progress sync 都会把本机 player
     * 重新唤回播放（applyMusicStatus 的 trackChanged=false + !isPaused +
     * !player.isPlaying 分支）。
     * 此函数同时停播、置 isPlaying=false、设置 lastManualActionTime（让后续
     * SSE 回声被冷却挡掉）、上报服务端"paused at 0"。
     */
    fun stopPlayback() {
        val player = audioPlayer ?: return
        lastManualActionTime = currentTimeMillis()
        player.stop()
        isPlaying = false
        if (currentPlayingTrack.isNotBlank() && roomName.isNotBlank()) {
            notifyServerMusicStatus(true, 0)
        }
    }

    fun playPrevious() {
        advancePlayback("previous")
    }

    fun playNext() {
        advancePlayback("next")
    }

    private fun onTrackCompleted() {
        if (!isInRoom) return
        isPlaying = false
        audioPlayer?.stop()
        advancePlayback("completed")
    }

    private fun advancePlayback(action: String) {
        if (!isInRoom || currentPlayingTrack.isBlank() || isAdvancingPlayback) return
        val expectedTrack = currentPlayingTrack
        val expectedExample = isPlayingExample
        val host = savedHost
        val room = roomName
        val user = userName
        isAdvancingPlayback = true
        lastManualActionTime = 0L
        lastApplyMusicStatusTime = 0L
        coroutineScope.launch {
            playlistSyncJob?.join()
            if (!isInRoom || savedHost != host || roomName != room ||
                currentPlayingTrack != expectedTrack || isPlayingExample != expectedExample
            ) {
                isAdvancingPlayback = false
                return@launch
            }
            QuantumApi.advancePlaylist(
                host,
                room,
                user,
                action,
                expectedTrack,
                expectedExample
            ).fold(
                onSuccess = { status ->
                    if (!isInRoom || savedHost != host || roomName != room) return@fold
                    applyPlaylistState(
                        PlaylistState(
                            playlist = status.playlist,
                            playback_mode = status.playback_mode,
                            update_time = status.playlist_update_time,
                            play_next = status.play_next
                        )
                    )
                    lastManualActionTime = 0L
                    lastApplyMusicStatusTime = 0L
                    applyMusicStatus(status)
                },
                onFailure = { error ->
                    _toastMessages.emit("切歌失败: ${error.message ?: "网络错误"}")
                }
            )
            isAdvancingPlayback = false
        }
    }

    fun currentDisplayList(): List<String> = when {
        isExampleMode && searchQuery.isNotBlank() -> searchResultList
        isExampleMode -> exampleMusicList
        else -> roomMusicList
    }

    fun currentPlaybackQueue(): List<PlaylistEntry> = if (playQueue.isNotEmpty()) {
        playQueue.toList()
    } else {
        when {
            !isPlayingExample -> roomMusicList.map { PlaylistEntry(it, false) }
            currentPlayingTrack in searchResultList -> searchResultList.map { PlaylistEntry(it, true) }
            else -> exampleMusicList.map { PlaylistEntry(it, true) }
        }
    }

    fun currentPlaybackList(): List<String> = currentPlaybackQueue().map(PlaylistEntry::name)

    fun currentQueueIndex(): Int = currentPlaybackQueue().indexOf(currentQueueEntry())

    fun canPlayPrevious(): Boolean = currentQueueIndex() > 0 && !isAdvancingPlayback

    fun canPlayNext(): Boolean {
        if (isAdvancingPlayback) return false
        val queue = currentPlaybackQueue()
        val index = queue.indexOf(currentQueueEntry())
        return when (playbackMode) {
            PlaybackMode.SHUFFLE -> queue.size > 1 && index >= 0
            else -> index >= 0 && index < queue.lastIndex
        }
    }

    // --- Music list loading ---

    fun loadRoomMusicList() {
        if (savedHost.isBlank() || roomName.isBlank()) return
        coroutineScope.launch {
            val result = QuantumApi.getMusicList(savedHost, roomName)
            result.fold(
                onSuccess = { list ->
                    val toAdd = list.filter { it !in roomMusicList }
                    val toRemove = roomMusicList.filter { it !in list }
                    roomMusicList.removeAll(toRemove)
                    roomMusicList.addAll(toAdd)
                },
                onFailure = {}
            )
        }
    }

    fun loadExampleMusicList(page: Int = 1) {
        if (savedHost.isBlank()) return

        if (page == 1) {
            val cached = loadExampleMusicCache()
            if (cached != null && cached.songs.isNotEmpty()) {
                exampleMusicList.clear()
                exampleMusicList.addAll(cached.songs)
                exampleCurrentPage = cached.currentPage
                exampleHasMore = exampleMusicList.size < cached.totalSongs
                return
            }
        }

        isLoadingMusic = true
        coroutineScope.launch {
            val result = QuantumApi.getExampleMusicList(savedHost, page, 20)
            result.fold(
                onSuccess = { response ->
                    val newSongs = response.songs.filter { it !in exampleMusicList }
                    exampleMusicList.addAll(newSongs)
                    exampleCurrentPage = page
                    exampleHasMore = exampleMusicList.size < response.total
                    if (page == 1) {
                        saveExampleMusicCache(MusicListCache(
                            songs = exampleMusicList.toList(),
                            currentPage = page,
                            totalSongs = response.total,
                            lastUpdated = currentTimeMillis()
                        ))
                    }
                },
                onFailure = {}
            )
            isLoadingMusic = false
        }
    }

    fun searchExampleSongs(keyword: String, page: Int = 1) {
        if (savedHost.isBlank()) return
        if (page == 1) {
            searchResultList.clear()
            searchPage = 1
            searchHasMore = false
        }
        if (keyword.isBlank()) {
            isSearching = false
            return
        }
        isSearching = true
        searchIsLoading = true
        coroutineScope.launch {
            val result = QuantumApi.searchExampleSongs(savedHost, keyword, page, 20)
            result.fold(
                onSuccess = { response ->
                    val newSongs = response.songs.filter { it !in searchResultList }
                    searchResultList.addAll(newSongs)
                    searchHasMore = searchResultList.size < response.total
                    searchPage = page
                },
                onFailure = {}
            )
            searchIsLoading = false
        }
    }

    fun updateSearchQuery(query: String) {
        searchQuery = query
        if (query.isBlank()) {
            isSearching = false
            searchResultList.clear()
        } else {
            searchExampleSongs(query, 1)
        }
    }

    fun toggleExampleMode(enabled: Boolean) {
        isExampleMode = enabled
        if (enabled && exampleMusicList.isEmpty()) {
            loadExampleMusicList(1)
        }
    }

    fun clearExampleMusicCache() {
        settings.putString(KEY_EXAMPLE_MUSIC_CACHE, "")
        exampleMusicList.clear()
        exampleCurrentPage = 1
        exampleHasMore = true
    }

    fun loadMoreExample() {
        if (!isLoadingMusic && exampleHasMore) {
            loadExampleMusicList(exampleCurrentPage + 1)
        }
    }

    fun loadMoreSearch() {
        if (!searchIsLoading && searchHasMore) {
            searchExampleSongs(searchQuery, searchPage + 1)
        }
    }

    // --- Chat ---

    fun sendMessage(message: String) {
        if (message.isBlank() || savedHost.isBlank() || roomName.isBlank()) return
        val displayMsg = "$userName:$message"
        messageList.add(displayMsg)
        isSendingMessage = true
        coroutineScope.launch {
            val result = QuantumApi.appendMessage(savedHost, roomName, userName, message)
            result.fold(
                onSuccess = { isSendingMessage = false },
                onFailure = { e ->
                    messageList.remove(displayMsg)
                    _toastMessages.emit("发送失败: ${e.message ?: "未知错误"}")
                    isSendingMessage = false
                }
            )
        }
    }

    // --- Voice ---

    fun startVoiceRecording() {
        if (!isInRoom || isRecordingVoice || isStartingVoiceRecording) return
        isStartingVoiceRecording = true
        coroutineScope.launch {
            // 防御性清理：释放可能因异常路径残留的旧 recorder（正常流程不应存在）
            voiceRecorder?.let { it.release(); voiceRecorder = null }
            val rec = createVoiceRecorder()
            try {
                // Web 的 getUserMedia 是异步的。必须等麦克风真正获取成功后再把 UI
                // 切到录音态，否则权限拒绝会让按钮永久卡在红色“停止录音”。
                rec.startRecording()
                if (!isInRoom) {
                    rec.release()
                    return@launch
                }
                voiceRecorder = rec
                // 使用 OR 保留现有值：若语音消息播放期间用户开始录音，
                // audioPlayer 此刻已暂停（isPlaying==false），直接赋值会把
                // 真正的"音乐播放前"标志清零，导致录音结束后音乐无法恢复。
                val player = audioPlayer
                val shouldResume = player?.isPlaying == true || isPlaying
                wasPlayingBeforeVoice = wasPlayingBeforeVoice || shouldResume
                isRecordingVoice = true
                player?.setTemporarilyInterrupted(true)
                if (shouldResume) player?.pause()
            } catch (_: AudioPermissionException) {
                // Android RECORD_AUDIO 未授权：触发运行时权限请求，授权后重试。
                rec.release()
                requestAudioPermission { granted ->
                    if (granted) {
                        startVoiceRecording()
                    } else {
                        coroutineScope.launch { _toastMessages.emit("麦克风权限被拒绝") }
                    }
                }
            } catch (e: Exception) {
                rec.release()
                _toastMessages.emit("无法开始录音: ${e.message ?: "未知错误"}")
            } finally {
                isStartingVoiceRecording = false
            }
        }
    }

    fun stopAndSendVoice() {
        if (!isRecordingVoice) return
        isRecordingVoice = false
        val rec = voiceRecorder ?: return
        voiceRecorder = null
        coroutineScope.launch {
            val result = rec.stopRecording()
            rec.release()
            // 录音结束后恢复音乐同步
            resumeMusicAfterVoice()
            if (result == null) { _toastMessages.emit("录音失败"); return@launch }
            val uploadResult = QuantumApi.uploadVoice(savedHost, roomName, result.bytes, result.fileName, result.durationMs)
            uploadResult.fold(
                onSuccess = { resp ->
                    sendMessage("[voice:${resp.voice_id}:${resp.duration_ms}]")
                },
                onFailure = { e -> _toastMessages.emit("语音发送失败: ${e.message}") }
            )
        }
    }

    fun cancelVoiceRecording() {
        if (!isRecordingVoice) return
        isRecordingVoice = false
        val rec = voiceRecorder ?: return
        voiceRecorder = null
        coroutineScope.launch {
            rec.stopRecording()
            rec.release()
            resumeMusicAfterVoice()
        }
    }

    fun playVoiceMessage(voiceId: String) {
        if (isRecordingVoice) return  // 录音期间不允许播放语音
        if (playingVoiceId == voiceId) {
            stopVoicePlayback(); return
        }
        // 切换到另一条语音时：保留"语音前是否在播音乐"标志，不在中间启动 resume 协程。
        // 若不保留，stopVoicePlaybackInternal 异步清零后，新语音结束时 should=false 导致音乐永远不恢复。
        val prevWasPlaying = wasPlayingBeforeVoice
        stopVoicePlaybackInternal(resumeMusic = false)
        // 播放语音期间暂停背景音乐，记录是否需要恢复。
        // 仅读一次 isPlaying，避免两次读取之间状态翻转导致标志与 pause() 不一致。
        val shouldResume = audioPlayer?.isPlaying == true || isPlaying
        wasPlayingBeforeVoice = prevWasPlaying || shouldResume
        playingVoiceId = voiceId
        audioPlayer?.setTemporarilyInterrupted(true)
        if (shouldResume) audioPlayer?.pause()
        val url = QuantumApi.getVoiceUrl(savedHost, roomName, voiceId)
        val vp = createVoicePlayer()
        voicePlayer = vp
        vp.play(
            url = url,
            onDone = {
                coroutineScope.launch {
                    playingVoiceId = null
                    voicePlayer = null
                    resumeMusicAfterVoice()
                }
            },
            onError = {
                coroutineScope.launch {
                    playingVoiceId = null
                    voicePlayer = null
                    resumeMusicAfterVoice()
                }
            }
        )
    }

    fun stopVoicePlayback() = stopVoicePlaybackInternal(resumeMusic = true)

    /** 内部停止语音播放。[resumeMusic]=false 用于切歌时不启动 resumeMusicAfterVoice 协程，
     *  避免与新语音的 wasPlayingBeforeVoice 设置产生竞争。*/
    private fun stopVoicePlaybackInternal(resumeMusic: Boolean) {
        voicePlayer?.stop()
        voicePlayer = null
        playingVoiceId = null
        if (resumeMusic) coroutineScope.launch { resumeMusicAfterVoice() }
    }

    /** 语音播放/录制结束后，恢复背景音乐。
     *
     * Android（handlesMusicSyncNatively=true）：
     *   直接调 resumePlayback()（MusicService.playPlayback()），会同时恢复本地
     *   MediaPlayer 并通过 updateMusicStatusToServer(isPause=false) 同步服务器。
     *   比 Web 路径少一次 HTTP 往返，延迟更低。
     *
     * Web/Desktop（handlesMusicSyncNatively=false）：
     *   audioPlayer.pause() 只暂停本地（未通知服务器），服务器仍显示"播放中"。
     *   通过 getMusicStatus 拉最新进度后 applyMusicStatus 恢复；网络失败时
     *   降级为 resumePlayback() 直接恢复本地元素，防止音乐永久静音。
     */
    private suspend fun resumeMusicAfterVoice() {
        // 若此时已有另一条语音开始播放，跳过本次恢复。
        // 场景：语音A结束 → onDone 进入协程队列，用户立即点播语音B。
        // 语音B的 playVoiceMessage 在主线程更新了 playingVoiceId 和 wasPlayingBeforeVoice，
        // 语音A的协程此后才执行到此处，若不跳过会错误地清零 wasPlayingBeforeVoice，
        // 导致语音B结束时音乐无法恢复。
        if (playingVoiceId != null || isRecordingVoice) return
        // 结构性前提检查：不成立则不应消耗 wasPlayingBeforeVoice，保留以备下次恢复
        if (!isInRoom || savedHost.isBlank() || roomName.isBlank()) return
        val player = audioPlayer ?: return  // player 瞬时 null（服务绑定竞态）时保留 flag
        val should = wasPlayingBeforeVoice
        wasPlayingBeforeVoice = false       // 确认 player 存在后再清零
        player.setTemporarilyInterrupted(false)

        // 语音播放前音乐没在播，不需要恢复
        if (!should) return

        val statusResult = QuantumApi.getMusicStatus(savedHost, roomName, userName)
        statusResult
            .onSuccess { status ->
                if (player.handlesMusicSyncNatively) {
                    // Android：pausePlayback() 已将 isPause=true 推送给服务器，因此服务器
                    // 此时必然返回 is_music_pause=true——不能以此作为"别人暂停了房间"的依据。
                    // should=true 是唯一可信的"语音前正在播放"证据，直接 seekTo 服务端位置后恢复。
                    val trackChanged = status.current_music.isNotBlank() &&
                        (status.current_music != currentPlayingTrack ||
                            status.is_playing_example != isPlayingExample)
                    if (trackChanged) {
                        setPlayingTrack(status.current_music, status.is_playing_example)
                        val url = if (status.is_playing_example) {
                            QuantumApi.getExampleStreamUrl(savedHost, status.current_music)
                        } else {
                            QuantumApi.getStreamUrl(savedHost, roomName, status.current_music)
                        }
                        player.play(url)
                        if (status.current_music_time > 0) {
                            player.seekTo(status.current_music_time * 1000)
                        }
                    } else {
                        player.seekTo(status.current_music_time * 1000)
                        player.resumePlayback()
                    }
                    isPlaying = true
                } else {
                    val sameTrack = status.current_music == currentPlayingTrack &&
                        status.is_playing_example == isPlayingExample
                    if (!status.is_music_pause && sameTrack) {
                        player.seekTo(status.current_music_time * 1000)
                        player.resumePlayback()
                        needsUserGestureToStart = player.needsUserGestureToStart
                        isPlaying = true
                    } else {
                        // 显式恢复使用刚拉取的权威状态，不应被普通 SSE 的节流/手动冷却挡住。
                        lastApplyMusicStatusTime = 0L
                        lastManualActionTime = 0L
                        applyMusicStatus(status)
                    }
                }
            }
            // 网络失败：本地直接恢复，避免音乐因瞬时网络失败永久静音。
            .onFailure { player.resumePlayback() }
    }

    // --- Polling ---

    private var pollingJob: Job? = null
    private var headcountJob: Job? = null
    private var progressSyncJob: Job? = null

    private fun startRoomPolling() {
        // Message polling
        pollingJob?.cancel()
        pollingJob = coroutineScope.launch {
            messageList.clear()
            while (isActive) {
                if (savedHost.isNotBlank() && roomName.isNotBlank()) {
                    val result = QuantumApi.getMessages(savedHost, roomName, userName)
                    result.fold(
                        onSuccess = { messages ->
                            val formatted = messages.map { msg ->
                                if (msg.sender.isNotEmpty()) "${msg.sender}:${msg.content}" else msg.content
                            }
                            if (formatted.size > messageList.size) {
                                val newMessages = formatted.subList(messageList.size, formatted.size)
                                messageList.addAll(newMessages)
                            }
                        },
                        onFailure = {}
                    )
                }
                delay(1500)
            }
        }

        // Headcount polling
        headcountJob?.cancel()
        headcountJob = coroutineScope.launch {
            while (isActive) {
                if (roomName.isNotBlank() && savedHost.isNotBlank()) {
                    val membership = QuantumApi.checkIsIn(savedHost, roomName, userName)
                    if (membership.getOrNull() == false) {
                        handleRoomUnavailable()
                        return@launch
                    }
                    QuantumApi.getPAMNumber(savedHost, roomName).onSuccess { numbers ->
                        if (numbers.max_number <= 0) {
                            handleRoomUnavailable()
                        } else {
                            roomNumbers = numbers
                        }
                    }
                }
                delay(20_000)
            }
        }

        // Progress sync (every 5s while playing, non-Android only — Android MusicService handles this)
        if (audioPlayer?.handlesMusicSyncNatively != true) {
            progressSyncJob?.cancel()
            progressSyncJob = coroutineScope.launch {
                var lastSyncedTime = -1
                while (isActive) {
                    if (isPlaying && currentPlayingTrack.isNotBlank()
                        && currentTimeMillis() - lastManualActionTime >= manualCooldownMs
                    ) {
                        val player = audioPlayer
                        if (player != null && player.isPlaying) {
                            val localTime = player.currentPosition / 1000
                            if (localTime > 0 && kotlin.math.abs(localTime - lastSyncedTime) > 2) {
                                QuantumApi.updateMusicStatus(
                                    savedHost, roomName, userName,
                                    false, localTime, currentPlayingTrack, isPlayingExample
                                )
                                lastSyncedTime = localTime
                            }
                        }
                    }
                    delay(5000)
                }
            }
        }
    }

    private fun stopPolling() {
        pollingJob?.cancel()
        headcountJob?.cancel()
        progressSyncJob?.cancel()
    }

    // --- Upload ---

    fun uploadMusic(fileName: String, fileBytes: ByteArray) {
        if (savedHost.isBlank() || roomName.isBlank()) return
        isUploading = true
        uploadFileName = fileName
        uploadProgress = 0f
        coroutineScope.launch {
            val result = QuantumApi.uploadMusic(savedHost, roomName, fileName, fileBytes)
            result.fold(
                onSuccess = {
                    loadRoomMusicList()
                    isUploading = false
                    uploadProgress = 1f
                    _toastMessages.emit("上传成功")
                },
                onFailure = {
                    isUploading = false
                    uploadProgress = 0f
                    _toastMessages.emit("上传失败")
                }
            )
        }
    }

    fun uploadFiles(files: List<PickedFile>) {
        if (savedHost.isBlank() || roomName.isBlank() || files.isEmpty()) return
        isUploading = true
        coroutineScope.launch {
            var successCount = 0
            files.forEachIndexed { index, file ->
                uploadFileName = file.name
                uploadProgress = index.toFloat() / files.size
                val result = QuantumApi.uploadMusic(savedHost, roomName, file.name, file.bytes)
                result.fold(
                    onSuccess = { successCount++ },
                    onFailure = { _toastMessages.emit("上传失败: ${file.name}") }
                )
            }
            isUploading = false
            uploadProgress = 1f
            if (successCount > 0) {
                loadRoomMusicList()
                _toastMessages.emit("上传完成: $successCount/${files.size}")
            }
        }
    }

    // --- URL helpers ---

    fun getStreamUrl(fileName: String): String {
        return if (isExampleMode) QuantumApi.getExampleStreamUrl(savedHost, fileName)
        else QuantumApi.getStreamUrl(savedHost, roomName, fileName)
    }

    fun getCoverUrl(fileName: String): String {
        return if (isExampleMode) QuantumApi.getExampleCoverUrl(savedHost, fileName)
        else QuantumApi.getRoomCoverUrl(savedHost, roomName, fileName)
    }

    fun getCurrentCoverUrl(): String? {
        if (currentPlayingTrack.isBlank()) return null
        return if (isPlayingExample) {
            QuantumApi.getExampleCoverUrl(savedHost, currentPlayingTrack)
        } else {
            QuantumApi.getRoomCoverUrl(savedHost, roomName, currentPlayingTrack)
        }
    }

    // --- Cleanup ---

    override fun onCleared() {
        stopSse()
        stopPolling()
        lyricsJob?.cancel()
        wasPlayingBeforeVoice = false
        audioPlayer?.setTemporarilyInterrupted(false)
        audioPlayer?.release()
        audioPlayer = null
    }

    fun toast(message: String) {
        coroutineScope.launch { _toastMessages.emit(message) }
    }
}
