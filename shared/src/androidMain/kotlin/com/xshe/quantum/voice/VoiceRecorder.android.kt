package com.xshe.quantum.voice

import android.media.MediaRecorder
import android.os.Build
import com.xshe.quantum.ApplicationContextHolder
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

class AndroidVoiceRecorder : VoiceRecorder {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startTime: Long = 0L

    override fun startRecording() {
        val ctx = ApplicationContextHolder.context
        val file = File(ctx.cacheDir, "voice_${System.currentTimeMillis()}.m4a")
        outputFile = file
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()
        mr.setAudioSource(MediaRecorder.AudioSource.MIC)
        mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        mr.setAudioSamplingRate(44100)
        mr.setAudioEncodingBitRate(64000)
        mr.setOutputFile(file.absolutePath)
        mr.prepare()
        mr.start()
        recorder = mr
        startTime = System.currentTimeMillis()
    }

    override suspend fun stopRecording(): VoiceRecorderResult? {
        val mr = recorder ?: return null
        val file = outputFile ?: return null
        val durationMs = (System.currentTimeMillis() - startTime).toInt()
        return try {
            mr.stop()
            mr.release()
            recorder = null
            VoiceRecorderResult(file.readBytes(), file.name, durationMs)
        } catch (e: Exception) {
            null
        }
    }

    override fun release() {
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
    }
}

actual fun createVoiceRecorder(): VoiceRecorder = AndroidVoiceRecorder()
