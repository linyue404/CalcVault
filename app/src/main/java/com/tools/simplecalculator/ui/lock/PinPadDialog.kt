package com.tools.simplecalculator.ui.lock

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.fragment.app.DialogFragment
import com.tools.simplecalculator.databinding.ViewPinBinding

/**
 * 密码输入弹窗（设置密码 / 改密码 / 危险操作二次确认）。
 *
 * 关键点：PIN 只在进程内存里以 CharArray 传递，不走 Intent、不走 Bundle、
 * 不转成 String（String 不可抹除，会留在堆里等 GC）。
 */
class PinPadDialog : DialogFragment() {

    /** 回调拿到的是 CharArray，调用方用完必须 fill('\u0000')。 */
    var onPin: ((CharArray) -> Unit)? = null

    var titleText: CharSequence? = null

    /** 期望位数，只影响点阵显示与最大长度，不参与校验。 */
    var slotCount: Int = 6

    private var _binding: ViewPinBinding? = null
    private val binding get() = _binding!!

    private val buffer = StringBuilder()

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

        // 弹窗也要防截屏：设置密码这一刻的屏幕最不该被录
        dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        binding.title.text = titleText ?: ""
        binding.dots.slotCount = slotCount

        binding.keypad.listener = object : SecureKeypadView.Listener {
            override fun onDigit(digit: Char) {
                if (buffer.length < slotCount) {
                    buffer.append(digit)
                    sync()
                }
            }

            override fun onBackspace() {
                if (buffer.isNotEmpty()) {
                    buffer.deleteCharAt(buffer.length - 1)
                    sync()
                }
            }

            override fun onConfirm() {
                if (buffer.isEmpty()) return
                val pin = buffer.toString().toCharArray()
                clearBuffer()
                sync()
                onPin?.invoke(pin)
            }
        }
    }

    private fun sync() {
        binding.dots.filled = buffer.length
    }

    private fun clearBuffer() {
        for (i in buffer.indices) buffer.setCharAt(i, '\u0000')
        buffer.setLength(0)
    }

    override fun onDestroyView() {
        clearBuffer()
        _binding?.keypad?.listener = null
        _binding = null
        super.onDestroyView()
    }
}
