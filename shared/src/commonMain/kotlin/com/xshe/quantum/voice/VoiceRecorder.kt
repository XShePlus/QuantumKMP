package com.xshe.quantum.voice

data class VoiceRecorderResult(
    val bytes: ByteArray,
    val fileName: String,
    val durationMs: Int
)

interface VoiceRecorder {
    fun startRecording()
    suspend fun stopRecording(): VoiceRecorderResult?
    fun release()
}

expect fun createVoiceRecorder(): VoiceRecorder
