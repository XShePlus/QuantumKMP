package com.xshe.quantum.api

import com.xshe.quantum.model.*
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.statement.*
import io.ktor.http.*

object QuantumApi {

    fun formatUrl(host: String): String {
        val trimmed = host.trim()
        val normalized = when {
            trimmed.startsWith("http://", ignoreCase = true) -> "http://${trimmed.substring(7)}"
            trimmed.startsWith("https://", ignoreCase = true) -> "https://${trimmed.substring(8)}"
            else -> "https://$trimmed"
        }
        return normalized.trimEnd('/')
    }

    suspend fun verifyConnect(hostName: String): Result<ServerInfo> = runCatching {
        val url = formatUrl(hostName)
        val response = QuantumHttpClient.client.post("$url/api/connect") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        response.body<ServerInfo>()
    }

    suspend fun createRoom(
        url: String, roomName: String, maxNumber: Int, cancelTime: Int, password: String
    ): Result<Unit> = runCatching {
        val response = QuantumHttpClient.client.post("${formatUrl(url)}/api/create_room") {
            contentType(ContentType.Application.Json)
            setBody(CreateRoomRequest(roomName, maxNumber, cancelTime, password))
        }
        if (!response.status.isSuccess()) {
            val body = runCatching { response.bodyAsText() }.getOrNull().orEmpty()
            throw Exception(if (body.isNotBlank()) body else "创建失败 (${response.status})")
        }
    }

    suspend fun enterRoom(
        url: String, roomName: String, password: String, userName: String
    ): Result<String> = runCatching {
        val response = QuantumHttpClient.client.post("${formatUrl(url)}/api/enter_room") {
            contentType(ContentType.Application.Json)
            setBody(EnterRoomRequest(roomName, password, userName))
        }
        when (response.status) {
            HttpStatusCode.Unauthorized -> throw RoomFullException()
            HttpStatusCode.PaymentRequired -> throw WrongPasswordException()
            else -> {
                if (!response.status.isSuccess()) throw Exception("Enter room failed: ${response.status}")
                response.bodyAsText()
            }
        }
    }

    suspend fun exitRoom(url: String, roomName: String, userName: String): Result<String> = runCatching {
        val response = QuantumHttpClient.client.post("${formatUrl(url)}/api/exit_room") {
            contentType(ContentType.Application.Json)
            setBody(ExitRoomRequest(roomName, userName))
        }
        if (!response.status.isSuccess()) throw Exception("Exit room failed: ${response.status}")
        response.bodyAsText()
    }

    suspend fun getMessages(hostName: String, roomName: String, userName: String): Result<List<ChatMessage>> = runCatching {
        val url = formatUrl(hostName)
        val response = QuantumHttpClient.client.post("$url/api/get_message") {
            contentType(ContentType.Application.Json)
            setBody(GetMessageRequest(roomName, userName))
        }
        response.body<List<ChatMessage>>()
    }

    suspend fun appendMessage(url: String, roomName: String, sender: String, content: String): Result<Unit> = runCatching {
        val response = QuantumHttpClient.client.post("${formatUrl(url)}/api/append_message") {
            contentType(ContentType.Application.Json)
            setBody(AppendMessageRequest(roomName, sender, content))
        }
        if (!response.status.isSuccess()) {
            val body = runCatching { response.bodyAsText() }.getOrNull().orEmpty()
            throw Exception("Append message failed: ${response.status}${if (body.isNotBlank()) " - $body" else ""}")
        }
    }

    suspend fun getMusicList(url: String, roomName: String): Result<List<String>> = runCatching {
        val response = QuantumHttpClient.client.post("${formatUrl(url)}/api/list_songs") {
            contentType(ContentType.Application.Json)
            setBody(ListSongsRequest(roomName))
        }
        response.body<List<String>>()
    }

    suspend fun getMusicStatus(hostName: String, roomName: String, userName: String): Result<MusicStatus> = runCatching {
        val url = formatUrl(hostName)
        val response = QuantumHttpClient.client.post("$url/api/get_music_status") {
            contentType(ContentType.Application.Json)
            setBody(GetMusicStatusRequest(roomName, userName))
        }
        response.body<MusicStatus>()
    }

