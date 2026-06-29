package com.xshe.quantum

import android.annotation.SuppressLint
import android.content.Context
import com.xshe.quantum.service.MusicService

@SuppressLint("StaticFieldLeak")
object ApplicationContextHolder {
    lateinit var context: Context

    @Volatile
    var musicService: MusicService? = null

    fun init(context: Context) {
        this.context = context.applicationContext
    }
}
