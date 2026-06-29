@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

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
import web.mediasession.MediaImage
import web.mediasession.MediaMetadata
import web.mediasession.MediaMetadataInit
import web.mediasession.MediaPositionState
import web.mediasession.MediaSession
import web.mediasession.MediaSessionAction
import web.mediasession.MediaSessionPlaybackState
import web.mediasession.nexttrack
import web.mediasession.none
import web.mediasession.pause
import web.mediasession.paused
import web.mediasession.play
import web.mediasession.playing
import web.mediasession.previoustrack
import web.mediasession.seekto
import web.mediasession.stop

private const val UPDATE_INTERVAL_MS = 1000L

private var mediaSessionScope: CoroutineScope? = null

@JsFun("() => navigator.mediaSession")
private external fun navigatorMediaSession(): MediaSession

@JsFun("() => ({})")
private external fun newEmptyObject(): JsAny

@JsFun("(obj, k, v) => { obj[k] = v; }")
private external fun setStringProperty(obj: JsAny, key: String, value: String)

@JsFun("(obj, k, v) => { obj[k] = v; }")
private external fun setDoubleProperty(obj: JsAny, key: String, value: Double)

@JsFun("(obj, k, v) => { obj[k] = v; }")
private external fun setAnyProperty(obj: JsAny, key: String, value: JsAny)

@JsFun("(arr, item) => { arr.push(item); }")
private external fun pushToArray(arr: JsAny, item: JsAny)

@JsFun("() => []")
private external fun newArray(): JsAny

actual fun setupWebMediaSession(player: AudioPlayer, viewModel: QuantumViewModel) {
    if (mediaSessionScope != null) return
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    mediaSessionScope = scope

    val session: MediaSession = navigatorMediaSession()

    session.setActionHandler(MediaSessionAction.play) {
        if (viewModel.isInRoom) viewModel.togglePlayPause()
    }
    session.setActionHandler(MediaSessionAction.pause) {
        if (viewModel.isInRoom) viewModel.togglePlayPause()
    }
    session.setActionHandler(MediaSessionAction.previoustrack) { viewModel.playPrevious() }
    session.setActionHandler(MediaSessionAction.nexttrack) { viewModel.playNext() }
    session.setActionHandler(MediaSessionAction.seekto) { details ->
        val time = details.seekTime ?: return@setActionHandler
        if (!viewModel.isInRoom) return@setActionHandler
        viewModel.seekTo((time * 1000).toInt())
    }
    session.setActionHandler(MediaSessionAction.stop) {
        viewModel.stopPlayback()
    }

    session.playbackState = MediaSessionPlaybackState.none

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
                session.metadata = null
                session.playbackState = MediaSessionPlaybackState.none
                lastKnownPositionSec = 0.0
                lastKnownDurationSec = 0.0
            } else {
                val cover = if (viewModel.savedHost.isNotBlank()) {
                    viewModel.getCoverUrl(track)
                } else ""
                session.metadata = buildMetadata(track, state.user, state.room, cover)
                session.playbackState = if (state.isPlaying) {
                    MediaSessionPlaybackState.playing
                } else {
                    MediaSessionPlaybackState.paused
                }
            }
        }
    }

    scope.launch {
        while (isActive) {
            val pos = player.currentPosition / 1000.0
            val dur = player.duration / 1000.0
            // 即使暂停也缓存最近一次非零位置 — 锁屏控件在暂停帧仍要看到稳定的时间
            if (player.isPlaying || pos > 0) {
                lastKnownPositionSec = pos
            }
            if (dur > 0) {
                lastKnownDurationSec = dur
            }
            if (lastKnownDurationSec > 0) {
                updatePositionStateSafe(session, lastKnownPositionSec, lastKnownDurationSec)
            }
            delay(UPDATE_INTERVAL_MS)
        }
    }
}

// 缓存：暂停时 player.currentPosition 不会自动归零，但用户期待"暂停前的最后位置"。
// 锁屏 / 灵动岛控件持续读取 session.setPositionState，因此必须维护一份非零缓存。
private var lastKnownPositionSec: Double = 0.0
private var lastKnownDurationSec: Double = 0.0

private fun updatePositionStateSafe(
    session: MediaSession,
    position: Double,
    duration: Double,
) {
    try {
        val state: MediaPositionState = newEmptyObject().unsafeCast<MediaPositionState>()
        state.position = position
        state.duration = duration
        state.playbackRate = 1.0
        session.setPositionState(state)
    } catch (_: Throwable) {
        // setPositionState is a newer API; silently no-op if not supported
    }
}

private fun buildMetadata(
    track: String,
    user: String,
    room: String,
    cover: String,
): MediaMetadata {
    val init: MediaMetadataInit = newEmptyObject().unsafeCast<MediaMetadataInit>()
    init.title = track
    init.artist = room.ifBlank { "Quantum" }
    init.album = user.ifBlank { "QuantumKMP" }
    if (cover.isNotBlank()) {
        val img: MediaImage = newEmptyObject().unsafeCast<MediaImage>()
        img.src = cover
        img.sizes = "512x512"
        img.type = "image/jpeg"
        val arr: JsAny = newArray()
        pushToArray(arr, img)
        setAnyProperty(init, "artwork", arr)
    }
    return MediaMetadata(init)
}

private data class MediaSessionState(
    val isPlaying: Boolean,
    val track: String,
    val user: String,
    val room: String,
)
