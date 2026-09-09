package com.xshe.quantum.voice

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import com.xshe.quantum.ApplicationContextHolder
import java.io.File

class AndroidVoiceRecorder : VoiceRecorder {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startTime: Long = 0L

    override suspend fun startRecording() {
        val ctx = ApplicationContextHolder.context
        // 在进入 native setAudioSource 之前先做权限检查，失败时抛出可捕获的
        // SecurityException，而不是让 native 层抛出不可恢复的 RuntimeException。
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw AudioPermissionException()
        }
        val file = File(ctx.cacheDir, "voice_${System.currentTimeMillis()}.m4a")
        outputFile = file
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()
        // Assign immediately so ViewModel's failure cleanup can release a partially
        // configured recorder when prepare() or start() throws.
        recorder = mr
        mr.setAudioSource(MediaRecorder.AudioSource.MIC)
        mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        mr.setAudioSamplingRate(44100)
        mr.setAudioEncodingBitRate(64000)
        mr.setOutputFile(file.absolutePath)
        mr.prepare()
        mr.start()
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
            val bytes = file.readBytes()
            file.delete()  // 用完即删，防止 cacheDir 无限累积
            VoiceRecorderResult(bytes, file.name, durationMs)
        } catch (e: Exception) {
            // stop() 异常时仍须 release，且删掉不完整文件
            try { mr.release() } catch (_: Exception) {}
            recorder = null
            file.delete()
            null
        }
    }

    override fun release() {
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        outputFile?.delete()
        outputFile = null
    }
}

actual fun createVoiceRecorder(): VoiceRecorder = AndroidVoiceRecorder()
