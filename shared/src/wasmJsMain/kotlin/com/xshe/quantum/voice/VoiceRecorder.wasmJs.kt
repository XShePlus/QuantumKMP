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
    // stopRecording() 在 promise resolve 前被调用时设此标志，promise 回调里立即 stop
    private var stopRequestedBeforeReady = false

    private var pendingContinuation: ((VoiceRecorderResult?) -> Unit)? = null
    private var pendingBytes: ByteArray? = null
    private var pendingMime: String? = null
    private var dataReady = false
    private var stopCalled = false

    override fun startRecording() {
        // 每次新录音前重置全部状态
        stopRequestedBeforeReady = false
        pendingContinuation = null
        pendingBytes = null
        pendingMime = null
        dataReady = false
        stopCalled = false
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
        promiseThen(promise) { mr ->
            if (mr != null) {
                if (stopRequestedBeforeReady) {
                    // stopRecording() 比 promise 先到：立即停止以释放麦克风
                    stopMediaRecorder(mr)
                } else {
                    mediaRecorder = mr
                }
            }
        }
    }

    private fun tryResume() {
        if (dataReady && stopCalled) {
            val bytes = pendingBytes ?: run {
                val cb = pendingContinuation
                pendingContinuation = null
                cb?.invoke(null)
                return
            }
            val mime = pendingMime ?: "audio/webm"
            val ext = if (mime.contains("webm")) ".webm" else ".ogg"
            val durationMs = (jsNow() - startMs).toInt()
            val result = VoiceRecorderResult(bytes, "voice$ext", durationMs)
            val cb = pendingContinuation
            pendingContinuation = null
            cb?.invoke(result)
        }
    }

    override suspend fun stopRecording(): VoiceRecorderResult? {
        val mr = mediaRecorder ?: run { stopRequestedBeforeReady = true; return null }
        return suspendCancellableCoroutine { cont ->
            pendingContinuation = { result -> if (cont.isActive) cont.resume(result) }
            cont.invokeOnCancellation { pendingContinuation = null }
            if (dataReady && stopCalled) {
                // 录音机已被外部中断（OS 抢占麦克风等），回调早于 stopRecording() 触发——
                // 直接用已有数据恢复，不再重置 flags，不再 stop（MediaRecorder 已停）
                mediaRecorder = null
                tryResume()
            } else {
                dataReady = false; stopCalled = false; pendingBytes = null; pendingMime = null
                stopMediaRecorder(mr)
                mediaRecorder = null
            }
        }
    }

    override fun release() {
        mediaRecorder?.let { stopMediaRecorder(it) }
        mediaRecorder = null
        // 唤醒可能挂起的 stopRecording() 协程，防止永久泄漏
        val cb = pendingContinuation
        pendingContinuation = null
        cb?.invoke(null)
    }
}

actual fun createVoiceRecorder(): VoiceRecorder = WasmJsVoiceRecorder()
