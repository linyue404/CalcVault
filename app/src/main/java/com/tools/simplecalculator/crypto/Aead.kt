package com.tools.simplecalculator.crypto

import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val KEY_BYTES = 32     // AES-256
internal const val NONCE_BYTES = 12   // GCM 标准 96-bit IV
internal const val TAG_BYTES = 16     // 128-bit tag
private const val TAG_BITS = 128
private const val TRANSFORM = "AES/GCM/NoPadding"

/**
 * 只做一件事：AES-256-GCM 的 seal / open。
 * 直接用 javax.crypto，不引入任何三方加密库。
 *
 * 规则（违反即出现安全漏洞）：
 *  1. 同一个 key 下 nonce 绝不能重复 —— 本项目的 nonce 全部是 SecureRandom 现生成，
 *     或 "8 字节随机前缀 + 4 字节块序号"，不存在复用；
 *  2. 任何"应当保持完整"的内容都要放进 aad，不要只加密不认证；
 *  3. open() 抛 AEADBadTagException 就代表被篡改或密钥错误，必须当作失败处理，不能忽略。
 */
object Aead {

    fun seal(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray?): ByteArray {
        require(key.size == KEY_BYTES) { "key must be 256-bit" }
        require(nonce.size == NONCE_BYTES) { "nonce must be 96-bit" }
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(plain)          // 返回 ciphertext || tag
    }

    fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray?): ByteArray {
        require(key.size == KEY_BYTES)
        require(nonce.size == NONCE_BYTES)
        require(sealed.size >= TAG_BYTES) { "sealed data too short" }
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(sealed)         // 校验失败抛 AEADBadTagException
    }
}
