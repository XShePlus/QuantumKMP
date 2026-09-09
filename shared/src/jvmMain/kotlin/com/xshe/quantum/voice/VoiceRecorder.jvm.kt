package com.xshe.quantum.voice

import javax.sound.sampled.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

class JvmVoiceRecorder : VoiceRecorder {
    private var targetLine: TargetDataLine? = null
    private var thread: Thread? = null
    private var buffer = ByteArrayOutputStream()
    private var fmt: AudioFormat? = null
    private var startMs = 0L

    override suspend fun startRecording() {
        val format = AudioFormat(16000f, 16, 1, true, false)
        fmt = format
        val info = DataLine.Info(TargetDataLine::class.java, format)
        if (!AudioSystem.isLineSupported(info)) return
        val line = AudioSystem.getLine(info) as TargetDataLine
        line.open(format)
        line.start()
        targetLine = line
        buffer = ByteArrayOutputStream()
        startMs = System.currentTimeMillis()
        thread = Thread {
            val data = ByteArray(4096)
            while (line.isOpen) {
                val n = line.read(data, 0, data.size)
                if (n > 0) buffer.write(data, 0, n)
            }
        }.also { it.isDaemon = true; it.start() }
    }

    override suspend fun stopRecording(): VoiceRecorderResult? {
        val line = targetLine ?: return null
        val durationMs = (System.currentTimeMillis() - startMs).toInt()
        line.stop(); line.close()
        thread?.join(1000)
        targetLine = null; thread = null
        val pcmBytes = buffer.toByteArray()
        if (pcmBytes.isEmpty()) return null
        val f = fmt ?: return null
        val wavBytes = pcmToWav(pcmBytes, f)
        return VoiceRecorderResult(wavBytes, "voice.wav", durationMs)
    }

    override fun release() {
        try { targetLine?.close() } catch (_: Exception) {}
        targetLine = null
    }

    private fun pcmToWav(pcm: ByteArray, fmt: AudioFormat): ByteArray {
        val out = ByteArrayOutputStream()
        val dataLen = pcm.size
        fun writeInt(v: Int) { out.write(byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())) }
        fun writeShort(v: Int) { out.write(byteArrayOf(v.toByte(), (v shr 8).toByte())) }
        out.write("RIFF".toByteArray()); writeInt(36 + dataLen); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); writeInt(16); writeShort(1)
        writeShort(fmt.channels); writeInt(fmt.sampleRate.toInt())
        writeInt(fmt.sampleRate.toInt() * fmt.channels * 2); writeShort(fmt.channels * 2); writeShort(16)
        out.write("data".toByteArray()); writeInt(dataLen); out.write(pcm)
        return out.toByteArray()
    }
}

actual fun createVoiceRecorder(): VoiceRecorder = JvmVoiceRecorder()

actual fun requestAudioPermission(onResult: (Boolean) -> Unit) = onResult(true)
