package com.tools.simplecalculator.ui.calculator

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.tools.simplecalculator.R

/**
 * 桌面图标/名称的动态伪装。
 *
 * 机制：Manifest 里 4 个 activity-alias 指向同一个 CalculatorActivity，
 * 各带一套 icon + label。任何时刻只允许一个 alias 处于 enabled 状态。
 *
 * 两个必须踩对的细节：
 *
 * 1) **先启用新的，再禁用旧的**。
 *    反过来会出现"桌面上一个图标都没有"的瞬间，部分国产桌面（MIUI/ColorOS）
 *    会把这个应用当成"已卸载"并删掉快捷方式，之后只能重装。
 *
 * 2) **必须带 DONT_KILL_APP**。
 *    否则切换瞬间进程被杀，用户会看到闪退。
 *
 * 已知限制（写进产品说明，不要假装没有）：
 *  - 图标刷新依赖桌面实现，个别桌面要等几秒甚至重启才更新；
 *  - 已拖到文件夹/桌面的快捷方式可能保留旧图标；
 *  - 切换后"设置 → 应用信息"里的名称也会跟着变，这是预期行为。
 */
object IconDisguise {

    enum class Skin(val alias: String, val labelRes: Int) {
        CALCULATOR(".alias.Calculator", R.string.disguise_calculator),
        WEATHER(".alias.Weather", R.string.disguise_weather),
        NOTES(".alias.Notes", R.string.disguise_notes),
        SCANNER(".alias.Scanner", R.string.disguise_scanner);

        /**
         * 注意：alias 是 ".alias.Calculator" 这种相对写法。
         * ComponentName(pkg, cls) 的构造函数**不会**帮你展开开头的点，
         * 直接传进去会得到一个不存在的组件名，setComponentEnabledSetting 要么抛
         * IllegalArgumentException、要么静默无效 —— 表现就是"外观切换没反应"。
         * 所以必须拼成全限定名。
         */
        fun component(context: Context): ComponentName =
            ComponentName(context.packageName, context.packageName + alias)
    }

    private const val PREFS = "st"
    private const val KEY_SKIN = "skin"

    fun current(context: Context): Skin {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SKIN, null)
        val byName = Skin.values().firstOrNull { it.name == saved } ?: Skin.CALCULATOR
        // 以 PackageManager 的实际状态为准：用户可能在系统里手动改过
        return if (isEnabled(context, byName)) byName else Skin.CALCULATOR
    }

    fun apply(context: Context, skin: Skin): Boolean {
        val pm = context.packageManager

        // 1) 先开新的
        val enabled = runCatching {
            pm.setComponentEnabledSetting(
                skin.component(context),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        }.isSuccess
        if (!enabled) return false

        // 2) 再关其余的
        for (other in Skin.values()) {
            if (other == skin) continue
            runCatching {
                pm.setComponentEnabledSetting(
                    other.component(context),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        }

        // 3) 回读确认真的生效了，别把"没报错"当成"成功了"
        val applied = runCatching {
            pm.getComponentEnabledSetting(skin.component(context)) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }.getOrDefault(false)

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SKIN, skin.name).apply()
        return applied
    }

    private fun isEnabled(context: Context, skin: Skin): Boolean = runCatching {
        when (context.packageManager.getComponentEnabledSetting(skin.component(context))) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
            // DEFAULT：还没被我们改过，按 manifest 里的声明算
            else -> skin == Skin.CALCULATOR
        }
    }.getOrDefault(false)
}
