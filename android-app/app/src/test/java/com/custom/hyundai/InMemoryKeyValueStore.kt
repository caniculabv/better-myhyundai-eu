package com.custom.hyundai

import com.custom.hyundai.data.auth.KeyValueStore
import java.util.concurrent.ConcurrentHashMap

class InMemoryKeyValueStore : KeyValueStore {
    private val map = ConcurrentHashMap<String, Any>()

    override fun getString(key: String, defaultValue: String?): String? =
        map[key] as? String ?: defaultValue

    override fun getInt(key: String, defaultValue: Int): Int =
        (map[key] as? Number)?.toInt() ?: defaultValue

    override fun getLong(key: String, defaultValue: Long): Long =
        (map[key] as? Number)?.toLong() ?: defaultValue

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        map[key] as? Boolean ?: defaultValue

    override fun putString(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }

    override fun putInt(key: String, value: Int) {
        map[key] = value
    }

    override fun putLong(key: String, value: Long) {
        map[key] = value
    }

    override fun putBoolean(key: String, value: Boolean) {
        map[key] = value
    }

    @Synchronized
    override fun editAtomic(block: KeyValueStore.AtomicEditor.() -> Unit) {
        val pending = mutableMapOf<String, Any?>()
        val editor = object : KeyValueStore.AtomicEditor {
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
        }
        editor.block()
        pending.forEach { (k, v) ->
            if (v == null) map.remove(k) else map[k] = v
        }
    }

    override fun clear() {
        map.clear()
    }
}
