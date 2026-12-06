package com.nullsec.opticore.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.nullsec.opticore.core.UpdateInfo
import kotlin.math.roundToInt

/**
 * 有新版时弹的那张卡。
 *
 * 刻意不用 AlertDialog：系统对话框边角、字体、按钮全是它的样子，
 * 和 App 里这套黑玻璃放在一起像两个应用。
 */
class UpdateDialog(ctx: Context) : FrameLayout(ctx) {

    var onUpdate: (() -> Unit)? = null
    var onLater: (() -> Unit)? = null
    var onIgnore: (() -> Unit)? = null

    private lateinit var card: LinearLayout
    private lateinit var scrim: View
    private lateinit var verLabel: TextView
    private lateinit var title: TextView
    private lateinit var meta: TextView
    private lateinit var notesBox: LinearLayout
    private lateinit var bar: Bar
    private lateinit var stateText: TextView
    private lateinit var primary: TextView
    private lateinit var secondaryRow: LinearLayout
    private lateinit var progressBox: LinearLayout

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun fdp(v: Float): Float = v * resources.displayMetrics.density

    init {
        visibility = View.GONE
        isClickable = true

        scrim = View(context).apply { setBackgroundColor(0xCC000000.toInt()) }
        addView(scrim, LayoutParams(-1, -1))

        card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = fdp(24f)
                setColor(Look.p.surfacePlus)
                setStroke(dp(1), Look.p.stroke)
            }
            setPadding(dp(22), dp(20), dp(22), dp(16))
            elevation = fdp(24f)
        }
        addView(
            card,
            LayoutParams(-1, -2, Gravity.CENTER).apply {
                marginStart = dp(26)
                marginEnd = dp(26)
            }
        )

        // 标签行
        val labelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = TextView(context).apply {
            text = "UPDATE"
            setTextColor(0xFF041014.toInt())
            textSize = 9.5f
            letterSpacing = 0.20f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                colors = intArrayOf(Look.p.accent, if (Look.p.isDark) 0xFF7CF7FF.toInt() else 0xFF4FC3D4.toInt())
                cornerRadius = fdp(6f)
            }
        }
        labelRow.addView(badge)
        verLabel = TextView(context).apply {
            setTextColor(Look.p.textSoft)
            textSize = 10f
            letterSpacing = 0.14f
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), 0, 0, 0)
        }
        labelRow.addView(verLabel)
        card.addView(labelRow)

        title = TextView(context).apply {
            setTextColor(Look.p.text)
            textSize = 21f
            letterSpacing = -0.01f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, dp(12), 0, 0)
        }
        card.addView(title)

        meta = TextView(context).apply {
            setTextColor(Look.p.textSoft)
            textSize = 10.5f
            letterSpacing = 0.10f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(meta)

        notesBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, dp(4))
        }
        card.addView(notesBox)

        progressBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, dp(6))
        }
        bar = Bar(context)
        progressBox.addView(bar, LinearLayout.LayoutParams(-1, dp(6)))
        stateText = TextView(context).apply {
            setTextColor(Look.p.textSoft)
            textSize = 10.5f
            letterSpacing = 0.08f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(10), 0, 0)
        }
        progressBox.addView(stateText)
        card.addView(progressBox)

        primary = TextView(context).apply {
            text = "立即更新"
            setTextColor(0xFF041014.toInt())
            textSize = 13f
            letterSpacing = 0.16f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                colors = intArrayOf(Look.p.accent, if (Look.p.isDark) 0xFF9BFBFF.toInt() else 0xFF59CBDD.toInt())
                cornerRadius = fdp(14f)
            }
            setOnClickListener { onUpdate?.invoke() }
        }
        card.addView(primary, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(18) })

        secondaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val later = TextView(context).apply {
            text = "稍后"
            setTextColor(Look.p.textDim)
            textSize = 11.5f
            letterSpacing = 0.14f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { onLater?.invoke() }
        }
        secondaryRow.addView(later, LinearLayout.LayoutParams(0, -2, 1f))

        val ignore = TextView(context).apply {
            text = "忽略此版本"
            setTextColor(Look.p.textSoft)
            textSize = 11.5f
            letterSpacing = 0.14f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { onIgnore?.invoke() }
        }
        secondaryRow.addView(ignore, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(secondaryRow)

        val tip = TextView(context).apply {
            text = "忽略后此版本不会再打扰，下个版本仍会提示"
            setTextColor(Look.p.textSoft)
            textSize = 9.5f
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            alpha = 0.75f
            setPadding(0, dp(2), 0, 0)
        }
        card.addView(tip)
    }

    fun bind(info: UpdateInfo) {
        verLabel.text = "v${info.versionName}"
        title.text = "有新版本可用"
        val mb = if (info.sizeBytes > 0) "%.1f MB".format(info.sizeBytes / 1048576.0) else "—"
        meta.text = "${info.date.ifEmpty { "—" }} · $mb · 多线程下载"
        notesBox.removeAllViews()
        info.notes.take(6).forEach { n ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, 0)
            }
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Look.p.accent)
                }
            }
            row.addView(dot, LinearLayout.LayoutParams(dp(4), dp(4)).apply {
                topMargin = dp(7)
                marginEnd = dp(10)
            })
            row.addView(TextView(context).apply {
                text = n
                setTextColor(Look.p.textDim)
                textSize = 12.5f
                setLineSpacing(dp(3).toFloat(), 1f)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            notesBox.addView(row)
        }
        setProgressState(false)
        bar.progress = 0f
    }

    private fun setProgressState(busy: Boolean) {
        progressBox.visibility = if (busy) View.VISIBLE else View.GONE
        primary.visibility = if (busy) View.GONE else View.VISIBLE
        secondaryRow.visibility = if (busy) View.GONE else View.VISIBLE
    }

    fun showCard() {
        visibility = View.VISIBLE
        scrim.alpha = 0f
        card.alpha = 0f
        card.scaleX = 0.93f
        card.scaleY = 0.93f
        card.translationY = fdp(18f)
        scrim.animate().alpha(1f).setDuration(200).start()
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
            .setDuration(300).setInterpolator(DecelerateInterpolator()).start()
    }

    fun dismiss() {
        card.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(160).start()
        scrim.animate().alpha(0f).setDuration(180).withEndAction { visibility = View.GONE }.start()
    }

    fun startDownload() {
        setProgressState(true)
        bar.progress = 0f
        stateText.text = "正在连接…"
    }

    fun setProgress(done: Long, total: Long, speedBps: Long) {
        if (total > 0) bar.progress = (done.toFloat() / total).coerceIn(0f, 1f)
        val d = done / 1048576.0
        val t = total / 1048576.0
        val pct = if (total > 0) (done * 100 / total) else 0
        val sp = when {
            speedBps >= 1048576 -> "%.1f MB/s".format(speedBps / 1048576.0)
            speedBps >= 1024 -> "%.0f KB/s".format(speedBps / 1024.0)
            else -> "—"
        }
        stateText.text = if (total > 0) "%.1f / %.1f MB · %d%% · %s".format(d, t, pct, sp)
        else "%.1f MB · %s".format(d, sp)
    }

    fun setStatus(text: String) {
        stateText.text = text
    }

    fun failBack() {
        setProgressState(false)
        primary.text = "重试"
    }

    /** 细进度条：底槽 + 渐变填充 + 头部一段高光，静止时也不难看。 */
    class Bar(ctx: Context) : View(ctx) {
        var progress = 0f
            set(v) {
                field = v.coerceIn(0f, 1f)
                invalidate()
            }

        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val box = RectF()
        private var anim = 0f

        init {
            val a = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1400
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener {
                    anim = it.animatedValue as Float
                    invalidate()
                }
            }
            a.start()
        }

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val h = height.toFloat()
            box.set(0f, 0f, width.toFloat(), h)
            p.shader = null
            p.color = if (Look.p.isDark) 0x2EFFFFFF else 0x1F000000
            canvas.drawRoundRect(box, h / 2, h / 2, p)

            val w = width * progress
            if (w > 0f) {
                box.set(0f, 0f, w, h)
                p.shader = LinearGradient(
                    0f, 0f, width.toFloat(), 0f,
                    intArrayOf(Look.p.accent, if (Look.p.isDark) 0xFF9BFBFF.toInt() else 0xFF59CBDD.toInt()),
                    null, Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(box, h / 2, h / 2, p)

                // 头部一点流光，进度在动的时候才亮
                val headX = w
                p.shader = null
                p.color = 0x66FFFFFF
                canvas.drawCircle(headX - h, h / 2, h * 0.55f, p)
                p.color = Color.WHITE
                p.alpha = ((0.18f + 0.22f * anim) * 255).roundToInt().coerceIn(0, 255)
                canvas.drawCircle(headX - h, h / 2, h * 0.9f, p)
                p.alpha = 255
            }
            p.shader = null
        }
    }
}