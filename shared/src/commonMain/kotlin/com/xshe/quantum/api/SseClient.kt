package com.xshe.quantum.api

import com.xshe.quantum.model.SseEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

enum class SseConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}

/**
 * 跨平台 SSE 客户端。
 *
 * - JVM / Android：`actual typealias SseClient = KtorSseClient`，沿用 Ktor(okhttp/cio)
 *   的手写流式读取——这两个引擎对无限不关闭的响应体做增量 readUTF8Line 是可靠的。
 * - JS / wasmJs：`actual class SseClient` 走浏览器原生 EventSource。原本 web 也复用
 *   Ktor(ktor-client-js / Fetch 引擎)，但 Fetch 引擎对永不结束的 SSE 响应体不保证
 *   增量吐流——`client.get()` 可能等到响应体结束才 resolve，导致一条 event 都读不到、
 *   对外完全无声。EventSource 是浏览器为 SSE 专门设计的 API，原生增量解析 + 自动重连。
 */
expect class SseClient() {
    val events: SharedFlow<SseEvent>
    val connectionState: StateFlow<SseConnectionState>

    fun start(hostName: String, roomName: String, userName: String, scope: CoroutineScope)
    fun stop()
    fun release()
}
