package com.tools.simplecalculator.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * 元数据剥离。
 *
 * 两条路线，**优先走无损那条**：
 *
 * 路线 A（首选，按容器删段，不解码）：
 *   JPEG 删 APP1(EXIF/XMP) / APP13(IPTC) / COM，PNG 删 tEXt/zTXt/iTXt/eXIf/tIME，
 *   WebP 删 EXIF/XMP 块。纯字节操作，画质零损失，也不依赖解码器。
 *   为什么先走这条：真机上"解码失败"绝大多数不是文件坏了，而是解码器不认
 *   （HEIF 10bit、AVIF、厂商私有编码、云端占位流）。既然只需要删元数据，
 *   根本没必要把像素解出来再压回去 —— 不解码就不会有解码失败。
 *
 * 路线 B（兜底，解码后重编码）：
 *   只有容器不认识（HEIF/AVIF 等）才走。API 28+ 用 ImageDecoder（支持 HEIF/AVIF），
 *   再退回 BitmapFactory。重编码后 EXIF/XMP/内嵌缩略图/ICC 全部消失。
 *
 * 路线 C（stripExifTags）：只删 tag 不重编码，覆盖不全，本流程不用。
 */
object MetadataStripper {

    private const val MAX_DIM = 4096      // 长边上限（高内存设备）
    private const val LOW_RAM_DIM = 2048  // 低内存设备上限，避免解码时 OOM
    private const val JPEG_QUALITY = 92
    private const val MAX_BYTES = 128L * 1024 * 1024   // 单张上限 128MB，防呆

    data class Stripped(
        val bytes: ByteArray,
        val mime: String,
        val width: Int,
        val height: Int
    )

    /** 主入口：先无损删段，不行再解码重编码 */
    fun strip(resolver: ContentResolver, uri: Uri, mimeHint: String?): Stripped {
        val raw = readAll(resolver, uri)

        val sniffed = sniff(raw) ?: normalizeHint(mimeHint)
        if (sniffed != null) {
            val lossless = when (sniffed) {
                "image/jpeg" -> stripJpeg(raw)
                "image/png" -> stripPng(raw)
                "image/webp" -> stripWebp(raw)
                else -> null
            }
            if (lossless != null && lossless.isNotEmpty()) {
                val (w, h) = dimensions(raw).let {
                    if (it.first > 0 && it.second > 0) it else bounds(raw)
                }
                return Stripped(lossless, sniffed, w, h)
            }
        }

        return decodeAndReencode(resolver, uri, sniffed ?: "image/jpeg")
    }

    // ---- 读取 --------------------------------------------------------------

