package com.xshe.quantum.settings

import web.storage.localStorage

class JsSettings(private val name: String) : Settings {
    private fun prefixedKey(key: String): String = "quantum_${name}_$key"

    override fun getString(key: String, defaultValue: String): String =
        localStorage.getItem(prefixedKey(key)) ?: defaultValue

    override fun putString(key: String, value: String) {
        localStorage.setItem(prefixedKey(key), value)
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
        val stored = localStorage.getItem(prefixedKey(key))
        return stored?.toBooleanStrictOrNull() ?: defaultValue
    }

    override fun putBoolean(key: String, value: Boolean) {
        localStorage.setItem(prefixedKey(key), value.toString())
    }

    override fun remove(key: String) {
        localStorage.removeItem(prefixedKey(key))
    }
}

actual fun createSettings(name: String): Settings = JsSettings(name)
