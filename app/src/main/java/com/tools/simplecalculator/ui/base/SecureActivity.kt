package com.tools.simplecalculator.ui.base

import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.tools.simplecalculator.security.SpacePrefs

/**
 * 所有“会显示敏感内容”的界面都必须继承它：VaultActivity / ViewerActivity / SetupActivity。
 * 计算器外壳不需要继承（它没有敏感内容，加了反而会让“计算器”截不了图，显得可疑）。
 *
 * FLAG_SECURE 的真实效果：
 *  1. 系统截屏、录屏、第三方 MediaProjection 抓取 → 得到黑帧；
 *  2. 最近任务（Recents）里的任务缩略图 → 纯黑；
 *  3. 无法被 adb shell screencap 抓到本窗口内容。
 *
 * 它挡不住的东西（必须在设计上认账）：
 *  - 用另一台手机对着屏幕拍照；
 *  - root / 系统级进程直接读内存；
 *  - 无障碍服务（AccessibilityService）读取 View 树文本。
 *
 * 「允许截屏」开关（SpacePrefs.isShotAllowed）：
 *  默认关闭防截屏保护；用户排障时可以临时打开，让系统能截屏/录屏，
 *  用完再关掉即可恢复。切换是即时生效的（clearFlags 立刻生效，不用重建 Activity）。
 *  密码键盘不走这个开关，见 PinPadDialog。
 */
abstract class SecureActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // 必须在 super.onCreate / setContentView 之前设置，避免首帧内容泄露
        applySecureFlag()
        super.onCreate(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        // 从设置页/其他界面回来时同步一次，防止开关被改过但窗口还挂着旧状态
        applySecureFlag()
    }

    override fun onPause() {
        super.onPause()
        // 兜底：个别 ROM 在 onPause 后会重建窗口 surface，按当前开关重新落一次
        applySecureFlag()
    }

    /** 按「允许截屏」开关决定当前窗口要不要挂 FLAG_SECURE。 */
    protected fun applySecureFlag() {
        if (SpacePrefs.isShotAllowed(this)) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
