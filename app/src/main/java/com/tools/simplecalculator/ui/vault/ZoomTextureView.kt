package com.tools.simplecalculator.ui.vault

import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.TextureView
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 视频画面视图：原始比例（contain）为基准，双指缩放 / 单指拖动 / 双指旋转 90° 步进。
 *
 * 为什么必须自己算比例：
 *   TextureView 不响应 MediaPlayer.setVideoScalingMode —— 那个开关作用在 Surface 的
 *   ANativeWindow crop 上，SurfaceTexture 根本不看它，结果就是纹理被硬拉伸铺满，
 *   竖屏手机放 16:9 视频，人物会被拉成竹竿。
 *
 * 为什么 1.0.14 从"纹理矩阵 setTransform"改成"View 变换"（这是"暂停后手势失灵"的根因）：
 *   TextureView.setTransform() 只是把矩阵交给纹理层，真正的重绘要靠新帧驱动。
 *   播放时每秒几十帧，下一帧就生效；一暂停就没有新帧，屏幕停在旧矩阵画出来的那一帧，
 *   手势算出了新矩阵，画面却一动不动 —— 用户看到的就是"暂停后不能缩放"。
 *   View 的 scaleX/scaleY/rotation/translation 由渲染管线直接合成，改了就重绘，
 *   跟有没有新帧无关，播放和暂停行为一致。
 *
 * 为什么手势不自己接、而要外层转发：
 *   View 一旦被缩放，系统会把触摸事件乘上逆矩阵再交给 onTouchEvent，
 *   此时 event.x 已经不是屏幕上的实际位移了；拿它算缩放比例会被 sx/sy 二次扭曲，
 *   捏起来"忽快忽慢"。而且 contain 缩放后 View 的触摸命中区也跟着缩小，
 *   黑边上的手势会直接丢。所以本 View isClickable=false 完全不接事件，
 *   由外层全屏、未做任何变换的 videoStage 把事件转发进 handleTouch()，
 *   那里拿到的 event.x/y 与 pivotX/pivotY、dx/dy 属于同一套空间。
 *
 * 变换顺序（View 的矩阵 = T·R·S，绕 pivot）：
 *   先把纹理（被拉伸到 view 尺寸）按 s·videoW/vw、s·videoH/vh 缩回原始比例，
 *   再绕中心旋转 angle，最后平移 dx/dy。
 */
class ZoomTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextureView(context, attrs) {

    private var videoW = 0
    private var videoH = 0

    /** 当前显示角度（动画中间态） */
    private var angle = 0f
    /** 目标角度：0 / 90 / 180 / 270 */
    private var targetRotation = 0

    private var userScale = 1f
    private var dx = 0f
    private var dy = 0f

    // 捏合基准：上一帧两指中点与间距。
    // 锚定公式要"上一帧焦点 → 这一帧焦点"，缺了 prevFocus 就只能假设焦点没动，
    // 两指一起平移时画面纹丝不动 —— 用户感觉就是"捏着挪不动、有阻碍"。
    private var pinching = false
    private var prevFocusX = 0f
    private var prevFocusY = 0f
    private var prevDist = 1f

    // 旋转基准
    private var lastAngle = 0f
    private var accumAngle = 0f

    // 拖动 / 点击基准（raw 屏幕坐标）
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var multiTouched = false

    private var animator: ValueAnimator? = null
    /** 松手后的惯性滑行，避免"到点急停"的僵硬手感 */
    private var flingAnimator: ValueAnimator? = null
    private var tracker: VelocityTracker? = null

    /** 旋转变化回调 */
    var onRotationChanged: ((Int) -> Unit)? = null

    /** 单击回调（点画面切换控制条）。手势由外层全屏 stage 转发进来，不靠 OnClickListener */
    var onTap: (() -> Unit)? = null

    init {
        // 必须不可点击：一旦这个 TextureView 自己消费了 DOWN，
        // 系统派发进来的坐标就是"乘过逆变换"的局部坐标，跟 dx/dy 不在一个空间；
        // 而黑边区域又会落到外层 stage 上，两套坐标系混着用必然跳。
        // 所以让它完全不接事件，所有手势统一由外层未变换的 stage 转发。
        isClickable = false
    }

