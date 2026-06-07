package com.xshe.quantum.filepicker

import android.content.Context
import android.net.Uri
import com.xshe.quantum.ApplicationContextHolder

actual fun createFilePicker(): FilePicker = AndroidFilePicker

object AndroidFilePicker : FilePicker {
    private var callback: ((List<PickedFile>) -> Unit)? = null

    fun setCallback(cb: (List<PickedFile>) -> Unit) {
        callback = cb
    }

    fun onFilesPicked(uris: List<Uri>) {
        val context = ApplicationContextHolder.context ?: return
        val files = uris.mapNotNull { uri ->
            readUri(context, uri)
        }
        callback?.invoke(files)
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
            it.moveToFirst()
            it.getString(nameIndex)
        }
    }

    override suspend fun pickFiles(): List<PickedFile> {
        // This is called from the UI - the actual picking is handled by the Activity
        return emptyList()
    }
}
