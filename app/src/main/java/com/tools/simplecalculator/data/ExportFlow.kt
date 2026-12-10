package com.tools.simplecalculator.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.tools.simplecalculator.crypto.CvFileReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 导出：把保险箱里的密文解密，写回系统相册。
 *
 * 两条路径，差别不在 API 号而在"要不要事先建目录"：
 *   API ≥ 29：insert + IS_PENDING=1 写入 → 改成 0。整个过程没有可见的半成品文件，
 *             也不需要任何权限（写自己插入的 uri 不需要 WRITE_EXTERNAL_STORAGE）。
 *   API ≤ 28：直接往公共目录写文件，再 MediaScanner 通知扫描。
 *             这条路径需要运行时 WRITE_EXTERNAL_STORAGE（由 Activity 负责申请）。
 *
 * 图片进 Pictures，视频进 Movies —— 视频塞进 Pictures 的话，相册能预览但系统
 * "视频"分类里找不到，用户会以为没导成功。
 *
 * 文件名一律用当前时间戳重新生成，**不带原文件名**：
 * 原文件名（IMG_20240101_某地.jpg）本身就是情报，导出时把它写回相册等于自我暴露。
 */
object ExportFlow {

    data class Report(val exported: Int, val failed: Int)

    data class Item(
        val file: File,
        val spaceId: Int,
        val vaultKey: ByteArray,
        val mime: String
    )

    /** 老系统导出前必须确认这个权限；29+ 恒为 true */
    fun needsLegacyPermission(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    suspend fun export(context: Context, items: List<Item>): Report = withContext(Dispatchers.IO) {
        var ok = 0
        var bad = 0
        for (item in items) {
            if (runCatching { writeOne(context, item) }.getOrDefault(false)) ok++ else bad++
        }
        Report(ok, bad)
    }

    private fun writeOne(context: Context, item: Item): Boolean {
        if (!item.file.isFile) return false
        val isVideo = item.mime.startsWith("video/")
        val name = fileNameFor(item.mime)
        val album = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, item.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$album/$FOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: return false

            val stream = runCatching { resolver.openOutputStream(uri) }.getOrNull()
            val wrote = if (stream == null) false else runCatching {
                stream.use { copyPlain(item, it) }
            }.getOrDefault(false)

            if (!wrote) {
                runCatching { resolver.delete(uri, null, null) }
                return false
            }

            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            runCatching { resolver.update(uri, values, null, null) }
            return true
        }

        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(album), FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) return false

        val target = File(dir, name)
        val wrote = runCatching {
            target.outputStream().use { copyPlain(item, it) }
        }.getOrDefault(false)
        if (!wrote) {
            target.delete()
            return false
        }
        MediaScannerConnection.scanFile(
            context,
            arrayOf(target.absolutePath),
            arrayOf(item.mime),
            null
        )
        return true
    }

    private fun copyPlain(item: Item, out: OutputStream): Boolean {
        CvFileReader.open(item.file, item.spaceId, item.vaultKey).use { reader ->
            reader.openStream().use { input -> input.copyTo(out, BUFFER) }
        }
        out.flush()
        return true
    }

    private fun fileNameFor(mime: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        if (mime.startsWith("video/")) return "VID_$stamp.mp4"
        val ext = when {
            mime.contains("png", true) -> "png"
            mime.contains("webp", true) -> "webp"
            mime.contains("gif", true) -> "gif"
            mime.contains("heic", true) -> "heic"
            else -> "jpg"
        }
        return "IMG_$stamp.$ext"
    }

    /** 落到 Pictures/Camera 与 Movies/Camera：和相机拍出来的目录一致，不显眼 */
    private const val FOLDER = "Camera"
    private const val BUFFER = 64 * 1024
}
