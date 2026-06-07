@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum

@JsFun("() => navigator.userAgent")
private external fun navigatorUserAgent(): String

@JsFun("(ua, target) => ua.toLowerCase().includes(target)")
private external fun userAgentContains(userAgent: String, target: String): Boolean

class WasmPlatform : Platform {
    private val userAgent: String = navigatorUserAgent()
    private val browserList = listOf("Chrome", "Firefox", "Safari", "Edge")

    override val name: String = browserList.firstOrNull { browser ->
        userAgentContains(userAgent, browser.lowercase())
    } ?: "Unknown"
}

actual fun getPlatform(): Platform = WasmPlatform()
