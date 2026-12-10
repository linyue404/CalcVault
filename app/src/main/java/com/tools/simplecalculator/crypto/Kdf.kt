package com.tools.simplecalculator.crypto

import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 密码 → 密钥。用系统自带的 PBKDF2WithHmacSHA256，不引三方库。
 *
 * 迭代次数说明：210000 次在中端机上约 0.6~1.2 秒，是可接受的上限。
 * 但要清楚：4~6 位纯数字密码的搜索空间只有 1e4~1e6，
 * PBKDF2 只能把"离线爆破"从秒级拖到小时级，拖不到"不可能"。
 * 真正让离线爆破失效的是 Keyring 里的 Keystore 包裹（见 DeviceKeyStore）。
 */
object Kdf {

    const val DEFAULT_ITERATIONS = 210_000
    private const val KEY_BITS = 256

    fun pbkdf2(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec)
                .encoded
        } finally {
            spec.clearPassword()
        }
    }
}
