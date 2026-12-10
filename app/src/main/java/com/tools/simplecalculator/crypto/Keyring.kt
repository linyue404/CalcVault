package com.tools.simplecalculator.crypto

import java.io.File
import javax.crypto.AEADBadTagException

/**
 * 密钥环：每个"空间"（真空间 / 假空间）一个文件。
 *
 * 布局（148 字节，整数为大端）：
 *   0   magic      4   "CVKR"
 *   4   version    1
 *   5   spaceId    1   0=真空间 1=假空间
 *   6   flags      1
 *   7   reserved   1
 *   8   iterations 4   PBKDF2 迭代次数（以后升级参数时靠它兼容旧数据）
 *  12   salt      16
 *  28   verifier  60   nonce(12) + AES-GCM(PIN 派生密钥, 32 字节零) 的密文(32) + tag(16)
 *  88   vk        60   nonce(12) + AES-GCM(Keystore 密钥, vaultKey) 的密文(32) + tag(16)
 *
 * 三把钥匙各司其职（这是整个方案的安全核心，请务必读懂）：
 *   PIN  ──PBKDF2──▶ PK        只用来解 verifier，证明"你记得密码"，不参与解密照片
 *   Keystore 密钥（不可导出）   解出 vaultKey，是唯一能真正解密照片的东西
 *   vaultKey（32 字节随机）     包裹每个文件的 DEK
 *
 * 为什么不把 vaultKey 用 PK 包起来？
 *   4 位数字密码的搜索空间只有 1e4。PBKDF2 只能把离线爆破从"秒"拖到"小时"，
 *   一旦 vaultKey 绑在 PK 上，拿到文件的人爆破几小时就能全解。
 *   绑在 Keystore 上则不同：密钥在 TEE 里不可导出，拷走文件也解不开。
 *   所以 PIN 的真实职责是"别人拿到你手机后打不开 App"，不是"防离线爆破"。
 */
class Keyring private constructor(
    private val dir: File,
    val spaceId: Int,
    private val salt: ByteArray,
    private val iterations: Int,
    private val verifier: ByteArray,
    private val wrappedVaultKey: ByteArray
) {

    companion object {
        private const val MAGIC = "CVKR"
        private const val VERSION = 1
        private const val SIZE = 148
        private const val O_ITER = 8
        private const val O_SALT = 12
        private const val O_VERIFIER = 28
        private const val O_VK = 88
        private const val VERIFIER_PLAIN = 32

        const val SPACE_REAL = 0
        const val SPACE_DECOY = 1

        fun aliasFor(spaceId: Int): String = "cv_vk_$spaceId"

        private fun fileOf(dir: File, spaceId: Int): File = File(dir, "kr_$spaceId.bin")

        fun exists(dir: File, spaceId: Int): Boolean = fileOf(dir, spaceId).isFile

        /** 首次设置密码：生成 vaultKey 并用 Keystore 包裹，PIN 只负责生成 verifier。 */
        fun create(dir: File, spaceId: Int, pin: CharArray): Keyring {
            dir.mkdirs()

            val salt = Bytes.random(16)
            val vaultKey = Bytes.random(32)
            val pk = Kdf.pbkdf2(pin, salt, Kdf.DEFAULT_ITERATIONS)
            val verifier = try {
                val n = Bytes.random(NONCE_BYTES)
                n + Aead.seal(pk, n, ByteArray(VERIFIER_PLAIN), null)
            } finally {
                Bytes.wipe(pk)
            }

            val wrapped = DeviceKeyStore.wrap(aliasFor(spaceId), vaultKey)
            Bytes.wipe(vaultKey)

            val kr = Keyring(dir, spaceId, salt, Kdf.DEFAULT_ITERATIONS, verifier, wrapped)
            kr.persist()
            return kr
        }

        fun load(dir: File, spaceId: Int): Keyring {
            val f = fileOf(dir, spaceId)
            require(f.isFile) { "keyring not found" }
            val raw = f.readBytes()
            require(raw.size == SIZE) { "keyring corrupted" }
            require(String(raw, 0, 4, Charsets.US_ASCII) == MAGIC) { "bad keyring magic" }
            require(raw[4].toInt() == VERSION) { "unsupported keyring version" }
            require(raw[5].toInt() == spaceId) { "keyring space mismatch" }
            return Keyring(
                dir = dir,
                spaceId = spaceId,
                salt = raw.copyOfRange(O_SALT, O_SALT + 16),
                iterations = Bytes.getInt(raw, O_ITER),
                verifier = raw.copyOfRange(O_VERIFIER, O_VERIFIER + 60),
                wrappedVaultKey = raw.copyOfRange(O_VK, O_VK + 60)
            )
        }
    }

    /** 只验证 PIN：不碰 Keystore，也不返回任何密钥。失败一律返回 false。 */
    fun verifyPin(pin: CharArray): Boolean {
        val pk = Kdf.pbkdf2(pin, salt, iterations)
        return try {
            val plain = Aead.open(
                pk,
                verifier.copyOfRange(0, NONCE_BYTES),
                verifier.copyOfRange(NONCE_BYTES, verifier.size),
                null
            )
            Bytes.eq(plain, ByteArray(VERIFIER_PLAIN))
        } catch (e: AEADBadTagException) {
            false
        } finally {
            Bytes.wipe(pk)
        }
    }

    /** 真正用于解密照片的密钥。调用方用完必须 wipe。 */
    fun vaultKey(): ByteArray = DeviceKeyStore.unwrap(aliasFor(spaceId), wrappedVaultKey)

    /** 改密码：只重算 salt + verifier，已加密的照片不需要重新加密 */
    fun changePin(newPin: CharArray): Keyring {
        val newSalt = Bytes.random(16)
        val pk = Kdf.pbkdf2(newPin, newSalt, iterations)
        val newVerifier = try {
            val n = Bytes.random(NONCE_BYTES)
            n + Aead.seal(pk, n, ByteArray(VERIFIER_PLAIN), null)
        } finally {
            Bytes.wipe(pk)
        }
        val kr = Keyring(dir, spaceId, newSalt, iterations, newVerifier, wrappedVaultKey)
        kr.persist()
        return kr
    }

    private fun persist() {
        dir.mkdirs()
        val out = ByteArray(SIZE)
        System.arraycopy(MAGIC.toByteArray(Charsets.US_ASCII), 0, out, 0, 4)
        out[4] = VERSION.toByte()
        out[5] = spaceId.toByte()
        out[6] = 0
        out[7] = 0
        Bytes.putInt(out, O_ITER, iterations)
        System.arraycopy(salt, 0, out, O_SALT, 16)
        System.arraycopy(verifier, 0, out, O_VERIFIER, 60)
        System.arraycopy(wrappedVaultKey, 0, out, O_VK, 60)

        val target = fileOf(dir, spaceId)
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeBytes(out)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    /** 彻底销毁：删 Keystore 密钥 + 删密钥环文件。照片从此不可解（不可逆！） */
    fun destroy() {
        DeviceKeyStore.delete(aliasFor(spaceId))
        fileOf(dir, spaceId).delete()
    }
}
