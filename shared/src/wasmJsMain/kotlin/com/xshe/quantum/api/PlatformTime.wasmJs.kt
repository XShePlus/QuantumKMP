@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum.api

@JsFun("() => Date.now()")
private external fun dateNow(): JsNumber

actual fun currentTimeMillis(): Long = dateNow().toDouble().toLong()
