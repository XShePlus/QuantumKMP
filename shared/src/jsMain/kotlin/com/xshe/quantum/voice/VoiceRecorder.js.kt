package com.xshe.quantum.voice

// Kotlin/JS目标实现（实际web产品用wasmJs，此处提供存根以满足编译）
class JsVoiceRecorder : VoiceRecorder {
    override fun startRecording() {}
    override suspend fun stopRecording(): VoiceRecorderResult? = null
    override fun release() {}
}

actual fun createVoiceRecorder(): VoiceRecorder = JsVoiceRecorder()
