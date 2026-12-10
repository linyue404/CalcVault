package com.tools.simplecalculator.ui.vault

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import com.tools.simplecalculator.crypto.CvFileReader
import com.tools.simplecalculator.data.VaultEntry
import com.tools.simplecalculator.data.VaultPaths
import com.tools.simplecalculator.media.SecureBitmapLoader
import com.tools.simplecalculator.security.VaultSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 缩略图加载器：解密 → 解码 → 进内存 LRU 缓存。
 *
 * 视频不走这条路去解整个视频（几百 MB 解一次会卡死列表），
 * 而是在导入时就抽好首帧、单独加密成 <id>.t.c，这里按普通 JPEG 解。
 *
 * 全程没有"解密后写临时文件"，所以磁盘上永远只有密文。
 * 缓存上限取堆的 1/8：给大图浏览留出余量，避免滑两下就 OOM。
 */
object ThumbLoader {

    private val cache = object : LruCache<String, Bitmap>(cacheSizeKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private fun cacheSizeKb(): Int =
        (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt().coerceAtLeast(4 * 1024)

    suspend fun load(context: Context, entry: VaultEntry, maxDim: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            cache.get(entry.id)?.let { return@withContext it }
            if (!VaultSession.isUnlocked) return@withContext null

            val spaceId = VaultSession.spaceId
            val dir = VaultPaths.spaceDir(context, spaceId)
            val main = File(dir, entry.id + ".c")
            val thumb = File(dir, entry.id + ".t.c")

            // 视频优先用缩略图；缩略图缺失（抽帧失败）才退回解主文件
            val source = if (entry.hasThumb && thumb.isFile) thumb else main
            if (!source.isFile) return@withContext null

            runCatching {
                CvFileReader.open(source, spaceId, VaultSession.requireKey()).use { reader ->
                    SecureBitmapLoader.decode(reader, maxDim)
                }
            }.getOrNull()?.also { cache.put(entry.id, it) }
        }

    fun evict(id: String) {
        cache.remove(id)
    }

    fun clear() {
        cache.evictAll()
    }
}
