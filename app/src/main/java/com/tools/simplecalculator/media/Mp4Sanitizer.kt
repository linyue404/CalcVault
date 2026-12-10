package com.tools.simplecalculator.media

import java.io.File
import java.io.RandomAccessFile
import java.util.Arrays

/**
 * 视频隐私元数据的**字节级**清理。
 *
 * 两条硬约束，任何改动都不能破坏：
 *
 * 1. **文件长度、每个字节的偏移绝对不能变。**
 *    mp4 的 `stco`/`co64` 记的是每个 chunk 的绝对偏移，只要文件长度变一点，
 *    或者 moov 变短导致后面的 mdat 前移，偏移就全错 —— 表现是音频有、画面黑。
 *    所以这里只做"原地覆盖成 0"，从不删除、不重排、不缩长度。
 *
 * 2. **只碰 `moov/udta` 的直接子 box，别的一律不动。**
 *    GPS（`©xyz`）、机型（`©mak`/`©mod`）、拍摄软件（`©swr`）全在 udta 这一层。
 *    `trak`/`mdia`/`stbl` 里根本没有隐私字段，递归进去只会增加写坏 moov 的风险；
 *    `meta` 是 FullBox，里面套着 ilst 等一堆结构，动它极容易让解码器解析失败 ——
 *    那点 XMP 的隐私价值远低于"视频能播"，直接跳过。
 *
 * 历史教训：1.0.5~1.0.8 删 box 导致 faststart 视频黑屏；1.0.9 整块清零 meta
 * 导致部分文件结构非法；1.0.10 递归进 meta/ilst 又把本来能播的文件写坏。
 * 现在这条路是"最小侵入"，宁可少清一点，也不能让一个视频打不开。
 */
object Mp4Sanitizer {

    /** udta 下的隐私叶子 box：payload 一律覆盖成 0。 */
    private val PRIVATE_BOXES = setOf(
        "\u00A9xyz", // GPS 坐标
        "\u00A9mak", // 制造商（Apple / HUAWEI / Xiaomi…）
        "\u00A9mod", // 机型
        "\u00A9swr", // 制作软件
        "\u00A9day", // 拍摄日期
        "\u00A9cmt", // 备注
        "\u00A9too", // 编码器
        "loci",      // 地理位置（3GPP）
        "XMP_"       // Adobe XMP
    )

    /** moov 一般几十 KB 到几 MB；超过这个量级说明结构异常，直接放弃。 */
    private const val MAX_MOOV = 32L * 1024 * 1024

    /**
     * 就地把 [file] 里 `moov/udta` 下的隐私 box 覆盖成 0。
     * 文件长度与所有偏移保持不变。
     *
     * @return true = 至少清掉了一处；false = 没找到 moov、没有隐私 box 或结构异常，
     *         文件保持原样（调用方不需要回退，因为什么都没改）。
     */
    fun sanitizeInPlace(file: File): Boolean {
        return try {
            RandomAccessFile(file, "rw").use { raf ->
                val total = raf.length()
                var pos = 0L
                val head = ByteArray(16)
                var scrubbed = false

                while (pos + 8 <= total) {
                    raf.seek(pos)
                    if (raf.read(head, 0, 8) != 8) return false

                    var size = be32(head, 0)
                    val type = String(head, 4, 4, Charsets.ISO_8859_1)
                    var headerLen = 8L

                    if (size == 1L) {
                        if (raf.read(head, 8, 8) != 8) return false
                        size = be64(head, 8)
                        headerLen = 16L
                    } else if (size == 0L) {
                        size = total - pos
                    }
                    if (size < headerLen) return false

                    val payloadLen = size - headerLen
                    if (type == "moov" && payloadLen in 1..MAX_MOOV) {
                        val payload = ByteArray(payloadLen.toInt())
                        raf.seek(pos + headerLen)
                        if (raf.read(payload, 0, payload.size) != payload.size) return false

                        val before = payload.copyOf()
                        scrubMoov(payload, 0, payload.size)
                        if (!payload.contentEquals(before)) {
                            raf.seek(pos + headerLen)
                            raf.write(payload)
                            scrubbed = true
                        }
                    }
                    pos += size
                }
                scrubbed
            }
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 复制一份再清（给单元测试和"不想动原文件"的场景用）。
     * 复制是整份字节复制，长度天然一致。
     */
    fun sanitize(input: File, output: File): Boolean {
        return try {
            input.copyTo(output, overwrite = true)
            sanitizeInPlace(output)
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 只看 moov 的直接子 box。找到 `udta` 就清它下面的隐私叶子，其余全部跳过。
     * 任何一处 size 对不上就立刻停手 —— 宁可少清，也不能把 moov 写坏。
     */
    private fun scrubMoov(buf: ByteArray, offset: Int, length: Int) {
        var p = offset
        val end = offset + length
        while (p + 8 <= end) {
            val size = be32(buf, p)
            if (size < 8 || p + size > end) return
            val type = String(buf, p + 4, 4, Charsets.ISO_8859_1)
            if (type == "udta") {
                scrubUdta(buf, p + 8, (size - 8).toInt())
            }
            p += size.toInt()
        }
    }

    /** udta 的直接子 box：命中 PRIVATE_BOXES 就把 payload 填 0，其余（含 meta）不碰。 */
    private fun scrubUdta(buf: ByteArray, offset: Int, length: Int) {
        var p = offset
        val end = offset + length
        while (p + 8 <= end) {
            val size = be32(buf, p)
            if (size < 8 || p + size > end) return
            val type = String(buf, p + 4, 4, Charsets.ISO_8859_1)
            if (type in PRIVATE_BOXES) {
                Arrays.fill(buf, p + 8, p + size.toInt(), 0)
            }
            p += size.toInt()
        }
    }

    private fun be32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private fun be64(b: ByteArray, off: Int): Long =
        (be32(b, off) shl 32) or be32(b, off + 4)
}
