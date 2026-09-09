@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum.filepicker

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.toJsBoolean
import kotlin.js.toJsString

@JsFun("() => document.createElement('input')")
private external fun createFileInput(): JsAny

@JsFun("(el, prop, value) => { el[prop] = value; }")
private external fun setElementProperty(el: JsAny, prop: String, value: JsAny)

@JsFun("(el) => el.click()")
private external fun clickElement(el: JsAny)

@JsFun("(el, name, handler) => el.addEventListener(name, handler)")
private external fun addElementListener(el: JsAny, name: String, handler: (JsAny?) -> Unit)

@JsFun("(ev) => ev.target.files")
private external fun eventTargetFiles(ev: JsAny): JsAny?

@JsFun("(files) => files.length")
private external fun fileListLength(files: JsAny): Int

@JsFun("(files, i) => files.item ? files.item(i) : files[i]")
private external fun fileListItem(files: JsAny, i: Int): JsAny

@JsFun("(file) => file.name")
private external fun fileName(file: JsAny): String

@JsFun("(blob) => blob.arrayBuffer()")
private external fun blobArrayBuffer(blob: JsAny): JsAny

@JsFun("(promise, onResolve, onReject) => promise.then(onResolve, onReject)")
private external fun promiseThen(promise: JsAny, onResolve: (JsAny?) -> Unit, onReject: (JsAny?) -> Unit)

@JsFun("(buf) => new Uint8Array(buf)")
private external fun arrayBufferToUint8Array(buf: JsAny): JsAny

@JsFun("(u8) => u8.length")
private external fun uint8ArrayLength(u8: JsAny): Int

@JsFun("(u8, i) => u8[i]")
private external fun uint8ArrayItem(u8: JsAny, i: Int): Int

actual fun createFilePicker(): FilePicker = WasmJsFilePicker

object WasmJsFilePicker : FilePicker {
    override suspend fun pickFiles(): List<PickedFile> = suspendCancellableCoroutine { cont ->
        val input = createFileInput()
        var completed = false

        fun complete(files: List<PickedFile>) {
            if (completed || !cont.isActive) return
            completed = true
            cont.resume(files)
        }

        fun fail(error: Throwable) {
            if (completed || !cont.isActive) return
            completed = true
            cont.resumeWithException(error)
        }

        setElementProperty(input, "type", "file".toJsString())
        setElementProperty(input, "multiple", true.toJsBoolean())
        setElementProperty(input, "accept", ".mp3,.flac,.aac,.wav,audio/*".toJsString())

        addElementListener(input, "change") { ev ->
            try {
                val files = ev?.let { eventTargetFiles(it) }
                if (files == null) {
                    complete(emptyList())
                    return@addElementListener
                }

                val length = fileListLength(files)
                if (length == 0) {
                    complete(emptyList())
                    return@addElementListener
                }

                val results = arrayOfNulls<Pair<String, ByteArray>?>(length)
                var remaining = length

                for (i in 0 until length) {
                    val file = fileListItem(files, i)
                    val name = fileName(file)
                    val promise = blobArrayBuffer(file)

                    promiseThen(
                        promise,
                        onResolve = { buf ->
                            val u8 = arrayBufferToUint8Array(buf as JsAny)
                            val len = uint8ArrayLength(u8)
                            val bytes = ByteArray(len)
                            for (j in 0 until len) {
                                bytes[j] = uint8ArrayItem(u8, j).toByte()
                            }
                            results[i] = name to bytes
                            remaining--
                            if (remaining == 0) {
                                complete(results.mapNotNull { it }.map { (n, b) -> PickedFile(n, b) })
                            }
                        },
                        onReject = { _ ->
                            remaining--
                            if (remaining == 0) {
                                complete(results.mapNotNull { it }.map { (n, b) -> PickedFile(n, b) })
                            }
                        }
                    )
                }
            } catch (error: Throwable) {
                fail(error)
            }
        }

        // change 不会在用户取消选择时触发；不处理 cancel 会让 UI 永久停在 isPicking。
        addElementListener(input, "cancel") { complete(emptyList()) }

        try {
            clickElement(input)
        } catch (error: Throwable) {
            fail(error)
        }
    }
}
