package com.xshe.quantum.ui

import androidx.compose.runtime.snapshotFlow
import com.xshe.quantum.audio.AudioPlayer
import com.xshe.quantum.viewmodel.QuantumViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val UPDATE_INTERVAL_MS = 1000L

private var mediaSessionScope: CoroutineScope? = null

actual fun setupWebMediaSession(player: AudioPlayer, viewModel: QuantumViewModel) {
    if (mediaSessionScope != null) return
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    mediaSessionScope = scope

    installActionHandlers(viewModel)
    session.playbackState = "none"

    // 缓存最近一次 position/duration：暂停时 player.currentPosition 不再递增，
    // 但锁屏控制 / 灵动岛在暂停帧也希望看到一致的位置。
    var lastKnownPositionSec = 0.0
    var lastKnownDurationSec = 0.0

    scope.launch {
        snapshotFlow {
            MediaSessionState(
                isPlaying = viewModel.isPlaying,
                track = viewModel.currentPlayingTrack,
                user = viewModel.userName,
                room = viewModel.roomName
            )
        }.distinctUntilChanged().collect { state ->
            val track = state.track
            if (track.isBlank()) {
                js("session.metadata = null")
                js("session.playbackState = 'none'")
                lastKnownPositionSec = 0.0
                lastKnownDurationSec = 0.0
            } else {
                val cover = if (viewModel.savedHost.isNotBlank()) {
                    viewModel.getCoverUrl(track)
                } else ""
                val metadata = buildMetadataJs(track, state.user, state.room, cover)
                js("session.metadata = metadata")
                js("session.playbackState = state.isPlaying ? 'playing' : 'paused'")
            }
        }
    }

    scope.launch {
        while (isActive) {
            val pos = player.currentPosition / 1000.0
            val dur = player.duration / 1000.0
            // 即使暂停也要读 currentPosition — 但 user 主动 pause 时 currentTime 不会归零，
            // 缓存最近一次非零值，避免锁屏看到"00:00"。
            if (player.isPlaying || pos > 0) {
                lastKnownPositionSec = pos
            }
            if (dur > 0) {
                lastKnownDurationSec = dur
            }
            if (lastKnownDurationSec > 0) {
                try {
                    js("session.setPositionState({ position: lastKnownPositionSec, duration: lastKnownDurationSec, playbackRate: 1.0 })")
                } catch (_: Throwable) {
                    // setPositionState 是较新 API，浏览器不支持时静默 no-op
                }
            }
            delay(UPDATE_INTERVAL_MS)
        }
    }
}

private val session: dynamic = js("navigator.mediaSession")

private fun installActionHandlers(viewModel: QuantumViewModel) {
    js("session.setActionHandler('play', () => { if (viewModel.isInRoom) viewModel.togglePlayPause() })")
    js("session.setActionHandler('pause', () => { if (viewModel.isInRoom) viewModel.togglePlayPause() })")
    js("session.setActionHandler('previoustrack', () => viewModel.playPrevious())")
    js("session.setActionHandler('nexttrack', () => viewModel.playNext())")
    js("session.setActionHandler('seekto', (details) => { if (viewModel.isInRoom && details && details.seekTime != null) viewModel.seekTo(Math.round(details.seekTime * 1000)) })")
    js("session.setActionHandler('stop', () => viewModel.stopPlayback())")
}

private fun buildMetadataJs(track: String, user: String, room: String, cover: String): dynamic {
    val artist = room.ifBlank { "Quantum" }
    val album = user.ifBlank { "QuantumKMP" }
    if (cover.isNotBlank()) {
        return js("({ title: track, artist: artist, album: album, artwork: [{ src: cover, sizes: '512x512', type: 'image/jpeg' }] })")
    }
    return js("({ title: track, artist: artist, album: album })")
}

private data class MediaSessionState(
    val isPlaying: Boolean,
    val track: String,
    val user: String,
    val room: String,
)
