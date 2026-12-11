package com.tools.simplecalculator.ui.calculator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import androidx.appcompat.widget.AppCompatTextView

/**
 * 大号数字显示区，外加一根可点的插入符（文本光标）。
 *
 * 为什么不用 EditText：
 *   EditText 会带出系统输入法、长按选中、复制粘贴菜单，外观也带下划线/光标底色，
 *   而这个界面必须看起来就是个普通计算器。我们要的其实只有两件事 ——
 *   "点一下换位置"和"退格删这个位置"，所以自己画一根竖线就够了。
 *
 * 坐标换算交给 Layout：`getPrimaryHorizontal(offset)` 给出某个字符间隙的 x，
 * 点击则反过来用 `getOffsetForHorizontal` 求出最近的间隙，两者用的是同一套排版数据，
 * 所以点哪儿光标就落哪儿，不会错位。
 */
class CalcDisplayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle
) : AppCompatTextView(context, attrs, defStyleAttr) {

    /** 插入符位置：0..text.length */
    var caret: Int = 0
        set(value) {
            val v = value.coerceIn(0, text?.length ?: 0)
            if (v != field) {
                field = v
                // 挪了位置就重新亮起来，别让用户点在闪烁的暗半拍上以为没生效
                if (caretVisible) startBlink()
                invalidate()
            }
        }

    /** 只有"正在输入"时才显示；按了 = 之后就该藏起来 */
    var caretVisible: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) startBlink() else stopBlink()
            invalidate()
        }

    /** 用户点了某个位置，把"离点击处最近的字符间隙"回调出去 */
    var onCaretPick: ((Int) -> Unit)? = null

    private val caretPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF8A00.toInt()
        strokeWidth = dp(2.4f)
        strokeCap = Paint.Cap.ROUND
    }

    private var caretOn = true

    private val blink = object : Runnable {
        override fun run() {
            caretOn = !caretOn
            invalidate()
            postDelayed(this, 550)
        }
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private fun startBlink() {
        caretOn = true
        removeCallbacks(blink)
        postDelayed(blink, 550)
    }

    private fun stopBlink() {
        removeCallbacks(blink)
        caretOn = true
    }

    override fun onDetachedFromWindow() {
        stopBlink()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!caretVisible || !caretOn) return
        val lay = layout ?: return
        if (lay.lineCount <= 0) return

        val len = text?.length ?: 0
        val x = totalPaddingLeft + lay.getPrimaryHorizontal(caret.coerceIn(0, len))
        val top = totalPaddingTop + lay.getLineTop(0) + dp(3f)
        val bottom = totalPaddingTop + lay.getLineBottom(lay.lineCount - 1) - dp(3f)
        if (bottom > top) canvas.drawLine(x, top, x, bottom, caretPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val lay = layout
            if (lay != null && lay.lineCount > 0) {
                val x = (event.x - totalPaddingLeft + scrollX).coerceAtLeast(0f)
                val idx = lay.getOffsetForHorizontal(0, x).coerceIn(0, text?.length ?: 0)
                startBlink()
                onCaretPick?.invoke(idx)
            }
            performClick()
            return true
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
