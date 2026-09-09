package com.xshe.quantum.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

@Serializable
enum class PlaybackMode {
    @SerialName("sequential")
    SEQUENTIAL,

    @SerialName("repeat_one")
    REPEAT_ONE,

    @SerialName("shuffle")
    SHUFFLE
}

@Serializable
data class PlaylistEntry(
    val name: String,
    val is_example: Boolean = false
)

@Serializable
data class PlaylistState(
    val playlist: List<PlaylistEntry> = emptyList(),
    val playback_mode: PlaybackMode = PlaybackMode.SEQUENTIAL,
    val update_time: Long = 0L,
    val play_next: PlaylistEntry? = null
)

@Serializable
data class MusicStatus(
    val is_music_pause: Boolean = true,
    val current_music_time: Int = 0,
    val current_music: String = "",
    val is_playing_example: Boolean = false,
    val update_time: Long = 0L,
    val playlist: List<PlaylistEntry> = emptyList(),
    val playback_mode: PlaybackMode = PlaybackMode.SEQUENTIAL,
    val playlist_update_time: Long = 0L,
    val play_next: PlaylistEntry? = null
)

fun addPlaylistEntry(queue: List<PlaylistEntry>, entry: PlaylistEntry): List<PlaylistEntry> =
    if (entry in queue) queue else queue + entry

fun insertPlaylistEntryNext(
    queue: List<PlaylistEntry>,
    current: PlaylistEntry?,
    entry: PlaylistEntry
): List<PlaylistEntry> {
    if (entry == current) return queue
    val result = queue.filterNot { it == entry }.toMutableList()
    val currentIndex = current?.let(result::indexOf) ?: -1
    result.add(if (currentIndex >= 0) currentIndex + 1 else 0, entry)
    return result
}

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
data class LyricsResponse(
    val synced_lyrics: String = "",
    val plain_lyrics: String = "",
    val source: String = ""
)

data class LyricLine(
    val timeMs: Int?,
    val text: String,
    val translation: String? = null
)

