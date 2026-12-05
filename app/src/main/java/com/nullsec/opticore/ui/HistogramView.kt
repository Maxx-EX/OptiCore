package com.nullsec.opticore.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** RGB 波形 + 亮度直方图。数据来自取景器离屏回读，不额外开流。 */
class HistogramView(context: Context) : View(context) {

    private var bins = IntArray(1024)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val lineR = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 92, 92)
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
    }
    private val lineG = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 92, 255, 140)
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
    }
    private val lineB = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 92, 170, 255)
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
    }
    private val baseline = Paint().apply {
        color = Color.argb(40, 255, 255, 255)
        strokeWidth = dp(0.6f)
    }

    fun setBins(b: IntArray) {
        bins = b
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawLine(0f, h / 2f, w, h / 2f, baseline)

        var peak = 1
        for (i in 4 until 252) if (bins[i] > peak) peak = bins[i]
        for (i in 260 until 508) if (bins[i] > peak) peak = bins[i]
        for (i in 516 until 764) if (bins[i] > peak) peak = bins[i]
        if (peak < 8) return

        val path = Path()
        path.moveTo(0f, h)
        for (i in 0 until 256) {
            val x = w * i / 255f
            val v = (bins[768 + i].toFloat() / peak).coerceAtMost(1f)
            path.lineTo(x, h - v * h * 0.95f)
        }
        path.lineTo(w, h)
        path.close()
        canvas.drawPath(path, fill)

        drawChannel(canvas, 0, lineR, w, h, peak)
        drawChannel(canvas, 256, lineG, w, h, peak)
        drawChannel(canvas, 512, lineB, w, h, peak)
    }

    private fun drawChannel(canvas: Canvas, base: Int, p: Paint, w: Float, h: Float, peak: Int) {
        val path = Path()
        for (i in 0 until 256) {
            val x = w * i / 255f
            val v = (bins[base + i].toFloat() / peak).coerceAtMost(1f)
            val y = h - v * h * 0.95f
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, p)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}