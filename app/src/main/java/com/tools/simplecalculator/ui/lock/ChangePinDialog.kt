package com.tools.simplecalculator.ui.lock

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.tools.simplecalculator.R
import com.tools.simplecalculator.databinding.ViewPinBinding
import com.tools.simplecalculator.security.PasswordRouter
import com.tools.simplecalculator.security.VaultSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 修改当前空间的密码。
 *
 * 为什么不用"回调 + 外部持有状态"的写法：
 *   改密码要连续输入三次（旧 / 新 / 再新），中间任何一次转屏、任何一次被系统回收，
 *   外部 Activity 持有的中间态就没了，用户会看到"输完旧密码突然回到第一步"。
 *   这里把三态状态机放在 DialogFragment 自己身上，视图重建不影响流程。
 *
 * 改密码不重新加密照片：
 *   PIN 只用来解 Keyring 里的 verifier，真正的 vaultKey 是被 Keystore 包着的。
 *   改密码 = 用新 PIN 重算 salt + verifier，wrappedVaultKey 原封不动。
 *   所以 3000 张照片的改密码操作是毫秒级的，而不是几十分钟。
 */
class ChangePinDialog : DialogFragment() {

    private enum class Step { OLD, NEW, CONFIRM }

    private var step = Step.OLD
    private var oldPin: CharArray? = null
    private var newPin: CharArray? = null
    private val buffer = StringBuilder()
    private var busy = false

    private var _binding: ViewPinBinding? = null
    private val binding get() = _binding!!

    var onChanged: (() -> Unit)? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        super.onCreateDialog(savedInstanceState).apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = ViewPinBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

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
        render()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onDestroy() {
        super.onDestroy()
        clearBuffer()
        oldPin?.fill('\u0000')
        newPin?.fill('\u0000')
        oldPin = null
        newPin = null
    }

    private fun submit() {
        if (buffer.isEmpty()) return
        val pin = buffer.toString().toCharArray()
        clearBuffer()

        when (step) {
            Step.OLD -> checkOld(pin)
            Step.NEW -> {
                if (pin.size < MIN_LEN) {
                    pin.fill('\u0000')
                    toast(R.string.pin_too_short)
                    return
                }
                newPin?.fill('\u0000')
                newPin = pin
                step = Step.CONFIRM
                render()
            }
            Step.CONFIRM -> {
                val first = newPin
                if (first == null || !first.contentEquals(pin)) {
                    pin.fill('\u0000')
                    newPin?.fill('\u0000')
                    newPin = null
                    step = Step.NEW
                    render()
                    toast(R.string.pin_mismatch)
                    return
                }
                pin.fill('\u0000')
                commit(pin = first)
            }
        }
    }

    private fun checkOld(pin: CharArray) {
        busy = true
        render()

        lifecycleScope.launch {
            val ok = withContext(Dispatchers.Default) {
                runCatching {
                    PasswordRouter(requireContext()).verifyOnly(VaultSession.spaceId, pin)
                }.getOrDefault(false)
            }
            busy = false

            if (ok) {
                oldPin?.fill('\u0000')
                oldPin = pin
                step = Step.NEW
                render()
            } else {
                pin.fill('\u0000')
                render()
                toast(R.string.pin_wrong)
            }
        }
    }

    private fun commit(pin: CharArray) {
        busy = true
        render()

        lifecycleScope.launch {
            val ok = withContext(Dispatchers.Default) {
                runCatching {
                    PasswordRouter(requireContext()).changePin(VaultSession.spaceId, pin)
                    true
                }.getOrDefault(false)
            }
            pin.fill('\u0000')
            newPin = null
            oldPin?.fill('\u0000')
            oldPin = null
            busy = false

            if (!isAdded) return@launch
            if (ok) {
                toast(R.string.pin_changed)
                onChanged?.invoke()
                dismissAllowingStateLoss()
            } else {
                step = Step.OLD
                render()
                toast(R.string.pin_change_failed)
            }
        }
    }

    private fun render() {
        if (_binding == null) return
        binding.title.setText(
            when (step) {
                Step.OLD -> R.string.pin_old_title
                Step.NEW -> R.string.pin_new_title
                Step.CONFIRM -> R.string.pin_confirm_title
            }
        )
        binding.dots.filled = buffer.length
        binding.dots.slotCount = SLOT
        binding.keypad.isEnabled = !busy
    }

    private fun sync() {
        if (_binding == null) return
        binding.dots.filled = buffer.length
    }

    private fun clearBuffer() {
        for (i in 0 until buffer.length) buffer.setCharAt(i, '\u0000')
        buffer.setLength(0)
    }

    private fun toast(resId: Int) {
        if (isAdded) Toast.makeText(requireContext(), resId, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val MIN_LEN = 4
        const val MAX_LEN = 12
        const val SLOT = 12
    }
}
