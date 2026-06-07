package com.xshe.quantum

import android.annotation.SuppressLint
import android.content.Context

@SuppressLint("StaticFieldLeak")
object ApplicationContextHolder {
    lateinit var context: Context

    fun init(context: Context) {
        this.context = context.applicationContext
    }
}
