package com.xshe.quantum.voice

data class VoiceRecorderResult(
    val bytes: ByteArray,
    val fileName: String,
    val durationMs: Int
)

interface VoiceRecorder {
    /** Starts recording after the platform has finished acquiring the microphone. */
    suspend fun startRecording()
    suspend fun stopRecording(): VoiceRecorderResult?
    fun release()
}

/** [startRecording] 在麦克风权限未授权时抛出此异常（Android 运行时权限场景）。 */
class AudioPermissionException : Exception("RECORD_AUDIO permission not granted")

expect fun createVoiceRecorder(): VoiceRecorder

/** 请求麦克风权限（Android 运行时权限）。非 Android 平台直接回调 true。 */
expect fun requestAudioPermission(onResult: (Boolean) -> Unit)
