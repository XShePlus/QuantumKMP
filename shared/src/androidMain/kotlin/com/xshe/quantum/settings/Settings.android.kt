package com.xshe.quantum.settings

import android.content.Context
import android.content.SharedPreferences
import com.xshe.quantum.ApplicationContextHolder

class AndroidSettings(private val prefs: SharedPreferences) : Settings {
    override fun getString(key: String, defaultValue: String): String =
        prefs.getString(key, defaultValue) ?: defaultValue

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

actual fun createSettings(name: String): Settings {
    val context = ApplicationContextHolder.context
    val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    return AndroidSettings(prefs)
}
