package com.nullsec.opticore.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 取景器叠层：构图线、螺旋水平仪、对焦框、锁指示。
 * 只做矢量绘制，不参与像素处理。
 */
class OverlayView(context: Context) : View(context), SensorEventListener {

    var gridMode = 1          // 0 关 / 1 三分 / 2 黄金分割
    var showLevel = true
    var locked = false

    private var focusX = -1f
    private var focusY = -1f
    private var focusT = 0f

    private var roll = 0f
    private var pitch = 0f
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.8f)
        color = Color.argb(90, 255, 255, 255)
    }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = Color.WHITE
    }
    private val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = Color.parseColor("#00E5FF")
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(10f)
        letterSpacing = 0.12f
    }

    init {
        setWillNotDraw(false)
    }

    fun onResume() {
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun onPause() {
        sensorManager.unregisterListener(this)
    }

    fun setFocus(nx: Float, ny: Float) {
        focusX = nx * width
        focusY = ny * height
        focusT = 1f
        invalidate()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        val r = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(r, event.values)
        val o = FloatArray(3)
        SensorManager.getOrientation(r, o)
        roll = Math.toDegrees(o[2].toDouble()).toFloat()
        pitch = Math.toDegrees(o[1].toDouble()).toFloat()
        if (showLevel) invalidate()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** 取景画幅矩形（像素）。设置后网格、水平仪、对焦框都只在框内画。 */
    var frameRect: android.graphics.RectF? = null

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f) return

        // 画幅外的黑边不叠引导线，否则像把网格画到了相框外面
        canvas.save()
        frameRect?.let { canvas.clipRect(it) }

        when (gridMode) {
            1 -> {
                for (i in 1..2) {
                    canvas.drawLine(w * i / 3f, 0f, w * i / 3f, h, line)
                    canvas.drawLine(0f, h * i / 3f, w, h * i / 3f, line)
                }
            }
            2 -> {
                val gx = w * 0.382f
                val gy = h * 0.382f
                canvas.drawLine(gx, 0f, gx, h, line)
                canvas.drawLine(w - gx, 0f, w - gx, h, line)
                canvas.drawLine(0f, gy, w, gy, line)
                canvas.drawLine(0f, h - gy, w, h - gy, line)
            }
        }

        // 螺旋水平仪
        if (showLevel) {
            val cx = w / 2f
            val cy = h / 2f
            val len = dp(120f)
            val ok = abs(roll) < 0.7f && abs(pitch) < 4f
            val p = if (ok) accent else line
            canvas.save()
            canvas.rotate(-roll, cx, cy)
            canvas.drawLine(cx - len / 2, cy, cx - len / 6, cy, p)
            canvas.drawLine(cx + len / 6, cy, cx + len / 2, cy, p)
            canvas.restore()
            canvas.drawCircle(cx, cy, dp(3f), p)
            if (ok) canvas.drawCircle(cx, cy, dp(1.2f), accent)
        }

        // 对焦框
        if (focusX > 0) {
            val half = dp(34f) * (1.25f - 0.25f * focusT)
            // 靠边对焦时框会有一半画到屏幕外，看着像多余的角标；先夹进画面再画
            val cx = focusX.coerceIn(half + dp(2f), w - half - dp(2f))
            val cy = focusY.coerceIn(half + dp(2f), h - half - dp(2f))
            val x0 = cx - half
            val y0 = cy - half
            val x1 = cx + half
            val y1 = cy + half
            val arm = dp(12f)
            val p = if (locked) accent else solid
            canvas.drawLine(x0, y0, x0 + arm, y0, p)
            canvas.drawLine(x0, y0, x0, y0 + arm, p)
            canvas.drawLine(x1, y0, x1 - arm, y0, p)
            canvas.drawLine(x1, y0, x1, y0 + arm, p)
            canvas.drawLine(x0, y1, x0 + arm, y1, p)
            canvas.drawLine(x0, y1, x0, y1 - arm, p)
            canvas.drawLine(x1, y1, x1 - arm, y1, p)
            canvas.drawLine(x1, y1, x1, y1 - arm, p)
        }

        if (locked) {
            canvas.drawText("AE/AF LOCK", dp(16f), dp(28f) + h * 0.5f - dp(90f), text)
        }
        canvas.restore()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    fun tick() {
        if (focusT > 0f) {
            focusT -= 0.12f
            if (focusT < 0f) focusT = 0f
            invalidate()
        }
    }

    fun angleToCenterForTest(): Float = atan2Deg()

    private fun atan2Deg(): Float {
        val v = sin(roll.toDouble()) * cos(pitch.toDouble())
        return (min(1.0, abs(v)) * 100).toFloat()
    }
}