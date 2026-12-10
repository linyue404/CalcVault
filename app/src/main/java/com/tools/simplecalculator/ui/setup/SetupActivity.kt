package com.tools.simplecalculator.ui.setup

import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.tools.simplecalculator.ui.base.EdgeToEdge
import com.tools.simplecalculator.R
import com.tools.simplecalculator.crypto.Keyring
import com.tools.simplecalculator.data.ImportFlow
import com.tools.simplecalculator.data.PhotoImporter
import com.tools.simplecalculator.data.VaultPaths
import com.tools.simplecalculator.databinding.ActivitySetupBinding
import com.tools.simplecalculator.security.PasswordRouter
import com.tools.simplecalculator.ui.base.SecureActivity
import com.tools.simplecalculator.ui.lock.SecureKeypadView
import com.tools.simplecalculator.ui.vault.SystemDeleter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 首次初始化：主密码 → 副密码 → （可选）往副空间放几张照片。
 *
 * 入口不显眼：在计算器里输入 4 位以上数字按 "="，且尚未初始化过，就会进到这里。
 * 这不是"隐藏"，而是"不主动提示"——陌生人不输入 4 位数按 = 就永远看不到这个页面。
 *
 * 为什么必须强制设置副密码：
 *   只有一个密码时，"交出密码"就等于交出全部。两个密码才有推诿空间。
 *   这也是本项目里唯一一条不给"跳过"的步骤。
 */
class SetupActivity : SecureActivity() {

    private enum class Step { MAIN, MAIN_CONFIRM, DECOY, DECOY_CONFIRM, SEED }

    private lateinit var binding: ActivitySetupBinding
    private val router by lazy { PasswordRouter(this) }

    private val buffer = StringBuilder()
    private var step = Step.MAIN
    private var mainPin: CharArray? = null
    private var decoyPin: CharArray? = null
    private var busy = false

