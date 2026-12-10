package com.tools.simplecalculator.ui.vault

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 双指缩放 + 拖动 + 双击放大 + 双指旋转 90° 步进（带过渡动画）。
 *
 * 为什么自己写而不是引 PhotoView：
 *   本项目的硬约束是"依赖只有基础 androidx"，任何一个第三方库都是一个
 *   会被反编译看到、会被供应链投毒的额外攻击面。这套数学只有几十行，不值得引库。
 *
 * 坐标模型（1.0.14 重写，1.0.13 这里写错了）：
 *   图片中心永远落在 (视图中心 + dx, 视图中心 + dy)。
 *   矩阵顺序是：把图片中心移到原点 → 缩放 → 旋转 → 平移到视图中心。
 *   1.0.13 少了第一步，等于把"左上角"当成了"中心"，于是整张图往右下偏了半个屏幕 ——
 *   就是用户截图里"图跑到右下角、左上全黑"的成因。
 *
 * 缩放锚点：
 *   双指捏合时，两指中点下方的那个像素必须钉在原地不动。设焦点 F、图片中心 C，
 *   缩放 f 倍后要满足 C' = F - f(F - C)，即 dx' = (F - C)(1 - f) + f·dx。
 *   这样用户捏住脸放大，脸就一直停在手指下面，不会"跳到胳膊上"。
 *
 * 旋转：
 *   离散 0/90/180/270，累计夹角过阈值翻一格；用 240ms 的动画把角度插值过去，
 *   而不是"啪"地一下跳 90°，避免生硬。动画期间按任意角度的包围盒算 fit，
 *   所以从第一帧到最后一帧都不会有尺寸跳变。
 */
class ZoomImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : AppCompatImageView(context, attrs, defStyle) {

    private var userScale = 1f
    private var dx = 0f
    private var dy = 0f
    private var lastX = 0f
    private var lastY = 0f

    /** 当前显示角度（动画中间态，可能是 37.5 这种小数） */
    private var angle = 0f
    /** 目标角度，只取 0/90/180/270 */
    private var targetRotation = 0
    private var lastAngle = 0f
    private var accumAngle = 0f

    private var animator: ValueAnimator? = null

    /** 拖动松手后的惯性滑行：没有它，放大后拖图是"到点急停"，手感很硬 */
    private var flingAnimator: ValueAnimator? = null
    private var tracker: VelocityTracker? = null
    /** 这一轮手势里出现过第二根手指（捏合/旋转），松手时不该触发惯性 */
    private var wasMulti = false

    // 双指捏合的逐帧基准：上一帧两指中点与间距。
    // 锚定公式需要"上一帧焦点 → 这一帧焦点"，缺了 prevFocus 就只能假设焦点没动，
    // 两指一起平移时画面纹丝不动 —— 用户感觉就是"捏着挪不动、有阻碍"。
    private var prevFocusX = 0f
    private var prevFocusY = 0f
    private var prevDist = 1f

    private val tapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                performClick()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (userScale > 1.05f) {
                    animateZoomTo(1f, baseCx() + dx, baseCy() + dy)
                } else {
                    animateZoomTo(DOUBLE_TAP_SCALE, e.x, e.y)
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        reset()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyMatrix()
    }

    fun currentScale(): Float = userScale

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (tracker == null) tracker = VelocityTracker.obtain()
        tracker?.addMovement(event)

        tapDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 手指一落下就掐掉上一次的惯性，否则会出现"抢方向"的黏滞感
                flingAnimator?.cancel()
                flingAnimator = null
                lastX = event.x
                lastY = event.y
                accumAngle = 0f
                wasMulti = false
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指落下时重置锚点，否则会出现一次跳变；顺手掐掉惯性
                flingAnimator?.cancel()
                flingAnimator = null
                wasMulti = true
                beginPinch(event)
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    handlePinch(event)
                } else if (userScale > 1.001f) {
                    dx += event.x - lastX
                    dy += event.y - lastY
                    lastX = event.x
                    lastY = event.y
                    applyMatrix()
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 抬起一根手指：剩下的那根要重新做基准，否则画面会突然跳一下
                val remain = if (event.actionIndex == 0) 1 else 0
                if (event.pointerCount > remain) {
                    lastX = event.getX(remain)
                    lastY = event.getY(remain)
                }
                accumAngle = 0f
            }

            MotionEvent.ACTION_UP -> {
                tracker?.let {
                    it.computeCurrentVelocity(1000)
                    if (!wasMulti && userScale > 1.001f && event.pointerCount == 1) {
                        fling(it.xVelocity, it.yVelocity)
                    }
                }
                tracker?.recycle()
                tracker = null
            }

            MotionEvent.ACTION_CANCEL -> {
                tracker?.recycle()
                tracker = null
            }

            else -> Unit
        }
        return true
    }

    /**
     * 惯性滑行。
     * 用"位移量 + 逐帧衰减"而不是 OverScroller，是为了复用同一套 dx/dy 钳制逻辑：
     * 每一帧都走 applyMatrix()，撞到边界就自然停住，不会滑出黑边再弹回来。
     */
    private fun fling(vx: Float, vy: Float) {
        val speed = kotlin.math.hypot(vx, vy)
        if (speed < FLING_MIN) return
        val fromX = dx
        val fromY = dy
        // 目标位移 = 速度 × 0.18s，够滑一段但不至于飞出去
        val toX = fromX + vx * FLING_FACTOR
        val toY = fromY + vy * FLING_FACTOR
        flingAnimator?.cancel()
        flingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = FLING_MS
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                val t = it.animatedValue as Float
                dx = fromX + (toX - fromX) * t
                dy = fromY + (toY - fromY) * t
                applyMatrix()
            }
            start()
        }
    }

    /** 双指按下：记下这一帧的焦点与间距，作为后续每帧的锚定基准 */
    private fun beginPinch(e: MotionEvent) {
        prevFocusX = pinchFocusX(e)
        prevFocusY = pinchFocusY(e)
        prevDist = pinchDist(e).coerceAtLeast(1f)
        lastAngle = angleOf(e)
        accumAngle = 0f
    }

    /**
     * 双指缩放 + 双指平移，用"上一帧焦点 → 这一帧焦点"的精确锚定：
     *
     *     C1 = F1 - r·(F0 - C0)        C = 图片中心在视图里的位置，r = 本帧缩放比
     *
     * 展开成 dx 就是：dx1 = fx - cx - r·(prevFocusX - cx - dx)。
     * 一个公式同时覆盖"捏合放大"和"两指一起拖"：
     *   - 间距不变、只有焦点移动时 r = 1，退化成纯平移；
     *   - 焦点不动时退化成绕焦点缩放。
     * 所以两指按住眼睛放大，眼睛会一直钉在手指中点下面。
     *
     * 之前用 ScaleGestureDetector 的 scaleFactor 只能拿到"缩放比"，拿不到焦点位移，
     * 两指一起挪的时候画面完全不动（就是"有阻碍、挪不动"），
     * 而且它的 spanSlop 会让捏合开头一小段没反应（就是"先有那么一点不听使唤"）。
     */
    private fun handlePinch(e: MotionEvent) {
        val dist = pinchDist(e).coerceAtLeast(1f)
        val fx = pinchFocusX(e)
        val fy = pinchFocusY(e)
        val want = (userScale * (dist / prevDist)).coerceIn(MIN_SCALE, MAX_SCALE)
        val r = if (userScale > 0f) want / userScale else 1f

        if (r != 1f || fx != prevFocusX || fy != prevFocusY) {
            val cx = baseCx()
            val cy = baseCy()
            dx = fx - cx - r * (prevFocusX - cx - dx)
            dy = fy - cy - r * (prevFocusY - cy - dy)
            userScale = want
            applyMatrix()
        }
        prevFocusX = fx
        prevFocusY = fy
        prevDist = dist

        // 旋转：累计两指夹角变化，过阈值翻 90°
        val a = angleOf(e)
        var d = a - lastAngle
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        lastAngle = a
        accumAngle += d
        if (abs(accumAngle) >= ROTATE_THRESHOLD) {
            rotateBy(if (accumAngle > 0f) 90 else -90)
            accumAngle = 0f
            // 转完一格重新取基准，否则接下来每一帧都会继续触发
            beginPinch(e)
        }
    }

    /** 两指中点（视图坐标） */
    private fun pinchFocusX(e: MotionEvent): Float {
        if (e.pointerCount < 2) return e.getX(0)
        return (e.getX(0) + e.getX(1)) / 2f
    }

    private fun pinchFocusY(e: MotionEvent): Float {
        if (e.pointerCount < 2) return e.getY(0)
        return (e.getY(0) + e.getY(1)) / 2f
    }

    private fun pinchDist(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 1f
        return hypot(
            (e.getX(1) - e.getX(0)).toDouble(),
            (e.getY(1) - e.getY(0)).toDouble()
        ).toFloat()
    }

    private fun angleOf(e: MotionEvent): Float {
        if (e.pointerCount < 2) return lastAngle
        val x0 = e.getX(0)
        val y0 = e.getY(0)
        val x1 = e.getX(1)
        val y1 = e.getY(1)
        return Math.toDegrees(atan2((y1 - y0).toDouble(), (x1 - x0).toDouble())).toFloat()
    }

    /** 90° 步进旋转，带动画；旋转时保留当前缩放（清掉缩放会让人觉得"被强行复位"） */
    private fun rotateBy(deg: Int) {
        targetRotation = ((targetRotation + deg) % 360 + 360) % 360
        val from = angle
        val to = from + deg
        animator?.cancel()
        animator = ValueAnimator.ofFloat(from, to).apply {
            duration = ROTATE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                angle = it.animatedValue as Float
                applyMatrix()
            }
            start()
        }
    }

    /** 双击缩放：平滑过渡到目标倍数，焦点保持在手指处 */
    private fun animateZoomTo(target: Float, focusX: Float, focusY: Float) {
        val startScale = userScale
        val startDx = dx
        val startDy = dy
        val f = target / startScale
        val cx = baseCx()
        val cy = baseCy()
        val fx = focusX - cx - startDx
        val fy = focusY - cy - startDy
        val endDx = startDx - fx * (f - 1f)
        val endDy = startDy - fy * (f - 1f)

        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ZOOM_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                userScale = startScale + (target - startScale) * t
                dx = startDx + (endDx - startDx) * t
                dy = startDy + (endDy - startDy) * t
                applyMatrix()
            }
            start()
        }
    }

    fun reset() {
        animator?.cancel()
        animator = null
        flingAnimator?.cancel()
        flingAnimator = null
        userScale = 1f
        dx = 0f
        dy = 0f
        angle = 0f
        targetRotation = 0
        accumAngle = 0f
        applyMatrix()
    }

    private fun baseCx(): Float = paddingLeft + (width - paddingLeft - paddingRight) / 2f
    private fun baseCy(): Float = paddingTop + (height - paddingTop - paddingBottom) / 2f

    private fun applyMatrix() {
        val d = drawable ?: return
        val vw = width - paddingLeft - paddingRight
        val vh = height - paddingTop - paddingBottom
        val dw = d.intrinsicWidth
        val dh = d.intrinsicHeight
        if (vw <= 0 || vh <= 0 || dw <= 0 || dh <= 0) return

        // 任意角度下的轴对齐包围盒：0° 退化成 (dw, dh)，90° 正好互换。
        // 用连续角度算而不是"旋转前 / 旋转后"两套，动画中间帧才不会跳尺寸。
        val rad = Math.toRadians(angle.toDouble())
        val ac = abs(cos(rad)).toFloat()
        val asn = abs(sin(rad)).toFloat()
        val boxW = dw * ac + dh * asn
        val boxH = dw * asn + dh * ac
        if (boxW <= 0f || boxH <= 0f) return

        val fit = min(vw / boxW, vh / boxH)
        val k = fit * userScale
        if (k.isNaN() || k <= 0f) return

        val bw = boxW * k
        val bh = boxH * k
        val maxDx = max(0f, (bw - vw) / 2f)
        val maxDy = max(0f, (bh - vh) / 2f)
        dx = dx.coerceIn(-maxDx, maxDx)
        dy = dy.coerceIn(-maxDy, maxDy)

        val cx = baseCx() + dx
        val cy = baseCy() + dy

        // 图片中心 → 原点 → 缩放 → 旋转 → 视图中心(+用户平移)
        val m = Matrix()
        m.postTranslate(-dw / 2f, -dh / 2f)
        m.postScale(k, k)
        m.postRotate(angle)
        m.postTranslate(cx, cy)
        imageMatrix = m
    }

    private companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 5f
        const val DOUBLE_TAP_SCALE = 2.5f
        const val ROTATE_THRESHOLD = 55f
        const val ROTATE_MS = 240L
        const val ZOOM_MS = 220L

        /** 惯性：低于这个速度（px/s）就不滑了，避免"松手还在飘"的错觉 */
        const val FLING_MIN = 320f
        const val FLING_FACTOR = 0.18f
        const val FLING_MS = 340L
    }
}