    suspend fun updateMusicStatus(
        hostName: String, roomName: String, userName: String,
        isPause: Boolean, time: Int, musicName: String, isExample: Boolean,
        updateTime: Long = currentTimeMillis()
    ): Result<Unit> = runCatching {
        val url = formatUrl(hostName)
        val response = QuantumHttpClient.client.post("$url/api/update_music_status") {
            contentType(ContentType.Application.Json)
            setBody(UpdateMusicStatusRequest(roomName, userName, isPause, time, musicName, isExample, updateTime))
        }
        if (!response.status.isSuccess()) throw Exception("Update status failed: ${response.status}")
    }

    suspend fun updatePlaylist(
        hostName: String,
        roomName: String,
        userName: String,
        playlist: List<PlaylistEntry>,
        playbackMode: PlaybackMode,
        playNext: PlaylistEntry?
    ): Result<PlaylistState> = runCatching {
        val response = QuantumHttpClient.client.post("${formatUrl(hostName)}/api/update_playlist") {
            contentType(ContentType.Application.Json)
            setBody(UpdatePlaylistRequest(roomName, userName, playlist, playbackMode, playNext))
        }
        if (!response.status.isSuccess()) throw Exception("Update playlist failed: ${response.status}")
        response.body<PlaylistState>()
    }

    suspend fun advancePlaylist(
        hostName: String,
        roomName: String,
        userName: String,
        action: String,
        expectedMusic: String,
        expectedIsExample: Boolean
    ): Result<MusicStatus> = runCatching {
        val response = QuantumHttpClient.client.post("${formatUrl(hostName)}/api/advance_playlist") {
            contentType(ContentType.Application.Json)
            setBody(
                AdvancePlaylistRequest(
                    roomName,
                    userName,
                    action,
                    expectedMusic,
                    expectedIsExample
                )
            )
        }
        if (!response.status.isSuccess()) throw Exception("Advance playlist failed: ${response.status}")
        response.body<MusicStatus>()
    }

    suspend fun getPAMNumber(hostName: String, roomName: String): Result<RoomNumbers> = runCatching {
        val url = formatUrl(hostName)
        val response = QuantumHttpClient.client.post("$url/api/get_numbers") {
            contentType(ContentType.Application.Json)
            setBody(GetNumbersRequest(roomName))
        }
        response.body<RoomNumbers>()
    }

    suspend fun checkIsIn(hostName: String, roomName: String, userName: String): Result<Boolean> = runCatching {
        val url = formatUrl(hostName)
        val response = QuantumHttpClient.client.post("$url/api/check_is_in") {
            contentType(ContentType.Application.Json)
            setBody(CheckIsInRequest(roomName, userName))
        }
        val result = response.body<CheckInResponse>()
        result.status == "in_room"
    }

    suspend fun getServerVersion(hostName: String): Result<VersionInfo> = runCatching {
        val url = formatUrl(hostName)
        val response = QuantumHttpClient.client.get("$url/api/version")
        response.body<VersionInfo>()
    }

    suspend fun searchExampleSongs(hostName: String, keyword: String, page: Int, pageSize: Int): Result<SongListResponse> = runCatching {
        val url = formatUrl(hostName)
        val response = QuantumHttpClient.client.get("$url/api/search_example_songs") {
            parameter("q", keyword)
            parameter("page", page)
            parameter("page_size", pageSize)
        }
        response.body<SongListResponse>()
    }

    suspend fun getExampleMusicList(hostName: String, page: Int = 1, pageSize: Int = 20): Result<SongListResponse> = runCatching {
        val url = formatUrl(hostName)
        val response = QuantumHttpClient.client.get("$url/api/list_example_songs") {
            parameter("page", page)
            parameter("page_size", pageSize)
        }
        response.body<SongListResponse>()
    }

    fun getStreamUrl(hostName: String, roomName: String, fileName: String): String {
        val url = formatUrl(hostName)
        val encodedRoom = roomName.encodeUrlPathSegment()
        val encodedFile = fileName.encodeUrlPathSegment()
        return "$url/api/stream/$encodedRoom/$encodedFile"
    }

    fun getExampleStreamUrl(hostName: String, fileName: String): String {
        val url = formatUrl(hostName)
        val encodedFile = fileName.encodeUrlPathSegment()
        return "$url/api/stream_example/$encodedFile"
    }

    fun getExampleCoverUrl(hostName: String, fileName: String): String {
        val url = formatUrl(hostName)
        val encodedFile = fileName.encodeUrlPathSegment()
        return "$url/api/cover/example/$encodedFile"
    }

