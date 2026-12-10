package com.tools.simplecalculator.ui.lock

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.tools.simplecalculator.R

/**
 * 自绘安全数字键盘。
 *
 * 它挡住的三个具体攻击面（不是"看起来更安全"这种空话）：
 *
 * 1) 第三方输入法
 *    InputMethodService 能拿到每一次按键的 InputConnection 事件，甚至上传。
 *    这里从头到尾没有 EditText、没有 InputConnection、没有 TextWatcher，
 *    输入法进程根本不知道用户按了什么。
 *
 * 2) 无障碍服务（AccessibilityService）
 *    它可以枚举 View 树里的文字节点，把 "1" "2" "3" "4" 读出来。
 *    Canvas 绘制的文字不产生任何节点，再加上 importantForAccessibility = NO，
 *    读屏软件与恶意无障碍服务都拿不到按键内容。
 *
 * 3) 多点同按（多指同时按 4 个数字）
 *    部分锁屏存在"四指同时按下即等于输入 4 位"的绕过，配合失败计数可以做秒破。
 *    这里 pointerCount > 1 直接丢弃整次触摸。
 *
 * 它挡不住的：录屏（已由 FLAG_SECURE 挡）、另一台手机对着屏幕拍、root 后直接读内存。
 */
class SecureKeypadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onDigit(digit: Char)
        fun onBackspace()
        fun onConfirm()
    }

    var listener: Listener? = null

    /** 4 行 × 3 列：1-9、退格、0、确认 */
    private val keys = charArrayOf(
        '1', '2', '3',
        '4', '5', '6',
        '7', '8', '9',
        BACKSPACE, '0', CONFIRM
    )

    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    }

    private val bgColor = ContextCompat.getColor(context, R.color.kp_bg)
    private val textColor = ContextCompat.getColor(context, R.color.kp_text)
    private val dimColor = ContextCompat.getColor(context, R.color.kp_text_dim)
    private val pressedColor = ContextCompat.getColor(context, R.color.kp_pressed)

    private var pressedIndex = -1

    init {
        isClickable = true
        isFocusable = false
        isSoundEffectsEnabled = false          // 关掉点击音：静音环境下的声音也是线索
        isHapticFeedbackEnabled = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val desiredH = (w * 4f / 3f).toInt()   // 4 行 3 列，每格正方形
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bgColor)

        val cw = width / 3f
        val ch = height / 4f
        val radius = minOf(cw, ch) * 0.36f
        textPaint.textSize = minOf(cw, ch) * 0.30f

        for (i in keys.indices) {
            val col = i % 3
            val row = i / 3
            val cx = cw * col + cw / 2f
            val cy = ch * row + ch / 2f

            if (i == pressedIndex) {
                pressPaint.color = pressedColor
                canvas.drawCircle(cx, cy, radius, pressPaint)
            }

            val key = keys[i]
            val label = when (key) {
                BACKSPACE -> "\u232B"     // ⌫
                CONFIRM -> "\u2713"       // ✓
                else -> key.toString()
            }
            textPaint.color = if (key == BACKSPACE || key == CONFIRM) dimColor else textColor

            val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(label, cx, baseline, textPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 多点同按一律丢弃（防"四指齐按"绕过失败计数）
        if (event.pointerCount > 1) {
            if (pressedIndex != -1) {
                pressedIndex = -1
                invalidate()
            }
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedIndex = indexAt(event.x, event.y)
                if (pressedIndex >= 0) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                invalidate()
                return pressedIndex >= 0
            }

            MotionEvent.ACTION_MOVE -> {
                val i = indexAt(event.x, event.y)
                if (i != pressedIndex) {
                    pressedIndex = i
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val i = indexAt(event.x, event.y)
                if (i >= 0 && i == pressedIndex) {
                    dispatch(i)
                    performClick()
                }
                pressedIndex = -1
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                pressedIndex = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun dispatch(i: Int) {
        when (val key = keys[i]) {
            BACKSPACE -> listener?.onBackspace()
            CONFIRM -> listener?.onConfirm()
            else -> listener?.onDigit(key)
        }
    }

    private fun indexAt(x: Float, y: Float): Int {
        if (x < 0f || y < 0f || x >= width || y >= height) return -1
        val cw = width / 3f
        val ch = height / 4f
        val col = (x / cw).toInt().coerceIn(0, 2)
        val row = (y / ch).toInt().coerceIn(0, 3)
        return row * 3 + col
    }

    companion object {
        private const val BACKSPACE = '\b'
        private const val CONFIRM = '\n'
    }
}
