package com.tools.simplecalculator.security

import android.content.Context
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.tools.simplecalculator.R
import com.tools.simplecalculator.crypto.Bytes
import com.tools.simplecalculator.crypto.Keyring
import com.tools.simplecalculator.data.VaultPaths
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 指纹解锁。只做"主空间"一个槽位 —— 假空间不给指纹，否则副密码的意义就少了一半。
 *
 * 关键设计：**不是"验过指纹就放行"，而是"指纹是打开这把钥匙的前提"**。
 *
 *   Keystore 里有一把 setUserAuthenticationRequired(true) 的 AES 密钥 bio（不可导出）。
 *   开启指纹时，用 bio 加密 vaultKey，密文存 b.bin。
 *   解锁时：把 bio 交给 BiometricPrompt，系统在 TEE 里校验指纹通过后才允许 cipher.doFinal()。
 *   也就是说 —— 就算有人改了 App、跳过了指纹弹窗，他拿到的也只是一个 init 失败的 Cipher，
 *   因为"能不能用这把钥匙"由内核/TEE 判定，不由我们的代码判定。
 *
 * 与 PIN 的关系：指纹是**加速器**，不是替代品。指纹失效（换指纹、删锁屏、刷机）时
 * 一律回退到 PIN，并且自动关闭指纹开关 —— 不能让用户因为指纹坏了而进不去自己的照片。
 *
 * 版本：API 28 起才有带 CryptoObject 的 BiometricPrompt；26/27 不提供指纹入口（不降级到
 * 已废弃的 FingerprintManager，那条路在多数 ROM 上不可靠，反而制造"指纹时好时坏"的错觉）。
 */
class BiometricUnlock(private val activity: FragmentActivity) {

    enum class Failure { UNAVAILABLE, CANCELLED, INVALIDATED, ERROR }

    fun interface Callback {
        fun onDone(ok: Boolean, spaceId: Int, vaultKey: ByteArray?, failure: Failure?)
    }

    /** 开启：需要当前已解锁（有 vaultKey），会弹一次指纹确认 */
    fun enable(spaceId: Int, vaultKey: ByteArray, callback: Callback) {
        if (!isSupported()) {
            callback.onDone(false, spaceId, null, Failure.UNAVAILABLE)
            return
        }
        val cipher = try {
            Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, ensureKey()) }
        } catch (e: Exception) {
            callback.onDone(false, spaceId, null, Failure.UNAVAILABLE)
            return
        }

        prompt(cipher) { done ->
            if (!done) {
                callback.onDone(false, spaceId, null, Failure.CANCELLED)
                return@prompt
            }
            val ok = runCatching {
                val sealed = cipher.doFinal(vaultKey)
                val iv = cipher.iv
                val blob = ByteArray(1 + iv.size + sealed.size)
                blob[0] = spaceId.toByte()
                System.arraycopy(iv, 0, blob, 1, iv.size)
                System.arraycopy(sealed, 0, blob, 1 + iv.size, sealed.size)
                fileOf(activity).writeBytes(blob)
                SpacePrefs.setBio(activity, spaceId, true)
            }.isSuccess
            callback.onDone(ok, spaceId, null, if (ok) null else Failure.ERROR)
        }
    }

    /** 解锁：弹指纹 → 用 bio 解出 vaultKey → 与密钥环里的真值比对 */
    fun unlock(callback: Callback) {
        val blob = runCatching { fileOf(activity).readBytes() }.getOrNull()
        if (!isSupported() || blob == null || blob.size < 1 + NONCE + 16) {
            callback.onDone(false, -1, null, Failure.UNAVAILABLE)
            return
        }

        val spaceId = blob[0].toInt()
        val iv = blob.copyOfRange(1, 1 + NONCE)
        val ct = blob.copyOfRange(1 + NONCE, blob.size)

        val cipher = try {
            Cipher.getInstance(TRANSFORM).apply {
                init(Cipher.DECRYPT_MODE, ensureKey(), GCMParameterSpec(128, iv))
            }
        } catch (e: KeyPermanentlyInvalidatedException) {
            // 新增/删除了指纹，或锁屏方式被改：密钥已被系统作废
            disable(activity)
            callback.onDone(false, spaceId, null, Failure.INVALIDATED)
            return
        } catch (e: Exception) {
            disable(activity)
            callback.onDone(false, spaceId, null, Failure.UNAVAILABLE)
            return
        }

        prompt(cipher) { done ->
            if (!done) {
                callback.onDone(false, spaceId, null, Failure.CANCELLED)
                return@prompt
            }
            val key = runCatching { cipher.doFinal(ct) }.getOrNull()
            if (key == null) {
                disable(activity)
                callback.onDone(false, spaceId, null, Failure.INVALIDATED)
                return@prompt
            }

            // 交叉校验：解出来的必须真的等于这个空间的 vaultKey，否则宁可让用户输密码
            val expected = runCatching {
                Keyring.load(VaultPaths.keyringDir(activity), spaceId).vaultKey()
            }.getOrNull()

            if (expected == null || !Bytes.eq(expected, key)) {
                Bytes.wipe(key)
                Bytes.wipe(expected)
                disable(activity)
                callback.onDone(false, spaceId, null, Failure.INVALIDATED)
                return@prompt
            }
            Bytes.wipe(expected)
            callback.onDone(true, spaceId, key, null)
        }
    }

    // ---- 内部 --------------------------------------------------------------

    private fun prompt(cipher: Cipher, onResult: (Boolean) -> Unit) {
        val executor = ContextCompat.getMainExecutor(activity)
        val signal = CancellationSignal()
        // 取消按钮和 onAuthenticationError 可能先后都回调，这里只认第一次
        var finished = false
        val once: (Boolean) -> Unit = { ok ->
            if (!finished) {
                finished = true
                onResult(ok)
            }
        }
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                once(result?.cryptoObject?.cipher === cipher)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                once(false)
            }

            override fun onAuthenticationFailed() {
                // 单次识别失败不结束会话，系统会继续等；这里刻意什么都不做
            }
        }

        runCatching {
            BiometricPrompt.Builder(activity)
                .setTitle(activity.getString(R.string.bio_title))
                .setNegativeButton(
                    activity.getString(android.R.string.cancel),
                    executor
                ) { _, _ -> once(false) }
                .apply {
                    // API 30+ 明确只要"强生物识别"：和上面生成密钥时的 AUTH_BIOMETRIC_STRONG 对齐，
                    // 否则系统可能用弱人脸去验，而弱生物识别根本解不开这把密钥
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setAllowedAuthenticators(
                            android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
                        )
                    }
                }
                .build()
                .authenticate(BiometricPrompt.CryptoObject(cipher), signal, executor, callback)
        }.onFailure { once(false) }
    }

    private fun ensureKey(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val builder = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            // 每次使用都必须过指纹：这是整条链路的安全根
            .setUserAuthenticationRequired(true)
            // 换指纹 / 删指纹 / 改锁屏 → 密钥作废，强制回退密码
            .setInvalidatedByBiometricEnrollment(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(
                0,
                KeyProperties.AUTH_BIOMETRIC_STRONG
            )
        }

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(builder.build())
        return gen.generateKey()
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val ALIAS = "bv"
        private const val NONCE = 12

        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

        private fun fileOf(context: Context): File = File(VaultPaths.root(context), "b.bin")

        fun disable(context: Context) {
            SpacePrefs.setBio(context, -1, false)
            runCatching { fileOf(context).delete() }
            runCatching {
                val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
                if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
            }
        }
    }
}
