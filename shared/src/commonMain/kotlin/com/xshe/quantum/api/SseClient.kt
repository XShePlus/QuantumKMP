package com.xshe.quantum.api

import com.xshe.quantum.model.SseEvent
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.random.Random

enum class SseConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}

class SseClient {
    private var sseJob: Job? = null
    private val _events = MutableSharedFlow<SseEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<SseEvent> = _events

    private val _connectionState = MutableStateFlow(SseConnectionState.DISCONNECTED)
    val connectionState: StateFlow<SseConnectionState> = _connectionState

    private val client = HttpClient {
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        }
    }

    @kotlin.concurrent.Volatile
    private var stopped = false
    private var reconnectDelay = 2000L
    private var consecutiveFailures = 0

    fun start(hostName: String, roomName: String, userName: String, scope: CoroutineScope) {
        stop()
        stopped = false
        reconnectDelay = 2000L
        consecutiveFailures = 0
        _connectionState.value = SseConnectionState.CONNECTING

        sseJob = scope.launch(Dispatchers.Default) {
            while (!stopped && isActive) {
                try {
                    connect(hostName, roomName, userName)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!stopped) {
                        consecutiveFailures++
                        _connectionState.value = SseConnectionState.RECONNECTING
                        // Add jitter: ±20% of delay
                        val jitter = (reconnectDelay * 0.2 * (Random.nextDouble() * 2 - 1)).toLong()
                        delay(reconnectDelay + jitter)
                        reconnectDelay = minOf(reconnectDelay * 2, 30_000L)
                        _connectionState.value = SseConnectionState.CONNECTING
                    }
                }
            }
        }
    }

    fun stop() {
        stopped = true
        sseJob?.cancel()
        sseJob = null
        _connectionState.value = SseConnectionState.DISCONNECTED
    }

    fun release() {
        stop()
        client.close()
    }

    private suspend fun connect(hostName: String, roomName: String, userName: String) {
        val baseUrl = QuantumApi.formatUrl(hostName)
        val encodedRoom = roomName.encodeURLParameter()
        val encodedUser = userName.encodeURLParameter()
        val url = "$baseUrl/api/sse?room=$encodedRoom&user=$encodedUser"

        val response = withTimeoutOrNull(10_000) {
            client.get(url) {
                header("Accept", "text/event-stream")
                header("Cache-Control", "no-cache")
            }
        } ?: throw Exception("SSE connect timeout")

        if (!response.status.isSuccess()) {
            throw Exception("SSE connection failed: ${response.status}")
        }

        reconnectDelay = 2000L
        consecutiveFailures = 0
        _connectionState.value = SseConnectionState.CONNECTED

        val channel = response.bodyAsChannel()
        var eventType = "message"
        val dataBuffer = StringBuilder()

        while (!stopped && !channel.isClosedForRead) {
            val line = channel.readUTF8Line() ?: break
            when {
                line.startsWith("event:") -> {
                    eventType = line.removePrefix("event:").trim()
                }
                line.startsWith("data:") -> {
                    dataBuffer.append(line.removePrefix("data:").trim())
                }
                line.startsWith(":") -> {
                    // Heartbeat comment, ignore
                }
                line.isEmpty() -> {
                    val data = dataBuffer.toString()
                    if (data.isNotEmpty()) {
                        _events.emit(SseEvent(eventType, data))
                    }
                    dataBuffer.clear()
                    eventType = "message"
                }
            }
        }
    }
}
