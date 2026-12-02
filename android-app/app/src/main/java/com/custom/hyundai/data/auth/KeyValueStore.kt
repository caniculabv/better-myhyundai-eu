package com.custom.hyundai.data.auth

import android.content.SharedPreferences

/**
 * Minimal synchronous key-value storage abstraction allowing [CredentialStore]
 * and [com.custom.hyundai.domain.RateLimitGuard] to use EncryptedSharedPreferences
 * on Android and an in-memory map in JVM unit tests.
 */
interface KeyValueStore {
    fun getString(key: String, defaultValue: String? = null): String?
    fun getInt(key: String, defaultValue: Int = 0): Int
    fun getLong(key: String, defaultValue: Long = 0L): Long
    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean

    fun putString(key: String, value: String?)
    fun putInt(key: String, value: Int)
    fun putLong(key: String, value: Long)
    fun putBoolean(key: String, value: Boolean)

    fun editAtomic(block: AtomicEditor.() -> Unit)
    fun clear()

    interface AtomicEditor {
        fun putString(key: String, value: String?): AtomicEditor
        fun putInt(key: String, value: Int): AtomicEditor
        fun putLong(key: String, value: Long): AtomicEditor
        fun putBoolean(key: String, value: Boolean): AtomicEditor
        fun remove(key: String): AtomicEditor
    }
}

class SharedPreferencesKeyValueStore(
    private val prefs: SharedPreferences,
) : KeyValueStore {

    override fun getString(key: String, defaultValue: String?): String? =
        prefs.getString(key, defaultValue)

    override fun getInt(key: String, defaultValue: Int): Int =
        prefs.getInt(key, defaultValue)

    override fun getLong(key: String, defaultValue: Long): Long =
        prefs.getLong(key, defaultValue)

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putString(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.commit()
    }

    override fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).commit()
    }

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).commit()
    }

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).commit()
    }

    override fun editAtomic(block: KeyValueStore.AtomicEditor.() -> Unit) {
        val editor = prefs.edit()
        val wrapper = object : KeyValueStore.AtomicEditor {
            override fun putString(key: String, value: String?) = apply {
                if (value == null) editor.remove(key) else editor.putString(key, value)
            }

            override fun putInt(key: String, value: Int) = apply {
                editor.putInt(key, value)
            }

            override fun putLong(key: String, value: Long) = apply {
                editor.putLong(key, value)
            }

            override fun putBoolean(key: String, value: Boolean) = apply {
                editor.putBoolean(key, value)
            }

            override fun remove(key: String) = apply {
                editor.remove(key)
            }
        }
        wrapper.block()
        editor.commit()
    }

    override fun clear() {
        prefs.edit().clear().commit()
    }
}
