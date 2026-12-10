package com.tools.simplecalculator.security

import android.content.Context
import com.tools.simplecalculator.crypto.Keyring
import com.tools.simplecalculator.data.VaultPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min

/**
 * 双密码路由：一个输入框，两个空间。
 *
 * 三条硬性设计约束，缺一条"合理推诿"就塌了：
 *
 * 1) 两个空间的密码必须互斥（setupBoth 强制校验）。
 *    如果副密码也能开真空间，那"副密码交出去"这件事就没有保护意义。
 *
 * 2) 两个空间都要验，而且并行验。
 *    如果"先验真空间、失败再验假空间"，进真空间会比进假空间快一次 PBKDF2
 *    （约 0.5~1.5 秒）。测一次解锁耗时就能推断出"你现在在哪个空间"，
 *    这是真实的时序侧信道。这里改成两个永远都跑、并行跑，耗时取两者的最大值，
 *    观察者只能得到"解锁大约 1.5 秒"，拿不到任何区分信息。
 *
 * 3) 失败次数必须计入同一个计数器。
 *    如果真假空间各算一套计数，攻击者就能用"副密码试 4 次 + 主密码试 4 次"翻倍爆破。
 */
class PasswordRouter(private val context: Context) {

    sealed interface Outcome {
        /** 命中某个空间。vaultKey 由调用方交给 VaultSession，用完必须抹掉。 */
        data class Unlocked(val spaceId: Int, val vaultKey: ByteArray) : Outcome

        /** 两个空间都没命中。调用方只提示"密码错误"，不能透露存在几个空间。 */
        data object Wrong : Outcome

        /** 一个空间都没初始化过。 */
        data object NotSetUp : Outcome

        /** 连续失败被限速。 */
        data class Throttled(val remainMs: Long) : Outcome
    }

    private val dir: File = VaultPaths.keyringDir(context)
    private val prefs = context.getSharedPreferences("st", Context.MODE_PRIVATE)

    fun hasSpace(spaceId: Int): Boolean = Keyring.exists(dir, spaceId)

    fun hasAnySpace(): Boolean = hasSpace(Keyring.SPACE_REAL) || hasSpace(Keyring.SPACE_DECOY)

    /**
     * 首次初始化：主密码 + 副密码一次性建立。
     * 副密码与主密码相同会被拒绝——相同等于没有假空间。
     */
    fun setupBoth(realPin: CharArray, decoyPin: CharArray) {
        require(realPin.isNotEmpty() && decoyPin.isNotEmpty()) { "密码不能为空" }
        require(!realPin.contentEquals(decoyPin)) { "副密码不能与主密码相同" }
        if (!hasSpace(Keyring.SPACE_REAL)) Keyring.create(dir, Keyring.SPACE_REAL, realPin)
        if (!hasSpace(Keyring.SPACE_DECOY)) Keyring.create(dir, Keyring.SPACE_DECOY, decoyPin)
    }

    fun changePin(spaceId: Int, newPin: CharArray) {
        require(newPin.isNotEmpty())
        // 改密码只重算 salt + verifier，vaultKey 不动，照片不需要重新加密
        Keyring.load(dir, spaceId).changePin(newPin)
    }

    suspend fun route(pin: CharArray): Outcome = withContext(Dispatchers.Default) {
        val remain = throttleRemainMs()
        if (remain > 0L) return@withContext Outcome.Throttled(remain)
        if (pin.isEmpty()) return@withContext Outcome.Wrong
        if (!hasAnySpace()) return@withContext Outcome.NotSetUp

        // 两个空间永远都验、并行验 —— 耗时一致，无法从时间上判断进的是哪个
        val (realOk, decoyOk) = coroutineScope {
            val real = async { verify(Keyring.SPACE_REAL, pin) }
            val decoy = async { verify(Keyring.SPACE_DECOY, pin) }
            real.await() to decoy.await()
        }

        val spaceId = when {
            realOk -> Keyring.SPACE_REAL
            decoyOk -> Keyring.SPACE_DECOY
            else -> {
                onFailure()
                return@withContext Outcome.Wrong
            }
        }

        onSuccess()

        val key = runCatching { Keyring.load(dir, spaceId).vaultKey() }.getOrNull()
            ?: return@withContext Outcome.Wrong

        Outcome.Unlocked(spaceId, key)
    }

    /** 只用于"修改密码前确认旧密码"，不做路由，不泄露另一个空间是否存在。 */
    suspend fun verifyOnly(spaceId: Int, pin: CharArray): Boolean = withContext(Dispatchers.Default) {
        val remain = throttleRemainMs()
        if (remain > 0L) return@withContext false
        val ok = verify(spaceId, pin)
        if (ok) onSuccess() else onFailure()
        ok
    }

    private fun verify(spaceId: Int, pin: CharArray): Boolean = runCatching {
        Keyring.exists(dir, spaceId) && Keyring.load(dir, spaceId).verifyPin(pin)
    }.getOrDefault(false)

    // ---- 失败限速 ----------------------------------------------------------
    // 计数器存在 SharedPreferences 里，看起来"清数据就能重置"。
    // 但清数据会删掉 filesDir 下的 kr_*.bin，而 Keystore 里的包裹密钥还在，
    // 于是 vaultKey 永久解不开 —— 清数据 = 照片全丢。这个计数器实际上是清不掉的。

    private fun throttleRemainMs(): Long {
        val until = prefs.getLong(KEY_LOCK_UNTIL, 0L)
        return (until - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    private fun onFailure() {
        val n = prefs.getInt(KEY_FAILS, 0) + 1
        val editor = prefs.edit().putInt(KEY_FAILS, n)
        if (n >= FREE_ATTEMPTS) {
            val step = (n - FREE_ATTEMPTS).coerceAtMost(6)
            val delay = min(BASE_DELAY_MS shl step, MAX_DELAY_MS)
            editor.putLong(KEY_LOCK_UNTIL, System.currentTimeMillis() + delay)
        }
        editor.apply()
    }

    private fun onSuccess() {
        prefs.edit().putInt(KEY_FAILS, 0).remove(KEY_LOCK_UNTIL).apply()
    }

    companion object {
        private const val KEY_FAILS = "f"
        private const val KEY_LOCK_UNTIL = "u"
        private const val FREE_ATTEMPTS = 5
        private const val BASE_DELAY_MS = 30_000L
        private const val MAX_DELAY_MS = 30L * 60_000L
    }
}
