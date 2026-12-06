package com.nullsec.opticore.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/**
 * 一条细滑杆：轨道 2dp、滑块 9dp，没有原生 SeekBar 那种大圆thumb和两端留白。
 * 面板里那些需要"连续可调"的参数（美颜强度）用它，档位式的还是 chip。
 */
class LineSlider(ctx: Context) : View(ctx) {

    var min = 0f
    var max = 1f
    var value = 0.4f
        set(v) {
            field = v.coerceIn(min, max)
            invalidate()
        }

    /** 拖动过程中回调（用于实时预览），松手再回调 onCommit。 */
    var onMove: ((Float) -> Unit)? = null
    var onCommit: ((Float) -> Unit)? = null

    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG)
    private var downX = 0f
    private var dragging = false

    init {
        isClickable = true
        track.strokeWidth = dp(2f)
        track.strokeCap = Paint.Cap.ROUND
        fill.strokeWidth = dp(2f)
        fill.strokeCap = Paint.Cap.ROUND
        knob.style = Paint.Style.FILL
        setPadding(dp(4f).toInt(), 0, dp(4f).toInt(), 0)
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    fun refreshColors() {
        track.color = Look.p.stroke
        fill.color = Look.p.accent
        knob.color = Look.p.accent
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, dp(34f).toInt())
    }

    private fun x0() = paddingLeft + dp(6f)
    private fun x1() = width - paddingRight - dp(6f)

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        val a = x0()
        val b = x1()
        if (b <= a) return
        track.color = Look.p.stroke
        fill.color = Look.p.accent
        knob.color = Look.p.accent
        canvas.drawLine(a, cy, b, cy, track)
        val t = ((value - min) / (max - min).coerceAtLeast(1e-6f)).coerceIn(0f, 1f)
        val px = a + (b - a) * t
        if (px > a) canvas.drawLine(a, cy, px, cy, fill)
        knob.alpha = if (isEnabled) 255 else 110
        canvas.drawCircle(px, cy, dp(5f), knob)
        // 中心一圈底色，让滑块看起来是"空心描边"，跟按钮的细线语言一致
        knob.color = Look.p.surface
        canvas.drawCircle(px, cy, dp(2.2f), knob)
    }

    private fun apply(x: Float) {
        val a = x0()
        val b = x1()
        if (b <= a) return
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        val v = min + (max - min) * t
        value = v
        onMove?.invoke(v)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                apply(e.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                apply(e.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    onCommit?.invoke(value)
                }
                return true
            }
        }
        return super.onTouchEvent(e)
    }
}