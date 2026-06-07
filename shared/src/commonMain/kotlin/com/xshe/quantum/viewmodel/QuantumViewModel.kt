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

    // --- Music state ---
    var isPlaying by mutableStateOf(false)
        private set
    var currentPlayingTrack by mutableStateOf("")
        private set
    val roomMusicList = mutableStateListOf<String>()
    val exampleMusicList = mutableStateListOf<String>()
    val searchResultList = mutableStateListOf<String>()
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
    private val json = Json { ignoreUnknownKeys = true }
    val filePicker: FilePicker = createFilePicker()

    // --- SSE connection state ---
    var sseConnectionState by mutableStateOf(SseConnectionState.DISCONNECTED)
        private set

    // --- Upload progress ---
    var uploadProgress by mutableStateOf(0f)
        private set
    var uploadFileName by mutableStateOf("")
        private set

    // Manual action cooldown
    private var lastManualActionTime = 0L
    private val MANUAL_COOLDOWN = 3000L

    companion object {
        private const val SETTINGS_NAME = "com.xshe.quantum"
        private const val KEY_USER = "User"
        private const val KEY_FIRST = "FIRST"
        private const val KEY_HISTORY_HOST = "history_host"
        private const val KEY_HOST_HISTORY_LIST = "host_history_list"
        private const val KEY_EXAMPLE_MUSIC_CACHE = "example_music_cache"
        private const val CACHE_EXPIRY_MS = 24 * 60 * 60 * 1000L // 24 hours
        private const val OFFICIAL_HOST = "quantum.xshenas.icu:61320"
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
        audioPlayer?.onCompletion = {
            onTrackCompleted()
        }
        audioPlayer?.onError = { error ->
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
        if ((index == 1 || index == 2) && isCanSelected) {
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

    fun createRoom(roomName: String, maxNumber: Int, cancelTime: Int, password: String) {
        if (roomName.isBlank() || savedHost.isBlank()) {
            coroutineScope.launch { _toastMessages.emit("信息不能为空") }
            return
        }
        coroutineScope.launch {
            val result = QuantumApi.createRoom(savedHost, roomName, maxNumber, cancelTime, password)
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
    }

    fun enterRoom(roomName: String, password: String) {
        if (savedHost.isBlank()) return
        coroutineScope.launch {
            val result = QuantumApi.enterRoom(savedHost, roomName, password, userName)
            result.fold(
                onSuccess = {
                    this@QuantumViewModel.roomName = roomName
                    isCanSelected = false
                    settings.putString("room_password_$roomName", password)
                    selectedTab = 2
                    refreshRooms()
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
        coroutineScope.launch {
            val result = QuantumApi.exitRoom(savedHost, roomName, userName)
            result.fold(
                onSuccess = {
                    audioPlayer?.stop()
                    isPlaying = false
                    currentPlayingTrack = ""
                    roomName = ""
                    isCanSelected = true
                    selectedTab = 0
                    messageList.clear()
                    stopSse()
                    refreshRooms()
                },
                onFailure = {
                    _toastMessages.emit("退出失败")
                }
            )
        }
    }

    // --- SSE ---

    private fun startSse() {
        sseClient?.stop()
        sseClient = SseClient().also { client ->
            client.start(savedHost, roomName, userName, coroutineScope)
            coroutineScope.launch {
                client.events.collect { event ->
                    handleSseEvent(event)
                }
            }
            coroutineScope.launch {
                client.connectionState.collect { state ->
                    sseConnectionState = state
                }
            }
        }
    }

    private fun stopSse() {
        sseClient?.stop()
        sseClient = null
        sseConnectionState = SseConnectionState.DISCONNECTED
    }

    private fun handleSseEvent(event: SseEvent) {
        when (event.type) {
            "music_status" -> {
                if (currentTimeMillis() - lastManualActionTime < MANUAL_COOLDOWN) return
                try {
                    val status = json.decodeFromString<MusicStatus>(event.data)
                    applyMusicStatus(status)
                } catch (_: Exception) {}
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
                refreshRooms()
            }
        }
    }

    // --- Music ---

    private fun applyMusicStatus(status: MusicStatus) {
        val player = audioPlayer ?: return
        val trackName = status.current_music
        val isPaused = status.is_music_pause
        val serverTime = status.current_music_time

        if (trackName.isBlank()) return

        val streamUrl = if (status.is_playing_example) {
            QuantumApi.getExampleStreamUrl(savedHost, trackName)
        } else {
            QuantumApi.getStreamUrl(savedHost, roomName, trackName)
        }

        if (trackName != currentPlayingTrack) {
            currentPlayingTrack = trackName
            player.play(streamUrl)
            if (serverTime > 0) {
                player.seekTo(serverTime * 1000)
            }
            if (status.is_music_pause) {
                player.pause()
                isPlaying = false
            } else {
                isPlaying = true
            }
        } else {
            val localTime = player.currentPosition / 1000
            val behind = serverTime - localTime

            when {
                isPaused && player.isPlaying -> {
                    player.pause()
                    isPlaying = false
                }
                !isPaused && !player.isPlaying -> {
                    if (behind > 5 || behind < -5) {
                        player.seekTo(serverTime * 1000)
                    }
                    player.play(streamUrl)
                    isPlaying = true
                }
                behind > 5 -> {
                    player.seekTo(serverTime * 1000)
                }
            }
        }
    }

    fun playTrack(fileName: String, isExample: Boolean) {
        if (fileName.isBlank()) return
        lastManualActionTime = currentTimeMillis()
        currentPlayingTrack = fileName

        val streamUrl = if (isExample) {
            QuantumApi.getExampleStreamUrl(savedHost, fileName)
        } else {
            QuantumApi.getStreamUrl(savedHost, roomName, fileName)
        }

        audioPlayer?.play(streamUrl)
        isPlaying = true

        coroutineScope.launch {
            QuantumApi.updateMusicStatus(
                savedHost, roomName, userName,
                false, 0, fileName, isExample
            )
        }
    }

    fun togglePlayPause(): Boolean {
        lastManualActionTime = currentTimeMillis()
        val player = audioPlayer ?: return isPlaying

        return if (player.isPlaying) {
            player.pause()
            isPlaying = false
            coroutineScope.launch {
                QuantumApi.updateMusicStatus(
                    savedHost, roomName, userName,
                    true, player.currentPosition / 1000,
                    currentPlayingTrack, isExampleMode
                )
            }
            false
        } else {
            if (currentPlayingTrack.isNotBlank()) {
                val url = if (isExampleMode) QuantumApi.getExampleStreamUrl(savedHost, currentPlayingTrack)
                else QuantumApi.getStreamUrl(savedHost, roomName, currentPlayingTrack)
                player.play(url)
                isPlaying = true
            }
            isPlaying
        }
    }

    fun seekTo(positionMs: Int) {
        lastManualActionTime = currentTimeMillis()
        audioPlayer?.seekTo(positionMs)
        coroutineScope.launch {
            QuantumApi.updateMusicStatus(
                savedHost, roomName, userName,
                !isPlaying, positionMs / 1000,
                currentPlayingTrack, isExampleMode
            )
        }
    }

    fun playPrevious() {
        val list = currentDisplayList()
        val idx = list.indexOf(currentPlayingTrack)
        if (idx > 0) playTrack(list[idx - 1], isExampleMode)
    }

    fun playNext() {
        val list = currentDisplayList()
        val idx = list.indexOf(currentPlayingTrack)
        if (idx >= 0 && idx < list.size - 1) playTrack(list[idx + 1], isExampleMode)
    }

    private fun onTrackCompleted() {
        val list = currentDisplayList()
        val idx = list.indexOf(currentPlayingTrack)
        if (idx >= 0 && idx < list.size - 1) {
            playTrack(list[idx + 1], isExampleMode)
        } else {
            isPlaying = false
            coroutineScope.launch {
                QuantumApi.updateMusicStatus(
                    savedHost, roomName, userName,
                    true, 0, currentPlayingTrack, isExampleMode
                )
            }
        }
    }

    fun currentDisplayList(): List<String> = when {
        isExampleMode && searchQuery.isNotBlank() -> searchResultList
        isExampleMode -> exampleMusicList
        else -> roomMusicList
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

    // --- Polling ---

    private var pollingJob: Job? = null
    private var musicPollingJob: Job? = null
    private var headcountJob: Job? = null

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
                if (selectedTab != 0 && roomName.isNotBlank() && savedHost.isNotBlank()) {
                    val result = QuantumApi.getPAMNumber(savedHost, roomName)
                    result.fold(
                        onSuccess = { numbers ->
                            roomNumbers = numbers
                        },
                        onFailure = {}
                    )
                }
                delay(20_000)
            }
        }

        // Music status polling
        musicPollingJob?.cancel()
        musicPollingJob = coroutineScope.launch {
            while (isActive) {
                if (savedHost.isNotBlank() && roomName.isNotBlank()) {
                    val result = QuantumApi.getMusicStatus(savedHost, roomName, userName)
                    result.fold(
                        onSuccess = { status ->
                            if (currentTimeMillis() - lastManualActionTime >= MANUAL_COOLDOWN) {
                                applyMusicStatus(status)
                            }
                        },
                        onFailure = {}
                    )
                }
                delay(1000)
            }
        }

        // Progress sync (every 5s while playing)
        coroutineScope.launch {
            while (isActive) {
                if (isPlaying && currentPlayingTrack.isNotBlank()) {
                    val player = audioPlayer
                    if (player != null) {
                        val localTime = player.currentPosition / 1000
                        if (localTime > 0) {
                            QuantumApi.updateMusicStatus(
                                savedHost, roomName, userName,
                                false, localTime, currentPlayingTrack, isExampleMode
                            )
                        }
                    }
                }
                delay(5000)
            }
        }
    }

    private fun stopPolling() {
        pollingJob?.cancel()
        musicPollingJob?.cancel()
        headcountJob?.cancel()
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

    // --- Cleanup ---

    override fun onCleared() {
        stopSse()
        stopPolling()
        audioPlayer?.release()
        audioPlayer = null
    }

    fun toast(message: String) {
        coroutineScope.launch { _toastMessages.emit(message) }
    }
}
