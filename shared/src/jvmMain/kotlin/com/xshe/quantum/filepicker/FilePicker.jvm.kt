package com.xshe.quantum.filepicker

import java.io.File
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

actual fun createFilePicker(): FilePicker = JvmFilePicker

object JvmFilePicker : FilePicker {
    override suspend fun pickFiles(): List<PickedFile> {
        val chooser = JFileChooser().apply {
            fileFilter = FileNameExtensionFilter("Audio Files", "mp3", "flac", "aac", "wav")
            isMultiSelectionEnabled = true
        }

        return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            chooser.selectedFiles.mapNotNull { file ->
                try {
                    PickedFile(file.name, file.readBytes())
                } catch (_: Exception) {
                    null
                }
            }
        } else {
            emptyList()
        }
    }
}
