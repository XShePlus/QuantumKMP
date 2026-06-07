package com.xshe.quantum.settings

import java.util.prefs.Preferences

class JvmSettings(name: String) : Settings {
    private val prefs = Preferences.userRoot().node("com/xshe/quantum/$name")

    override fun getString(key: String, defaultValue: String): String =
        prefs.get(key, defaultValue)

    override fun putString(key: String, value: String) {
        prefs.put(key, value)
        prefs.flush()
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.putBoolean(key, value)
        prefs.flush()
    }

    override fun remove(key: String) {
        prefs.remove(key)
        prefs.flush()
    }
}

actual fun createSettings(name: String): Settings = JvmSettings(name)
