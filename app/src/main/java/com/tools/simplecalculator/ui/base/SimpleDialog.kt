package com.tools.simplecalculator.ui.base

import android.app.Activity
import android.app.Dialog
import android.view.View
import android.view.WindowManager
import com.tools.simplecalculator.R
import com.tools.simplecalculator.databinding.DialogSheetBinding
import com.tools.simplecalculator.databinding.ItemSheetBinding
import com.tools.simplecalculator.databinding.ItemSheetChoiceBinding

/**
 * 自绘对话框。
 *
 * 为什么不用系统 AlertDialog：
 *   AlertDialog 的标题、正文、列表项文字颜色全部来自主题属性
 *   （textColorPrimary / textColorAlertDialogListItem），主题继承链上任何一层
 *   把它改掉（尤其是 DayNight 在深色模式下把 textColorPrimary 变成白色），
 *   结果就是"白底白字、看起来整个弹窗是空的"。
 *   1.0.6 和 1.0.7 两次都栽在这里，所以这次不再赌主题，直接自己画：
 *   布局里的每个字都写死颜色，不依赖任何主题属性。
 */
class SimpleDialog private constructor(private val activity: Activity) {

    private val binding = DialogSheetBinding.inflate(activity.layoutInflater)
    private val dialog = Dialog(activity, R.style.AppDialog)

    private var positiveAction: (() -> Unit)? = null
    private var negativeAction: (() -> Unit)? = null
    private var neutralAction: (() -> Unit)? = null

    fun title(text: CharSequence?): SimpleDialog {
        if (text.isNullOrEmpty()) {
            binding.dTitle.visibility = View.GONE
        } else {
            binding.dTitle.text = text
            binding.dTitle.visibility = View.VISIBLE
        }
        return this
    }

    fun message(text: CharSequence?): SimpleDialog {
        if (text.isNullOrEmpty()) {
            binding.dMessage.visibility = View.GONE
        } else {
            binding.dMessage.text = text
            binding.dMessage.visibility = View.VISIBLE
        }
        return this
    }

    /**
     * 列表项。selected >= 0 时按单选用（右侧打勾）。
     * 点击后先关窗再回调 —— 和 AlertDialog 的 setItems 行为保持一致，
     * 这样调用方不用自己记得 dismiss。
     */
    fun items(
        items: List<CharSequence>,
        selected: Int = -1,
        onPick: (Int) -> Unit
    ): SimpleDialog {
        val inflater = activity.layoutInflater
        items.forEachIndexed { index, label ->
            if (selected >= 0) {
                val row = ItemSheetChoiceBinding.inflate(inflater, binding.dContent, false)
                row.label.text = label
                row.check.visibility = if (index == selected) View.VISIBLE else View.GONE
                row.root.setOnClickListener {
                    dialog.dismiss()
                    onPick(index)
                }
                binding.dContent.addView(row.root)
            } else {
                val row = ItemSheetBinding.inflate(inflater, binding.dContent, false)
                row.root.text = label
                row.root.setOnClickListener {
                    dialog.dismiss()
                    onPick(index)
                }
                binding.dContent.addView(row.root)
            }
        }
        return this
    }

    fun custom(view: View): SimpleDialog {
        binding.dContent.addView(view)
        return this
    }

    fun positive(text: CharSequence, action: (() -> Unit)? = null): SimpleDialog {
        binding.dPositive.text = text
        binding.dPositive.visibility = View.VISIBLE
        positiveAction = action
        return this
    }

    fun negative(text: CharSequence, action: (() -> Unit)? = null): SimpleDialog {
        binding.dNegative.text = text
        binding.dNegative.visibility = View.VISIBLE
        negativeAction = action
        return this
    }

    fun neutral(text: CharSequence, action: (() -> Unit)? = null): SimpleDialog {
        binding.dNeutral.text = text
        binding.dNeutral.visibility = View.VISIBLE
        neutralAction = action
        return this
    }

    fun show(): Dialog {
        binding.dPositive.setOnClickListener {
            dialog.dismiss()
            positiveAction?.invoke()
        }
        binding.dNegative.setOnClickListener {
            dialog.dismiss()
            negativeAction?.invoke()
        }
        binding.dNeutral.setOnClickListener {
            dialog.dismiss()
            neutralAction?.invoke()
        }

        dialog.setContentView(binding.root)
        dialog.setCanceledOnTouchOutside(true)

        val metrics = activity.resources.displayMetrics
        val width = (metrics.widthPixels * 0.88f).toInt()
        val maxHeight = (metrics.heightPixels * 0.80f).toInt()

        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()

        // 内容超高时把 ScrollView 压到上限，让列表能滚，而不是被窗口裁掉
        binding.root.post {
            val total = binding.root.height
            if (total > maxHeight) {
                val chrome = total - binding.dScroll.height
                val target = (maxHeight - chrome).coerceAtLeast(160)
                binding.dScroll.layoutParams = binding.dScroll.layoutParams.also { it.height = target }
                binding.root.requestLayout()
            }
        }
        return dialog
    }

    companion object {
        fun create(activity: Activity): SimpleDialog = SimpleDialog(activity)
    }
}