    /** 播放器 onPrepared / onVideoSizeChanged 时调用 */
    fun setVideoSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (w == videoW && h == videoH) return
        videoW = w
        videoH = h
        apply()
    }

    fun resetView() {
        animator?.cancel()
        animator = null
        flingAnimator?.cancel()
        flingAnimator = null
        targetRotation = 0
        angle = 0f
        userScale = 1f
        dx = 0f
        dy = 0f
        accumAngle = 0f
        pinching = false
        // 换了视频、新尺寸还没报到时 apply() 会提前返回，
        // 那就得手动把上一支视频留下的变换清干净，否则新画面会先歪着闪一下
        videoW = 0
        videoH = 0
        scaleX = 1f
        scaleY = 1f
        rotation = 0f
        translationX = 0f
        translationY = 0f
        // 隐藏到"新视频第一帧真的画出来"为止。
        // TextureView 的 SurfaceTexture 会一直留着上一支视频的最后一帧，
        // 这时候 scaleX/scaleY 已经被清成 1，那一帧就会被硬拉伸铺满整屏 ——
        // 就是左右滑切下一个视频时"画面被上下拉长一瞬间"的来源。
        alpha = 0f
        apply()
    }

    /** 视频原始尺寸是否已经拿到（拿到之前 apply() 是空操作，画面比例不可信） */
    fun hasVideoSize(): Boolean = videoW > 0 && videoH > 0

    /** 第一帧真正渲染出来之后调用，把画面显示出来 */
    fun revealFirstFrame() {
        if (alpha < 1f) alpha = 1f
    }

    fun currentRotation(): Int = targetRotation

    fun currentScale(): Float = userScale

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 旋转屏幕后 view 宽高变了，旧变换立刻失效 —— 必须按新尺寸重算，
        // 否则就是"横屏时画面被压成底部一条"的成因。
        apply()
    }

    /**
     * 手势入口。外层 videoStage 是全屏且不参与变换的，触摸命中区不会因为
     * contain 缩放而缩小，所以由它把事件转发到这里。
     */
    fun handleTouch(event: MotionEvent): Boolean {
        if (tracker == null) tracker = VelocityTracker.obtain()
        tracker?.addMovement(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                flingAnimator?.cancel()
                flingAnimator = null
                lastRawX = event.x
                lastRawY = event.y
                downRawX = event.x
                downRawY = event.y
                multiTouched = false
                accumAngle = 0f
                pinching = false
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                flingAnimator?.cancel()
                flingAnimator = null
                multiTouched = true
                beginPinch(event)
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    if (!pinching) beginPinch(event)
                    handlePinch(event)
                } else if (!pinching && userScale > 1.001f) {
                    // 单指拖动：只有放大之后才有意义，原始比例下拖动会让画面跑出黑边
                    dx += event.x - lastRawX
                    dy += event.y - lastRawY
                    lastRawX = event.x
                    lastRawY = event.y
                    apply()
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 抬起一根手指：剩下的那根要重新做基准，否则画面会突然跳一下
                pinching = false
                val remain = if (event.actionIndex == 0) 1 else 0
                if (event.pointerCount > remain) {
                    lastRawX = event.getX(remain)
                    lastRawY = event.getY(remain)
                }
                accumAngle = 0f
            }

            MotionEvent.ACTION_UP -> {
                pinching = false
                val moved = hypot(event.x - downRawX, event.y - downRawY)
                val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
                val tapped = !multiTouched && moved < slop * 2f
                if (tapped) {
                    performClick()
                    onTap?.invoke()
                } else if (!multiTouched && userScale > 1.001f) {
                    tracker?.let {
                        it.computeCurrentVelocity(1000)
                        fling(it.xVelocity, it.yVelocity)
                    }
                }
                tracker?.recycle()
                tracker = null
            }

            MotionEvent.ACTION_CANCEL -> {
                pinching = false
                tracker?.recycle()
                tracker = null
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun beginPinch(e: MotionEvent) {
        pinching = true
        prevFocusX = pinchFocusX(e)
        prevFocusY = pinchFocusY(e)
        prevDist = pinchDist(e).coerceAtLeast(1f)
        lastAngle = pinchAngle(e)
        accumAngle = 0f
    }

    /**
     * 双指缩放 + 双指平移，用"上一帧焦点 → 这一帧焦点"的精确锚定：
     *
     *     C1 = F1 - r·(F0 - C0)        C = 画面中心在视图里的位置，r = 本帧缩放比
     *
     * 展开成 dx 就是：dx1 = fx - cx - r·(prevFocusX - cx - dx)。
     * 间距不变、只有焦点移动时 r = 1，公式退化成纯平移；焦点不动时退化成绕焦点缩放。
     * 一个公式把捏合和两指拖动都覆盖了，所以画面永远跟着手指中点走。
     */
    private fun handlePinch(e: MotionEvent) {
        val dist = pinchDist(e).coerceAtLeast(1f)
        val fx = pinchFocusX(e)
        val fy = pinchFocusY(e)
        val want = (userScale * (dist / prevDist)).coerceIn(MIN_SCALE, MAX_SCALE)
        val r = if (userScale > 0f) want / userScale else 1f

        if (r != 1f || fx != prevFocusX || fy != prevFocusY) {
            val cx = width / 2f
            val cy = height / 2f
            dx = fx - cx - r * (prevFocusX - cx - dx)
            dy = fy - cy - r * (prevFocusY - cy - dy)
            userScale = want
            apply()
        }
        prevFocusX = fx
        prevFocusY = fy
        prevDist = dist

        // 旋转：累计两指夹角变化，过阈值翻 90°
        val a = pinchAngle(e)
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

    /** 90° 步进旋转，带动画 */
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
                apply()
            }
            start()
        }
        onRotationChanged?.invoke(targetRotation)
    }

    // ---- 坐标工具 ---------------------------------------------------------
    //
    // 手势是从外层 videoStage（全屏、未做任何变换）转进来的，所以这里的
    // event.x / event.y 就是 stage 坐标系下的位置，和 pivotX/pivotY、dx/dy
    // 属于同一套空间，可以直接相减、求中点、求夹角。
    //
    // 反过来说：绝对不能让这个 TextureView 自己接事件 —— 它被 scaleX/scaleY
    // 变换过，系统派发时会先乘逆矩阵，拿到的坐标跟 dx/dy 不是一套空间，
    // 混用就会"捏一下跳一下"。这是 1.0.14 之前手感发飘的根因之一。

    /** 两指中点（stage 坐标，与 dx/dy 同空间） */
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
        return hypot((e.getX(1) - e.getX(0)).toDouble(), (e.getY(1) - e.getY(0)).toDouble()).toFloat()
    }

    private fun pinchAngle(e: MotionEvent): Float {
        if (e.pointerCount < 2) return lastAngle
        val ddx = e.getX(1) - e.getX(0)
        val ddy = e.getY(1) - e.getY(0)
        return Math.toDegrees(atan2(ddy.toDouble(), ddx.toDouble())).toFloat()
    }

    /** 惯性滑行：每帧都走 apply()，撞到钳制边界自然停住 */
    private fun fling(vx: Float, vy: Float) {
        if (hypot(vx, vy) < FLING_MIN) return
        val fromX = dx
        val fromY = dy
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
                apply()
            }
            start()
        }
    }

    private fun apply() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return

        // 任意角度的轴对齐包围盒（0° 就是 videoW×videoH，90° 互换），
        // 动画中间帧按连续角度算，不会出现尺寸跳变
        val rad = Math.toRadians(angle.toDouble())
        val ac = abs(cos(rad)).toFloat()
        val asn = abs(sin(rad)).toFloat()
        val boxW = videoW * ac + videoH * asn
        val boxH = videoW * asn + videoH * ac
        if (boxW <= 0f || boxH <= 0f) return

        val s = min(vw / boxW, vh / boxH)
        if (s.isNaN() || s <= 0f) return

        // 纹理被拉伸到 view 尺寸，所以要按 view 尺寸反算两个方向的缩放
        val sx = s * videoW / vw
        val sy = s * videoH / vh
        if (sx <= 0.001f || sy <= 0.001f || sx > 60f || sy > 60f) return

        // 渲染后的包围盒，用于平移钳制
        val bw = boxW * s * userScale
        val bh = boxH * s * userScale
        val maxDx = ((bw - vw) / 2f).coerceAtLeast(0f)
        val maxDy = ((bh - vh) / 2f).coerceAtLeast(0f)
        dx = dx.coerceIn(-maxDx, maxDx)
        dy = dy.coerceIn(-maxDy, maxDy)

        pivotX = vw / 2f
        pivotY = vh / 2f
        scaleX = sx * userScale
        scaleY = sy * userScale
        rotation = angle
        translationX = dx
        translationY = dy
        invalidate()
    }

    private companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 6f

        /** 两指夹角累计到这个度数就翻 90°：太小会误触发，太大转起来费劲 */
        const val ROTATE_THRESHOLD = 55f
        const val ROTATE_MS = 240L
        const val FLING_MIN = 320f
        const val FLING_FACTOR = 0.18f
        const val FLING_MS = 340L
    }
}