    fun getRoomCoverUrl(hostName: String, roomName: String, fileName: String): String {
        val url = formatUrl(hostName)
        val encodedRoom = roomName.encodeUrlPathSegment()
        val encodedFile = fileName.encodeUrlPathSegment()
        return "$url/api/cover/$encodedRoom/$encodedFile"
    }

    suspend fun getLyrics(
        hostName: String,
        roomName: String,
        fileName: String,
        isExample: Boolean
    ): Result<LyricsResponse> = runCatching {
        val url = formatUrl(hostName)
        val encodedLibrary = (if (isExample) "example" else roomName).encodeUrlPathSegment()
        val encodedFile = fileName.encodeUrlPathSegment()
        val response = QuantumHttpClient.client.get("$url/api/lyrics/$encodedLibrary/$encodedFile")
        if (!response.status.isSuccess()) {
            throw Exception("Lyrics request failed: ${response.status}")
        }
        response.body<LyricsResponse>()
    }

    suspend fun uploadVoice(
        url: String, roomName: String, audioBytes: ByteArray, fileName: String, durationMs: Int
    ): Result<UploadVoiceResponse> = runCatching {
        val response = QuantumHttpClient.uploadClient.post("${formatUrl(url)}/api/upload_voice") {
            contentType(ContentType.MultiPart.FormData)
            setBody(MultiPartFormDataContent(formData {
                append("room_name", roomName)
                append("duration_ms", durationMs.toString())
                append("file", audioBytes, Headers.build {
                    append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"")
                    append(HttpHeaders.ContentType, when {
                        fileName.endsWith(".m4a")  -> "audio/mp4"
                        fileName.endsWith(".aac")  -> "audio/aac"
                        fileName.endsWith(".wav")  -> "audio/wav"
                        fileName.endsWith(".ogg")  -> "audio/ogg"
                        else                       -> "audio/webm"
                    })
                })
            }))
        }
        response.body<UploadVoiceResponse>()
    }

    fun getVoiceUrl(hostName: String, roomName: String, voiceId: String): String {
        val url = formatUrl(hostName)
        val encodedRoom = roomName.encodeUrlPathSegment()
        val encodedId = voiceId.encodeUrlPathSegment()
        return "$url/api/voice/$encodedRoom/$encodedId"
    }

    suspend fun uploadMusic(
        url: String, roomName: String, fileName: String, fileBytes: ByteArray,
        onProgress: ((Float) -> Unit)? = null
    ): Result<Unit> = runCatching {
        // Note: file upload with progress tracking requires platform-specific implementation
        // For now, using simple multipart upload
        val response = QuantumHttpClient.uploadClient.post("${formatUrl(url)}/api/upload") {
            contentType(ContentType.MultiPart.FormData)
            setBody(MultiPartFormDataContent(
                formData {
                    append("room_name", roomName)
                    append("file", fileBytes, Headers.build {
                        append(HttpHeaders.ContentType, when {
                            fileName.endsWith(".flac", true) -> "audio/flac"
                            fileName.endsWith(".aac", true) -> "audio/aac"
                            else -> "audio/mpeg"
                        })
                        append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"")
                    })
                }
            ))
        }
        if (!response.status.isSuccess()) throw Exception("Upload failed: ${response.status}")
    }
}

class RoomFullException : Exception("Room is full")
class WrongPasswordException : Exception("Wrong password")

expect fun currentTimeMillis(): Long

private const val URL_HEX = "0123456789ABCDEF"

private fun String.encodeUrlPathSegment(): String {
    val bytes = encodeToByteArray()
    val result = StringBuilder(bytes.size)
    for (byte in bytes) {
        val value = byte.toInt() and 0xFF
        if (value.isUnreservedUrlByte()) {
            result.append(value.toChar())
        } else {
            result.append('%')
            result.append(URL_HEX[value ushr 4])
            result.append(URL_HEX[value and 0x0F])
        }
    }
    return result.toString()
}

private fun Int.isUnreservedUrlByte(): Boolean =
    this in 'A'.code..'Z'.code ||
        this in 'a'.code..'z'.code ||
        this in '0'.code..'9'.code ||
        this == '-'.code ||
        this == '.'.code ||
        this == '_'.code ||
        this == '~'.code
