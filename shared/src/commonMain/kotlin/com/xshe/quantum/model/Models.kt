package com.xshe.quantum.model

import kotlinx.serialization.Serializable

@Serializable
data class MusicStatus(
    val is_music_pause: Boolean = true,
    val current_music_time: Int = 0,
    val current_music: String = "",
    val is_playing_example: Boolean = false,
    val update_time: Long = 0L
)

@Serializable
data class ServerInfo(
    val room_name_list: List<String> = emptyList(),
    val room_status_list: List<Boolean> = emptyList(),
    val code: Int? = null
)

@Serializable
data class RoomNumbers(
    val present_number: Int = 0,
    val max_number: Int = 0
)

@Serializable
data class ChatMessage(
    val sender: String = "",
    val content: String = ""
)

/**
 * 服务端 room_update SSE 事件载荷。
 *
 * 服务端在房间成员变化（进/出/被踢）时推送此事件，包含当前人数与在线用户名列表，
 * 客户端应直接据此更新 UI，而不是再额外请求一次 `/api/connect` 全量刷新。
 *
 * `max_number` 不在此载荷中——历史 room_list 缓存已持有，仍按需走 refreshRooms()。
 */
@Serializable
data class RoomUpdate(
    val present_number: Int = 0,
    val users_list: List<String> = emptyList()
)

@Serializable
data class SongListResponse(
    val songs: List<String> = emptyList(),
    val total: Int = 0,
    val page: Int = 1,
    val page_size: Int = 20
)

@Serializable
data class VersionInfo(
    val versionCode: Int = 0,
    val versionName: String = "",
    val updateURL: String = ""
)

@Serializable
data class CheckInResponse(
    val status: String = ""
)

@Serializable
data class SseEvent(
    val type: String = "message",
    val data: String = ""
)

data class RoomState(
    val isCanSelected: Boolean = true,
    val roomName: String = "null",
    val messageList: MutableList<String> = mutableListOf(),
    val historyHost: String = ""
) {
    val isInRoom: Boolean get() = !isCanSelected
}

data class ListItem(
    val itemHost: String,
    val itemStatus: String,
    val isSelected: Boolean = false
)

@Serializable
data class MusicListCache(
    val songs: List<String> = emptyList(),
    val currentPage: Int = 1,
    val totalSongs: Int = 0,
    val lastUpdated: Long = 0L
)

@Serializable
data class CreateRoomRequest(
    val room_name: String,
    val max_number: Int,
    val cancel_time: Int,
    val password: String
)

@Serializable
data class EnterRoomRequest(
    val room_name: String,
    val password: String,
    val user_name: String
)

@Serializable
data class ExitRoomRequest(
    val room_name: String,
    val user_name: String
)

@Serializable
data class GetMessageRequest(
    val room_name: String,
    val user_name: String
)

@Serializable
data class AppendMessageRequest(
    val room_name: String,
    val sender: String,
    val content: String
)

@Serializable
data class ListSongsRequest(
    val room_name: String
)

@Serializable
data class GetMusicStatusRequest(
    val room_name: String,
    val user_name: String
)

@Serializable
data class UpdateMusicStatusRequest(
    val room_name: String,
    val user_name: String,
    val is_music_pause: Boolean,
    val current_music_time: Int,
    val current_music: String,
    val is_example: Boolean,
    val update_time: Long
)

@Serializable
data class GetNumbersRequest(
    val room_name: String
)

@Serializable
data class CheckIsInRequest(
    val room_name: String,
    val user_name: String
)

@Serializable
data class UploadVoiceResponse(
    val voice_id: String,
    val duration_ms: Int
)

/** 解析消息内容中的语音消息。格式：[voice:<voice_id>:<duration_ms>] */
data class VoiceMessageInfo(val voiceId: String, val durationMs: Int)

fun parseVoiceMessage(content: String): VoiceMessageInfo? {
    if (!content.startsWith("[voice:") || !content.endsWith("]")) return null
    val inner = content.removePrefix("[voice:").removeSuffix("]")
    val lastColon = inner.lastIndexOf(':')
    if (lastColon < 0) return null
    val voiceId = inner.substring(0, lastColon)
    val durationMs = inner.substring(lastColon + 1).toIntOrNull() ?: return null
    return VoiceMessageInfo(voiceId, durationMs)
}
