package com.xshe.quantum.filepicker

import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidFilePickerTest {

    @AfterTest
    fun clearLauncher() {
        AndroidFilePicker.setLauncher(null)
    }

    @Test
    fun pickFilesLaunchesSystemPickerAndCompletesOnCancel() = runBlocking {
        var launched = false
        AndroidFilePicker.setLauncher {
            launched = true
            AndroidFilePicker.onFilesPicked(emptyList())
        }

        val files = AndroidFilePicker.pickFiles()

        assertTrue(launched)
        assertTrue(files.isEmpty())
    }

    @Test
    fun pickFilesFailsClearlyWhenActivityLauncherIsMissing() {
        runBlocking {
            AndroidFilePicker.setLauncher(null)

            assertFailsWith<IllegalStateException> {
                AndroidFilePicker.pickFiles()
            }
        }
    }
}
