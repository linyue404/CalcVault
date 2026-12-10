package com.tools.simplecalculator.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tools.simplecalculator.crypto.CvFileReader
import com.tools.simplecalculator.crypto.CvFileWriter
import com.tools.simplecalculator.media.MetadataStripper
import com.tools.simplecalculator.media.Mp4Sanitizer
import com.tools.simplecalculator.media.VideoTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * 单个条目的"加密落盘 + 校验"。图片和视频走两条路径，但两段式提交的规则完全一样。
 *
 * 严格分两段，绝不合并：
 *   阶段 A  stage()   读原文件 → 剥离元数据 → 加密写入私有目录 → **解密回读并比对 SHA-256**
 *   阶段 B  commit()/rollback()  只有 A 通过、且原文件确认删除之后，才写索引
 *
 * 为什么必须先校验再删原图：
 *   如果顺序是"删原图 → 写密文"，那么任何一次写失败（磁盘满、进程被杀、加密异常）
 *   都会导致照片永久消失。反过来做，最坏情况只是"多留一张原图"，用户还能重来。
 *   这是本步骤唯一不能妥协的顺序。
 *
 * 视频为什么要先落一个临时文件：
 *   重封装（MediaMuxer）必须走文件路径，没法纯流式。所以视频会在 cacheDir 里
 *   短暂出现一份明文 —— 但它在 finally 里一定被删掉，且 cacheDir 是应用私有目录，
 *   不是公共相册，不会被 MediaStore 索引，也不会被相册 App 看到。
 */
