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
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 专业模式专属面板：底部升起的一张哑光卡片。
 *
 * 和设置面板分开是有原因的——设置是低频、一堆开关；专业参数是高频、每次
 * 拍摄都在动的东西。混在一张列表里，找一个 ISO 要滚三屏。
 *
 * 交互：
 *  - 顶部把手 / 标题区按住往下拖，超过阈值（或快速下拉）即关闭，否则弹回
 *  - 点遮罩关闭
 *  - 四个分组横向切换，下划线带动画
 */
class ProPanel(context: Context) : FrameLayout(context) {

    interface Host {
        fun proNorm(key: String): Float
        fun proText(key: String): String
        fun proSet(key: String, t: Float)
        fun proOn(key: String): Boolean
        fun proTap(key: String)
        fun proSummary(): String
        fun proOpenSettings()
        fun proReset()
    }

    var host: Host? = null
    var onClosed: (() -> Unit)? = null

    private class Group(
        val name: String,
        val sliders: List<Pair<String, String>>,
        val toggles: List<Pair<String, String>>
    )

    private val groups = listOf(
        Group(
            "曝光",
            listOf("EV" to "曝光补偿", "ISO" to "感光度", "S" to "快门速度"),
            listOf("M" to "手动曝光", "ZEB" to "斑马纹")
        ),
        Group(
            "色彩",
            listOf("WB" to "色温"),
            listOf("HZ" to "雾天去雾")
        ),
        Group(
            "对焦",
            listOf("F" to "手动对焦"),
            listOf("AFL" to "对焦锁定", "PEAK" to "峰值辅助")
        ),
        // DNG 归设置面板的「处理域」，多帧（含 1/3/5/8F 与 HDR）归「多帧堆栈」，
        // 这里只留拍摄时要当场拧的两个量，避免同一个开关三处出现。
        Group(
            "画质",
            listOf("DN" to "降噪", "SH" to "成片锐化"),
            emptyList()
        )
    )

    private lateinit var scrim: View
    private lateinit var sheet: LinearLayout
    private lateinit var titleRow: LinearLayout
    private lateinit var tabBar: ProTabBar
    private lateinit var content: FrameLayout
    private lateinit var scroll: ScrollView
    private lateinit var summary: TextView
    private var index = 0
    private var built = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun fdp(v: Float): Float = v * resources.displayMetrics.density

