package com.tools.simplecalculator.data

import com.tools.simplecalculator.crypto.CvFileReader
import com.tools.simplecalculator.crypto.CvFileWriter
import java.io.ByteArrayInputStream
import java.io.File

/**
 * 显示名的加密旁挂文件（<id>.n.c）。
 *
 * 为什么不把名字写进索引：索引是明文 JSON，而"身份证正反面.pdf"这种文件名
 * 本身就是情报。图片/视频干脆不存名字；音频/文件/便签需要一个能看的标题，
 * 就单独加密存一份小的。
 *
 * 为什么不做成缩略图那样的内存缓存：名字只有几十字节，解密一次的开销
 * 比维护缓存更省事，也不会因为缓存把标题长期留在内存里。
 */
object NameStore {

    private const val MAX_NAME = 120

    fun file(dir: File, id: String): File = File(dir, "$id.n.c")

    fun write(dir: File, id: String, name: String, spaceId: Int, vaultKey: ByteArray): Boolean =
        runCatching {
            val clean = name.trim().replace('\n', ' ').take(MAX_NAME).ifEmpty { "未命名" }
            CvFileWriter.write(
                target = file(dir, id),
                spaceId = spaceId,
                vaultKey = vaultKey,
                mime = "text/plain",
                input = ByteArrayInputStream(clean.toByteArray(Charsets.UTF_8))
            )
            true
        }.getOrDefault(false)

    fun read(dir: File, id: String, spaceId: Int, vaultKey: ByteArray): String? = runCatching {
        val f = file(dir, id)
        if (!f.isFile) return null
        CvFileReader.open(f, spaceId, vaultKey).use { reader ->
            val out = ByteArray(MAX_NAME * 4)
            reader.openStream().use { ins ->
                var n = 0
                while (n < out.size) {
                    val r = ins.read(out, n, out.size - n)
                    if (r < 0) break
                    n += r
                }
                String(out, 0, n, Charsets.UTF_8)
            }
        }
    }.getOrNull()

    fun delete(dir: File, id: String) {
        runCatching { file(dir, id).delete() }
    }
}