private val LRC_TIMESTAMP = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]""")
private val LRC_OFFSET = Regex("""\[offset:([+-]?\d+)\]""", RegexOption.IGNORE_CASE)

private enum class LyricScript {
    CHINESE,
    LATIN,
    OTHER
}

private data class TimedLyricGroup(
    val lines: List<LyricLine>
)

/** Parse enhanced/classic LRC, including multiple timestamps on one line and [offset]. */
fun parseLyrics(syncedLyrics: String, plainLyrics: String = ""): List<LyricLine> {
    if (syncedLyrics.isNotBlank()) {
        val offset = LRC_OFFSET.find(syncedLyrics)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val timedLines = buildList {
            syncedLyrics.lineSequence().forEach { rawLine ->
                val matches = LRC_TIMESTAMP.findAll(rawLine).toList()
                if (matches.isEmpty()) return@forEach
                val text = rawLine.substring(matches.last().range.last + 1).trim()
                if (text.isEmpty()) return@forEach
                matches.forEach { match ->
                    val minutes = match.groupValues[1].toIntOrNull() ?: return@forEach
                    val seconds = match.groupValues[2].toIntOrNull() ?: return@forEach
                    if (seconds >= 60) return@forEach
                    val fraction = match.groupValues[3]
                    val millis = when (fraction.length) {
                        1 -> fraction.toInt() * 100
                        2 -> fraction.toInt() * 10
                        3 -> fraction.toInt()
                        else -> 0
                    }
                    add(LyricLine(((minutes * 60 + seconds) * 1000 + millis + offset).coerceAtLeast(0), text))
                }
            }
        }.sortedBy { it.timeMs }
        if (timedLines.isNotEmpty()) return mergeTimedBilingualLyrics(timedLines)
    }

    val plainLines = plainLyrics.lineSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map { LyricLine(null, it) }
        .toList()
    return mergePlainBilingualLyrics(plainLines)
}

private fun mergeTimedBilingualLyrics(lines: List<LyricLine>): List<LyricLine> {
    val groups = buildList {
        var index = 0
        while (index < lines.size) {
            val timeMs = lines[index].timeMs
            var end = index + 1
            while (end < lines.size && lines[end].timeMs == timeMs) end++
            add(TimedLyricGroup(lines.subList(index, end)))
            index = end
        }
    }

    return buildList {
        var groupIndex = 0
        while (groupIndex < groups.size) {
            val laggedRunEnd = findLaggedTranslationRunEnd(groups, groupIndex)
            if (laggedRunEnd != null) {
                var original = groups[groupIndex].lines.single()
                for (index in groupIndex + 1 until laggedRunEnd) {
                    val (translation, nextOriginal) = groups[index].lines
                    add(mergeLaggedPair(original, translation))
                    original = nextOriginal
                }
                add(mergeLaggedPair(original, groups[laggedRunEnd].lines.single()))
                groupIndex = laggedRunEnd + 1
                continue
            }

            val group = groups[groupIndex].lines
            if (group.size == 2 && isChineseEnglishPair(group[0].text, group[1].text)) {
                add(group[0].copy(translation = group[1].text))
            } else {
                addAll(group)
            }
            groupIndex++
        }
    }
}

/**
 * Some embedded-lyrics writers timestamp a translated line at the end of its original line. The resulting
 * groups look like: English(A), then [Chinese(A), English(B)], then [Chinese(B), English(C)].
 * Only shift a closed run with at least three middle groups so an untranslated intro followed by
 * ordinary same-time pairs is not mistaken for this format.
 */
private fun findLaggedTranslationRunEnd(
    groups: List<TimedLyricGroup>,
    start: Int
): Int? {
    val firstGroup = groups[start].lines
    if (firstGroup.size != 1) return null
    val originalScript = lyricScript(firstGroup.single().text)
    if (originalScript == LyricScript.OTHER) return null

    var translationScript: LyricScript? = null
    var middleGroupCount = 0
    var index = start + 1
    while (index < groups.size) {
        val group = groups[index].lines
        if (group.size != 2) break
        val firstScript = lyricScript(group[0].text)
        val secondScript = lyricScript(group[1].text)
        if (secondScript != originalScript || !areBilingualScripts(firstScript, secondScript)) break
        if (translationScript != null && firstScript != translationScript) break
        translationScript = firstScript
        middleGroupCount++
        index++
    }

    if (middleGroupCount < 3 || index >= groups.size) return null
    val closingGroup = groups[index].lines
    if (closingGroup.size != 1 || lyricScript(closingGroup.single().text) != translationScript) return null
    return index
}

private fun mergeLaggedPair(original: LyricLine, translated: LyricLine): LyricLine {
    return if (lyricScript(translated.text) == LyricScript.CHINESE) {
        translated.copy(timeMs = original.timeMs, translation = original.text)
    } else {
        original.copy(translation = translated.text)
    }
}

private fun mergePlainBilingualLyrics(lines: List<LyricLine>): List<LyricLine> = buildList {
    var index = 0
    while (index < lines.size) {
        val next = lines.getOrNull(index + 1)
        if (next != null && isChineseEnglishPair(lines[index].text, next.text)) {
            add(lines[index].copy(translation = next.text))
            index += 2
        } else {
            add(lines[index])
            index++
        }
    }
}

private fun lyricScript(text: String): LyricScript {
    var chinese = 0
    var latin = 0
    text.forEach { character ->
        when {
            character in '\u3400'..'\u4DBF' || character in '\u4E00'..'\u9FFF' -> chinese++
            character in 'A'..'Z' || character in 'a'..'z' -> latin++
        }
    }
    return when {
        chinese > 0 && chinese >= latin -> LyricScript.CHINESE
        latin > 0 && latin > chinese -> LyricScript.LATIN
        else -> LyricScript.OTHER
    }
}

private fun areBilingualScripts(first: LyricScript, second: LyricScript): Boolean {
    return (first == LyricScript.CHINESE && second == LyricScript.LATIN) ||
        (first == LyricScript.LATIN && second == LyricScript.CHINESE)
}

private fun isChineseEnglishPair(first: String, second: String): Boolean =
    areBilingualScripts(lyricScript(first), lyricScript(second))

fun activeLyricIndex(lines: List<LyricLine>, positionMs: Int): Int {
    var low = 0
    var high = lines.lastIndex
    var result = -1
    while (low <= high) {
        val mid = (low + high).ushr(1)
        val time = lines[mid].timeMs ?: return -1
        if (time <= positionMs) {
            result = mid
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    return result
}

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
data class UpdatePlaylistRequest(
    val room_name: String,
    val user_name: String,
    val playlist: List<PlaylistEntry>,
    val playback_mode: PlaybackMode,
    val play_next: PlaylistEntry?
)

@Serializable
data class AdvancePlaylistRequest(
    val room_name: String,
    val user_name: String,
    val action: String,
    val expected_music: String,
    val expected_is_example: Boolean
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
    if (voiceId.isBlank() || durationMs < 0) return null
    return VoiceMessageInfo(voiceId, durationMs)
}
