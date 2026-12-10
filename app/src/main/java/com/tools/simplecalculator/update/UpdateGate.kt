package com.tools.simplecalculator.update

import android.app.Activity
import android.content.Context
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.tools.simplecalculator.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 自动检查更新的节流闸门。
 *
 * 三条规则，都是为了"不烦人、不暴露"：
 *   1. 6 小时内只查一次 —— 清单就几十字节，但也别每次开保险箱都发请求；
 *   2. 只在解锁之后（VaultActivity）弹窗 —— 计算器界面上弹"发现新版本"等于自曝；
 *   3. 点了"稍后"就安静三天 —— 同一个版本不会天天追着问。
 *
 * 离线版（HAS_NET=false）整段直接短路，一个字节都不发。
 */
object UpdateGate {

    private const val PREFS = "cv_update"
    private const val KEY_LAST = "last_check"
    private const val KEY_SKIP_CODE = "skip_code"
    private const val KEY_SKIP_AT = "skip_at"

    private const val INTERVAL_MS = 6 * 60 * 60 * 1000L      // 6 小时
    private const val SNOOZE_MS = 3 * 24 * 60 * 60 * 1000L   // 3 天

    fun maybePrompt(activity: Activity) {
        if (!BuildConfig.HAS_NET) return
        val owner = activity as? LifecycleOwner ?: return
        val sp = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val now = System.currentTimeMillis()
        if (now - sp.getLong(KEY_LAST, 0L) < INTERVAL_MS) return
        sp.edit().putLong(KEY_LAST, now).apply()

        owner.lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { UpdateChecker.check() } ?: return@launch
            if (!UpdateChecker.isNewer(info)) return@launch

            // 同一版本点过"稍后"，三天内不再打扰
            val skipCode = sp.getInt(KEY_SKIP_CODE, -1)
            val skipAt = sp.getLong(KEY_SKIP_AT, 0L)
            if (skipCode == info.versionCode && now - skipAt < SNOOZE_MS) return@launch

            if (activity.isFinishing || activity.isDestroyed) return@launch
            UpdateUi.showAvailable(activity, info) {
                sp.edit()
                    .putInt(KEY_SKIP_CODE, info.versionCode)
                    .putLong(KEY_SKIP_AT, System.currentTimeMillis())
                    .apply()
            }
        }
    }
}