    init {
        visibility = View.GONE
        setBackgroundColor(Color.TRANSPARENT)

        scrim = View(context).apply {
            setBackgroundColor(0xB3000000.toInt())
            alpha = 0f
            setOnClickListener { hide() }
        }
        addView(scrim, LayoutParams(-1, -1))

        sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Look.p.surfacePlus)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    fdp(26f), fdp(26f), fdp(26f), fdp(26f), 0f, 0f, 0f, 0f
                )
                setColor(Look.p.surfacePlus)
            }
            setPadding(0, dp(8), 0, dp(10))
            elevation = fdp(18f)
        }
        addView(
            sheet,
            LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
        )

        // 顶部把手
        val handle = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = fdp(3f)
                setColor(if (Look.p.isDark) 0x40FFFFFF else 0x33000000)
            }
        }
        sheet.addView(handle, LinearLayout.LayoutParams(dp(42), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8)
        })

        // 标题区：PRO 徽标 + 标题 + 当前参数摘要
        titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(14), dp(10))
        }
        val badge = TextView(context).apply {
            text = "PRO"
            setTextColor(0xFF041014.toInt())
            textSize = 10f
            letterSpacing = 0.18f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                colors = intArrayOf(Look.p.accent, if (Look.p.isDark) 0xFF7CF7FF.toInt() else 0xFF4FC3D4.toInt())
                cornerRadius = fdp(7f)
            }
        }
        titleRow.addView(badge, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })

        val titles = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(TextView(context).apply {
            text = "专业模式"
            setTextColor(Look.p.text)
            textSize = 15f
            letterSpacing = 0.06f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        summary = TextView(context).apply {
            setTextColor(Look.p.textSoft)
            textSize = 9.5f
            letterSpacing = 0.10f
            typeface = Typeface.MONOSPACE
            text = "—"
            setPadding(0, dp(2), 0, 0)
        }
        titles.addView(summary)
        titleRow.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))

        val close = TextView(context).apply {
            text = "✕"
            setTextColor(Look.p.textDim)
            textSize = 15f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Look.p.chip)
            }
            setOnClickListener { hide() }
        }
        titleRow.addView(close, LinearLayout.LayoutParams(dp(30), dp(30)))
        sheet.addView(titleRow)

        tabBar = ProTabBar(context, groups.map { it.name })
        tabBar.onPick = { i -> select(i) }
        sheet.addView(tabBar, LinearLayout.LayoutParams(-1, dp(38)))

        content = FrameLayout(context)
        scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(content, ViewGroup.LayoutParams(-1, -2))
        }
        sheet.addView(scroll, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(14), dp(6), dp(14), dp(4))
        })

        // 底部操作条
        val footRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(4), dp(16), dp(2))
        }
        footRow.addView(footButton("完整设置") { host?.proOpenSettings() }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        footRow.addView(footButton("复位参数") { host?.proReset() }, LinearLayout.LayoutParams(0, dp(40), 1f))
        sheet.addView(footRow)

        // 下拉关闭手势挂在标题区（含把手）：这里没有滚动冲突
        attachDrag()
        select(0, false)
    }

    private fun footButton(text: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(Look.p.text)
            textSize = 11f
            letterSpacing = 0.12f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = fdp(12f)
                setColor(Look.p.chip)
                setStroke(fdp(1f).toInt().coerceAtLeast(1), Look.p.stroke)
            }
            setOnClickListener { onClick() }
        }

    private fun attachDrag() {
        var startY = 0f
        var tracking = false
        val tracker = VelocityTracker.obtain()

        val listener = OnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = e.rawY
                    tracking = true
                    tracker.clear()
                    tracker.addMovement(e)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!tracking) return@OnTouchListener false
                    tracker.addMovement(e)
                    val dy = (e.rawY - startY).coerceAtLeast(0f)
                    sheet.translationY = dy
                    scrim.alpha = (1f - (dy / fdp(420f))).coerceIn(0f, 1f)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!tracking) return@OnTouchListener false
                    tracking = false
                    tracker.addMovement(e)
                    tracker.computeCurrentVelocity(1000)
                    val vy = tracker.yVelocity
                    val dy = sheet.translationY
                    v.performClick()
                    if (dy > fdp(110f) || vy > 900f) hide() else springBack()
                    true
                }
                else -> false
            }
        }
        titleRow.setOnTouchListener(listener)
    }

    private fun springBack() {
        val from = sheet.translationY
        ValueAnimator.ofFloat(from, 0f).apply {
            duration = 240
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                sheet.translationY = it.animatedValue as Float
                scrim.alpha = (1f - (sheet.translationY / fdp(420f))).coerceIn(0f, 1f)
            }
            start()
        }
    }

    private fun select(i: Int, animate: Boolean = true) {
        index = i
        tabBar.selected = i
        buildGroup()
        if (animate) {
            content.alpha = 0f
            content.translationY = fdp(10f)
            content.animate().alpha(1f).translationY(0f).setDuration(180).start()
        }
    }

    private fun buildGroup() {
        content.removeAllViews()
        val g = groups[index]
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        g.sliders.forEach { (key, name) ->
            val s = ProSlider(context, key, name)
            s.valueText = host?.proText(key) ?: "—"
            s.value = host?.proNorm(key) ?: 0.5f
            s.onChange = { t ->
                host?.proSet(key, t)
                s.valueText = host?.proText(key) ?: s.valueText
                refreshSummary()
            }
            col.addView(s, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        val lab = TextView(context).apply {
            text = "开关"
            setTextColor(Look.p.textSoft)
            textSize = 9f
            letterSpacing = 0.20f
            typeface = Typeface.MONOSPACE
            setPadding(dp(4), dp(10), 0, dp(6))
        }
        col.addView(lab)

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        g.toggles.forEach { (key, name) ->
            val on = host?.proOn(key) ?: false
            val chip = TextView(context).apply {
                text = name
                setTextColor(if (on) Look.p.accent else Look.p.textDim)
                textSize = 10.5f
                letterSpacing = 0.10f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = GradientDrawable().apply {
                    cornerRadius = fdp(13f)
                    setColor(if (on) Look.p.accentSoft else Look.p.chip)
                    if (on) setStroke(dp(1), Look.p.accent)
                }
                setOnClickListener {
                    host?.proTap(key)
                    buildGroup()
                    refreshSummary()
                }
            }
            row.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        val wrap = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row, ViewGroup.LayoutParams(-2, -2))
        }
        col.addView(wrap)

        content.addView(col, FrameLayout.LayoutParams(-1, -2))
    }

    fun refresh() {
        built = true
        summary.text = host?.proSummary() ?: "—"
        buildGroup()
    }

    private fun refreshSummary() {
        summary.text = host?.proSummary() ?: "—"
    }

    fun show() {
        if (visibility == View.VISIBLE) {
            refresh()
            return
        }
        refresh()
        visibility = View.VISIBLE
        bringToFront()
        post {
            val h = if (sheet.height > 0) sheet.height.toFloat()
            else resources.displayMetrics.heightPixels * 0.6f
            sheet.translationY = h
            scrim.alpha = 0f
            scrim.animate().alpha(1f).setDuration(200).start()
            sheet.animate().translationY(0f).setDuration(280)
                .setInterpolator(DecelerateInterpolator()).start()
        }
    }

    fun hide() {
        if (visibility != View.VISIBLE) return
        val h = if (sheet.height > 0) sheet.height.toFloat()
        else resources.displayMetrics.heightPixels * 0.6f
        scrim.animate().alpha(0f).setDuration(180).start()
        sheet.animate().translationY(h).setDuration(220)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                visibility = View.GONE
                onClosed?.invoke()
            }.start()
    }

    fun isShowing(): Boolean = visibility == View.VISIBLE

    /** 横屏时改成右侧竖栏：底部弹层在 360dp 高的屏幕里装不下四组参数。 */
    fun setCompact(c: Boolean) {
        val lp = sheet.layoutParams as LayoutParams
        if (c) {
            lp.width = dp(340)
            lp.height = -1
            lp.gravity = Gravity.END or Gravity.BOTTOM
            lp.marginStart = 0
            lp.marginEnd = dp(8)
            lp.topMargin = dp(8)
            lp.bottomMargin = dp(8)
        } else {
            lp.width = -1
            lp.height = -2
            lp.gravity = Gravity.BOTTOM
            lp.marginStart = dp(8)
            lp.marginEnd = dp(8)
            lp.topMargin = 0
            lp.bottomMargin = 0
        }
        sheet.layoutParams = lp
    }

    // ------------------------------------------------------------------
    // 分组下划线标签栏
    // ------------------------------------------------------------------
    private class ProTabBar(ctx: Context, private val names: List<String>) : View(ctx) {
        var onPick: ((Int) -> Unit)? = null
        var selected = 0
            set(v) {
                field = v
                animateTo(v)
            }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG)
        private var animX = 0f
        private var animW = 0f
        private val barFont = Typeface.MONOSPACE

        init {
            paint.typeface = barFont
            isClickable = true
        }

        private fun slot(i: Int): RectF {
            val w = width.toFloat() / names.size
            return RectF(i * w, 0f, (i + 1) * w, height.toFloat())
        }

        private fun animateTo(i: Int) {
            val r = slot(i.coerceIn(0, names.size - 1))
            val inset = r.width() * 0.26f
            val targetX = r.left + inset
            val targetW = r.width() - inset * 2
            if (animW <= 0f) {
                animX = targetX
                animW = targetW
                invalidate()
                return
            }
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220
                addUpdateListener {
                    val k = it.animatedValue as Float
                    val x = animX + (targetX - animX) * k
                    val w = animW + (targetW - animW) * k
                    animX = x
                    animW = w
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            paint.textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics
            )
            paint.textAlign = Paint.Align.CENTER
            for (i in names.indices) {
                val r = slot(i)
                paint.color = if (i == selected) Look.p.text else Look.p.textSoft
                paint.isFakeBoldText = i == selected
                val y = r.centerY() - (paint.descent() + paint.ascent()) / 2f
                canvas.drawText(names[i], r.centerX(), y, paint)
            }
            line.color = Look.p.accent
            line.strokeWidth = 2f * resources.displayMetrics.density
            line.strokeCap = Paint.Cap.ROUND
            val by = height - 5f * resources.displayMetrics.density
            canvas.drawLine(animX, by, animX + animW, by, line)
            // 顶边一道极细的强调渐变，卡片不至于太平
            val sh = LinearGradient(
                0f, 0f, width.toFloat(), 0f,
                intArrayOf(Color.TRANSPARENT, Look.p.accent, Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
            )
            line.shader = sh
            line.strokeWidth = 1.2f * resources.displayMetrics.density
            canvas.drawLine(0f, 1f, width.toFloat(), 1f, line)
            line.shader = null
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                val i = (e.x / (width.toFloat() / names.size)).toInt().coerceIn(0, names.size - 1)
                performClick()
                onPick?.invoke(i)
            }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    // ------------------------------------------------------------------
    // 参数卡：左名称、右数值、底部一条可拖的细轨
    // ------------------------------------------------------------------
    private class ProSlider(ctx: Context, val key: String, val name: String) : View(ctx) {
        var value = 0.5f
            set(v) {
                field = v.coerceIn(0f, 1f)
                invalidate()
            }
        var valueText = ""
            set(v) {
                field = v
                invalidate()
            }
        var onChange: ((Float) -> Unit)? = null

        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val track = Paint(Paint.ANTI_ALIAS_FLAG)
        private val accent = Paint(Paint.ANTI_ALIAS_FLAG)
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG)
        private val valTxt = Paint(Paint.ANTI_ALIAS_FLAG)
        private val box = RectF()
        private val groove = RectF()

        init {
            isClickable = true
            setWillNotDraw(false)
            bg.color = Look.p.chip
            track.color = if (Look.p.isDark) 0x33FFFFFF else 0x1F000000
            accent.color = Look.p.accent
            txt.color = Look.p.text
            txt.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
            txt.typeface = Typeface.DEFAULT
            valTxt.color = Look.p.accent
            valTxt.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
            valTxt.typeface = Typeface.MONOSPACE
            valTxt.textAlign = Paint.Align.RIGHT
        }

        private fun pad(): Float = 14f * resources.displayMetrics.density

        override fun onMeasure(w: Int, h: Int) {
            val d = resources.displayMetrics.density
            setMeasuredDimension(
                MeasureSpec.getSize(w),
                (70f * d).toInt()
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            box.set(0f, 0f, width.toFloat(), height.toFloat())
            bg.alpha = if (dragging) 255 else 225
            canvas.drawRoundRect(box, 15f * d, 15f * d, bg)

            val p = pad()
            txt.color = Look.p.text
            canvas.drawText(name, p, 30f * d, txt)

            valTxt.color = Look.p.accent
            canvas.drawText(valueText, width - p, 30f * d, valTxt)

            val y = 50f * d
            groove.set(p, y - 1.6f * d, width - p, y + 1.6f * d)
            track.color = if (Look.p.isDark) 0x33FFFFFF else 0x1F000000
            canvas.drawRoundRect(groove, 2f * d, 2f * d, track)

            val knobX = p + (width - p * 2) * value
            accent.color = Look.p.accent
            groove.set(p, y - 1.6f * d, knobX, y + 1.6f * d)
            canvas.drawRoundRect(groove, 2f * d, 2f * d, accent)

            accent.style = Paint.Style.FILL
            canvas.drawCircle(knobX, y, (if (dragging) 7.5f else 6f) * d, accent)
            val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Look.p.surfacePlus
                style = Paint.Style.STROKE
                strokeWidth = 2.2f * d
            }
            canvas.drawCircle(knobX, y, (if (dragging) 7.5f else 6f) * d, ring)
        }

        private var dragging = false

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val p = pad()
            return when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    apply(e.x)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    apply(e.x)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    performClick()
                    invalidate()
                    true
                }
                else -> false
            }
        }

        private fun apply(x: Float) {
            val p = pad()
            val k = ((x - p) / (width - p * 2)).coerceIn(0f, 1f)
            value = k
            onChange?.invoke(k)
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }
}