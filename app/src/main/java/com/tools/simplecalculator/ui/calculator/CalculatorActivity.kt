package com.tools.simplecalculator.ui.calculator

import com.tools.simplecalculator.ui.base.SimpleDialog

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.tools.simplecalculator.BuildConfig
import com.tools.simplecalculator.ui.base.EdgeToEdge
import com.tools.simplecalculator.R
import com.tools.simplecalculator.databinding.ActivityCalculatorBinding
import com.tools.simplecalculator.security.BiometricUnlock
import com.tools.simplecalculator.security.PasswordRouter
import com.tools.simplecalculator.security.SpacePrefs
import com.tools.simplecalculator.security.VaultSession
import com.tools.simplecalculator.ui.setup.SetupActivity
import com.tools.simplecalculator.ui.vault.VaultActivity
import com.tools.simplecalculator.update.UpdateChecker
import com.tools.simplecalculator.update.UpdateUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 伪装外壳。桌面上看到的就是一个普通计算器，没有任何 intent-filter 能把它和别的东西联系起来。
 *
 * 解锁方式：在计算器里输入密码，按 "="。
 *
 * 这里有一个关键的体验/安全权衡，处理不好会露馅：
 *
 *   PBKDF2 两次并行大约要 1~1.5 秒。如果按 "=" 之后才去算密码，
 *   用户会看到"按 = 卡住一秒半"——而真计算器是瞬时的，这就是破绽。
 *
 *   所以顺序必须是：**先立刻算出并显示结果（和真计算器一样快），再在后台试密码**。
 *   密码不对时，用户看到的就是 "1234 = 1234"（真计算器按裸数字再按 = 就是这个结果），
 *   没有任何错误提示、没有抖动、没有延迟差异。
 */
class CalculatorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCalculatorBinding
    private val router by lazy { PasswordRouter(this) }

    private val expr = StringBuilder()

    /**
     * 插入符位置（0..expr.length）。
     *
     * 为什么要它：密码可以是 "007" 这种带前导 0 的，而普通计算器会把 "0" 后面接数字
     * 理解成"替换掉前导 0"，那样用户永远打不出 007，等于把自己锁在门外。
     * 所以这里不再做前导 0 替换 —— 输入什么就是什么；想改中间某一位，
     * 点一下数字区把光标挪过去，退格就删那一位。
     */
    private var caret = 0
    private var resultText = "0"
    private var justEvaluated = false
    private var routing = false

    private val keyListener = CalcKeypadView.Listener { token -> onKey(token) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCalculatorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.pad(binding.root)

        binding.keypad.listener = keyListener
        // 长按 "=" = 指纹解锁（只有开启过才会响应，否则静默无反应，和真计算器长按一样）
        binding.keypad.longPressListener = { if (it == "=") tryBiometric() }
        binding.help.setOnClickListener { showHelpMenu() }
        // 点数字区 = 把光标挪到最近的那个字符间隙
        binding.result.onCaretPick = { idx ->
            if (!justEvaluated) {
                caret = idx
                render()
            }
        }
        clearDisplay()
    }

    override fun onResume() {
        super.onResume()
        // 从保险箱回来时不能残留上一次的输入（那串数字本身就是密码）
        if (routing) return
        clearDisplay()
    }

    // ---- 左上角圆钮：介绍 / 赞助 -------------------------------------------

    /**
     * 计算器上有个"?"是再正常不过的事，所以这个入口不算破绽 —— 但它里面写的是
     * "这是加密保险箱"，谁点谁知道。要不要藏起来由用户决定，默认按用户要求常显。
     */
    private fun showHelpMenu() {
        val items = listOf(
            getString(R.string.help_about),
            getString(R.string.help_repo),
            getString(R.string.help_feedback),
            getString(R.string.help_update),
            getString(R.string.help_sponsor)
        )
        SimpleDialog.create(this)
            .title(getString(R.string.help_menu_title))
            .items(items) { which ->
                when (which) {
                    0 -> showAbout()
                    1 -> showRepo()
                    2 -> showFeedback()
                    3 -> checkUpdate()
                    else -> showSponsor()
                }
            }
            .negative(getString(android.R.string.cancel))
            .show()
    }

    private fun showAbout() {
        val view = layoutInflater.inflate(R.layout.dialog_about, null)
        SimpleDialog.create(this)
            .title(getString(R.string.about_title))
            .custom(view)
            .positive(getString(android.R.string.ok))
            .show()
    }

    private fun showSponsor() {
        val view = layoutInflater.inflate(R.layout.dialog_sponsor, null)
        // 对话框里尺寸有限，二维码扫不动。点一下进全屏大图，再长按保存。
        // 按名字取图而不是 R.drawable.xxx：万一哪天位图又被移出仓库（资源收缩会连引用一起删），
        // 这里会回落到 qr_placeholder，不至于编译不过或运行崩溃。
        view.findViewById<android.view.View>(R.id.qrWechat)?.setOnClickListener {
            openQr(drawableId("qr_wechat"))
        }
        view.findViewById<android.view.View>(R.id.qrAlipay)?.setOnClickListener {
            openQr(drawableId("qr_alipay"))
        }
        SimpleDialog.create(this)
            .custom(view)
            .positive(getString(android.R.string.ok))
            .show()
    }

    /** 按名字取 drawable；开源版没有收款码位图，回落到 qr_placeholder */
    private fun drawableId(name: String): Int {
        val id = resources.getIdentifier(name, "drawable", packageName)
        return if (id != 0) id else resources.getIdentifier("qr_placeholder", "drawable", packageName)
    }

    private fun openQr(resId: Int) {
        startActivity(
            Intent(this, com.tools.simplecalculator.ui.qr.QrActivity::class.java)
                .putExtra(com.tools.simplecalculator.ui.qr.QrActivity.EXTRA_RES, resId)
        )
    }

    // ---- 左上角圆钮里的另外三项：开源仓库 / 反馈邮箱 / 检查更新 ----------------

    /**
     * 开源仓库。
     *
     * 这里只把地址交给系统浏览器，App 自己不下载任何东西 ——
     * 离线版依旧一个网络权限都没有，把"看源码"这件事外包给浏览器是最干净的实现。
     */
    private fun showRepo() {
        SimpleDialog.create(this)
            .title(getString(R.string.repo_title))
            .message(getString(R.string.repo_body))
            .positive(getString(R.string.repo_open)) { openUrl(UpdateChecker.REPO_URL) }
            .negative(getString(android.R.string.cancel))
            .show()
    }

    /**
     * 反馈邮箱。给"发邮件"和"复制邮箱"两条路：
     * 有些人手机上根本没配邮件客户端，只弹一句"没有应用"就断了反馈路径，
     * 所以兜底永远是复制到剪贴板。
     */
    private fun showFeedback() {
        SimpleDialog.create(this)
            .title(getString(R.string.feedback_title))
            .message(getString(R.string.feedback_body))
            .positive(getString(R.string.feedback_send)) { sendFeedbackMail() }
            .neutral(getString(R.string.feedback_copy)) { copyEmail() }
            .negative(getString(android.R.string.cancel))
            .show()
    }

    private fun sendFeedbackMail() {
        val subject = "CalcVault v${BuildConfig.VERSION_NAME} 反馈"
        val uri = Uri.parse("mailto:$FEEDBACK_MAIL?subject=${Uri.encode(subject)}")
        try {
            startActivity(Intent(Intent.ACTION_SENDTO, uri))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.feedback_no_mail, Toast.LENGTH_SHORT).show()
            copyEmail()
        }
    }

    private fun copyEmail() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("email", FEEDBACK_MAIL))
        Toast.makeText(this, R.string.feedback_copied, Toast.LENGTH_SHORT).show()
    }

    /**
     * 检查更新。
     *
     * 离线版（HAS_NET=false）压根没有网络权限，所以这里不是"检查失败"，
     * 而是诚实地告诉用户：本版本不联网，点按钮去下载页看最新版本。
     */
    private fun checkUpdate() {
        if (!BuildConfig.HAS_NET) {
            SimpleDialog.create(this)
                .title(getString(R.string.update_title))
                .message(getString(R.string.update_offline_body, BuildConfig.VERSION_NAME))
                .positive(getString(R.string.update_open_page)) { openUrl(UpdateChecker.PAGE_URL) }
                .negative(getString(android.R.string.cancel))
                .show()
            return
        }

        // 先弹一个"正在检查"，避免用户以为点了没反应
        val dlg = SimpleDialog.create(this)
            .title(getString(R.string.update_title))
            .message(getString(R.string.update_checking))
            .show()

        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { UpdateChecker.check() }
            dlg.dismiss()
            when {
                info == null -> UpdateUi.showFailed(this@CalculatorActivity, null)
                !UpdateChecker.isNewer(info) -> UpdateUi.showLatest(this@CalculatorActivity)
                else -> UpdateUi.showAvailable(this@CalculatorActivity, info)
            }
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- 键盘 --------------------------------------------------------------

    private fun onKey(token: String) {
        when (token) {
            "C" -> clearDisplay()
            "B" -> backspace()
            "=" -> onEquals()
            "+", "-", "*", "/" -> onOperator(token)
            else -> onDigit(token)
        }
    }

    private fun onDigit(digit: String) {
        if (justEvaluated) {
            expr.setLength(0)
            caret = 0
            resultText = "0"
            justEvaluated = false
        }
        if (expr.length >= MAX_LEN) return

        // 注意：这里刻意**不**做"前导 0 被替换"的处理。
        // 计算器惯例是 0 后面接 5 变成 5，但那样 "007" 这种密码就打不出来了，
        // 用户会被自己的密码锁在门外。多打几个 0 无非是显示难看，比打不开强。
        if (digit == ".") {
            val (start, end) = numberSpanAt(caret)
            if (expr.substring(start, end).contains('.')) return
            if (start == end) {
                // 光标正好在某个数字段外面：补成 "0."，和真计算器一样
                expr.insert(caret, "0.")
                caret += 2
                render()
                return
            }
            expr.insert(caret, '.')
            caret += 1
            render()
            return
        }

        expr.insert(caret, digit)
        caret += 1
        render()
    }

    /** 光标所在的数字段（连续的数字与小数点）在 expr 里的范围 */
    private fun numberSpanAt(pos: Int): Pair<Int, Int> {
        var start = pos.coerceIn(0, expr.length)
        while (start > 0 && (expr[start - 1].isDigit() || expr[start - 1] == '.')) start--
        var end = pos.coerceIn(0, expr.length)
        while (end < expr.length && (expr[end].isDigit() || expr[end] == '.')) end++
        return start to end
    }

    private fun onOperator(op: String) {
        if (justEvaluated) {
            expr.setLength(0)
            expr.append(resultText)
            justEvaluated = false
        }
        // 光标停在中间时，运算符一律接到末尾：
        // 往 "12|3" 中间插一个 ×，得到 "12×3" 没问题，但插 + 会变成 "12+3"，
        // 用户以为自己只是"接着算"，结果整串都变了。统一收到末尾最符合直觉。
        caret = expr.length
        if (expr.isEmpty()) {
            if (op == "-") {
                expr.append('-')
                caret = 1
            }
            render()
            return
        }
        // 末尾已经是运算符就替换，避免 "1++2"
        if (expr.last() in OPERATORS) {
            expr.setLength(expr.length - 1)
        }
        expr.append(displayOp(op))
        caret = expr.length
        render()
    }

    private fun backspace() {
        if (justEvaluated) {
            clearDisplay()
            return
        }
        // 删的是光标左边那一位，不是末尾 —— 光标在中间时就能定点改
        if (caret > 0) {
            expr.deleteCharAt(caret - 1)
            caret -= 1
        }
        render()
    }

    // ---- 求值 + 路由 -------------------------------------------------------

    private fun onEquals() {
        val input = expr.toString()
        if (input.isEmpty()) return

        // 第一步：像真计算器一样立刻出结果
        when (val outcome = CalcEngine.evaluate(input)) {
            is CalcEngine.Outcome.Value -> {
                resultText = outcome.text
                binding.result.text = resultText
                binding.expr.text = input
            }
            CalcEngine.Outcome.Error -> {
                resultText = "0"
                binding.result.text = getString(R.string.calc_error)
                binding.expr.text = input
            }
        }
        justEvaluated = true
        caret = expr.length
        binding.result.caretVisible = false

        // 第二步：后台试密码，不影响上面已经画出来的界面
        maybeRoute(input)
    }

    private fun maybeRoute(input: String) {
        if (routing) return
        if (!CalcEngine.looksLikePin(input)) return

        routing = true
        val pin = input.toCharArray()

        lifecycleScope.launch {
            try {
                when (val outcome = router.route(pin)) {
                    is PasswordRouter.Outcome.Unlocked -> {
                        VaultSession.unlock(outcome.spaceId, outcome.vaultKey)
                        outcome.vaultKey.fill(0)      // 副本已进 session，这份立刻抹掉
                        clearDisplay()                // 回到计算器时是干净的 0
                        startActivity(Intent(this@CalculatorActivity, VaultActivity::class.java))
                    }

                    PasswordRouter.Outcome.NotSetUp -> {
                        // 首次使用：输入 4 位以上数字按 = 进入初始化
                        startActivity(Intent(this@CalculatorActivity, SetupActivity::class.java))
                    }

                    else -> Unit   // 密码错 / 被限速：什么都不做，看起来就是一次普通计算
                }
            } finally {
                pin.fill('\u0000')
                routing = false
            }
        }
    }

    /**
     * 指纹解锁入口。三条约束：
     *  1. 没开启过指纹 → 完全静默，不弹任何提示（弹了等于告诉别人"这个计算器有别的功能"）；
     *  2. 指纹失败 / 取消 → 什么都不做，回到计算器界面，用户还可以继续输密码；
     *  3. 指纹成功 → 和输对密码走同一条路，直接进保险箱。
     */
    private fun tryBiometric() {
        if (routing) return
        if (!BiometricUnlock.isSupported() || !SpacePrefs.isBioOn(this)) return

        routing = true
        BiometricUnlock(this).unlock { ok, spaceId, key, _ ->
            routing = false
            if (ok && key != null) {
                VaultSession.unlock(spaceId, key)
                key.fill(0)
                clearDisplay()
                startActivity(Intent(this, VaultActivity::class.java))
            }
        }
    }

    // ---- 显示 --------------------------------------------------------------

    private fun render() {
        val text = expr.toString()
        binding.expr.text = text
        binding.result.text = if (justEvaluated) resultText else text.ifEmpty { "0" }
        binding.result.caret = if (justEvaluated) 0 else caret
        // 空输入时显示的是占位 "0"，这时候光标没有意义，藏起来更像计算器
        binding.result.caretVisible = !justEvaluated && text.isNotEmpty()
    }

    private fun clearDisplay() {
        expr.setLength(0)
        caret = 0
        resultText = "0"
        justEvaluated = false
        binding.expr.text = ""
        binding.result.text = "0"
        binding.result.caret = 0
        binding.result.caretVisible = false
    }

    private fun displayOp(op: String): String = when (op) {
        "*" -> "×"
        "/" -> "÷"
        "-" -> "-"
        else -> op
    }

    private companion object {
        const val MAX_LEN = 24
        const val FEEDBACK_MAIL = "1834235154@qq.com"
        val OPERATORS = charArrayOf('+', '-', '*', '/', '×', '÷')
    }
}
