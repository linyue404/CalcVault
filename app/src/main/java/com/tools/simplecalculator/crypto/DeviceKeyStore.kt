package com.tools.simplecalculator.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 设备级密钥：真实密钥永远不会以明文出现在文件系统里。
 *
 * 它解决的问题：假设有人把 /data/data/<pkg>/ 整个目录拷走（备份、root 拷贝、取证镜像），
 * 没有 Keystore 里那把不可导出的 AES 密钥，vaultKey 就解不开，照片就是一堆随机字节。
 *
 * 代价（必须提前告知用户）：
 *  - 卸载 App / 恢复出厂 / 换机 → Keystore 条目消失 → 保险箱数据永久无法解密；
 *  - 因此"导出备份"功能要么不做，要么必须用密码独立加密后再导出。
 *
 * 额外好处：改包重签名的"破解版"装不上（签名不同必须卸载），一卸载密钥就没了，
 * 等于从机制上阻断了"装个改版跳过密码"这条路。
 */
object DeviceKeyStore {

    private const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val KEY_SIZE = 256

    /** 返回 iv(12) || ciphertext || tag(16) */
    fun wrap(alias: String, plain: ByteArray): ByteArray {
        val key = getOrCreate(alias)
        val c = Cipher.getInstance(TRANSFORM)
        // 不传 IV：AndroidKeyStore 默认 setRandomizedEncryptionRequired(true)，IV 由 TEE 生成
        c.init(Cipher.ENCRYPT_MODE, key)
        val iv = c.iv
        val sealed = c.doFinal(plain)
        val out = ByteArray(iv.size + sealed.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(sealed, 0, out, iv.size, sealed.size)
        return out
    }

    fun unwrap(alias: String, blob: ByteArray): ByteArray {
        require(blob.size > NONCE_BYTES + TAG_BYTES) { "wrapped blob too short" }
        val key = getOrCreate(alias)
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, NONCE_BYTES))
        return c.doFinal(blob, NONCE_BYTES, blob.size - NONCE_BYTES)
    }

    fun delete(alias: String) {
        runCatching {
            val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
    }

    private fun getOrCreate(alias: String): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(KEY_SIZE)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                // 不要求生物识别：本 App 的解锁是自绘键盘输入密码，不依赖指纹
                .setUserAuthenticationRequired(false)
                .build()
        )
        return gen.generateKey()
    }
}
