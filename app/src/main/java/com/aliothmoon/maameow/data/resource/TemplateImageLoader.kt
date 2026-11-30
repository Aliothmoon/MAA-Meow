package com.aliothmoon.maameow.data.resource

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * 按 id 取 template 子目录下的图：内存 LRU + 缺失记忆，解码在 IO 线程
 *
 * 从 [MaaFileSystem] 按 sync > maa_overlay.pak > maa_base.pak 优先级读取原始字节
 */
abstract class TemplateImageLoader(
    private val fileSystem: MaaFileSystem,
    private val subDir: String,
    cacheSize: Int,
) {
    private val cache = LruCache<String, ImageBitmap>(cacheSize)

    private val missing = ConcurrentHashMap.newKeySet<String>()

    private val _generation = MutableStateFlow(0)

    /** 缺图记忆作废时递增，界面据此重试 */
    val generation: StateFlow<Int> = _generation.asStateFlow()

    fun peek(id: String): ImageBitmap? = cache.get(id)

    fun invalidateMissing() {
        if (missing.isEmpty()) return
        missing.clear()
        _generation.update { it + 1 }
    }

    suspend fun load(id: String): ImageBitmap? {
        if (id.isEmpty()) return null
        cache.get(id)?.let { return it }
        if (id in missing) return null

        return withContext(Dispatchers.IO) {
            // 双重检查：可能在切线程期间已被其他协程填充
            cache.get(id)?.let { return@withContext it }
            if (id in missing) return@withContext null

            val bytes = listOfNotNull(id, fallbackOf(id)).asSequence()
                .mapNotNull { name -> fileSystem.readBytes("$subDir/$name.png", includeSync = true) }
                .firstOrNull()
            val bitmap = try {
                bytes?.let(::decode)
            } catch (e: Exception) {
                Timber.w(e, "加载图片失败: $subDir/$id")
                null
            }
            if (bitmap == null) {
                missing.add(id)
                return@withContext null
            }
            cache.put(id, bitmap)
            bitmap
        }
    }

    protected open fun fallbackOf(id: String): String? = null

    protected open fun decode(bytes: ByteArray): ImageBitmap? {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        // 提前上传纹理
        bitmap.prepareToDraw()
        return bitmap.asImageBitmap()
    }
}
