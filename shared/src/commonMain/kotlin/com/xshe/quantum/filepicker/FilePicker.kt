package com.xshe.quantum.filepicker

data class PickedFile(
    val name: String,
    val bytes: ByteArray
)

interface FilePicker {
    suspend fun pickFiles(): List<PickedFile>
}

expect fun createFilePicker(): FilePicker
