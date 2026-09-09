package com.xshe.quantum.filepicker

import android.content.Context
import android.net.Uri
import com.xshe.quantum.ApplicationContextHolder
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

actual fun createFilePicker(): FilePicker = AndroidFilePicker

object AndroidFilePicker : FilePicker {
    private var launcher: (() -> Unit)? = null
    private var pendingPick: CancellableContinuation<List<Uri>>? = null

    /** Activity 注入系统文件选择器的启动函数。 */
    fun setLauncher(launch: (() -> Unit)?) {
        launcher = launch
        if (launch == null) {
            pendingPick?.takeIf { it.isActive }?.resume(emptyList())
            pendingPick = null
        }
    }

    /** ActivityResult 无论选中文件还是取消，都必须调用这里结束挂起。 */
    fun onFilesPicked(uris: List<Uri>) {
        val continuation = pendingPick ?: return
        pendingPick = null
        if (continuation.isActive) continuation.resume(uris)
    }

    private fun readUri(context: Context, uri: Uri): PickedFile? {
        return try {
            val name = getFileName(context, uri) ?: "unknown.mp3"
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
            PickedFile(name, bytes)
        } catch (_: Exception) {
            null
        }
    }

    private fun getFileName(context: Context, uri: Uri): String? {
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        return cursor?.use {
            val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && it.moveToFirst()) it.getString(nameIndex) else null
        }
    }

    override suspend fun pickFiles(): List<PickedFile> {
        val uris = suspendCancellableCoroutine { continuation ->
            val launch = launcher
            if (launch == null) {
                continuation.resumeWithException(
                    IllegalStateException("Android file picker launcher is not registered")
                )
                return@suspendCancellableCoroutine
            }

            pendingPick?.takeIf { it.isActive }?.resumeWithException(
                IllegalStateException("Another file picker request replaced this request")
            )
            pendingPick = continuation
            continuation.invokeOnCancellation {
                if (pendingPick === continuation) pendingPick = null
            }

            try {
                launch()
            } catch (error: Throwable) {
                if (pendingPick === continuation) pendingPick = null
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }

        if (uris.isEmpty()) return emptyList()
        val context = ApplicationContextHolder.context
        return withContext(Dispatchers.IO) {
            uris.mapNotNull { uri -> readUri(context, uri) }
        }
    }
}
