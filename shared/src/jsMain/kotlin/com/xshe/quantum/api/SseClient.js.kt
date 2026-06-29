package com.xshe.quantum.api

import com.xshe.quantum.model.SseEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.w3c.dom.EventSource
import org.w3c.dom.MessageEvent

// 浏览器全局，用于安全编码 room/user 查询参数。
private external fun encodeURIComponent(s: String): String

/**
 * Web(js) 端 SSE，基于浏览器原生 EventSource。
 *
 * 为什么不复用 commonMain 的 Ktor 实现：ktor-client-js 走 Fetch 引擎，对永不结束的
 * SSE 响应体不保证增量 readUTF8Line——`client.get()` 可能等响应体关闭才 resolve，
 * 结果一条 event 都收不到，其他客户端的切歌/进度在 Web 端「完全没反应」。
 * EventSource 是浏览器为 SSE 专门设计的：原生增量解析帧、自动重连(带 retry 退避)。
 */
actual class SseClient {
    private val _events = MutableSharedFlow<SseEvent>(extraBufferCapacity = 64)
    actual val events: SharedFlow<SseEvent> = _events

    private val _connectionState = MutableStateFlow(SseConnectionState.DISCONNECTED)
    actual val connectionState: StateFlow<SseConnectionState> = _connectionState

    private var eventSource: EventSource? = null

    // 服务端推送的全部具名事件(main.py)。EventSource 的 onmessage 只接无名事件，
    // 具名事件必须逐个 addEventListener。
    private val knownEventTypes = arrayOf("music_status", "room_update", "chat_message")

    actual fun start(hostName: String, roomName: String, userName: String, scope: CoroutineScope) {
        stop()
        _connectionState.value = SseConnectionState.CONNECTING

        val baseUrl = QuantumApi.formatUrl(hostName)
        val url = "$baseUrl/api/sse?room=${encodeURIComponent(roomName)}&user=${encodeURIComponent(userName)}"

        val es = EventSource(url)
        eventSource = es

        es.onopen = { _ ->
            _connectionState.value = SseConnectionState.CONNECTED
        }
        es.onerror = { _ ->
            // EventSource 在瞬时错误下自动重连(readyState=CONNECTING=0)；
            // 致命错误(如 4xx/CORS)下置 CLOSED=2 且不再重连。
            _connectionState.value = if (es.readyState == EventSource.CLOSED) {
                SseConnectionState.DISCONNECTED
            } else {
                SseConnectionState.RECONNECTING
            }
        }
        for (type in knownEventTypes) {
            es.addEventListener(type, { event ->
                val data = (event as? MessageEvent)?.data as? String ?: ""
                if (data.isNotEmpty()) {
                    // tryEmit 配合 64 缓冲：回调非 suspend，缓冲足够吸收突发事件。
                    _events.tryEmit(SseEvent(type, data))
                }
            })
        }
    }

    actual fun stop() {
        eventSource?.close()
        eventSource = null
        _connectionState.value = SseConnectionState.DISCONNECTED
    }

    actual fun release() {
        // EventSource 无独立的连接池资源；close() 即释放。与 Ktor 版语义对齐。
        stop()
    }
}
