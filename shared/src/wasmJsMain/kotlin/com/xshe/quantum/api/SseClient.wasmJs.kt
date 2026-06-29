@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum.api

import com.xshe.quantum.model.SseEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

// 不透明的 JS EventSource 句柄。通过下面的 @JsFun 互操作驱动。
private external class EventSourceHandle : JsAny

@JsFun("(url) => new EventSource(url)")
private external fun esCreate(url: String): EventSourceHandle

@JsFun("(es) => es.close()")
private external fun esClose(es: EventSourceHandle)

@JsFun("(es) => es.readyState")
private external fun esReadyState(es: EventSourceHandle): Int

@JsFun("(es, onOpen, onError) => { es.onopen = () => onOpen(); es.onerror = () => onError(es.readyState); }")
private external fun esSetLifecycle(es: EventSourceHandle, onOpen: () -> Unit, onError: (Int) -> Unit)

// 为具名事件注册监听；回调收到 event.data(字符串)。
@JsFun("(es, type, cb) => es.addEventListener(type, (e) => cb(String(e.data || '')))")
private external fun esAddListener(es: EventSourceHandle, type: String, cb: (String) -> Unit)

@JsFun("(s) => encodeURIComponent(s)")
private external fun encodeUriComponent(s: String): String

/**
 * Web(wasmJs) 端 SSE，基于浏览器原生 EventSource。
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

    private var eventSource: EventSourceHandle? = null

    // 服务端推送的全部具名事件(main.py)。EventSource 的默认 message 监听只接无名事件，
    // 具名事件必须逐个 addEventListener。
    private val knownEventTypes = arrayOf("music_status", "room_update", "chat_message")

    actual fun start(hostName: String, roomName: String, userName: String, scope: CoroutineScope) {
        stop()
        _connectionState.value = SseConnectionState.CONNECTING

        val baseUrl = QuantumApi.formatUrl(hostName)
        val url = "$baseUrl/api/sse?room=${encodeUriComponent(roomName)}&user=${encodeUriComponent(userName)}"

        val es = esCreate(url)
        eventSource = es

        esSetLifecycle(
            es,
            onOpen = { _connectionState.value = SseConnectionState.CONNECTED },
            onError = { readyState ->
                // readyState: CONNECTING=0(自动重连中) / OPEN=1 / CLOSED=2(致命，不再重连)
                _connectionState.value = if (readyState == 2) {
                    SseConnectionState.DISCONNECTED
                } else {
                    SseConnectionState.RECONNECTING
                }
            }
        )

        for (type in knownEventTypes) {
            esAddListener(es, type) { data ->
                if (data.isNotEmpty()) {
                    // tryEmit 配合 64 缓冲：回调非 suspend，缓冲足够吸收突发事件。
                    _events.tryEmit(SseEvent(type, data))
                }
            }
        }
    }

    actual fun stop() {
        eventSource?.let { esClose(it) }
        eventSource = null
        _connectionState.value = SseConnectionState.DISCONNECTED
    }

    actual fun release() {
        // EventSource 无独立连接池资源；close() 即释放。与 Ktor 版语义对齐。
        stop()
    }
}
