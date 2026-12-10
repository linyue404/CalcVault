package com.tools.simplecalculator.crypto

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 字节工具。所有随机数都来自 SecureRandom（不是 Random、不是时间戳）。
 */
internal object Bytes {

    private val rng = SecureRandom()

    fun random(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    /** 常量时间比较：避免通过比较耗时反推密码/密钥 */
    fun eq(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    /** 用完即抹。Kotlin/JVM 无法保证 GC 前不被拷贝，但能显著缩短密钥在堆上的存活时间 */
    fun wipe(vararg arrays: ByteArray?) {
        arrays.forEach { it?.fill(0) }
    }

    fun putInt(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v ushr 24).toByte()
        dst[off + 1] = (v ushr 16).toByte()
        dst[off + 2] = (v ushr 8).toByte()
        dst[off + 3] = v.toByte()
    }

    fun putLong(dst: ByteArray, off: Int, v: Long) {
        dst[off] = (v ushr 56).toByte()
        dst[off + 1] = (v ushr 48).toByte()
        dst[off + 2] = (v ushr 40).toByte()
        dst[off + 3] = (v ushr 32).toByte()
        dst[off + 4] = (v ushr 24).toByte()
        dst[off + 5] = (v ushr 16).toByte()
        dst[off + 6] = (v ushr 8).toByte()
        dst[off + 7] = v.toByte()
    }

    fun getInt(src: ByteArray, off: Int): Int =
        ((src[off].toInt() and 0xFF) shl 24) or
            ((src[off + 1].toInt() and 0xFF) shl 16) or
            ((src[off + 2].toInt() and 0xFF) shl 8) or
            (src[off + 3].toInt() and 0xFF)

    fun getLong(src: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (src[off + i].toLong() and 0xFF)
        return v
    }
}
