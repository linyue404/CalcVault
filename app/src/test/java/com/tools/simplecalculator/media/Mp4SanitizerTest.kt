package com.tools.simplecalculator.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 这条测试盯的是 sanitizer 的唯一底线：
 *
 * **文件长度、mdat 偏移、moov 里非隐私区域的每一个字节，都必须和输入完全一致。**
 *
 * 历史 bug：
 *  - 1.0.5~1.0.8 删 udta 里的 box → moov 变短 → faststart 视频的 stco 绝对偏移全失效 → 黑屏；
 *  - 1.0.9 整块清零 meta → moov 里留非法结构 → 部分文件打不开；
 *  - 1.0.10 递归进 meta/ilst → 本来能播的文件被写坏。
 *
 * 现在的实现是"只覆盖 moov/udta 下的已知隐私叶子，长度不变，meta 完全不碰"，
 * 所以这里验证：长度一致、mdat 一致、mvhd 一致、meta 一致、隐私字段被清零。
 */
class Mp4SanitizerTest {

    private fun box(type: String, body: ByteArray): ByteArray {
        val size = body.size + 8
        val out = ByteArray(size)
        out[0] = (size ushr 24).toByte()
        out[1] = (size ushr 16).toByte()
        out[2] = (size ushr 8).toByte()
        out[3] = size.toByte()
        type.toByteArray(Charsets.ISO_8859_1).copyInto(out, 4)
        body.copyInto(out, 8)
        return out
    }

    private fun buildFastStartMp4(): ByteArray {
        val ftyp = box("ftyp", "isom".toByteArray() + ByteArray(4) + "isomiso2".toByteArray())
        val mvhd = box("mvhd", ByteArray(100) { (it and 0xFF).toByte() })
        val gps = box("\u00A9xyz", "GPS:39.9,116.4".toByteArray(Charsets.ISO_8859_1))
        val udta = box("udta", gps)
        val moov = box("moov", mvhd + udta)
        val mdat = box("mdat", ByteArray(1000) { (it % 251).toByte() })
        return ftyp + moov + mdat
    }

    private fun writeTmp(bytes: ByteArray, name: String): File {
        val f = File.createTempFile(name, ".mp4")
        f.writeBytes(bytes)
        f.deleteOnExit()
        return f
    }

    private fun indexOf(hay: ByteArray, needle: String): Int {
        val n = needle.toByteArray(Charsets.ISO_8859_1)
        outer@ for (i in 0..hay.size - n.size) {
            for (j in n.indices) if (hay[i + j] != n[j]) continue@outer
            return i
        }
        return -1
    }

    @Test
    fun fastStart_keepsLengthAndOffsets() {
        val input = buildFastStartMp4()
        val src = writeTmp(input, "src")
        val dst = File.createTempFile("out", ".mp4").also { it.deleteOnExit() }

        assertTrue("sanitize 应该成功", Mp4Sanitizer.sanitize(src, dst))

        val out = dst.readBytes()

        // 1) 长度必须一模一样 —— 长度一变，stco 里的绝对偏移就全错
        assertEquals(input.size, out.size)

        // 2) mdat 的起始位置必须一模一样
        assertEquals(indexOf(input, "mdat"), indexOf(out, "mdat"))

        // 3) mdat 的画面字节一个都不能动
        val mdatStart = indexOf(input, "mdat") - 4
        assertArrayEquals(
            input.copyOfRange(mdatStart, input.size),
            out.copyOfRange(mdatStart, out.size)
        )

        // 4) GPS box 的 payload 必须被清零
        val gpsPos = indexOf(out, "\u00A9xyz")
        assertTrue(gpsPos > 0)
        val gpsBody = out.copyOfRange(gpsPos + 4, gpsPos + 4 + "GPS:39.9,116.4".length)
        assertTrue("GPS 内容必须被覆盖", gpsBody.all { it.toInt() == 0 })

        // 5) mvhd（编码参数）必须原样保留
        val mvhdIn = indexOf(input, "mvhd")
        val mvhdOut = indexOf(out, "mvhd")
        assertArrayEquals(
            input.copyOfRange(mvhdIn, mvhdIn + 108),
            out.copyOfRange(mvhdOut, mvhdOut + 108)
        )
    }

