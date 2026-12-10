package com.tools.simplecalculator.security

import android.os.SystemClock

/**
 * 解锁后的密钥只活在内存里。
 *
 * 设计要点：
 * - vaultKey 只在这里留一份，页面通过 requireKey() 借用，不各自持有副本。
 * - 空闲超时后自动 lock()，把内存里的 32 字节抹零。
 * - 进程被杀 = 内存清零，下次进入必须重新输密码。
 */
object VaultSession {

    /** 空闲多久自动锁。60 秒：够切出去看一眼消息，不够让别人慢慢翻。 */
    private const val IDLE_TIMEOUT_MS = 60_000L

    @Volatile
    private var vaultKey: ByteArray? = null

    @Volatile
    private var currentSpace: Int = -1

    @Volatile
    private var lastActiveAt: Long = 0L

    val isUnlocked: Boolean get() = vaultKey != null

    val spaceId: Int get() = currentSpace

    fun unlock(spaceId: Int, key: ByteArray) {
        lock()
        vaultKey = key.copyOf()
        currentSpace = spaceId
        touch()
    }

    /** 每次用户交互调用一次，刷新空闲计时。 */
    fun touch() {
        lastActiveAt = SystemClock.elapsedRealtime()
    }

    fun isExpired(): Boolean =
        isUnlocked && SystemClock.elapsedRealtime() - lastActiveAt > IDLE_TIMEOUT_MS

    fun requireKey(): ByteArray = vaultKey ?: throw IllegalStateException("vault is locked")

    fun lock() {
        vaultKey?.fill(0)
        vaultKey = null
        currentSpace = -1
        lastActiveAt = 0L
    }
}
