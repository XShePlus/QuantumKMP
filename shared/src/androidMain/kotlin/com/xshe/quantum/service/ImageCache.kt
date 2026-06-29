package com.xshe.quantum.service

import android.graphics.Bitmap
import android.util.LruCache
import java.security.MessageDigest

internal fun String.md5(): String {
    val md = MessageDigest.getInstance("MD5")
    val digest = md.digest(toByteArray())
    return digest.joinToString("") { "%02x".format(it) }
}

internal object ImageCache {
    private val maxMemory = (Runtime.getRuntime().maxMemory() / 1024).toInt()
    private val cacheSize = maxMemory / 8

    private val lruCache = object : LruCache<String, Bitmap>(cacheSize) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    fun get(url: String): Bitmap? = lruCache.get(url)

    fun put(url: String, bitmap: Bitmap) {
        if (get(url) == null) {
            lruCache.put(url, bitmap)
        }
    }
}
