package com.tools.simplecalculator.crypto

/**
 * CVF1 容器格式常量。任何改动都必须同步改 tools/verify_format.py 并重跑验证。
 *
 * ┌──────────── 128 字节 header ────────────┬───────── payload ─────────┐
 * │ 0..120 参与 AEAD 认证（AAD）             │ 64KB 明文块 → +16B tag   │
 * │ 120..128 plainSize（不参与认证，仅提示） │ 每块独立 GCM              │
 * └─────────────────────────────────────────┴──────────────────────────┘
 *
 * 分块 AAD = header[0..120) ‖ counter(4B, 大端) ‖ isLast(1B)
 * 分块 nonce = baseNonce(8B) ‖ counter(4B, 大端)
 *
 * 这样设计的直接收益：
 *  - 改 header 任何一个字节        → AAD 不匹配 → 解密失败
 *  - 改/删/换任意一块密文          → tag 或 counter 不匹配 → 解密失败
 *  - 删掉文件尾部（截断攻击）      → 最后一块 isLast 标志对不上 → 解密失败
 *  - 把 A 文件的块塞进 B 文件      → DEK 不同 → 解密失败
 */
object CvFormat {

    const val MAGIC = "CVF1"
    const val VERSION = 1

    const val HEADER = 128
    const val AAD_LEN = 120
    const val CHUNK = 64 * 1024
    const val META_MAX = 39

    const val O_MAGIC = 0
    const val O_VERSION = 4
    const val O_SPACE = 5
    const val O_FLAGS = 6
    const val O_RESERVED = 7
    const val O_CHUNK = 8
    const val O_BASE_NONCE = 12
    const val O_DEK_NONCE = 20
    const val O_DEK_CT = 32
    const val O_DEK_TAG = 64
    const val O_META_LEN = 80
    const val O_META = 81
    const val O_PLAIN_SIZE = 120

    /** 包 DEK 时使用的 AAD：header[0..32)，此时 dekCt/dekTag 还没写入，不参与 */
    const val DEK_AAD_LEN = 32

    fun chunkNonce(baseNonce: ByteArray, counter: Int): ByteArray {
        val n = ByteArray(NONCE_BYTES)
        System.arraycopy(baseNonce, 0, n, 0, 8)
        Bytes.putInt(n, 8, counter)
        return n
    }

    fun chunkAad(header: ByteArray, counter: Int, last: Boolean): ByteArray {
        require(header.size == HEADER)
        val aad = ByteArray(AAD_LEN + 5)
        System.arraycopy(header, 0, aad, 0, AAD_LEN)
        Bytes.putInt(aad, AAD_LEN, counter)
        aad[AAD_LEN + 4] = if (last) 1 else 0
        return aad
    }
}