    @Test
    fun nonFastStart_alsoKeepsLength() {
        val ftyp = box("ftyp", "isom".toByteArray() + ByteArray(4))
        val mdat = box("mdat", ByteArray(500) { 7 })
        val mvhd = box("mvhd", ByteArray(64) { 1 })
        val gps = box("\u00A9xyz", "GPS".toByteArray())
        val moov = box("moov", mvhd + box("udta", gps))
        val input = ftyp + mdat + moov

        val src = writeTmp(input, "src2")
        val dst = File.createTempFile("out2", ".mp4").also { it.deleteOnExit() }
        assertTrue(Mp4Sanitizer.sanitize(src, dst))

        val out = dst.readBytes()
        assertEquals(input.size, out.size)
        assertEquals(indexOf(input, "moov"), indexOf(out, "moov"))
    }

    /**
     * moov/udta/meta/ilst 是 iPhone 和大多数 AI 工具（豆包、即梦）导出的元数据位置。
     * meta 是 FullBox，里面结构复杂，任何改动都可能让解码器放弃整个文件。
     * 现在的策略是**完全不碰**：只清同级的 ©xyz，meta 区域逐字节原样保留。
     */
    @Test
    fun metaInsideUdta_isUntouched() {
        val versionFlags = byteArrayOf(0, 0, 0, 0)
        val data = box("data", ByteArray(4) + ByteArray(4) + "林悦".toByteArray(Charsets.UTF_8))
        val item = box("\u00A9nam", ByteArray(4) + data)
        val ilst = box("ilst", item)
        val meta = box("meta", versionFlags + ilst)
        val gps = box("\u00A9xyz", "GPS:39.9,116.4".toByteArray(Charsets.ISO_8859_1))
        val udta = box("udta", meta + gps)
        val mvhd = box("mvhd", ByteArray(100) { (it and 0xFF).toByte() })
        val moov = box("moov", mvhd + udta)
        val mdat = box("mdat", ByteArray(600) { (it % 97).toByte() })
        val input = box("ftyp", "isom".toByteArray() + ByteArray(4)) + moov + mdat

        val src = writeTmp(input, "meta_src")
        val dst = File.createTempFile("meta_out", ".mp4").also { it.deleteOnExit() }
        assertTrue(Mp4Sanitizer.sanitize(src, dst))

        val out = dst.readBytes()
        assertEquals(input.size, out.size)
        assertEquals(indexOf(input, "mdat"), indexOf(out, "mdat"))

        // meta 整段（从 size 头到末尾）必须逐字节原样
        val metaIn = indexOf(input, "meta") - 4
        val metaOut = indexOf(out, "meta") - 4
        val metaLen = meta.size
        assertArrayEquals(
            input.copyOfRange(metaIn, metaIn + metaLen),
            out.copyOfRange(metaOut, metaOut + metaLen)
        )

        // 同级的 GPS 依然要被清掉
        val gpsPos = indexOf(out, "\u00A9xyz")
        assertTrue(gpsPos > 0)
        assertTrue(
            "GPS 内容必须被覆盖",
            out.copyOfRange(gpsPos + 4, gpsPos + 4 + "GPS:39.9,116.4".length).all { it.toInt() == 0 }
        )
    }

    @Test
    fun garbage_returnsFalse() {
        val src = writeTmp(ByteArray(64) { 0x41 }, "junk")
        val dst = File.createTempFile("out3", ".bin").also { it.deleteOnExit() }
        assertEquals(false, Mp4Sanitizer.sanitize(src, dst))
    }
}
