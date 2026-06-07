@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.xshe.quantum.settings

@JsFun("(key) => { const v = localStorage.getItem(key); return v === null ? '' : v; }")
private external fun storageGet(key: String): String

@JsFun("(key) => localStorage.getItem(key) !== null")
private external fun storageHasKey(key: String): Boolean

@JsFun("(key, value) => localStorage.setItem(key, value)")
private external fun storageSet(key: String, value: String)

@JsFun("(key) => localStorage.removeItem(key)")
private external fun storageRemove(key: String)

class WasmJsSettings(private val name: String) : Settings {
    private fun prefixedKey(key: String): String = "quantum_${name}_$key"

    override fun getString(key: String, defaultValue: String): String {
        val pk = prefixedKey(key)
        return if (storageHasKey(pk)) storageGet(pk) else defaultValue
    }

    override fun putString(key: String, value: String) {
        storageSet(prefixedKey(key), value)
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
        val pk = prefixedKey(key)
        return if (storageHasKey(pk)) storageGet(pk).toBooleanStrictOrNull() ?: defaultValue else defaultValue
    }

    override fun putBoolean(key: String, value: Boolean) {
        storageSet(prefixedKey(key), value.toString())
    }

    override fun remove(key: String) {
        storageRemove(prefixedKey(key))
    }
}

actual fun createSettings(name: String): Settings = WasmJsSettings(name)
