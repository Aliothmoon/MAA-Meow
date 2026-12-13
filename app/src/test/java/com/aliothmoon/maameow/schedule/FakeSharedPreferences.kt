package com.aliothmoon.maameow.schedule

import android.content.SharedPreferences

/** 内存版 SharedPreferences，apply 与 commit 都同步落到 [data] */
internal class FakeSharedPreferences : SharedPreferences {
    val data = mutableMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = data.toMutableMap()
    override fun getString(key: String, defValue: String?) = data[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?) =
        data[key] as? MutableSet<String> ?: defValues

    override fun getInt(key: String, defValue: Int) = data[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long) = data[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float) = data[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = data[key] as? Boolean ?: defValue
    override fun contains(key: String) = key in data
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val ops = mutableListOf<(MutableMap<String, Any?>) -> Unit>()
        override fun putString(key: String, value: String?) = apply { ops += { it[key] = value } }
        override fun putStringSet(key: String, values: MutableSet<String>?) = apply { ops += { it[key] = values } }
        override fun putInt(key: String, value: Int) = apply { ops += { it[key] = value } }
        override fun putLong(key: String, value: Long) = apply { ops += { it[key] = value } }
        override fun putFloat(key: String, value: Float) = apply { ops += { it[key] = value } }
        override fun putBoolean(key: String, value: Boolean) = apply { ops += { it[key] = value } }
        override fun remove(key: String) = apply { ops += { it.remove(key) } }
        override fun clear() = apply { ops += { it.clear() } }
        override fun commit(): Boolean {
            ops.forEach { it(data) }
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
