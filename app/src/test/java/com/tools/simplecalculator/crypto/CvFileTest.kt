package com.tools.simplecalculator.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * CVF1 容器的 JVM 单元测试（不需要真机 / 模拟器）。
 *
 * 运行：./gradlew :app:testDebugUnitTest --tests "com.tools.simplecalculator.crypto.CvFileTest"
 *
 * 这一组用例对应 tools/verify_format.py 的 Python 参考实现，两边必须同时通过。
 * 任何一次格式改动，先改 python 参考实现跑通，再改 Kotlin —— 不要反过来。
 */
class CvFileTest {

    private val dir: File = Files.createTempDirectory("cvf").toFile()
    private val key: ByteArray = Bytes.random(KEY_BYTES)

    private fun roundTrip(plain: ByteArray, spaceId: Int = 0): ByteArray {
        val f = File(dir, "t_${System.nanoTime()}.cvf")
        CvFileWriter.write(f, spaceId, key, "image/jpeg", ByteArrayInputStream(plain))
        val reader = CvFileReader.open(f, spaceId, key)
        return reader.use { r ->
            r.openStream().use { it.readBytes() }
        }
    }

    private fun makeFile(plain: ByteArray, spaceId: Int = 0): File {
        val f = File(dir, "t_${System.nanoTime()}.cvf")
        CvFileWriter.write(f, spaceId, key, "image/jpeg", ByteArrayInputStream(plain))
        return f
    }

    @Test
    fun roundTrip_edgeSizes() {
        val sizes = intArrayOf(0, 1, CvFormat.CHUNK - 1, CvFormat.CHUNK, CvFormat.CHUNK + 1, CvFormat.CHUNK * 3 + 1234)
        for (size in sizes) {
            val plain = ByteArray(size).also { Bytes.random(size).copyInto(it) }
            assertArrayEquals("size=$size", plain, roundTrip(plain))
        }
    }

    @Test
    fun mimeSurvives() {
        val f = makeFile(ByteArray(10))
        CvFileReader.open(f, 0, key).use { assertEquals("image/jpeg", it.mime) }
    }

    @Test(expected = IOException::class)
    fun flippedPayloadByte_isRejected() {
        val plain = ByteArray(CvFormat.CHUNK * 2 + 777)
        val f = makeFile(plain)
        val raw = f.readBytes()
        raw[CvFormat.HEADER + CvFormat.CHUNK + 100] = (raw[CvFormat.HEADER + CvFormat.CHUNK + 100].toInt() xor 1).toByte()
        f.writeBytes(raw)
        CvFileReader.open(f, 0, key).use { it.openStream().use { s -> s.readBytes() } }
    }

    @Test(expected = IOException::class)
    fun flippedHeaderByte_isRejected() {
        val f = makeFile(ByteArray(100))
        val raw = f.readBytes()
        raw[CvFormat.O_BASE_NONCE] = (raw[CvFormat.O_BASE_NONCE].toInt() xor 1).toByte()
        f.writeBytes(raw)
        CvFileReader.open(f, 0, key).use { it.openStream().use { s -> s.readBytes() } }
    }

    @Test
    fun truncatedLastChunk_isRejected() {
        val plain = ByteArray(CvFormat.CHUNK * 2 + 100)
        val f = makeFile(plain)
        val raw = f.readBytes()
        val per = CvFormat.CHUNK + TAG_BYTES
        // 砍掉最后一块：分块数由文件长度反推，新的"最后一块" isLast 标志对不上
        f.writeBytes(raw.copyOf(CvFormat.HEADER + per * 2))
        var failed = false
        try {
            CvFileReader.open(f, 0, key).use { it.openStream().use { s -> s.readBytes() } }
        } catch (e: IOException) {
            failed = true
        }
        assertTrue("截断必须被拒绝", failed)
    }

    @Test
    fun swappedChunks_isRejected() {
        val plain = ByteArray(CvFormat.CHUNK * 2 + 50)
        val f = makeFile(plain)
        val raw = f.readBytes()
        val per = CvFormat.CHUNK + TAG_BYTES
        val c0 = raw.copyOfRange(CvFormat.HEADER, CvFormat.HEADER + per)
        val c1 = raw.copyOfRange(CvFormat.HEADER + per, CvFormat.HEADER + per * 2)
        val swapped = raw.copyOfRange(0, CvFormat.HEADER) + c1 + c0 + raw.copyOfRange(CvFormat.HEADER + per * 2, raw.size)
        f.writeBytes(swapped)
        var failed = false
        try {
            CvFileReader.open(f, 0, key).use { it.openStream().use { s -> s.readBytes() } }
        } catch (e: IOException) {
            failed = true
        }
        assertTrue("换块必须被拒绝", failed)
    }

    @Test
    fun wrongKey_isRejected() {
        val f = makeFile(ByteArray(1000))
        var failed = false
        try {
            CvFileReader.open(f, 0, Bytes.random(KEY_BYTES))
        } catch (e: IOException) {
            failed = true
        }
        assertTrue("错误密钥必须被拒绝", failed)
    }

    @Test
    fun wrongSpace_isRejected() {
        val f = makeFile(ByteArray(1000), spaceId = Keyring.SPACE_DECOY)
        var failed = false
        try {
            CvFileReader.open(f, Keyring.SPACE_REAL, key)
        } catch (e: IOException) {
            failed = true
        }
        assertTrue("假空间文件不能进真空间", failed)
    }
}
