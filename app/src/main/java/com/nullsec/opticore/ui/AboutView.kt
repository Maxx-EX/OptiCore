package com.nullsec.opticore.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** 关于页：只放系统级参数，不放任何营销文案。 */
class AboutView(
    context: Context,
    private val version: String,
    private val onClose: () -> Unit = {}
) : FrameLayout(context) {

    init {
        setBackgroundColor(Color.argb(238, 0, 0, 0))
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(32), dp(48), dp(32), dp(48))
        }
        col.addView(title("OPTI CORE"))
        col.addView(sub("光学核心 · 影像引擎 1.0"))
        col.addView(spacer(28))

        listOf(
            "影像引擎" to "OptiCore 1.0（光学核心）",
            "处理管线" to "OC-Bayer / OC-Fuse / OC-Color / OC-Detail / OC-IO",
            "场景引擎" to "肤色占比自适应 · 人像保肤色 / 物体提鲜",
            "采集域" to "RAW16 · YUV_420_888 · GPU Compute 回退",
            "输出" to "DNG 1.4（LinearRaw）· JPEG",
            "渲染" to "OpenGL ES 3.1 Compute · NEON",
            "录像" to "GL 直通滤镜 · 1080p · 0.5×–2× 回放",
            "作者" to "无定工作室 Null Sector",
            "协议" to "Apache-2.0"
        ).forEach { (k, v) -> col.addView(row(k, v)) }

        col.addView(spacer(24))
        col.addView(sub(version))
        col.addView(spacer(8))
        col.addView(sub("无定 · 无相 · 无定形"))

        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
        })
        setOnClickListener {
            visibility = View.GONE
            onClose()
        }
    }

    private fun title(t: String) = TextView(context).apply {
        text = t
        setTextColor(Color.WHITE)
        textSize = 26f
        letterSpacing = 0.42f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    }

    private fun sub(t: String) = TextView(context).apply {
        text = t
        setTextColor(Color.parseColor("#00E5FF"))
        textSize = 10f
        letterSpacing = 0.2f
        setPadding(0, dp(6), 0, 0)
        typeface = Typeface.MONOSPACE
    }

    private fun row(k: String, v: String) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(9), 0, dp(9))
        addView(TextView(context).apply {
            text = k
            setTextColor(Color.argb(120, 255, 255, 255))
            textSize = 10f
            width = dp(72)
            typeface = Typeface.MONOSPACE
        })
        addView(TextView(context).apply {
            text = v
            setTextColor(Color.argb(225, 255, 255, 255))
            textSize = 11f
            typeface = Typeface.MONOSPACE
        })
    }

    private fun spacer(h: Int) = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(h))
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}