    private lateinit var deleter: SystemDeleter

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result -> deleter.onResult(result.resultCode) }

    private val pickLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(20)
    ) { uris -> if (uris.isNotEmpty()) seedDecoy(uris) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.pad(binding.root)
        deleter = SystemDeleter(this, consentLauncher)

        binding.keypad.listener = object : SecureKeypadView.Listener {
            override fun onDigit(digit: Char) {
                if (busy) return
                if (buffer.length < MAX_LEN) {
                    buffer.append(digit)
                    sync()
                }
            }

            override fun onBackspace() {
                if (busy) return
                if (buffer.isNotEmpty()) {
                    buffer.deleteCharAt(buffer.length - 1)
                    sync()
                }
            }

            override fun onConfirm() {
                if (!busy) submit()
            }
        }

        binding.btnPick.setOnClickListener {
            if (busy) return@setOnClickListener
            pickLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnSkip.setOnClickListener { finish() }

        renderStep()
    }

    // ---- 密码录入 ----------------------------------------------------------

    private fun submit() {
        if (buffer.isEmpty()) return
        val pin = buffer.toString().toCharArray()
        clearBuffer()

        when (step) {
            Step.MAIN -> {
                if (pin.size < MIN_LEN) {
                    pin.fill('\u0000')
                    hint(getString(R.string.setup_too_short))
                    return
                }
                mainPin?.fill('\u0000')
                mainPin = pin
                step = Step.MAIN_CONFIRM
                renderStep()
            }

            Step.MAIN_CONFIRM -> {
                val first = mainPin
                if (first == null || !first.contentEquals(pin)) {
                    pin.fill('\u0000')
                    mainPin?.fill('\u0000')
                    mainPin = null
                    step = Step.MAIN
                    renderStep()
                    hint(getString(R.string.setup_mismatch))
                    return
                }
                pin.fill('\u0000')
                step = Step.DECOY
                renderStep()
            }

            Step.DECOY -> {
                if (pin.size < MIN_LEN) {
                    pin.fill('\u0000')
                    hint(getString(R.string.setup_too_short))
                    return
                }
                if (mainPin?.contentEquals(pin) == true) {
                    pin.fill('\u0000')
                    hint(getString(R.string.setup_same))
                    return
                }
                decoyPin?.fill('\u0000')
                decoyPin = pin
                step = Step.DECOY_CONFIRM
                renderStep()
            }

            Step.DECOY_CONFIRM -> {
                val first = decoyPin
                if (first == null || !first.contentEquals(pin)) {
                    pin.fill('\u0000')
                    decoyPin?.fill('\u0000')
                    decoyPin = null
                    step = Step.DECOY
                    renderStep()
                    hint(getString(R.string.setup_mismatch))
                    return
                }
                pin.fill('\u0000')
                create()
            }

            Step.SEED -> Unit
        }
    }

    private fun create() {
        val main = mainPin ?: return
        val decoy = decoyPin ?: return
        busy = true
        hint("")

        lifecycleScope.launch {
            // 两个 Keyring 各自跑一次 PBKDF2（210k 次），必须离开主线程
            val ok = withContext(Dispatchers.Default) {
                runCatching { router.setupBoth(main, decoy) }.isSuccess
            }
            main.fill('\u0000')
            decoy.fill('\u0000')
            mainPin = null
            decoyPin = null
            busy = false

            if (!ok) {
                step = Step.MAIN
                renderStep()
                hint(getString(R.string.setup_failed))
                return@launch
            }

            step = Step.SEED
            renderStep()
        }
    }

    // ---- 往副空间放照片 ----------------------------------------------------

    private fun seedDecoy(uris: List<Uri>) {
        if (busy) return
        busy = true
        binding.btnPick.isEnabled = false
        hint(getString(R.string.setup_importing))

        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = VaultPaths.keyringDir(this@SetupActivity)
                    val key = Keyring.load(dir, Keyring.SPACE_DECOY).vaultKey()
                    try {
                        val importer = PhotoImporter(this@SetupActivity, Keyring.SPACE_DECOY, key)
                        ImportFlow(importer, deleter).run(uris).imported
                    } finally {
                        key.fill(0)
                    }
                }.getOrDefault(0)
            }

            busy = false
            binding.btnPick.isEnabled = true
            hint(getString(R.string.setup_seeded, count))
            finish()
        }
    }

    // ---- 界面 --------------------------------------------------------------

    private fun renderStep() {
        val pinPhase = step != Step.SEED

        binding.dots.visibility = if (pinPhase) View.VISIBLE else View.GONE
        binding.keypad.visibility = if (pinPhase) View.VISIBLE else View.GONE
        binding.btnPick.visibility = if (pinPhase) View.GONE else View.VISIBLE
        binding.btnSkip.visibility = if (pinPhase) View.GONE else View.VISIBLE

        binding.dots.filled = 0

        binding.title.text = when (step) {
            Step.MAIN -> getString(R.string.setup_main_title)
            Step.MAIN_CONFIRM -> getString(R.string.setup_confirm_title)
            Step.DECOY -> getString(R.string.setup_decoy_title)
            Step.DECOY_CONFIRM -> getString(R.string.setup_confirm_title)
            Step.SEED -> getString(R.string.setup_seed_title)
        }
        binding.hint.text = when (step) {
            Step.MAIN -> getString(R.string.setup_main_hint)
            Step.MAIN_CONFIRM -> getString(R.string.setup_confirm_hint)
            Step.DECOY -> getString(R.string.setup_decoy_hint)
            Step.DECOY_CONFIRM -> getString(R.string.setup_confirm_hint)
            Step.SEED -> getString(R.string.setup_seed_hint)
        }
    }

    private fun sync() {
        binding.dots.filled = buffer.length
    }

    private fun hint(text: String) {
        binding.hint.text = text
    }

    private fun clearBuffer() {
        for (i in buffer.indices) buffer.setCharAt(i, '\u0000')
        buffer.setLength(0)
        sync()
    }

    override fun onDestroy() {
        clearBuffer()
        mainPin?.fill('\u0000')
        decoyPin?.fill('\u0000')
        mainPin = null
        decoyPin = null
        super.onDestroy()
    }

    private companion object {
        const val MIN_LEN = 4
        const val MAX_LEN = 8
    }
}
