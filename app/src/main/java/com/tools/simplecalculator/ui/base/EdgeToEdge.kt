package com.tools.simplecalculator.ui.base

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Android 15（targetSdk 35）起强制 edge-to-edge：内容会画到状态栏和导航栏下面。
 * 不处理的话，计算器显示区会被状态栏压住，键盘底部会被手势条挡住。
 *
 * 这里只在根布局上补 padding：
 *  - API 35+：拿到真实的系统栏高度，补上；
 *  - API 26~34：DecorView 已经自己消费掉了，这里拿到的是 0，不会重复加。
 */
object EdgeToEdge {

    fun pad(view: View) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }
}
