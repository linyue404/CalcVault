package com.tools.simplecalculator.security

import android.content.Context

/**
 * 纯界面状态的开关，存在 SharedPreferences 里。
 *
 * 只放"开关位"，绝不放任何密钥 / 密码 / 文件名。
 * 文件名用 "ui"，键名用单字母 —— 这些名字会被文件管理器 / 备份工具看到，
 * 不该出现 mask / hide / fake / bio 这类一眼就能读懂的词。
 */
object SpacePrefs {

    private const val FILE = "ui"
    private const val KEY_MASK = "m"      // 伪装成"数据已损坏"
    private const val KEY_BIO = "b"       // 指纹解锁已开启
    private const val KEY_BIO_SPACE = "bs"
    private const val KEY_SHOT = "s"      // 允许截屏（关掉防截屏）

    private fun sp(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isMasked(context: Context, spaceId: Int): Boolean =
        sp(context).getBoolean(KEY_MASK + spaceId, false)

    fun setMasked(context: Context, spaceId: Int, on: Boolean) {
        sp(context).edit().putBoolean(KEY_MASK + spaceId, on).apply()
    }

    /** 是否开过指纹（不区分空间）。计算器外壳用这个判断"要不要响应长按 = " */
    fun isBioOn(context: Context): Boolean = sp(context).getBoolean(KEY_BIO, false)

    fun isBioEnabled(context: Context, spaceId: Int): Boolean =
        sp(context).getBoolean(KEY_BIO, false) && sp(context).getInt(KEY_BIO_SPACE, -1) == spaceId

    /**
     * 防截屏开关（排障用）。默认 false = 开防截屏。
     * 打开后本 App 的敏感界面允许截屏 / 录屏 / 最近任务缩略图。
     * 只影响 SecureActivity 这一层；密码键盘（PinPadDialog）永远自带 FLAG_SECURE，
     * 不跟着这个开关走 —— 截密码键盘没有任何排障价值，只有泄露价值。
     */
    fun isShotAllowed(context: Context): Boolean = sp(context).getBoolean(KEY_SHOT, false)

    fun setShotAllowed(context: Context, on: Boolean) {
        sp(context).edit().putBoolean(KEY_SHOT, on).apply()
    }

    fun setBio(context: Context, spaceId: Int, on: Boolean) {
        sp(context).edit()
            .putBoolean(KEY_BIO, on)
            .putInt(KEY_BIO_SPACE, if (on) spaceId else -1)
            .apply()
    }
}
