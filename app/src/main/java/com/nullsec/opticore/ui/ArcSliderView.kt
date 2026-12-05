package com.nullsec.opticore.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 圆弧参数滑杆。沿弧线拖动，线性方向上的误触完全无效，
 * 这是专业相机上「转盘」的手感在触屏上的对应物。
 */
class ArcSliderView(context: Context) : View(context) {

    var label: String = ""
    var valueText: String = ""
    var onValue: ((Float) -> Unit)? = null
    var tickMarks: List<Float> = emptyList()

    private var norm = 0.5f
    private var dragging = false

    private val startAngle = 200f
    private val sweepAngle = 140f

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = Color.argb(70, 255, 255, 255)
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = Color.parseColor("#00E5FF")
        strokeCap = Paint.Cap.ROUND
    }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255)
        textSize = dp(10f)
        letterSpacing = 0.2f
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(20f)
        isFakeBoldText = false
    }

    fun setValue(v: Float, silent: Boolean = true) {
        norm = v.coerceIn(0f, 1f)
        invalidate()
        if (!silent) onValue?.invoke(norm)
    }

    private fun geometry(): Triple<Float, Float, Float> {
        val r = min(width * 0.42f, height * 0.92f)
        return Triple(width / 2f, height * 0.94f, r)
    }

    override fun onDraw(canvas: Canvas) {
        val (cx, cy, r) = geometry()
        val rect = RectF(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(rect, startAngle, sweepAngle, false, arcPaint)

        for (t in tickMarks) {
            val a = Math.toRadians((startAngle + sweepAngle * t).toDouble())
            val x0 = cx + cos(a).toFloat() * (r - dp(7f))
            val y0 = cy + sin(a).toFloat() * (r - dp(7f))
            val x1 = cx + cos(a).toFloat() * (r + dp(1f))
            val y1 = cy + sin(a).toFloat() * (r + dp(1f))
            canvas.drawLine(x0, y0, x1, y1, arcPaint)
        }

        canvas.drawArc(rect, startAngle, sweepAngle * norm, false, activePaint)

        val a = Math.toRadians((startAngle + sweepAngle * norm).toDouble())
        val tx = cx + cos(a).toFloat() * r
        val ty = cy + sin(a).toFloat() * r
        canvas.drawCircle(tx, ty, dp(5.5f), thumb)
        canvas.drawCircle(tx, ty, dp(9f), activePaint)

        canvas.drawText(label, cx, cy - dp(46f), labelPaint.apply { textAlign = Paint.Align.CENTER })
        canvas.drawText(valueText, cx, cy - dp(20f), valuePaint.apply { textAlign = Paint.Align.CENTER })
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val (cx, cy, r) = geometry()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                handle(event.x, event.y, cx, cy, r)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) handle(event.x, event.y, cx, cy, r)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handle(x: Float, y: Float, cx: Float, cy: Float, r: Float) {
        var deg = Math.toDegrees(atan2((y - cy).toDouble(), (x - cx).toDouble())).toFloat()
        if (deg < 0) deg += 360f
        // 允许在弧两端之外继续拖，极端值会被钳住
        if (deg > startAngle + sweepAngle + 30f && deg < 300f) return
        val t = ((deg - startAngle) / sweepAngle).coerceIn(0f, 1f)
        norm = t
        onValue?.invoke(t)
        invalidate()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}