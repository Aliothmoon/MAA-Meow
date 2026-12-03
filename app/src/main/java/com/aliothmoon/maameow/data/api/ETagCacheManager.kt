package com.aliothmoon.maameow.data.api

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import okhttp3.Headers

class ETagCacheManager(
    private val context: Context
) {
    companion object {
        private const val PREFS_NAME = "ETagCache"
        private const val SCHEMA_KEY = "schema"
        private const val SCHEMA = 1
        private val ETAG_KEY_MAKER: (String) -> String = {
            "ETag_$it"
        }
        private val LAST_MODIFIED_KEY_MAKER: (String) -> String = {
            "LastModified_$it"
        }

        const val IF_NONE_MATCH = "If-None-Match"
        const val IF_MODIFIED_SINCE = "If-Modified-Since"
        const val ETAG = "ETag"
        const val LAST_MODIFIED = "Last-Modified"
    }

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also {
            // 0.29.0 删了 beta.1 的内部热更正文但留下 ETag，304 会命中外置旧文件
            if (it.getInt(SCHEMA_KEY, 0) < SCHEMA) it.edit { clear(); putInt(SCHEMA_KEY, SCHEMA) }
        }
    }


    /** [key] 必须与调用方存放正文的键一致，否则 304 可能命中别的正文 */
    fun getConditionalHeader(key: String): Map<String, String> {
        return buildMap {
            prefs.getString(ETAG_KEY_MAKER(key), null)?.let {
                put(IF_NONE_MATCH, it)
            }
            prefs.getString(LAST_MODIFIED_KEY_MAKER(key), null)?.let {
                put(IF_MODIFIED_SINCE, it)
            }
        }
    }

    /**
     * 同时保存 ETag 和 Last-Modified
     */
    fun updateConditionalHeaders(key: String, headers: Headers) {
        prefs.edit {
            headers[ETAG]?.let {
                putString(ETAG_KEY_MAKER(key), it)
            }
            headers[LAST_MODIFIED]?.let {
                putString(LAST_MODIFIED_KEY_MAKER(key), it)
            }
        }
    }


    /**
     * 清除所有缓存
     */
    fun invalidate() {
        prefs.edit { clear(); putInt(SCHEMA_KEY, SCHEMA) }
    }

    /**
     * 清除单个键的条件请求头，下次请求会强制拿完整响应
     */
    fun invalidateKey(key: String) {
        prefs.edit {
            remove(ETAG_KEY_MAKER(key))
            remove(LAST_MODIFIED_KEY_MAKER(key))
        }
    }
}
