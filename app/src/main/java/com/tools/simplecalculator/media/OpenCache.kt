package com.tools.simplecalculator.media

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * "用其他应用打开" 用的临时明文目录。
 *
 * 和 VideoCache 同一套规则：只在 cacheDir、名字随机、退出即删。
 * 唯一区别是保留扩展名 —— 别的 App 靠扩展名判断类型，去掉就打不开了。
 *
 * 这里必须说清楚风险：文件一旦交给外部应用（WPS、PDF 阅读器…），
 * 那个应用会拿到一份明文，可能自己缓存、可能上传。所以这个入口只用于
 * "确实要看这个文件"，看完把临时文件删掉，别指望它和照片一样严。
 */
object OpenCache {

    private const val DIR = "open"

    private fun dir(context: Context): File = File(context.cacheDir, DIR).apply { mkdirs() }

    fun newFile(context: Context, extension: String): File {
        val ext = extension.trim('.').take(8).ifEmpty { "bin" }
        return File(dir(context), "o_" + UUID.randomUUID().toString().replace("-", "") + "." + ext)
    }

    fun purge(context: Context) {
        runCatching { dir(context).listFiles()?.forEach { it.delete() } }
    }
}
