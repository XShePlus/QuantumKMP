@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum.voice

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

@JsFun("() => { try { return !!(window.MediaRecorder && navigator.mediaDevices); } catch(e) { return false; } }")
private external fun mediaRecorderSupported(): Boolean

@JsFun("""
(onData, onStop) => {
  return navigator.mediaDevices.getUserMedia({audio: true}).then(stream => {
    const chunks = [];
    const mr = new MediaRecorder(stream);
    mr.ondataavailable = e => { if (e.data.size > 0) chunks.push(e.data); };
    mr.onstop = () => {
      stream.getTracks().forEach(t => t.stop());
      const blob = new Blob(chunks, {type: mr.mimeType || 'audio/webm'});
      const reader = new FileReader();
      reader.onloadend = () => {
        const arr = new Uint8Array(reader.result);
        onData(arr, mr.mimeType || 'audio/webm');
        onStop();
      };
      reader.readAsArrayBuffer(blob);
    };
    mr.start();
    return mr;
  });
}
""")
private external fun startMediaRecorder(
    onData: (JsAny, String) -> Unit,
    onStop: () -> Unit
): JsAny  // Promise<MediaRecorder>

@JsFun("(mr) => { try { mr.stop(); } catch(e) {} }")
private external fun stopMediaRecorder(mr: JsAny)

@JsFun("(jsArr) => { const a = []; for (let i = 0; i < jsArr.length; i++) a.push(jsArr[i]); return a; }")
private external fun jsUint8ArrayToKotlin(jsArr: JsAny): JsArray<JsNumber>

@JsFun("() => Date.now()")
private external fun jsNow(): Double

@JsFun("(p, cb) => p.then(v => cb(v)).catch(() => cb(null))")
private external fun promiseThen(promise: JsAny, cb: (JsAny?) -> Unit)

class WasmJsVoiceRecorder : VoiceRecorder {
    private var mediaRecorder: JsAny? = null
    private var startMs: Double = 0.0

    // Shared state between JS callbacks and Kotlin coroutine
    private var pendingContinuation: ((VoiceRecorderResult?) -> Unit)? = null
    private var pendingBytes: ByteArray? = null
    private var pendingMime: String? = null
    private var dataReady = false
    private var stopCalled = false

    override fun startRecording() {
        startMs = jsNow()
        val onData: (JsAny, String) -> Unit = { jsArr, mime ->
            val jsKt = jsUint8ArrayToKotlin(jsArr)
            val bytes = ByteArray(jsKt.length) { i -> jsKt[i]!!.toInt().toByte() }
            pendingBytes = bytes
            pendingMime = mime
            dataReady = true
            tryResume()
        }
        val onStop: () -> Unit = {
            stopCalled = true
            tryResume()
        }
        val promise = startMediaRecorder(onData, onStop)
        promiseThen(promise) { mr -> mediaRecorder = mr }
    }

    private fun tryResume() {
        if (dataReady && stopCalled) {
            val bytes = pendingBytes ?: run { pendingContinuation?.invoke(null); return }
            val mime = pendingMime ?: "audio/webm"
            val ext = if (mime.contains("webm")) ".webm" else ".ogg"
            val durationMs = (jsNow() - startMs).toInt()
            val result = VoiceRecorderResult(bytes, "voice$ext", durationMs)
            pendingContinuation?.invoke(result)
            pendingContinuation = null
        }
    }

    override suspend fun stopRecording(): VoiceRecorderResult? {
        val mr = mediaRecorder ?: return null
        dataReady = false
        stopCalled = false
        pendingBytes = null
        return suspendCancellableCoroutine { cont ->
            pendingContinuation = { result -> cont.resume(result) }
            stopMediaRecorder(mr)
            mediaRecorder = null
        }
    }

    override fun release() {
        mediaRecorder?.let { stopMediaRecorder(it) }
        mediaRecorder = null
    }
}

actual fun createVoiceRecorder(): VoiceRecorder = WasmJsVoiceRecorder()
