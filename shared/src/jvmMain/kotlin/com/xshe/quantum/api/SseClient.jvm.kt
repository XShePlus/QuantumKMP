package com.xshe.quantum.api

// JVM 用 Ktor(cio) 引擎，手写流式读取对无限响应体可靠，直接复用 KtorSseClient。
actual typealias SseClient = KtorSseClient