    private fun readAll(resolver: ContentResolver, uri: Uri): ByteArray {
        // 只读一次。老版本为了"先量尺寸再解码"开了两次流，部分国产相册/云相册的
        // provider 第二次 open 会直接返回 null 或空流 —— 这是"解码失败"的常见真凶。
        val input = runCatching { resolver.openInputStream(uri) }.getOrNull()
            ?: runCatching { resolver.openAssetFileDescriptor(uri, "r")?.createInputStream() }.getOrNull()
            ?: throw IOException("cannot open source")
        return input.use { ins ->
            val out = ByteArrayOutputStream(1 shl 20)
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_BYTES) throw IOException("source too large: $total")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    private fun sniff(b: ByteArray): String? {
        if (b.size < 12) return null
        if (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) return "image/jpeg"
        if (b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() &&
            b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
        ) return "image/png"
        if (b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() &&
            b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()
        ) return "image/webp"
        if (b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()
        ) return "image/heif"
        if (b[4] == 'a'.code.toByte() && b[5] == 'v'.code.toByte() &&
            b[6] == 'i'.code.toByte() && b[7] == 'f'.code.toByte()
        ) return "image/avif"
        return null
    }

    private fun normalizeHint(hint: String?): String? = when {
        hint == null -> null
        hint.contains("jpeg", true) || hint.contains("jpg", true) -> "image/jpeg"
        hint.contains("png", true) -> "image/png"
        hint.contains("webp", true) -> "image/webp"
        hint.startsWith("image/") -> hint
        else -> null
    }

    // ---- 路线 A：无损删段 ---------------------------------------------------

    /** JPEG：删 APP1(EXIF/XMP) / APP13(IPTC) / COM，其余原样搬运（含 ICC 的 APP2 保留，否则偏色） */
    fun stripJpeg(src: ByteArray): ByteArray? {
        if (src.size < 4 || src[0] != 0xFF.toByte() || src[1] != 0xD8.toByte()) return null
        val out = ByteArrayOutputStream(src.size)
        out.write(0xFF)
        out.write(0xD8)

        var i = 2
        while (i + 1 < src.size) {
            if (src[i] != 0xFF.toByte()) {
                // 已经进入熵编码数据，后面整体搬走
                out.write(src, i, src.size - i)
                return out.toByteArray()
            }
            var p = i
            while (p < src.size && src[p] == 0xFF.toByte()) p++   // 跳过填充的 FF
            if (p >= src.size) break
            val marker = src[p].toInt() and 0xFF

            if (marker == 0xDA) {                       // SOS：之后是压缩数据，整体搬运
                out.write(src, i, src.size - i)
                return out.toByteArray()
            }
            if (marker == 0xD9) {                       // EOI
                out.write(0xFF)
                out.write(0xD9)
                return out.toByteArray()
            }
            if (marker == 0x01 || marker in 0xD0..0xD7) { // 无长度的独立标记
                out.write(src, i, p - i + 1)
                i = p + 1
                continue
            }
            if (p + 2 >= src.size) break
            val len = ((src[p + 1].toInt() and 0xFF) shl 8) or (src[p + 2].toInt() and 0xFF)
            if (len < 2) break
            val segEnd = p + 1 + len
            if (segEnd > src.size) break

            val drop = marker == 0xE1 || marker == 0xED || marker == 0xFE
            if (!drop) out.write(src, i, segEnd - i)
            i = segEnd
        }
        // 结构不完整就别硬来，交给兜底路径
        return if (i >= src.size - 1) out.toByteArray() else null
    }

    /** PNG：删 tEXt/zTXt/iTXt/eXIf/tIME，CRC 随整块搬运所以不用重算 */
    fun stripPng(src: ByteArray): ByteArray? {
        if (src.size < 8 + 25) return null
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (k in sig.indices) if (src[k] != sig[k]) return null

        val out = ByteArrayOutputStream(src.size)
        out.write(src, 0, 8)

        var i = 8
        var sawIhdr = false
        while (i + 12 <= src.size) {
            val len = be32(src, i)
            if (len < 0 || i + 12L + len > src.size) return null
            val type = String(src, i + 4, 4, Charsets.US_ASCII)
            val total = 12 + len
            val drop = type == "tEXt" || type == "zTXt" || type == "iTXt" ||
                type == "eXIf" || type == "tIME"
            if (!drop) out.write(src, i, total)
            if (type == "IHDR") sawIhdr = true
            i += total
            if (type == "IEND") break
        }
        if (!sawIhdr) return null
        return out.toByteArray()
    }

    /** WebP：删 EXIF / XMP 块，重算 RIFF 长度 */
    fun stripWebp(src: ByteArray): ByteArray? {
        if (src.size < 20) return null
        val out = ByteArrayOutputStream(src.size)
        out.write(src, 0, 12)                       // RIFF + size + WEBP

        var i = 12
        while (i + 8 <= src.size) {
            val fourcc = String(src, i, 4, Charsets.US_ASCII)
            val len = le32(src, i + 4)
            if (len < 0) return null
            val padded = len + (len and 1)
            if (i + 8L + padded > src.size) return null
            val drop = fourcc == "EXIF" || fourcc == "XMP "
            if (!drop) out.write(src, i, 8 + padded)
            i += 8 + padded
        }
        val body = out.toByteArray()
        val riffLen = body.size - 8
        body[4] = (riffLen and 0xFF).toByte()
        body[5] = ((riffLen ushr 8) and 0xFF).toByte()
        body[6] = ((riffLen ushr 16) and 0xFF).toByte()
        body[7] = ((riffLen ushr 24) and 0xFF).toByte()
        return body
    }

    // ---- 路线 B：解码重编码（HEIF/AVIF 等） --------------------------------

    private fun decodeAndReencode(
        resolver: ContentResolver,
        uri: Uri,
        mime: String
    ): Stripped {
        val keepAlpha = mime.contains("png", true) || mime.contains("webp", true)

        // API 28+ 的 ImageDecoder 能解 HEIF/AVIF，且自带目标尺寸缩放
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val src = ImageDecoder.createSource(resolver, uri)
                val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = false
                    val w = info.size.width
                    val h = info.size.height
                    val s = sampleSize(w, h, maxDimension())
                    if (s > 1) {
                        decoder.setTargetSize(maxOf(1, w / s), maxOf(1, h / s))
                    }
                }
                return encode(bmp, keepAlpha)
            } catch (e: OutOfMemoryError) {
                throw IOException("out of memory while decoding", e)
            } catch (t: Throwable) {
                // 落到 BitmapFactory 再试一次
            }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("not a decodable image (mime=$mime)")
        }

        var sample = sampleSize(bounds.outWidth, bounds.outHeight, maxDimension())
        var bmp: Bitmap? = null
        var lastOom: OutOfMemoryError? = null
        while (bmp == null && sample <= 16) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            bmp = try {
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            } catch (e: OutOfMemoryError) {
                lastOom = e
                null
            }
            if (bmp == null) sample *= 2
        }
        val decoded = bmp ?: throw IOException("decode failed (mime=$mime)", lastOom)
        return encode(decoded, keepAlpha)
    }

    private fun encode(bmp: Bitmap, keepAlpha: Boolean): Stripped = try {
        val out = ByteArrayOutputStream(if (keepAlpha) 1 shl 21 else 1 shl 20)
        val ok = bmp.compress(
            if (keepAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
            JPEG_QUALITY,
            out
        )
        if (!ok) throw IOException("compress failed")
        Stripped(
            bytes = out.toByteArray(),
            mime = if (keepAlpha) "image/png" else "image/jpeg",
            width = bmp.width,
            height = bmp.height
        )
    } finally {
        bmp.recycle()
    }

    // ---- 尺寸 --------------------------------------------------------------

    /** 从已经读进内存的字节里量尺寸，绝不为了量尺寸再开一次流 */
    private fun bounds(raw: ByteArray): Pair<Int, Int> = runCatching {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, b)
        b.outWidth to b.outHeight
    }.getOrDefault(0 to 0)

    fun dimensions(b: ByteArray): Pair<Int, Int> = when (sniff(b)) {
        "image/jpeg" -> jpegSize(b)
        "image/png" -> pngSize(b)
        "image/webp" -> webpSize(b)
        else -> 0 to 0
    }

    private fun jpegSize(s: ByteArray): Pair<Int, Int> {
        var i = 2
        while (i + 9 < s.size) {
            if (s[i] != 0xFF.toByte()) return 0 to 0
            var p = i
            while (p < s.size && s[p] == 0xFF.toByte()) p++
            if (p >= s.size) return 0 to 0
            val m = s[p].toInt() and 0xFF
            if (m == 0xDA || m == 0xD9) return 0 to 0
            if (m == 0x01 || m in 0xD0..0xD7) { i = p + 1; continue }
            if (p + 2 >= s.size) return 0 to 0
            val len = ((s[p + 1].toInt() and 0xFF) shl 8) or (s[p + 2].toInt() and 0xFF)
            // SOF0..SOF3 / SOF5..SOF7 / SOF9..SOF11 / SOF13..SOF15
            val isSof = m in 0xC0..0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC
            if (isSof && p + 8 < s.size) {
                val h = ((s[p + 4].toInt() and 0xFF) shl 8) or (s[p + 5].toInt() and 0xFF)
                val w = ((s[p + 6].toInt() and 0xFF) shl 8) or (s[p + 7].toInt() and 0xFF)
                return w to h
            }
            if (len < 2) return 0 to 0
            i = p + 1 + len
        }
        return 0 to 0
    }

    private fun pngSize(s: ByteArray): Pair<Int, Int> {
        if (s.size < 24) return 0 to 0
        val w = be32(s, 16)
        val h = be32(s, 20)
        return w to h
    }

    private fun webpSize(s: ByteArray): Pair<Int, Int> {
        if (s.size < 30) return 0 to 0
        val fourcc = String(s, 12, 4, Charsets.US_ASCII)
        return when (fourcc) {
            "VP8X" -> {
                val w = 1 + ((s[24].toInt() and 0xFF) or ((s[25].toInt() and 0xFF) shl 8) or ((s[26].toInt() and 0xFF) shl 16))
                val h = 1 + ((s[27].toInt() and 0xFF) or ((s[28].toInt() and 0xFF) shl 8) or ((s[29].toInt() and 0xFF) shl 16))
                w to h
            }
            "VP8 " -> {
                if (s.size < 30) return 0 to 0
                val w = ((s[26].toInt() and 0xFF) or ((s[27].toInt() and 0xFF) shl 8)) and 0x3FFF
                val h = ((s[28].toInt() and 0xFF) or ((s[29].toInt() and 0xFF) shl 8)) and 0x3FFF
                w to h
            }
            else -> 0 to 0
        }
    }

    private fun be32(s: ByteArray, o: Int): Int =
        ((s[o].toInt() and 0xFF) shl 24) or ((s[o + 1].toInt() and 0xFF) shl 16) or
            ((s[o + 2].toInt() and 0xFF) shl 8) or (s[o + 3].toInt() and 0xFF)

    private fun le32(s: ByteArray, o: Int): Int =
        (s[o].toInt() and 0xFF) or ((s[o + 1].toInt() and 0xFF) shl 8) or
            ((s[o + 2].toInt() and 0xFF) shl 16) or ((s[o + 3].toInt() and 0xFF) shl 24)

    // ---- 兼容旧接口 ---------------------------------------------------------

    /**
     * 路线 C：只删敏感 tag，不重编码（画质优先，覆盖不全，慎用）。
     * 必须在"已经落到私有目录的临时文件"上调用，不能对公共相册原图直接改。
     */
    fun stripExifTags(file: File) {
        runCatching {
            val exif = ExifInterface(file.absolutePath)
            DROP_TAGS.forEach { exif.setAttribute(it, null) }
            exif.saveAttributes()
        }
    }

    /** 按可用堆大小决定长边上限：<192MB 堆的设备降到 2048，避免 50MP 图解码 OOM */
    private fun maxDimension(): Int =
        if (Runtime.getRuntime().maxMemory() < 192L * 1024 * 1024) LOW_RAM_DIM else MAX_DIM

    /** 长边限制的 2 的幂降采样 */
    fun sampleSize(width: Int, height: Int, maxDim: Int): Int {
        var s = 1
        while (maxOf(width, height) / s > maxDim) s *= 2
        return s
    }

    private val DROP_TAGS = arrayOf(
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_USER_COMMENT
    )
}