class PhotoImporter(
    private val context: Context,
    private val spaceId: Int,
    private val vaultKey: ByteArray
) {

    enum class Reason {
        NOT_MEDIA,          // 既不是图片也不是视频
        NOT_IMAGE,          // 兼容旧调用方
        DECODE_FAILED,      // 解不开（损坏 / 编码不支持）
        WRITE_FAILED,       // 写盘失败（磁盘满 / 权限）
        VERIFY_FAILED,      // 解密回读对不上
        VIDEO_UNSUPPORTED,  // 视频重封装失败（MKV/AVI 等容器不支持）
        OUT_OF_MEMORY,      // 解码/编码时内存不足（大图 + 低堆设备）
        UNKNOWN             // 兜底：任何没预料到的 Throwable
    }

    sealed interface Stage {
        data class Ok(
            val entry: VaultEntry,
            val file: File,
            val thumb: File?,
            val original: Uri
        ) : Stage

        data class Fail(val original: Uri, val reason: Reason, val cause: Throwable? = null) : Stage
    }

    val resolver = context.contentResolver
    private val index = VaultIndex(VaultPaths.indexFile(context, spaceId))

    suspend fun stage(uri: Uri): Stage = withContext(Dispatchers.IO) {
        // 有些相册/文件管理器给的 uri 查不到 MIME（getType 返回 null）。
        // 这时先按图片试一次，不行再当通用文件收下 —— 比一句"不支持"有用得多。
        val mimeHint = runCatching { resolver.getType(uri) }.getOrNull()

        // 兜底：任何 Throwable（含 OOM、StackOverflowError）都不允许把整批导入打断
        try {
            when {
                mimeHint == null -> {
                    val asImage = stageImage(uri, "image/jpeg")
                    if (asImage is Stage.Ok) asImage
                    else stageGeneric(uri, "application/octet-stream")
                }
                mimeHint.startsWith("video/") -> stageVideo(uri)
                mimeHint.startsWith("image/") -> stageImage(uri, mimeHint)
                else -> stageGeneric(uri, mimeHint)
            }
        } catch (e: OutOfMemoryError) {
            Stage.Fail(uri, Reason.OUT_OF_MEMORY, e)
        } catch (t: Throwable) {
            Stage.Fail(uri, Reason.UNKNOWN, t)
        }
    }

    // ---- 图片 --------------------------------------------------------------

    private fun stageImage(uri: Uri, mimeHint: String): Stage {
        // 1. 解码 + 重编码，EXIF/GPS/设备型号/内嵌缩略图全部消失
        val stripped = try {
            MetadataStripper.strip(resolver, uri, mimeHint)
        } catch (e: OutOfMemoryError) {
            return Stage.Fail(uri, Reason.OUT_OF_MEMORY, e)
        } catch (t: Throwable) {
            return Stage.Fail(uri, Reason.DECODE_FAILED, t)
        }
        if (stripped.bytes.isEmpty()) return Stage.Fail(uri, Reason.DECODE_FAILED)

        // 2. 流式加密写入私有目录（明文只在内存里，且不落任何临时文件）
        val target = VaultPaths.newEntry(context, spaceId)
        val plainSize = try {
            CvFileWriter.write(
                target = target,
                spaceId = spaceId,
                vaultKey = vaultKey,
                mime = stripped.mime,
                input = ByteArrayInputStream(stripped.bytes)
            )
        } catch (t: Throwable) {
            target.delete()
            return Stage.Fail(uri, Reason.WRITE_FAILED, t)
        }

        // 3. 解密回读，SHA-256 逐字节比对。过不了就当这次导入没发生
        if (!verify(target, digestOf(stripped.bytes), stripped.bytes.size.toLong())) {
            target.delete()
            return Stage.Fail(uri, Reason.VERIFY_FAILED)
        }

        return Stage.Ok(
            entry = VaultEntry(
                id = target.nameWithoutExtension,
                mime = stripped.mime,
                width = stripped.width,
                height = stripped.height,
                size = plainSize,
                importedAt = System.currentTimeMillis(),
                kind = VaultEntry.KIND_IMAGE
            ),
            file = target,
            thumb = null,
            original = uri
        )
    }

    // ---- 通用文件（音频 / 文档 / 压缩包 / 任何东西） --------------------------

    /**
     * 非图片非视频：原样加密收下，不改内容、不解码。
     *
     * 为什么不重编码：这些文件没有可剥离的 EXIF，改内容只会破坏它们。
     * 文件名单独加密存在 <id>.n.c 里（见 NameStore），索引里不留名字。
     */
    private fun stageGeneric(uri: Uri, mime: String): Stage {
        val target = VaultPaths.newEntry(context, spaceId)
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val size = resolver.openInputStream(uri)?.use { raw ->
                CvFileWriter.write(
                    target = target,
                    spaceId = spaceId,
                    vaultKey = vaultKey,
                    mime = shortMime(mime),
                    input = DigestInputStream(raw, digest)
                )
            } ?: run {
                target.delete()
                return Stage.Fail(uri, Reason.NOT_MEDIA)
            }

            if (size <= 0L) {
                target.delete()
                return Stage.Fail(uri, Reason.WRITE_FAILED)
            }
            if (!verify(target, digest.digest(), size)) {
                target.delete()
                return Stage.Fail(uri, Reason.VERIFY_FAILED)
            }

            val dir = target.parentFile ?: context.filesDir
            val id = target.nameWithoutExtension
            val display = displayName(uri)
            val named = display != null && NameStore.write(dir, id, display, spaceId, vaultKey)

            Stage.Ok(
                entry = VaultEntry(
                    id = id,
                    mime = shortMime(mime),
                    width = 0,
                    height = 0,
                    size = size,
                    importedAt = System.currentTimeMillis(),
                    kind = if (mime.startsWith("audio/")) VaultEntry.KIND_AUDIO else VaultEntry.KIND_FILE,
                    hasName = named
                ),
                file = target,
                thumb = null,
                original = uri
            )
        } catch (e: OutOfMemoryError) {
            target.delete()
            Stage.Fail(uri, Reason.OUT_OF_MEMORY, e)
        } catch (t: Throwable) {
            target.delete()
            Stage.Fail(uri, Reason.WRITE_FAILED, t)
        }
    }

    /** 用户看到的原始文件名（可能为 null：Photo Picker / 某些 provider 不给） */
    private fun displayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    /**
     * 文件头里只留 39 字节放 mime，长 mime 会被截断成垃圾。
     * 长的统一折成 octet-stream：分类靠 kind，不靠 mime 字符串。
     */
    private fun shortMime(mime: String): String =
        if (mime.length <= 39) mime else "application/octet-stream"

    // ---- 视频 --------------------------------------------------------------

    /**
     * 视频 mime 按原始容器定：mp4/mov/3gp 都交给系统播放器最省事。
     * 猜错的代价只是"用其他应用打开"时选错播放器，不影响播放本身。
     */
    private fun videoMime(src: File): String {
        val head = ByteArray(12)
        val n = runCatching { src.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n >= 12) {
            val brand = String(head, 8, 4, Charsets.ISO_8859_1)
            if (brand.startsWith("qt")) return "video/quicktime"
            if (brand.startsWith("3g")) return "video/3gpp"
        }
        return "video/mp4"
    }

    private fun stageVideo(uri: Uri): Stage {
        val workDir = File(context.cacheDir, "import").apply { mkdirs() }
        val src = File(workDir, "src_${System.nanoTime()}.tmp")
        var target: File? = null
        var thumbFile: File? = null

        return try {
            resolver.openInputStream(uri)?.use { input ->
                src.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
            } ?: return Stage.Fail(uri, Reason.DECODE_FAILED)

            // 原地清 moov/udta 下的隐私 box（GPS / 机型 / 拍摄软件）：只覆写已知叶子，
            // 文件长度和每个字节的偏移都不变，也不产生第二份文件 —— "写出半截"的风险
            // 直接归零。清不动就保持原样，能播永远优先于"干净"。
            runCatching { Mp4Sanitizer.sanitizeInPlace(src) }
            val payload = src
            val meta = VideoTool.meta(payload) ?: return Stage.Fail(uri, Reason.VIDEO_UNSUPPORTED)

            // 主文件：流式加密，不整份读进内存
            val main = VaultPaths.newEntry(context, spaceId)
            target = main
            val plainSize = CvFileWriter.write(
                target = main,
                spaceId = spaceId,
                vaultKey = vaultKey,
                mime = videoMime(src),
                input = payload.inputStream()
            )

            // 缩略图：单独加密一份，浏览时不用为了小格子解密整个视频
            val frame = VideoTool.frame(payload, THUMB_DIM)
            if (frame != null) {
                val tf = File(main.parentFile, main.nameWithoutExtension + ".t.c")
                runCatching {
                    CvFileWriter.write(
                        target = tf,
                        spaceId = spaceId,
                        vaultKey = vaultKey,
                        mime = "image/jpeg",
                        input = ByteArrayInputStream(frame)
                    )
                }.onSuccess { thumbFile = tf }
            }

            // 校验：拿明文文件的摘要跟解密流对
            val plainDigest = digestOfFile(payload)
            if (!verify(main, plainDigest, payload.length())) {
                return Stage.Fail(uri, Reason.VERIFY_FAILED)
            }

            Stage.Ok(
                entry = VaultEntry(
                    id = main.nameWithoutExtension,
                    mime = videoMime(src),
                    width = meta.width,
                    height = meta.height,
                    size = plainSize,
                    importedAt = System.currentTimeMillis(),
                    kind = VaultEntry.KIND_VIDEO,
                    hasThumb = thumbFile != null,
                    durationMs = meta.durationMs
                ),
                file = main,
                thumb = thumbFile,
                original = uri
            )
        } catch (e: OutOfMemoryError) {
            target?.delete()
            thumbFile?.delete()
            Stage.Fail(uri, Reason.OUT_OF_MEMORY, e)
        } catch (t: Throwable) {
            target?.delete()
            thumbFile?.delete()
            Stage.Fail(uri, Reason.WRITE_FAILED, t)
        } finally {
            src.delete()
        }
    }

    // ---- 提交 / 回滚 -------------------------------------------------------

    /** 原文件确认删除后调用 */
    fun commit(stage: Stage.Ok) {
        index.add(stage.entry)
    }

    /** 原文件没删掉 / 用户取消：把密文副本也撤掉，保证"要么都在保险箱，要么都在相册" */
    fun rollback(stage: Stage.Ok) {
        stage.file.delete()
        stage.thumb?.delete()
        stage.file.parentFile?.let { NameStore.delete(it, stage.entry.id) }
    }

    fun entries(): List<VaultEntry> = index.all()

    /** 给便签等"自己生成内容"的场景用：直接写一段文本进保险箱 */
    fun addText(text: String, title: String, kind: String): VaultEntry? = runCatching {
        val target = VaultPaths.newEntry(context, spaceId)
        val bytes = text.toByteArray(Charsets.UTF_8)
        CvFileWriter.write(
            target = target,
            spaceId = spaceId,
            vaultKey = vaultKey,
            mime = "text/plain",
            input = ByteArrayInputStream(bytes)
        )
        val dir = target.parentFile ?: context.filesDir
        val id = target.nameWithoutExtension
        val named = NameStore.write(dir, id, title, spaceId, vaultKey)
        val entry = VaultEntry(
            id = id,
            mime = "text/plain",
            width = 0,
            height = 0,
            size = bytes.size.toLong(),
            importedAt = System.currentTimeMillis(),
            kind = kind,
            hasName = named
        )
        index.add(entry)
        entry
    }.getOrNull()

    /** 覆盖保存便签正文（沿用同一个 id，导入时间不变） */
    fun rewriteText(entry: VaultEntry, text: String, title: String): Boolean = runCatching {
        val target = entryFile(entry)
        val bytes = text.toByteArray(Charsets.UTF_8)
        CvFileWriter.write(
            target = target,
            spaceId = spaceId,
            vaultKey = vaultKey,
            mime = "text/plain",
            input = ByteArrayInputStream(bytes)
        )
        val dir = target.parentFile ?: context.filesDir
        NameStore.write(dir, entry.id, title, spaceId, vaultKey)
        index.add(
            entry.copy(
                size = bytes.size.toLong(),
                importedAt = System.currentTimeMillis(),
                hasName = true
            )
        )
        true
    }.getOrDefault(false)

    /** 读一段纯文本（便签正文） */
    fun readText(entry: VaultEntry): String? = runCatching {
        CvFileReader.open(entryFile(entry), spaceId, vaultKey).use { reader ->
            reader.openStream().use { it.readBytes().toString(Charsets.UTF_8) }
        }
    }.getOrNull()

    fun readName(entry: VaultEntry): String? =
        NameStore.read(VaultPaths.spaceDir(context, spaceId), entry.id, spaceId, vaultKey)

    fun entryFile(entry: VaultEntry): File =
        File(VaultPaths.spaceDir(context, spaceId), entry.id + ".c")

    fun thumbFile(entry: VaultEntry): File =
        File(VaultPaths.spaceDir(context, spaceId), entry.id + ".t.c")

    /** 供浏览界面使用：拿到一个只能顺序读的解密流 */
    fun openReader(entry: VaultEntry): CvFileReader =
        CvFileReader.open(entryFile(entry), spaceId, vaultKey)

    /** 从保险箱里彻底删掉一条（密文 + 缩略图 + 索引） */
    fun deleteEntry(entry: VaultEntry): Boolean {
        val main = entryFile(entry)
        val ok = main.delete() || !main.exists()
        thumbFile(entry).delete()
        main.parentFile?.let { NameStore.delete(it, entry.id) }
        if (ok) index.remove(entry.id)
        return ok
    }

    // ---- 校验 --------------------------------------------------------------

    private fun verify(file: File, expectedDigest: ByteArray, expectedSize: Long): Boolean {
        return try {
            CvFileReader.open(file, spaceId, vaultKey).use { reader ->
                if (reader.plainSizeHint != expectedSize) return false
                val md = MessageDigest.getInstance("SHA-256")
                reader.openStream().use { s ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                    }
                }
                MessageDigest.isEqual(md.digest(), expectedDigest)
            }
        } catch (t: Throwable) {
            false
        }
    }

    private fun digestOf(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun digestOfFile(file: File): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { s ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest()
    }

    private companion object {
        const val THUMB_DIM = 512
    }
}
