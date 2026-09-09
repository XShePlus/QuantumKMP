@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum.voice

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@JsFun("() => { try { return !!(window.MediaRecorder && navigator.mediaDevices); } catch(e) { return false; } }")
private external fun mediaRecorderSupported(): Boolean

@JsFun("""
(onData, onStop) => navigator.mediaDevices.getUserMedia({audio: true}).then(stream => {
  try {
    const chunks = [];
    const mr = new MediaRecorder(stream);
    mr.ondataavailable = e => { if (e.data.size > 0) chunks.push(e.data); };
    mr.onstop = () => {
      stream.getTracks().forEach(t => t.stop());
      const blob = new Blob(chunks, {type: mr.mimeType || 'audio/webm'});
      const reader = new FileReader();
      reader.onloadend = () => {
        onData(new Uint8Array(reader.result), mr.mimeType || 'audio/webm');
        onStop();
      };
      reader.onerror = () => {
        onData(new Uint8Array(), mr.mimeType || 'audio/webm');
        onStop();
      };
      reader.readAsArrayBuffer(blob);
    };
    mr.start();
    return mr;
  } catch (error) {
    stream.getTracks().forEach(t => t.stop());
    throw error;
  }
})
""")
private external fun startMediaRecorder(
    onData: (JsAny, String) -> Unit,
    onStop: () -> Unit
): JsAny

@JsFun("(mr) => { try { if (mr.state === 'inactive') return false; mr.stop(); return true; } catch(e) { return false; } }")
private external fun stopMediaRecorder(mr: JsAny): Boolean

@JsFun("(u8) => u8.length")
private external fun uint8ArrayLength(u8: JsAny): Int

@JsFun("(u8, i) => u8[i]")
private external fun uint8ArrayItem(u8: JsAny, index: Int): Int

@JsFun("(p, onResolve, onReject) => p.then(onResolve, onReject)")
private external fun promiseThen(
    promise: JsAny,
    onResolve: (JsAny?) -> Unit,
    onReject: (JsAny?) -> Unit
)

@JsFun("(error) => String(error && error.message || error || 'microphone unavailable')")
private external fun jsErrorMessage(error: JsAny?): String

@JsFun("() => Date.now()")
private external fun jsNow(): Double

class WasmJsVoiceRecorder : VoiceRecorder {
    private var mediaRecorder: JsAny? = null
    private var startMs = 0.0
    private var pendingContinuation: ((VoiceRecorderResult?) -> Unit)? = null
    private var pendingBytes: ByteArray? = null
    private var pendingMime: String? = null
    private var dataReady = false
    private var stopCalled = false

    override suspend fun startRecording() {
        if (!mediaRecorderSupported()) {
            throw IllegalStateException("This browser does not support audio recording")
        }

        resetResultState()
        val promise = startMediaRecorder(
            onData = { jsArray, mime ->
                val length = uint8ArrayLength(jsArray)
                pendingBytes = ByteArray(length) { index -> uint8ArrayItem(jsArray, index).toByte() }
                pendingMime = mime
                dataReady = true
                tryResumeStop()
            },
            onStop = {
                stopCalled = true
                tryResumeStop()
            }
        )

        suspendCancellableCoroutine { continuation ->
            promiseThen(
                promise,
                onResolve = { recorder ->
                    if (recorder == null) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(IllegalStateException("Microphone initialization failed"))
                        }
                    } else if (continuation.isActive) {
                        mediaRecorder = recorder
                        startMs = jsNow()
                        continuation.resume(Unit)
                    } else {
                        stopMediaRecorder(recorder)
                    }
                },
                onReject = { error ->
                    if (continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException(jsErrorMessage(error)))
                    }
                }
            )
            continuation.invokeOnCancellation {
                mediaRecorder?.let { stopMediaRecorder(it) }
                mediaRecorder = null
            }
        }
    }

    override suspend fun stopRecording(): VoiceRecorderResult? {
        val recorder = mediaRecorder ?: return null
        return suspendCancellableCoroutine { continuation ->
            pendingContinuation = { result ->
                if (continuation.isActive) continuation.resume(result)
            }
            continuation.invokeOnCancellation { pendingContinuation = null }

            if (dataReady && stopCalled) {
                mediaRecorder = null
                tryResumeStop()
            } else if (!stopMediaRecorder(recorder)) {
                mediaRecorder = null
                finishStop(null)
            } else {
                mediaRecorder = null
            }
        }
    }

    override fun release() {
        mediaRecorder?.let { stopMediaRecorder(it) }
        mediaRecorder = null
        finishStop(null)
    }

    private fun tryResumeStop() {
        if (!dataReady || !stopCalled) return
        val bytes = pendingBytes ?: return finishStop(null)
        if (bytes.isEmpty()) return finishStop(null)
        val mime = pendingMime ?: "audio/webm"
        val extension = when {
            mime.contains("ogg") -> ".ogg"
            mime.contains("mp4") -> ".m4a"
            else -> ".webm"
        }
        finishStop(
            VoiceRecorderResult(
                bytes = bytes,
                fileName = "voice$extension",
                durationMs = (jsNow() - startMs).toInt().coerceAtLeast(0)
            )
        )
    }

    private fun finishStop(result: VoiceRecorderResult?) {
        val callback = pendingContinuation
        pendingContinuation = null
        resetResultState()
        callback?.invoke(result)
    }

    private fun resetResultState() {
        pendingBytes = null
        pendingMime = null
        dataReady = false
        stopCalled = false
    }
}

actual fun createVoiceRecorder(): VoiceRecorder = WasmJsVoiceRecorder()

actual fun requestAudioPermission(onResult: (Boolean) -> Unit) = onResult(true)
