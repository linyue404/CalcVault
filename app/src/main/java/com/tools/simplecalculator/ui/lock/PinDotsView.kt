package com.tools.simplecalculator.ui.lock

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.tools.simplecalculator.R

/**
 * 密码点阵指示器（只显示"输入了几位"，不显示具体数字）。
 * 同样用 Canvas 绘制，不产生文本节点。
 */
class PinDotsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var slotCount: Int = 6
        set(value) {
            field = value.coerceIn(4, 12)
            requestLayout()
            invalidate()
        }

    var filled: Int = 0
        set(value) {
            field = value.coerceIn(0, slotCount)
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val accent = ContextCompat.getColor(context, R.color.kp_accent)
    private val dim = ContextCompat.getColor(context, R.color.kp_text_dim)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val desired = (56 * density).toInt()
        setMeasuredDimension(w, resolveSize(desired, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val r = 5f * density
        val gap = 18f * density
        val total = slotCount * r * 2 + (slotCount - 1) * gap
        var x = (width - total) / 2f + r
        val cy = height / 2f

        for (i in 0 until slotCount) {
            paint.color = if (i < filled) accent else dim
            paint.style = if (i < filled) Paint.Style.FILL else Paint.Style.STROKE
            canvas.drawCircle(x, cy, r, paint)
            x += r * 2 + gap
        }
    }
}
