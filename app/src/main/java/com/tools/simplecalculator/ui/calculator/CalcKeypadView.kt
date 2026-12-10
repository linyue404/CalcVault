package com.tools.simplecalculator.ui.calculator

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.tools.simplecalculator.R

/**
 * 计算器键盘：和 SecureKeypadView 同一套思路（纯 Canvas 绘制、无文本节点、拒绝多点同按）。
 *
 * 为什么外壳也要自绘而不是用一堆 Button：
 *  1. 密码是在这块键盘上敲进去的。只要它由真实 View 组成，无障碍服务就能逐个读出 "1" "2" "3" "4"；
 *  2. Button 自带长按/复制/文本选择语义，全是多余攻击面；
 *  3. 自绘可以让 0 占两格、= 占两行，看起来和系统计算器一模一样。
 */
class CalcKeypadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    fun interface Listener {
        /** token 取值：0-9 . + - * / C B = */
        fun onKey(token: String)
    }

    var listener: Listener? = null

    /**
     * 长按回调。默认只对 "=" 生效 —— 长按 "=" 是隐藏的指纹解锁入口。
     * 为什么放在 "=" 上：它本来就占两行，是唯一"按住不动也不奇怪"的键；
     * 放在数字键上会干扰正常输入（用户按数字时手重一点就会误触）。
     */
    var longPressListener: ((String) -> Unit)? = null
    var longPressToken: String = "="

    private data class Cell(
        val label: String,
        val token: String,
        val row: Int,
        val col: Int,
        val colSpan: Int = 1,
        val rowSpan: Int = 1,
        val op: Boolean = false
    )

    /** 4 列 × 5 行，和 iOS 计算器一致：0 占两格、= 占两行 */
    private val cells = listOf(
        Cell("C", "C", 0, 0), Cell("\u232B", "B", 0, 1),
        Cell("÷", "/", 0, 2, op = true), Cell("×", "*", 0, 3, op = true),

        Cell("7", "7", 1, 0), Cell("8", "8", 1, 1), Cell("9", "9", 1, 2),
        Cell("−", "-", 1, 3, op = true),

        Cell("4", "4", 2, 0), Cell("5", "5", 2, 1), Cell("6", "6", 2, 2),
        Cell("+", "+", 2, 3, op = true),

        Cell("1", "1", 3, 0), Cell("2", "2", 3, 1), Cell("3", "3", 3, 2),
        Cell("=", "=", 3, 3, rowSpan = 2, op = true),

        Cell("0", "0", 4, 0, colSpan = 2),
        Cell(".", ".", 4, 2)
    )

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        // 全键盘统一字重。之前数字用 NORMAL、运算符沿用系统字形，
        // 结果就是"数字细、符号粗"，一眼看出是拼出来的 —— 这是廉价感的主要来源之一。
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val rect = RectF()
    private val density = resources.displayMetrics.density

    private val bgColor = ContextCompat.getColor(context, R.color.calc_bg)
    private val textColor = ContextCompat.getColor(context, R.color.calc_text)
    private val opTextColor = ContextCompat.getColor(context, R.color.calc_op_text)
    private val numBg = ContextCompat.getColor(context, R.color.key_num_bg)
    private val fnBg = ContextCompat.getColor(context, R.color.key_fn_bg)
    private val numBgPressed = ContextCompat.getColor(context, R.color.key_num_bg_pressed)
    private val opBg = ContextCompat.getColor(context, R.color.key_op_bg)
    private val opBgPressed = ContextCompat.getColor(context, R.color.key_op_bg_pressed)

    private var pressedCell: Cell? = null
    private var downAt = 0L

    init {
        isClickable = true
        isFocusable = false
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val desired = (w * 5f / 4f).toInt()
        setMeasuredDimension(w, resolveSize(desired, heightMeasureSpec))
    }

    /**
     * 所有按键画成同一套圆角方块：同样的圆角、同样的间距、同样的字号、同样的字重。
     *
     * 之前是"数字裸字 + 运算符实心圆"，两套视觉语言混在一起，
     * 屏幕上就有大有小、有粗有细。现在统一成一种块，只靠颜色区分功能：
     *   数字  = 浅灰底深字
     *   功能键 = 稍深的灰底深字
     *   运算符 = 橙色底白字
     */
    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bgColor)

        val cw = width / 4f
        val ch = height / 5f
        val unit = minOf(cw, ch)
        // 字号只跟"一格"的大小有关，和键占几格无关 —— 所以 0 和 = 的字跟别的键一样大
        textPaint.textSize = unit * 0.34f
        val radius = unit * 0.30f

        for (cell in cells) {
            rectOf(cell, rect)

            val pressed = cell === pressedCell
            fillPaint.color = when {
                cell.op && pressed -> opBgPressed
                cell.op -> opBg
                pressed -> numBgPressed
                cell.token == "C" || cell.token == "B" -> fnBg
                else -> numBg
            }
            canvas.drawRoundRect(rect, radius, radius, fillPaint)

            textPaint.color = if (cell.op) opTextColor else textColor
            val baseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(cell.label, rect.centerX(), baseline, textPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount > 1) {
            if (pressedCell != null) {
                pressedCell = null
                invalidate()
            }
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedCell = cellAt(event.x, event.y)
                downAt = SystemClock.uptimeMillis()
                if (pressedCell != null) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                invalidate()
                return pressedCell != null
            }

            MotionEvent.ACTION_MOVE -> {
                val c = cellAt(event.x, event.y)
                if (c !== pressedCell) {
                    pressedCell = c
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val c = cellAt(event.x, event.y)
                if (c != null && c === pressedCell) {
                    val long = SystemClock.uptimeMillis() - downAt >= LONG_PRESS_MS
                    if (long && c.token == longPressToken && longPressListener != null) {
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        longPressListener?.invoke(c.token)
                    } else {
                        listener?.onKey(c.token)
                    }
                    performClick()
                }
                pressedCell = null
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                pressedCell = null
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

    private fun rectOf(cell: Cell, out: RectF) {
        val cw = width / 4f
        val ch = height / 5f
        // 统一的键间距：所有键都往里收同样的距离，视觉上才会整齐
        val pad = 4f * density
        out.set(
            cell.col * cw + pad,
            cell.row * ch + pad,
            (cell.col + cell.colSpan) * cw - pad,
            (cell.row + cell.rowSpan) * ch - pad
        )
    }

    private companion object {
        const val LONG_PRESS_MS = 550L
    }

    private fun cellAt(x: Float, y: Float): Cell? {
        for (cell in cells) {
            rectOf(cell, rect)
            if (rect.contains(x, y)) return cell
        }
        return null
    }
}
