package com.xshe.quantum.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import com.xshe.quantum.api.QuantumHttpClient
import io.ktor.client.call.*
import io.ktor.client.request.*

data class CoverImageState(
    val bitmap: ImageBitmap? = null,
    val isLoading: Boolean = false
)

object CoverImageLoader {
    private val cache = mutableMapOf<String, ImageBitmap>()

    @Composable
    fun rememberCoverImage(url: String): CoverImageState {
        var bitmap by remember(url) { mutableStateOf(cache[url]) }
        var isLoading by remember(url) { mutableStateOf(false) }

        LaunchedEffect(url) {
            if (url in cache) {
                bitmap = cache[url]
                isLoading = false
                return@LaunchedEffect
            }

            isLoading = true
            try {
                val bytes = QuantumHttpClient.client.get(url).body<ByteArray>()
                val image = decodeImage(bytes)
                if (image != null) {
                    cache[url] = image
                    bitmap = image
                }
            } catch (_: Exception) {
            } finally {
                isLoading = false
            }
        }

        return CoverImageState(bitmap, isLoading)
    }
}

expect fun decodeImage(bytes: ByteArray): ImageBitmap?
