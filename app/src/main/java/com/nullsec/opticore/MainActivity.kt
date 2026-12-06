package com.nullsec.opticore

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.ContentUris
import android.hardware.camera2.CameraCharacteristics
import android.provider.MediaStore
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import android.view.View
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.nullsec.opticore.camera.CameraController
import com.nullsec.opticore.core.Capabilities
import com.nullsec.opticore.core.Caps
import com.nullsec.opticore.core.CubeLut
import com.nullsec.opticore.core.Native
import com.nullsec.opticore.core.Presets
import com.nullsec.opticore.core.Storage
import com.nullsec.opticore.core.UpdateClient
import com.nullsec.opticore.core.UpdateInfo
import com.nullsec.opticore.core.UpdateStore
import com.nullsec.opticore.core.FastDownload
import com.nullsec.opticore.core.ApkProvider
import com.nullsec.opticore.gl.PreviewView
import com.nullsec.opticore.ui.AboutView
import com.nullsec.opticore.ui.ArcSliderView
import com.nullsec.opticore.ui.LineSlider
import com.nullsec.opticore.ui.Look
import com.nullsec.opticore.ui.HistogramView
import com.nullsec.opticore.ui.VideoPlayerView
import com.nullsec.opticore.ui.OverlayView
import com.nullsec.opticore.ui.ProPanel
import com.nullsec.opticore.ui.UpdateDialog
import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : Activity() {

    private enum class P(val label: String, val unit: String) {
        EV("EV", "EV"), ISO("ISO", ""), SHUTTER("S", "s"), WB("WB", "K"), FOCUS("F", "")
    }

    private lateinit var root: FrameLayout
    private lateinit var preview: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var hist: HistogramView
    private lateinit var arc: ArcSliderView
    private lateinit var status: TextView
    private lateinit var presetChip: TextView
    private lateinit var panel: LinearLayout
    private var proPanel: ProPanel? = null
    private lateinit var about: AboutView
    private var chipsBar: LinearLayout? = null
    private var manualMode = false

    private enum class Mode(val label: String) { STD("标准"), PRO("专业"), PORTRAIT("人像"), VID("录像") }
    private var mode = Mode.STD
    private lateinit var modeBar: LinearLayout
    private lateinit var chipsRow: HorizontalScrollView
    private lateinit var timer: TextView
    private lateinit var shutterBtn: ShutterButton
    private var arcOpen = false
    private var recStartAt = 0L
    private var crashFile: File? = null
    private var crashLine: String? = null
    private lateinit var autoChip: TextView
    private lateinit var timerChip: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var zoomBadge: TextView
    private val zoomHide = Runnable { zoomBadge.visibility = View.GONE }
    private val zoomChips = ArrayList<TextView>()
    private lateinit var deck: LinearLayout
    private lateinit var panelScroll: ScrollView
    private lateinit var actionRow: LinearLayout
    private lateinit var flashBtn: FlashIcon
    private lateinit var gearBtn: GearIcon
    private lateinit var topDock: LinearLayout
    private lateinit var portraitScroll: HorizontalScrollView
    private lateinit var portraitRow: LinearLayout
    private lateinit var beautyChip: TextView
    private lateinit var skinChip: TextView
    private lateinit var softChip: TextView
    private lateinit var vigChip: TextView
    private lateinit var bokehChip: TextView
    private lateinit var flipBtn: FlipIcon
    private var flash = 0
    private var compact = false
    private var rotOffset = 0
    private var displayRot = 0
    private var adaptive = true
    private var sceneSkin = 0f
    private var stillSat = 1f
    private var stillCon = 0f
    private var stillTemp = 0f
    private var photoRot = 0
    private var falseColor = false
    private var beauty = 0.4f
    private var videoBeauty = 0.35f
    private var video4k = false
    private var hiPreview = true
    private var stillSharpen = 0.70f
    private var haze = 0f
    private var skinWarm = 0.35f
    private var softGlow = 0.2f
    private var vig = 0.18f
    private var bokeh = 0f
    private var denoise = 0.35f
    private var shadow = 0f
    private var zebraTh = 0.95f

    /**
     * 场景自适应：按肤色像素占比把画面分成"人像"和"物体"两档。
     * 人像 -> 保肤色（略降饱和、降对比、轻暖）；物体 -> 提鲜（升饱和、加对比）。
     * 用慢速 EMA 平滑，避免手在镜头前晃一下就跳色。
     */
    private fun onSceneSample(v: Float) {
        sceneSkin = sceneSkin * 0.82f + v * 0.18f
        if (!adaptive || manualMode || mode == Mode.PORTRAIT) return
        val human = sceneSkin > 0.10f
        val sat = if (human) 0.97f else 1.10f
        val con = if (human) -0.03f else 0.05f
        val tmp = if (human) 0.035f else 0f
        val cla = if (human) 0.02f else 0.12f
        if (abs(sat - preview.saturation) > 0.004f) preview.saturation = sat
        if (abs(con - preview.contrast) > 0.004f) preview.contrast = con
        if (abs(tmp - preview.temp) > 0.004f) preview.temp = tmp
        if (abs(cla - preview.clarity) > 0.004f) preview.clarity = cla
        stillSat = sat
        stillCon = con
        stillTemp = tmp
    }
    private lateinit var thumb: ImageView
    private lateinit var countOverlay: TextView
    private var zoom = 1f

    /**
     * 画幅：0 自适应（竖屏 9:16 / 横屏 16:9）、1 9:16、2 16:9、3 4:3、4 1:1。
     * 取景器按这个比例裁一块画出来，成片也照同一块裁。
     */
    private var aspectMode = 0
    private var timerSec = 0
    private var lastMediaUri: Uri? = null
    private var lastMediaIsVideo = false

    private var controller: CameraController? = null
    private var caps: Caps? = null

    private var param = P.EV
    private var presetId = 0
    private var frames = 1
    private var sizeIndex = -1
    private var wantDng = false
    private var rawMode = false
    private var gridMode = 1
    private var peaking = false
    private var zebra = false
    private var customLut: FloatArray? = null

    private var ev = 0f
    private var iso = 400
    private var shutterNs = 8_000_000L
    private var kelvin = 5200
    private var focusDiag = 0f
    private var manualWb = false

    private val ui = Handler(Looper.getMainLooper())
    private var cameraIds: List<String> = emptyList()
    private var cameraIndex = 0
    private var glFault = false
    private lateinit var fallback: SurfaceView
    private var surfaceReady = false
    private var fallbackOn = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        installCrashHandler()
        loadLook()
        immersive()
        buildUi()
        reportLastCrash()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            boot()
            askAudio()
            ui.postDelayed({ checkUpdate(false) }, 2200)
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 7)
        }
    }

    private fun immersive() {
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Look.p.bg))
        // 只"画到系统栏底下"，不再把系统栏藏起来。
        // 之前用 FULLSCREEN + IMMERSIVE 强行隐藏，一旦被系统抢回焦点，
        // 状态栏和导航栏会以黑条形式压在内容外面，整屏看着像被切了一刀。
        var flags = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        if (!Look.dark) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = flags
    }

    private fun loadLook() {
        hiPreview = getSharedPreferences("opticore", Context.MODE_PRIVATE)
            .getBoolean("preview_hi", true)
        Look.dark = getSharedPreferences("opticore", Context.MODE_PRIVATE)
            .getBoolean("look_dark", true)
    }

    /** 换外观：落盘 + 重建界面。相机要重新 open，重新进来一次约 1 秒。 */
    private fun setLook(dark: Boolean) {
        if (Look.dark == dark) return
        getSharedPreferences("opticore", Context.MODE_PRIVATE).edit()
            .putBoolean("look_dark", dark).apply()
        Look.dark = dark
        recreate()
    }

    /** 预览清晰度：高清取设备最大档，省电退回 1280×720。改完要重开相机。 */
    private fun setHiPreview(hi: Boolean) {
        if (hiPreview == hi) return
        getSharedPreferences("opticore", Context.MODE_PRIVATE).edit()
            .putBoolean("preview_hi", hi).apply()
        hiPreview = hi
        recreate()
    }

    private fun lookChip(label: String, dark: Boolean): TextView {
        val v = chip(label) { setLook(dark) }
        paintToggle(v, Look.dark == dark)
        return v
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 7) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) boot() else finish()
    }

    /** 录音权限是可选的：不给就录无声视频。 */
    private fun askAudio() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            runCatching { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 8) }
        }
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Look.p.bg) }
        preview = PreviewView(this)
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))

        fallback = SurfaceView(this).apply {
            visibility = View.GONE
            setZOrderMediaOverlay(true)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {
                    if (fallbackOn) controller?.rebind(h.surface)
                }

                override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = Unit
                override fun surfaceDestroyed(h: SurfaceHolder) = Unit
            })
        }
        root.addView(fallback, FrameLayout.LayoutParams(-1, -1))

        overlay = OverlayView(this).apply {
            isClickable = false
            isFocusable = false
        }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        countOverlay = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 64f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(countOverlay, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        // 顶部信息坞
        topDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 顶部信息改成一张浮起的小卡：不再通栏压一条，取景器显得更整
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(if (Look.p.isDark) 0x8C0B0B0B.toInt() else Look.p.dockA)
                setStroke(dp(1), if (Look.p.isDark) 0x1AFFFFFF else Look.p.stroke)
            }
            elevation = dp(4).toFloat()
            setPadding(dp(14), dp(8), dp(8), dp(8))
        }
        status = TextView(this).apply {
            setTextColor(Look.p.text)
            textSize = 10f
            letterSpacing = 0.16f
            typeface = Typeface.MONOSPACE
            text = "OPTI CORE\n正在初始化"
        }
        topDock.addView(status, LinearLayout.LayoutParams(0, -2, 1f))

        hist = HistogramView(this)
        topDock.addView(hist, LinearLayout.LayoutParams(dp(104), dp(42)).apply { marginEnd = dp(2) })

        flashBtn = FlashIcon(this).apply { setOnClickListener { cycleFlash() } }
        topDock.addView(flashBtn, LinearLayout.LayoutParams(dp(40), dp(40)))

        gearBtn = GearIcon(this).apply {
            setOnClickListener { if (mode == Mode.PRO) openPro() else togglePanel() }
            setOnLongClickListener { togglePanel(); true }
        }
        topDock.addView(gearBtn, LinearLayout.LayoutParams(dp(40), dp(40)))

        // 顶上/底部托盘必须自己吃掉点击：留白处漏到取景器上会变成对焦手势，
        // 用起来就像"按钮点不动"。
        topDock.isClickable = true
        topDock.setOnClickListener { }
        root.addView(
            topDock,
            FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
                // 悬浮卡不能压在状态栏底下，往下让出一个状态栏高度
                topMargin = statusBarHeight() + dp(8)
            }
        )


        // 底部托盘：整块深色底，信息不再压在画面上
        deck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // 托盘改成上圆角的一块：和取景框之间有条边界，画面不再被硬切一刀
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(
                    dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setColor(Look.p.surface)
            }
            clipToPadding = false
        }
        deck.addView(
            View(this).apply { setBackgroundColor(Look.p.divider) },
            LinearLayout.LayoutParams(-1, dp(1)).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
            }
        )

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(14))
        }
        // 设置面板单独一层：竖屏从底部升起、横屏从右侧滑出，
        // 都带滚动，高度不再把托盘和取景框顶变形。
        panelScroll = ScrollView(this).apply {
            visibility = View.GONE
            isFillViewport = false
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Look.p.surfacePlus)
                setStroke(dp(1), Look.p.stroke)
            }
            clipToOutline = true
            addView(panel, ViewGroup.LayoutParams(-1, -2))
        }
        // 面板浮在托盘之上，四角都是圆的，底边给导航栏让出位置——
        // 之前贴着屏幕最底下，最后一行"关于"永远被系统条切掉。
        root.addView(
            panelScroll,
            FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
                bottomMargin = navBarHeight() + dp(6)
            }
        )

        // 滑杆不再塞进托盘：托盘高度固定，滑杆浮在托盘上方，
        // 一调参数取景框不会跟着被压掉半屏。
        arc = ArcSliderView(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Look.p.arcBg)
                setStroke(dp(1), Look.p.stroke)
            }
        }
        root.addView(
            arc,
            FrameLayout.LayoutParams(-1, dp(118), Gravity.BOTTOM).apply {
                marginStart = dp(12)
                marginEnd = dp(12)
                bottomMargin = dp(240)
            }
        )

        val paramRow = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
        }
        chipsRow = paramRow
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(4), dp(14), dp(2))
        }
        P.values().forEach { p ->
            chips.addView(chip(p.label) { selectParam(p) }.also { it.tag = p })
        }
        chips.addView(chip("\u22EF") { togglePanel() })
        autoChip = chip("AUTO") { toggleAuto() }
        chips.addView(autoChip)
        chipsBar = chips
        paramRow.addView(chips)
        deck.addView(paramRow, LinearLayout.LayoutParams(-1, -2))

        timer = TextView(this).apply {
            setTextColor(Look.p.danger)
            textSize = 14f
            letterSpacing = 0.18f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            text = "00:00"
            visibility = View.GONE
            setPadding(0, dp(6), 0, dp(2))
        }
        deck.addView(timer, LinearLayout.LayoutParams(-1, -2))

        zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(4), dp(14), dp(2))
        }
        listOf(1f, 2f, 3f).forEach { z ->
            val v = chip(zoomLabel(z)) { setZoom(z) }
            v.tag = z
            zoomChips.add(v)
            zoomRow.addView(v)
        }
        timerChip = chip("\u23F1 0s") { cycleTimer() }
        zoomRow.addView(timerChip)
        deck.addView(zoomRow, LinearLayout.LayoutParams(-1, -2))

        // 捏合调倍率时，屏幕上方实时显示当前倍数；松手 0.8s 后自动淡出
        zoomBadge = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0xB3000000.toInt())
            }
            setPadding(dp(16), dp(6), dp(16), dp(6))
            visibility = View.GONE
        }
        root.addView(zoomBadge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(96)
        })

        portraitRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(2), dp(14), dp(2))
            visibility = View.GONE
        }
        portraitScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(portraitRow, ViewGroup.LayoutParams(-2, -2))
        }
        deck.addView(portraitScroll, LinearLayout.LayoutParams(-1, -2))
        beautyChip = chip("") {
            beauty = when {
                beauty < 0.05f -> 0.35f
                beauty < 0.45f -> 0.7f
                beauty < 0.85f -> 1f
                else -> 0f
            }
            paintPortrait(); applyLook()
        }
        portraitRow.addView(beautyChip, LinearLayout.LayoutParams(-2, -2))
        skinChip = chip("") {
            skinWarm = when {
                skinWarm < -0.1f -> 0f
                skinWarm < 0.2f -> 0.6f
                else -> -0.5f
            }
            paintPortrait(); applyLook()
        }
        portraitRow.addView(skinChip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        softChip = chip("") {
            softGlow = when {
                softGlow < 0.1f -> 0.3f
                softGlow < 0.5f -> 0.65f
                else -> 0f
            }
            paintPortrait(); applyLook()
        }
        portraitRow.addView(softChip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        vigChip = chip("") {
            vig = when {
                vig < 0.1f -> 0.2f
                vig < 0.35f -> 0.45f
                else -> 0f
            }
            paintPortrait(); applyLook()
        }
        portraitRow.addView(vigChip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        bokehChip = chip("") {
            bokeh = when {
                bokeh < 0.05f -> 0.25f
                bokeh < 0.4f -> 0.5f
                bokeh < 0.7f -> 0.75f
                else -> 0f
            }
            paintPortrait(); applyLook()
        }
        portraitRow.addView(bokehChip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        paintPortrait()

        modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(2), dp(14), dp(4))
        }
        Mode.values().forEach { m ->
            val v = chip(m.label) { setMode(m) }
            v.tag = m
            modeBar.addView(v)
        }
        deck.addView(modeBar, LinearLayout.LayoutParams(-1, -2))

        actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(2), dp(18), dp(30))
        }

        val leftGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Look.p.chipStrong)
                setStroke(dp(1), Look.p.stroke)
            }
            setOnClickListener { openGallery() }
            setOnLongClickListener {
                lastMediaUri?.let { u ->
                    if (lastMediaIsVideo) { playVideo(u); true } else { openGallery(); true }
                } ?: false
            }
        }
        leftGroup.addView(thumb, LinearLayout.LayoutParams(dp(42), dp(42)))
        presetChip = chip("NEUTRAL") { cyclePreset() }
        leftGroup.addView(presetChip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        actionRow.addView(leftGroup, LinearLayout.LayoutParams(0, -2, 1f))

        shutterBtn = ShutterButton(this, { onShutter() }, { onBurst() })
        actionRow.addView(shutterBtn, LinearLayout.LayoutParams(dp(78), dp(78)))

        val rightGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        flipBtn = FlipIcon(this) { switchCamera() }
        rightGroup.addView(flipBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        actionRow.addView(rightGroup, LinearLayout.LayoutParams(0, -2, 1f))

        deck.addView(actionRow, LinearLayout.LayoutParams(-1, -2))

        deck.isClickable = true
        deck.setOnClickListener { }
        root.addView(deck, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        // 托盘最后加入且提到最上层，保证按钮永远压在取景器之上收得到点击
        deck.bringToFront()
        deck.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top == oldBottom - oldTop) return@addOnLayoutChangeListener
            val lp = arc.layoutParams as FrameLayout.LayoutParams
            lp.bottomMargin = (bottom - top) + dp(6)
            arc.layoutParams = lp
        }
        setContentView(root)
        root.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            val bottom = insets.systemWindowInsetBottom
            actionRow.setPadding(dp(18), dp(2), dp(18), dp(30) + bottom)
            insets
        }
        applyProfile()
    }

    private fun chip(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(Look.p.text)
            textSize = 10f
            letterSpacing = 0.14f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(13), dp(7), dp(13), dp(7))
            background = pill(Look.p.chip, 0)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(7) }
        }

    private fun pill(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(15).toFloat()
            setColor(fill)
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private fun markSelected(p: P) {
        val chips = chipsBar ?: return
        for (i in 0 until chips.childCount) {
            val v = chips.getChildAt(i) as? TextView ?: continue
            val active = v.tag == p
            v.background = pill(
                if (active) Look.p.accentSoft else Look.p.chip,
                if (active) Look.p.accent else 0
            )
            v.setTextColor(if (active) Look.p.accent else Look.p.text)
        }
    }

    private fun selectParam(p: P) {
        param = p
        markSelected(p)
        arcOpen = true
        arc.visibility = View.VISIBLE
        arc.label = p.label
        arc.tickMarks = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
        arc.onValue = { t -> applyParam(t) }
        arc.setValue(currentNorm(), true)
        updateArcText()
    }

    private fun currentNorm(): Float {
        val c = caps ?: return 0.5f
        return when (param) {
            P.EV -> ((ev - c.evMin) / (c.evMax - c.evMin).toFloat()).coerceIn(0f, 1f)
            P.ISO -> (ln(iso.toFloat() / c.isoMin) / ln(c.isoMax.toFloat() / c.isoMin)).coerceIn(0f, 1f)
            P.SHUTTER -> (ln(shutterNs.toFloat() / c.shutterMinNs) /
                    ln(c.shutterMaxNs.toFloat() / c.shutterMinNs)).coerceIn(0f, 1f)
            P.WB -> ((kelvin - 2000) / 7000f).coerceIn(0f, 1f)
            P.FOCUS -> focusDiag
        }
    }

    private fun applyParam(t: Float) {
        val c = caps ?: return
        when (param) {
            P.EV -> ev = c.evMin + t * (c.evMax - c.evMin)
            P.ISO -> iso = (c.isoMin * (c.isoMax.toFloat() / c.isoMin).pow(t)).roundToInt()
            P.SHUTTER -> {
                val lo = c.shutterMinNs.toDouble()
                val hi = c.shutterMaxNs.toDouble()
                shutterNs = (lo * (hi / lo).pow(t.toDouble())).toLong()
            }
            P.WB -> { kelvin = (2000 + t * 7000).roundToInt(); manualWb = true }
            P.FOCUS -> { focusDiag = t; controller?.let { it.afLocked = true; it.focusDiag = t } }
        }
        pushToController()
        updateArcText()
        refreshStatus()
    }

    /** 参数的文字形式，弧线滑杆和专业面板共用，别两处各写一份。 */
    private fun paramText(p: P): String = when (p) {
        P.EV -> String.format("%+.1f EV", ev)
        P.ISO -> "$iso"
        P.SHUTTER -> fmtShutter(shutterNs)
        P.WB -> "$kelvin K"
        P.FOCUS -> fmtFocus()
    }

    private fun updateArcText() {
        arc.valueText = paramText(param)
        arc.invalidate()
    }

    private val proKeyMap = mapOf(
        "EV" to P.EV, "ISO" to P.ISO, "S" to P.SHUTTER, "WB" to P.WB, "F" to P.FOCUS
    )

    private fun openPro() {
        if (proPanel == null) {
            val pp = ProPanel(this)
            pp.host = object : ProPanel.Host {
                override fun proNorm(key: String): Float {
                    proKeyMap[key]?.let { param = it; return currentNorm() }
                    return when (key) {
                        "DN" -> (denoise / 0.90f).coerceIn(0f, 1f)
                        "SH" -> ((stillSharpen - 0.35f) / 0.70f).coerceIn(0f, 1f)
                        else -> 0.5f
                    }
                }

                override fun proText(key: String): String {
                    proKeyMap[key]?.let { return paramText(it) }
                    return when (key) {
                        "DN" -> when {
                            denoise < 0.05f -> "关"
                            denoise < 0.45f -> "低"
                            denoise < 0.75f -> "中"
                            else -> "高"
                        }
                        "SH" -> Math.round(stillSharpen / 1.05f * 100).toString() + "%"
                        else -> "—"
                    }
                }

                override fun proSet(key: String, t: Float) {
                    val k = proKeyMap[key]
                    if (k != null) {
                        param = k
                        markSelected(k)
                        applyParam(t)
                        return
                    }
                    when (key) {
                        "DN" -> { denoise = t * 0.90f; applyLook() }
                        "SH" -> { stillSharpen = 0.35f + t * 0.70f }
                    }
                }

                override fun proOn(key: String): Boolean = when (key) {
                    "M" -> manualMode
                    "ZEB" -> zebra
                    "NEUTRAL" -> customLut == null && presetId == 0
                    "HZ" -> haze > 0.05f && haze < 0.6f
                    "AFL" -> afLock
                    "PEAK" -> peaking
                    "DNG" -> wantDng
                    "MF" -> frames > 1
                    else -> false
                }

                override fun proTap(key: String) {
                    when (key) {
                        "M" -> toggleAuto()
                        "ZEB" -> { zebra = !zebra; preview.zebra = zebra }
                        "NEUTRAL" -> {
                            customLut = null
                            presetId = 0
                            applyPreset()
                            applyLook()
                        }
                        "HZ" -> {
                            haze = when {
                                haze < 0.05f -> 0.45f
                                haze < 0.6f -> 0.80f
                                else -> 0f
                            }
                            applyLook()
                        }
                        "AFL" -> {
                            afLock = !afLock
                            overlay.locked = afLock
                            controller?.afLocked = afLock
                        }
                        "PEAK" -> { peaking = !peaking; preview.peaking = peaking }
                        "DNG" -> wantDng = !wantDng
                        "MF" -> { frames = if (frames == 1) 3 else if (frames == 3) 5 else 1 }
                    }
                }

                override fun proSummary(): String = buildString {
                    append(fmtShutter(shutterNs)).append(" · ISO ").append(iso)
                    append(" · ").append(kelvin).append("K")
                    append(String.format(" · %+.1fEV", ev))
                    append(" · ").append(if (manualMode) "M" else "A")
                    append(" · ").append(frames).append("F")
                }

                override fun proOpenSettings() {
                    proPanel?.hide()
                    if (panelScroll.visibility != View.VISIBLE) togglePanel()
                }

                override fun proReset() {
                    ev = 0f
                    iso = 400
                    shutterNs = 8_000_000L
                    kelvin = 5200
                    manualWb = false
                    focusDiag = 0f
                    manualMode = false
                    afLock = false
                    overlay.locked = false
                    haze = 0f
                    controller?.afLocked = false
                    pushToController()
                    applyLook()
                    refreshStatus()
                    proPanel?.refresh()
                    toast("专业参数已复位")
                }
            }
            pp.onClosed = { }
            root.addView(pp, FrameLayout.LayoutParams(-1, -1))
            proPanel = pp
        }
        proPanel?.setCompact(compact)
        proPanel?.show()
    }

    private fun fmtShutter(ns: Long): String =
        if (ns >= 1_000_000_000L) String.format("%.1f s", ns / 1e9)
        else "1/${(1e9 / ns).roundToInt()} s"

    private fun fmtFocus(): String {
        val c = caps ?: return "∞"
        if (focusDiag <= 0.02f || c.focusMax <= 0f) return "∞"
        val meters = 1f / (focusDiag * c.focusMax)
        return if (meters >= 10f) "%.0f m".format(meters) else "%.2f m".format(meters)
    }

    private fun pushToController() {
        controller?.apply {
            manual = manualMode
            this.iso = this@MainActivity.iso
            exposureNs = shutterNs
            ev = this@MainActivity.ev.roundToInt()
            wbKelvin = kelvin
            manualWb = this@MainActivity.manualWb
            updateRepeating()
        }
        val evScale = 2.0.pow((ev * 0.12).toDouble()).toFloat()
        preview.exposure = evScale
    }

    private fun refreshStatus() {
        val c = caps ?: return
        val mp = (c.sensorW.toLong() * c.sensorH / 1_000_000.0)
        status.text = buildString {
            if (mode == Mode.VID) {
                append(c.lensLabel).append(" · VIDEO 1080p30")
                val ns = controller?.lastExposureNs ?: 0L
                if (ns > 0) {
                    val deg = Math.round(ns / 1e9 * 30f * 360f)
                    append(" · 1/").append(Math.round(1e9 / ns)).append("s · ").append(deg).append("°")
                }
                if (controller?.recording == true) append(" · REC")
                return@buildString
            }
            if (mode == Mode.PORTRAIT) {
                append(c.lensLabel).append(" · PORTRAIT · 美化").append(Math.round(beauty * 100)).append("%")
                return@buildString
            }
            append(c.lensLabel).append(" · ").append(if (rawMode) "RAW16" else "YUV")
            append(" · sRGB")
            append('\n')
            append(String.format("%.1fMP · %d×%d", mp, c.sensorW, c.sensorH))
            if (mode == Mode.PRO) {
                val faces = controller?.faceCount ?: 0
                if (faces > 0) append(" · 人脸").append(faces)
                if (manualMode) append(" · M")
                if (afLock) append(" · LOCK")
                if (frames > 1) append(" · ${frames}F")
            }
            if (zoom > 1.01f) append(" · ").append(String.format("%.1f×", zoom))
            if (timerSec > 0) append(" · ⏱${timerSec}s")
            crashLine?.let { append("\n⚠ ").append(it.take(60)) }
        }
    }

    // ------------------------------------------------------------- 崩溃留痕

    private fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val dir = getExternalFilesDir(null) ?: filesDir
                File(dir, "last_crash.txt").writeText(
                    "${System.currentTimeMillis()}\n" + android.util.Log.getStackTraceString(e)
                )
            }
            if (prev != null) prev.uncaughtException(t, e)
            else android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun reportLastCrash() {
        val dir = getExternalFilesDir(null) ?: filesDir
        val f = File(dir, "last_crash.txt")
        if (!f.exists()) return
        crashFile = f
        val txt = runCatching { f.readText() }.getOrNull() ?: return
        val line = txt.lineSequence().firstOrNull { it.contains("Exception") || it.contains("Error") }
            ?: txt.lines().getOrNull(1) ?: "未知异常"
        crashLine = line
        if (caps != null) refreshStatus() else status.text = "OPTI CORE\n$line"
        status.setOnLongClickListener {
            AlertDialog.Builder(this)
                .setTitle("上次崩溃")
                .setMessage(txt.take(4000))
                .setPositiveButton("知道了") { _, _ ->
                    f.delete(); crashFile = null; crashLine = null; refreshStatus()
                }
                .show()
            true
        }
        ui.postDelayed({ toast("上次启动崩溃过，长按左上角可看日志") }, 1200)
    }

    private var afLock = false

    private fun toggleAuto() {
        controller?.let {
            manualMode = !manualMode
            it.manual = manualMode
            afLock = false
            overlay.locked = false
            pushToController()
            autoChip.text = if (manualMode) "M" else "AUTO"
            paintToggle(autoChip, manualMode)
            refreshStatus()
        }
    }

    private fun togglePanel() {
        val show = panelScroll.visibility != View.VISIBLE
        panelScroll.visibility = if (show) View.VISIBLE else View.GONE
        layoutDeck()
        if (show) panelScroll.bringToFront() else deck.bringToFront()
        if (panel.childCount == 0) buildPanel()
        // 打开时永远从第一屏开始看：以前会停在上次滚到的位置，
        // 看起来像"菜单被缩到下面去了"，找不到"收起面板"。
        if (show) panelScroll.post { panelScroll.scrollTo(0, 0) }
    }

    /** 横屏抽屉打开时，托盘收到左边，别被抽屉盖住半截。 */
    private fun layoutDeck() {
        val lp = deck.layoutParams as? FrameLayout.LayoutParams ?: return
        val drawerOpen = compact && panelScroll.visibility == View.VISIBLE
        if (drawerOpen) {
            lp.width = (resources.displayMetrics.widthPixels - dp(346)).coerceAtLeast(dp(260))
            lp.gravity = Gravity.BOTTOM or Gravity.START
        } else {
            lp.width = -1
            lp.gravity = Gravity.BOTTOM
        }
        deck.layoutParams = lp
    }


    /** 当前画幅（宽/高）。自适应时跟着屏幕方向走。 */
    private fun targetAspect(): Float = when (aspectMode) {
        1 -> 9f / 16f
        2 -> 16f / 9f
        3 -> if (compact) 4f / 3f else 3f / 4f
        4 -> 1f
        else -> if (compact) 16f / 9f else 9f / 16f
    }

    /** 把画幅套到取景器、引导层和成片裁切上。 */
    private fun applyAspect() {
        val a = targetAspect()
        preview.frameAspect = a
        controller?.stillAspect = a
        root.post {
            val w = root.width.toFloat()
            val h = root.height.toFloat()
            if (w <= 0f || h <= 0f) return@post
            val vr = w / h
            overlay.frameRect = if (vr > a) {
                val bw = h * a
                android.graphics.RectF((w - bw) / 2f, 0f, (w + bw) / 2f, h)
            } else {
                val bh = w / a
                android.graphics.RectF(0f, (h - bh) / 2f, w, (h + bh) / 2f)
            }
            overlay.invalidate()
        }
        preview.requestRender()
    }

    private fun aspectLabel(): String = when (aspectMode) {
        1 -> "9:16"
        2 -> "16:9"
        3 -> "4:3"
        4 -> "1:1"
        else -> if (compact) "16:9 自适应" else "9:16 自适应"
    }

    private fun denoiseLabel(): String = when {
        denoise < 0.05f -> "降噪 关"
        denoise < 0.5f -> "降噪 低"
        denoise < 0.85f -> "降噪 中"
        else -> "降噪 高"
    }


    /**
     * 重建设置面板。以前各处都是 removeAllViews + buildPanel 直接来一遍，
     * ScrollView 会跟着内容重建跳到末尾，看起来就像"菜单缩到最下面去了"。
     * 这里把滚动位置记下来，重建完再放回去。
     */
    private fun rebuildPanel() {
        val y = panelScroll.scrollY
        buildPanel()
        panelScroll.post { panelScroll.scrollTo(0, y) }
    }

    private fun buildPanel() {
        val headRow = row()
        headRow.addView(actionChip("收起面板") { togglePanel() })
        headRow.addView(actionChip("专业面板") { openPro() })
        panel.addView(headRow)

        panel.addView(sectionTitle("外观"))
        val lookRow = row()
        lookRow.addView(lookChip("深色", true))
        lookRow.addView(lookChip("浅色", false))
        panel.addView(lookRow)

        panel.addView(sectionTitle("画幅"))
        panel.addView(choiceRow(listOf("自适应", "9:16", "16:9", "4:3", "1:1"), aspectMode) { i ->
            aspectMode = i
            applyAspect()
            refreshStatus()
            toast("画幅：" + aspectLabel())
        })

        panel.addView(sectionTitle("美颜"))
        // 档位换成滑杆：0–100 连续调，松手才落盘。拖动时只更新预览，
        // 不然每动一格就 refreshStatus，状态行会跳。
        val beautyPct = TextView(this).apply {
            text = if (beauty < 0.005f) "关" else Math.round(beauty * 100).toString() + "%"
            setTextColor(if (beauty < 0.005f) Look.p.textSoft else Look.p.accent)
            textSize = 12f
            gravity = android.view.Gravity.END
            minWidth = dp(44)
        }
        val bRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        bRow.addView(TextView(this).apply {
            text = "强度"
            setTextColor(Look.p.text)
            textSize = 13f
        })
        val bSlide = LineSlider(this).apply {
            min = 0f
            max = 1f
            value = beauty
            refreshColors()
            onMove = { v ->
                beauty = v.coerceIn(0f, 1f)
                beautyPct.text = if (beauty < 0.005f) "关" else Math.round(beauty * 100).toString() + "%"
                beautyPct.setTextColor(if (beauty < 0.005f) Look.p.textSoft else Look.p.accent)
                beautyChip.text = "美化 " + Math.round(beauty * 100) + "%"
                paintToggle(beautyChip, beauty > 0.05f)
                applyLook()
            }
            onCommit = {
                refreshStatus()
                toast(if (beauty < 0.005f) "美颜已关闭" else "美颜：" + Math.round(beauty * 100) + "%")
            }
        }
        bRow.addView(bSlide, LinearLayout.LayoutParams(0, dp(34), 1f))
        bRow.addView(beautyPct)
        panel.addView(bRow)

        panel.addView(sectionTitle("滤镜"))
        val flRow = row()
        Presets.all.forEach { p ->
            val cv = chip(p.label) {
                presetId = p.id
                customLut = null
                applyPreset()
                rebuildPanel()
                toast("滤镜：" + p.label)
            }
            paintToggle(cv, customLut == null && presetId == p.id)
            flRow.addView(cv)
        }
        panel.addView(flRow)

        panel.addView(sectionTitle("雾天"))
        val hzRow = row()
        listOf(0f to "关", 0.45f to "轻", 0.8f to "重").forEach { pair ->
            val cv = chip(pair.second) {
                haze = pair.first
                applyLook()
                rebuildPanel()
                toast(if (pair.first < 0.01f) "雾天去雾已关闭" else "雾天去雾：" + pair.second + "（成片与取景同步）")
            }
            paintToggle(cv, Math.abs(haze - pair.first) < 0.02f)
            hzRow.addView(cv)
        }
        panel.addView(hzRow)

        panel.addView(sectionTitle("相机稳定性"))
        val cfgRow = row()
        cfgRow.addView(chip("当前降档 " + getSharedPreferences("opticore", Context.MODE_PRIVATE)
            .getInt("cfg_level", 0)) { toast("档位会随相机报错自动上升") })
        cfgRow.addView(chip("复位配置") {
            controller?.resetConfigLevel()
            getSharedPreferences("opticore", Context.MODE_PRIVATE).edit().putInt("cfg_level", 0).apply()
            toast("配置已复位，正在重开相机")
            recreate()
        })
        panel.addView(cfgRow)

        panel.addView(sectionTitle("成片锐化"))
        val shRow = row()
        listOf(0.35f to "轻", 0.70f to "中", 1.05f to "强").forEach { pair ->
            val cv = chip(pair.second) {
                stillSharpen = pair.first
                rebuildPanel()
                toast("成片锐化：" + pair.second)
            }
            paintToggle(cv, Math.abs(stillSharpen - pair.first) < 0.02f)
            shRow.addView(cv)
        }
        panel.addView(shRow)

        panel.addView(sectionTitle("取景清晰度"))
        val pvRow = row()
        val hiChip = chip("高清") { setHiPreview(true) }
        paintToggle(hiChip, hiPreview)
        val loChip = chip("省电") { setHiPreview(false) }
        paintToggle(loChip, !hiPreview)
        pvRow.addView(hiChip)
        pvRow.addView(loChip)
        panel.addView(pvRow)

        panel.addView(sectionTitle("录像磨皮"))
        val vbRow = row()
        listOf(0f to "关", 0.3f to "低", 0.6f to "中", 1f to "高").forEach { pair ->
            val cv = chip(pair.second) {
                videoBeauty = pair.first
                applyLook()
                rebuildPanel()
                toast(if (pair.first < 0.05f) "录像磨皮已关闭" else "录像磨皮：" + pair.second)
            }
            paintToggle(cv, Math.abs(videoBeauty - pair.first) < 0.05f)
            vbRow.addView(cv)
        }
        panel.addView(vbRow)

        panel.addView(sectionTitle("处理域"))
        val domainRow = row()
        domainRow.addView(toggle("RAW16", rawMode) { on ->
            // RAW16 与 DNG 直出是两条互斥分支：一条只留传感器原始数据，
            // 一条把管线结果封进 DNG。同时开等于让自己打架。
            if (on) wantDng = false
            toggleRaw(on)
            rebuildPanel()
        })
        domainRow.addView(toggle("DNG 直出", wantDng) { on ->
            if (on && !rawMode) toggleRaw(true)
            wantDng = on
            rebuildPanel()
        })
        domainRow.addView(toggle(denoiseLabel(), denoise > 0.001f) {
            denoise = when {
                denoise < 0.05f -> 0.35f
                denoise < 0.5f -> 0.7f
                denoise < 0.85f -> 1f
                else -> 0f
            }
            controller?.denoise = denoise
            rebuildPanel()
            toast(if (denoise > 0.001f) "降噪：" + denoiseLabel().removePrefix("降噪 ") + "（按区域自适应）" else "降噪已关闭")
        })
        panel.addView(domainRow)
        if (wantDng) {
            panel.addView(TextView(this).apply {
                text = "DNG 按当前画幅裁切，与 JPEG 同框：像素数据仍是整幅，只在文件里写了裁切窗口，所以体积不变、后期随时能拉回全幅。"
                setTextColor(Look.p.textSoft)
                textSize = 10f
                setPadding(dp(16), dp(2), dp(16), dp(2))
                setLineSpacing(dp(2).toFloat(), 1f)
            })
        }
        if (denoise > 0.001f) {
            panel.addView(TextView(this).apply {
                text = "降噪按区域分配：雾、天空、墙面这类平坦低反差区加压去噪；招牌字、屋瓦、织物这类高反差结构自动减量保护。不用手动切档。"
                setTextColor(Look.p.textSoft)
                textSize = 10f
                setPadding(dp(16), dp(2), dp(16), dp(2))
                setLineSpacing(dp(2).toFloat(), 1f)
            })
        }

        val toneRow = row()
        listOf(0f, 0.35f, 0.7f).forEach { v ->
            toneRow.addView(toggle(if (v == 0f) "动态 关" else "动态 " + Math.round(v * 100) + "%", shadow == v) {
                shadow = v
                applyLook()
                if (v > 0.01f) toast("动态范围是成片算法，取景里不预演；低反差场景会自动收增益")
                rebuildPanel()
            })
        }
        panel.addView(toneRow)

        panel.addView(sectionTitle("分辨率"))
        val sizes = caps?.let { Capabilities.resolutionChoices(it, rawMode) } ?: emptyList()
        val resLabels = sizes.map {
            String.format("%.0f", it.width * it.height / 1_000_000.0) + "MP"
        }
        panel.addView(choiceRow(resLabels, sizeIndex) { i ->
            sizeIndex = i
            controller?.reconfigure(sizes[i], rawMode)
            refreshStatus()
            toast("分辨率：" + resLabels[i])
        })

        panel.addView(sectionTitle("多帧堆栈"))
        val frameRow = choiceRow(listOf("1F", "3F", "5F", "夜景 8F"),
            when (frames) { 3 -> 1; 5 -> 2; 8 -> 3; else -> 0 }
        ) { i ->
            frames = listOf(1, 3, 5, 8)[i]
            if (frames == 8) toast(
                if (controller?.hdr == true) "夜景 + HDR：8 帧三档曝光轮转，约 4 秒"
                else "夜景：8 帧合成，约 4 秒，手别动"
            )
        }
        val hdrOn = controller?.hdr == true
        val hdrBtn = toggle("HDR 包围", hdrOn) {
            val c = controller ?: return@toggle
            c.hdr = !c.hdr
            if (c.hdr && frames < 3) frames = 3
            rebuildPanel()
            toast(if (c.hdr) "HDR 包围：−1.5 / 0 / +1.5 EV 三帧融合" else "HDR 包围已关闭")
        }
        frameRow.addView(hdrBtn)
        panel.addView(frameRow)
        if (hdrOn) {
            val hdrHint = TextView(this).apply {
                text = "逆光、窗边、灯下开启。帧数 ≥3 时按 −1.5 / 0 / +1.5 循环分组，同曝光帧互相压噪。运动掩膜会挡掉帧间变化的区域：路上的车不会重影，静止的背景照样压噪。"
                setTextColor(Look.p.textSoft)
                textSize = 10f
                setPadding(dp(16), dp(2), 0, 0)
            }
            panel.addView(hdrHint)
        }

        panel.addView(sectionTitle("取景辅助"))
        val auxRow = row()
        auxRow.addView(toggle("三分", gridMode == 1) {
            gridMode = if (gridMode == 1) 0 else 1
            overlay.gridMode = gridMode
        })
        auxRow.addView(toggle("峰值", peaking) { on ->
            peaking = on
            preview.peaking = on
        })
        auxRow.addView(toggle("斑马纹", zebra) { on ->
            zebra = on
            preview.zebra = on
        })
        auxRow.addView(toggle("假色", false) { on ->
            falseColor = on
            preview.falseColor = on
        })
        auxRow.addView(toggle("斑马 " + Math.round(zebraTh * 100) + "%", false) {
            zebraTh = when {
                zebraTh < 0.90f -> 0.98f
                zebraTh < 0.95f -> 0.90f
                else -> 0.95f
            }
            preview.zebraThreshold = zebraTh
            toast("斑马阈值 ${Math.round(zebraTh * 100)}%")
        })
        panel.addView(auxRow)

        panel.addView(sectionTitle("白平衡预设"))
        val wbPresets = listOf(3200 to "钨丝", 4000 to "荧光", 5600 to "日光", 6500 to "阴天")
        val wbSelected = wbPresets.indexOfFirst { it.first == kelvin }
        // 自动 + 四个预设，仍然是单选：要么自动，要么某一个固定色温
        val wbLabels = listOf("自动") + wbPresets.map { "${it.second} ${it.first}K" }
        panel.addView(choiceRow(wbLabels, if (manualWb) wbSelected + 1 else 0) { i ->
            if (i == 0) {
                manualWb = false
                toast("白平衡：自动")
            } else {
                kelvin = wbPresets[i - 1].first
                manualWb = true
                toast("白平衡：" + wbPresets[i - 1].second)
            }
            pushToController()
            refreshStatus()
        })

        panel.addView(sectionTitle("滤镜"))
        val lutRow = row()
        Presets.all.forEach { p ->
            lutRow.addView(toggle(p.code, presetId == p.id) {
                presetId = p.id
                customLut = null
                applyPreset()
            })
        }
        panel.addView(lutRow)

        val ioRow = row()
        ioRow.addView(toggle("导入 .cube", false) { pickLut() })
        ioRow.addView(toggle("场景自适应", adaptive) { on ->
            adaptive = on
            if (!on) {
                preview.saturation = 1f
                preview.contrast = 0f
                preview.temp = 0f
                preview.clarity = 0f
                stillSat = 1f
                stillCon = 0f
                stillTemp = 0f
            } else {
                applyPreset()
            }
        })
        ioRow.addView(toggle("方向 +90", false) {
            rotOffset = (rotOffset + 90) % 360
            applyProfile()
            toast("预览方向补偿 $rotOffset°")
        })
        ioRow.addView(toggle("照片方向", false) {
            photoRot = (photoRot + 90) % 360
            controller?.photoRotOffset = photoRot
            controller?.updateRepeating()
            toast("照片方向 +$photoRot°")
        })
        ioRow.addView(actionChip("检查更新") { checkUpdate(true) })
        ioRow.addView(actionChip("关于") { showAbout() })
        panel.addView(ioRow)
        wrapPanelRows()
    }

    /**
     * 面板里的横向行统一装进 HorizontalScrollView。
     * 之前直接塞进 LinearLayout，横屏窄栏放不下就把最后几个 chip 压成竖排文字。
     */
    private fun wrapPanelRows() {
        val kids = ArrayList<View>()
        for (i in 0 until panel.childCount) kids.add(panel.getChildAt(i))
        panel.removeAllViews()
        for (v in kids) {
            if (v is LinearLayout) {
                val sc = HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(v, ViewGroup.LayoutParams(-2, -2))
                }
                panel.addView(sc, LinearLayout.LayoutParams(-1, -2))
            } else {
                panel.addView(v)
            }
        }
    }

    private fun sectionTitle(t: String) = TextView(this).apply {
        text = t
        setTextColor(Look.p.textSoft)
        textSize = 9f
        letterSpacing = 0.24f
        typeface = Typeface.MONOSPACE
        setPadding(0, dp(14), 0, dp(6))
    }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
    }

    private fun toggle(label: String, active: Boolean, on: (Boolean) -> Unit): TextView {
        var state = active
        lateinit var v: TextView
        v = chip(label) {
            state = !state
            paintToggle(v, state)
            on(state)
        }
        paintToggle(v, active)
        return v
    }

    /** 纯动作按钮：点一下执行，不留选中态。 */
    private fun actionChip(label: String, onClick: () -> Unit): TextView = chip(label) { onClick() }

    /**
     * 单选组：点一个，整排重画，永远只有一个亮。
     * 之前这些行用的是 toggle()，每个 chip 各自记自己的状态，
     * 结果 1F/3F/5F 全亮、13MP 和 10MP 同时亮——逻辑上是单选，画面上不是。
     */
    private fun choiceRow(labels: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
        val r = row()
        val views = ArrayList<TextView>()
        labels.forEachIndexed { i, s ->
            val v = chip(s) {
                views.forEachIndexed { j, tv -> paintToggle(tv, j == i) }
                onPick(i)
            }
            paintToggle(v, i == selected)
            views.add(v)
            r.addView(v)
        }
        return r
    }

    private fun paintToggle(v: TextView, active: Boolean) {
        v.background = pill(
            if (active) Look.p.accentSoft else Look.p.chip,
            if (active) Look.p.accent else 0
        )
        v.setTextColor(if (active) Look.p.accent else Look.p.text)
    }

    private fun applyPreset() {
        val lut = customLut ?: Presets.lutFor(presetId)
        preview.setLut(lut)
        presetChip.text = customLut?.let { "CUSTOM" } ?: Presets.labelOf(presetId)
    }

    private fun cyclePreset() {
        if (customLut != null) {
            customLut = null
            applyPreset()
            return
        }
        presetId = (Presets.all.indexOfFirst { it.id == presetId } + 1) % Presets.all.size
        presetId = Presets.all[presetId].id
        applyPreset()
    }

    private fun pickLut() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, 21)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 21 && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            val f = File(cacheDir, "import.cube")
            runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    f.outputStream().use { input.copyTo(it) }
                }
            }
            val lut = CubeLut.load(f)
            if (lut == null) {
                toast("LUT 解析失败，需为 3D .cube")
            } else {
                customLut = lut
                preview.setLut(lut)
                presetChip.text = "CUSTOM"
                toast("LUT 已载入")
            }
        }
    }

    private fun toggleRaw(on: Boolean) {
        val c = caps ?: return
        if (on && !c.hasRaw) { toast("该机型不暴露 RAW_SENSOR"); return }
        rawMode = on
        val sizes = Capabilities.resolutionChoices(c, on)
        sizes.firstOrNull()?.let { controller?.reconfigure(it, on) }
        refreshStatus()
    }

    private fun switchCamera() {
        if (cameraIds.size <= 1) { toast("仅一枚摄像头"); return }
        cameraIndex = (cameraIndex + 1) % cameraIds.size
        controller?.switchTo(cameraIds[cameraIndex])
        toast("切换至 " + cameraIds[cameraIndex])
    }

    // ------------------------------------------------------------- 模式

    private fun setMode(m: Mode) {
        if (controller?.recording == true) { toast("请先停止录像"); return }
        mode = m
        styleModeBar()
        chipsRow.visibility = if (m == Mode.PRO) View.VISIBLE else View.GONE
        portraitScroll.visibility = if (m == Mode.PORTRAIT) View.VISIBLE else View.GONE
        if (m == Mode.PORTRAIT && frames < 3) frames = 3
        hist.visibility = if (m == Mode.PRO && !compact) View.VISIBLE else View.GONE
        timer.visibility = if (m == Mode.VID) View.VISIBLE else View.GONE
        arc.visibility = if (m == Mode.PRO && arcOpen && !compact) View.VISIBLE else View.GONE
        shutterBtn.video = (m == Mode.VID)
        shutterBtn.recording = false
        shutterBtn.invalidate()
        if (m == Mode.VID) timer.text = "00:00"
        applyLook()
        if (m != Mode.PRO) {
            manualMode = false
            afLock = false
            overlay.locked = false
            controller?.let { it.manual = false; it.afLocked = false }
            pushToController()
        }
        if (m == Mode.PRO) ui.postDelayed({ if (mode == Mode.PRO) openPro() }, 140)
        else proPanel?.hide()
        refreshStatus()
    }

    private fun paintPortrait() {
        beautyChip.text = "美化 " + Math.round(beauty * 100) + "%"
        skinChip.text = when {
            skinWarm < -0.1f -> "肤色 冷"
            skinWarm < 0.2f -> "肤色 中性"
            else -> "肤色 暖"
        }
        softChip.text = "柔光 " + Math.round(softGlow * 100) + "%"
        vigChip.text = "暗角 " + Math.round(vig * 100) + "%"
        bokehChip.text = if (bokeh < 0.05f) "虚化 关" else "虚化 " + Math.round(bokeh * 100) + "%"
        paintToggle(bokehChip, bokeh > 0.05f)
        paintToggle(beautyChip, beauty > 0.05f)
        paintToggle(softChip, softGlow > 0.05f)
        paintToggle(vigChip, vig > 0.05f)
        paintToggle(skinChip, true)
    }

    /** 按模式把整组外观参数下发到取景，成片读同一组值，做到所见即所得。 */
    private fun applyLook() {
        controller?.denoise = denoise
        controller?.shadow = shadow
        // 取景也跑同一套色度抑制，取景与成片观感才一致；录像走同一着色器，自动带上
        preview.denoise = denoise
        preview.haze = haze
        // 取景轻锐化：前置镜头偏软、预览还要放大，不补一层看着就是糊的。
        // 人像模式收一半，磨皮和锐化同时拉满会互相打架。
        preview.sharp = when {
            video4k -> 0f
            mode == Mode.PORTRAIT -> 0.32f
            else -> 0.55f
        }
        when (mode) {
            Mode.PORTRAIT -> {
                preview.beauty = beauty
                preview.skinWarm = skinWarm
                preview.softGlow = softGlow
                preview.vignette = vig
                preview.bokeh = bokeh
                controller?.bokeh = bokeh
                preview.saturation = 1.02f + 0.03f * skinWarm
                preview.contrast = -0.02f
                preview.temp = 0.02f + 0.03f * skinWarm
                preview.clarity = 0.02f
            }
            Mode.VID -> {
                // 录像磨皮走同一套 shader，压进去的视频自带这层，不用另做一条管线。
                // 4K 一帧要渲染两个面，采样预算收一半，宁可轻一点也不要掉帧。
                preview.beauty = if (video4k) videoBeauty * 0.55f else videoBeauty
                preview.skinWarm = 0f
                preview.softGlow = 0f
                preview.vignette = 0f
                preview.bokeh = 0f
                controller?.bokeh = 0f
                preview.saturation = stillSat
                preview.contrast = stillCon
                preview.temp = stillTemp
                preview.clarity = 0f
            }
            else -> {
                // 标准/专业也能用美颜：档位是手动的，用户点了就该生效，
                // 只是不带人像模式那套暖调与暗角。
                preview.beauty = beauty
                preview.softGlow = 0f
                preview.vignette = 0f
                preview.bokeh = 0f
                controller?.bokeh = 0f
                preview.skinWarm = 0f
                preview.saturation = stillSat
                preview.contrast = stillCon
                preview.temp = stillTemp
                preview.clarity = if (adaptive && !manualMode) (if (sceneSkin > 0.10f) 0.02f else 0.12f) else 0f
            }
        }
    }

    private fun styleModeBar() {
        for (i in 0 until modeBar.childCount) {
            val v = modeBar.getChildAt(i) as? TextView ?: continue
            val active = v.tag == mode
            v.background = pill(
                if (active) Look.p.accentLine else Look.p.chip,
                if (active) Look.p.accent else 0
            )
            v.setTextColor(if (active) Look.p.accent else Look.p.textDim)
        }
    }

    private fun onShutter() {
        if (mode == Mode.VID) toggleVideo() else shoot()
    }

    private val recTick = object : Runnable {
        override fun run() {
            if (controller?.recording != true) return
            val s = (System.currentTimeMillis() - recStartAt) / 1000
            timer.text = String.format("● REC %02d:%02d", s / 60, s % 60)
            ui.postDelayed(this, 500)
        }
    }

    private fun toggleVideo() {
        val c = controller ?: return
        if (c.recording) {
            ui.removeCallbacks(recTick)
            preview.detachRecorderSync()
            val f = c.stopRecording()
            video4k = false
            applyLook()      // 4K 录像时临时关掉的实时降噪与减半的磨皮都要还回去
            shutterBtn.recording = false
            shutterBtn.invalidate()
            timer.text = "00:00"
            refreshStatus()
            if (f == null) { toast("录像未写入"); return }
            val ok = Storage.publishVideo(this, f, "OC_${Storage.stamp()}.mp4")
            f.delete()
            toast(if (ok) "录像已保存" else "写入相册失败")
            refreshThumb()
            return
        }

        val target = Storage.tempFile(this, "mp4")
        val surf = c.prepareRecording(target)
        if (surf == null) {
            target.delete()
            toast("录像启动失败")
            return
        }
        val rs = c.currentRecordSize()
        // 录像跟着画幅走：尺寸按比例挑，剩一点零头就由 GL 裁掉，不拉伸也不留黑边。
        preview.recFrameAspect = c.recordFrameAspect()
        // 4K 时同一帧要渲染预览 + 录像两个面，四邻域采样在 G57 上会吃掉太多帧时间
        video4k = rs.width >= 3000
        if (video4k) preview.denoise = 0f
        applyLook()
        preview.attachRecorder(surf, rs.width, rs.height) { ok ->
            if (!ok) {
                toast("滤镜通道建立失败，本次不录像")
                c.stopRecording()
                target.delete()
                return@attachRecorder
            }
            if (!c.startRecording()) {
                preview.detachRecorderSync()
                c.stopRecording()
                target.delete()
                toast("录像启动失败")
                return@attachRecorder
            }
            shutterBtn.recording = true
            shutterBtn.invalidate()
            recStartAt = System.currentTimeMillis()
            timer.text = "● 00:00"
            ui.post(recTick)
            refreshStatus()
        }
    }

    // ------------------------------------------------------------- 变焦 / 定时 / 相册

    /**
     * 档位跟着机器能力走：没到 2 倍就别摆 2×，最大档是多少就直接标多少。
     * 以前固定写死 1/2/3，遇到只支持 4 倍数码变焦的机器，3× 那一格根本按不动。
     */
    private fun cycZoomLevels(): List<Float> {
        val m = (caps?.maxZoom ?: 1f).coerceAtLeast(1f)
        val out = ArrayList<Float>()
        out.add(1f)
        if (m >= 1.9f) out.add(2f)
        if (m >= 2.9f) out.add(3f)
        if (m > 3.6f) out.add(m)
        return out.distinct()
    }

    private fun rebuildZoomChips() {
        zoomChips.clear()
        zoomRow.removeAllViews()
        cycZoomLevels().forEach { z ->
            val v = chip(zoomLabel(z)) { setZoom(z) }
            v.tag = z
            zoomChips.add(v)
            zoomRow.addView(v)
        }
        if (::timerChip.isInitialized) zoomRow.addView(timerChip)
        paintZoom()
    }

    private fun showZoomBadge() {
        val max = caps?.maxZoom ?: 1f
        zoomBadge.text = if (zoom <= 1.02f) "1.0×  最大 " + zoomLabel(max)
                         else String.format("%.1f×", zoom)
        zoomBadge.visibility = View.VISIBLE
        ui.removeCallbacks(zoomHide)
        ui.postDelayed(zoomHide, 900)
    }

    private fun zoomLabel(z: Float): String =
        if (abs(z - z.toInt()) < 0.05f) "${z.toInt()}\u00D7" else String.format("%.1f\u00D7", z)

    private fun paintZoom() {
        for (v in zoomChips) {
            val z = v.tag as? Float ?: continue
            val on = abs(z - zoom) < 0.05f
            v.background = pill(
                if (on) Look.p.accentLine else Look.p.chip,
                if (on) Look.p.accent else 0
            )
            v.setTextColor(if (on) Look.p.accent else Look.p.textDim)
        }
    }

    private fun setZoomSilently(z: Float) {
        zoom = z
        controller?.applyZoom(z)
        preview.zoom = z
        paintZoom()
        showZoomBadge()
    }

    private fun setZoom(z: Float) {
        val max = caps?.maxZoom ?: 1f
        setZoomSilently(z.coerceIn(1f, max))
        refreshStatus()
    }

    private fun cycleFlash() {
        if (caps?.hasFlash != true) { toast("该机无闪光灯"); return }
        flash = (flash + 1) % 4
        flashBtn.mode = flash
        flashBtn.invalidate()
        controller?.flash = flash
        controller?.updateRepeating()
        controller?.updateRepeating()
        toast(listOf("闪光灯 关", "闪光灯 自动", "闪光灯 强制", "手电筒常亮")[flash])
    }

    /** 横竖屏与尺寸档位：竖屏宽松，横屏压缩。 */
    private fun applyProfile() {
        compact = resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE
        @Suppress("DEPRECATION")
        displayRot = when (windowManager.defaultDisplay.rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
        preview.extraRot = -displayRot + rotOffset
        controller?.deviceRotation = displayRot
        topDock.setPadding(dp(18), if (compact) dp(10) else dp(38), dp(14), 0)
        // 竖屏：底部升起的抽屉，最多占半屏；横屏：右侧窄栏，整屏高
        panelScroll.layoutParams = if (compact) {
            FrameLayout.LayoutParams(dp(330), -1, Gravity.END).apply {
                topMargin = dp(12)
                bottomMargin = navBarHeight() + dp(10)
                marginEnd = dp(8)
            }
        } else {
            FrameLayout.LayoutParams(
                -1, (resources.displayMetrics.heightPixels * 0.56f).toInt(), Gravity.BOTTOM
            ).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
                bottomMargin = navBarHeight() + dp(6)
            }
        }
        val sz = if (compact) dp(64) else dp(78)
        shutterBtn.layoutParams = LinearLayout.LayoutParams(sz, sz)
        shutterBtn.requestLayout()
        actionRow.setPadding(dp(18), dp(2), dp(18), if (compact) dp(12) else dp(30))
        zoomRow.visibility = if (compact) View.GONE else View.VISIBLE
        layoutDeck()
        hist.visibility = if (mode == Mode.PRO && !compact) View.VISIBLE else View.GONE
        arc.visibility = if (mode == Mode.PRO && arcOpen && !compact) View.VISIBLE else View.GONE
        applyAspect()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyProfile()
        refreshStatus()
        // 窗口面会重建，稍等一下再把新的相机面接回去，不然会定格在最后一帧
        ui.postDelayed({
            preview.cameraSurfaceOrNull()?.let { controller?.attachPreview(it) }
            preview.requestRender()
        }, 180)
    }

    private fun cycleTimer() {
        timerSec = when (timerSec) { 0 -> 3; 3 -> 10; else -> 0 }
        timerChip.text = "⏱ " + if (timerSec == 0) "0s" else "${timerSec}s"
        timerChip.setTextColor(
            if (timerSec == 0) Look.p.textDim else Look.p.accent
        )
    }

    private fun countdownThen(action: () -> Unit) {
        if (timerSec <= 0) { action(); return }
        var left = timerSec
        countOverlay.visibility = View.VISIBLE
        countOverlay.text = "$left"
        val r = object : Runnable {
            override fun run() {
                left--
                if (left <= 0) {
                    countOverlay.visibility = View.GONE
                    action()
                } else {
                    countOverlay.text = "$left"
                    ui.postDelayed(this, 1000)
                }
            }
        }
        ui.postDelayed(r, 1000)
    }

    private fun openGallery() {
        val uri = lastMediaUri
        if (uri == null) {
            toast("还没有拍过照片")
            return
        }
        if (lastMediaIsVideo) { playVideo(uri); return }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { toast("没有可用的相册应用") }
    }

    private var player: VideoPlayerView? = null

    /** 自带回放器：倍速、暂停、不拉伸。 */
    private fun playVideo(uri: Uri) {
        player?.let { old -> runCatching { root.removeView(old) }; old.release() }
        lateinit var p: VideoPlayerView
        p = VideoPlayerView(this, uri) {
            runCatching { root.removeView(p) }
            p.release()
            player = null
            deck.bringToFront()
        }
        player = p
        root.addView(p, FrameLayout.LayoutParams(-1, -1))
        p.bringToFront()
    }

    private fun showAbout() {
        about.visibility = View.VISIBLE
        about.bringToFront()
    }

    /** 取 DCIM/Movies/OptiCore 里最新的一项做缩略图，图片和视频都算。 */
    private fun refreshThumb() {
        Thread {
            data class Latest(val uri: Uri, val at: Long, val video: Boolean)

            fun newest(collection: Uri, relPath: String, video: Boolean): Latest? = runCatching {
                contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED),
                    MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                    arrayOf(relPath),
                    MediaStore.MediaColumns.DATE_ADDED + " DESC"
                )?.use { c ->
                    if (!c.moveToFirst()) null
                    else Latest(ContentUris.withAppendedId(collection, c.getLong(0)), c.getLong(1), video)
                }
            }.getOrNull()

            val img = newest(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "DCIM/OptiCore%", false)
            val vid = newest(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/OptiCore%", true
            ) ?: newest(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "DCIM/OptiCore%", true)
            val best = listOfNotNull(img, vid).maxByOrNull { it.at } ?: return@Thread
            val bmp = runCatching {
                contentResolver.loadThumbnail(best.uri, Size(dp(68), dp(68)), null)
            }.getOrNull()
            ui.post {
                lastMediaUri = best.uri
                lastMediaIsVideo = best.video
                if (bmp != null) thumb.setImageBitmap(bmp)
            }
        }.start()
    }

    private fun shoot() {
        countdownThen { doShoot(frames) }
    }

    /** 长按快门：连拍 3 帧 + 位移对齐，暗光下噪点更干净。 */
    private fun onBurst() {
        val c = controller ?: return
        if (mode == Mode.VID || c.recording) return
        toast("连拍 3 帧 · 已对齐")
        countdownThen { doShoot(3) }
    }

    private fun doShoot(n: Int) {
        val c = controller ?: return
        val evScale = 2.0.pow((ev * 0.12).toDouble()).toFloat()
        c.shoot(
            n, evScale,
            preview.contrast, preview.saturation, preview.temp, 0f, haze,
            if (mode == Mode.PORTRAIT) stillSharpen * 0.6f else stillSharpen,
            customLut ?: Presets.lutFor(presetId), wantDng,
            { msg -> ui.post { toast(msg); refreshThumb() } },
            { err -> ui.post { toast(err) } }
        )
    }

    // --------------------------------------------------------------- lifecycle

    private fun boot() {
        cameraIds = Capabilities.listCameras(this)
        if (cameraIds.isEmpty()) { toast("无可用摄像头"); return }

        about = AboutView(this, Native.version()) {
            deck.bringToFront()
            refreshThumb()
        }
        about.visibility = View.GONE
        root.addView(about, FrameLayout.LayoutParams(-1, -1))
        deck.bringToFront()

        val mgr = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        cameraIndex = cameraIds.indexOfFirst {
            mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
        }.coerceAtLeast(0)

        val camId = cameraIds[cameraIndex]
        val cfgLevel = getSharedPreferences("opticore", Context.MODE_PRIVATE)
            .getInt("cfg_level", 0)
        val pvSize = Capabilities.previewSize(this, camId, hiPreview && cfgLevel < 1)
        preview.previewSize = pvSize

        val ctl = CameraController(this)
        ctl.cameraId = camId
        ctl.outputAspect = pvSize.width.toFloat() / pvSize.height.toFloat()
        controller = ctl
        ctl.callback = object : CameraController.Callback {
            override fun onCapabilities(c: Caps) {
                caps = c
                preview.mirror = c.lensLabel == "FRONT"
                // 能力表到手后才能知道这台机器最大能数码变到几倍
                rebuildZoomChips()
                applyAspect()
                iso = ((c.isoMin + c.isoMax) / 4).coerceAtLeast(c.isoMin)
                shutterNs = (1_000_000_000L / 60).coerceIn(c.shutterMinNs, c.shutterMaxNs)
                ui.post { refreshStatus() }
            }

            override fun onError(msg: String) {
                ui.post { toast(msg) }
            }
        }
        ctl.start()

        preview.listener = object : PreviewView.Listener {
            override fun onSurfaceReady(surface: android.view.Surface) {
                if (fallbackOn) return   // 已降级到兼容预览，不再来回切
                surfaceReady = true
                ctl.attachPreview(surface)
            }

            override fun onHistogram(bins: IntArray) {
                ui.post { hist.setBins(bins) }
            }

            override fun onScene(skinRatio: Float) {
                ui.post { onSceneSample(skinRatio) }
            }

            override fun onGlError(message: String) {
                ui.post {
                    if (!glFault) {
                        glFault = true
                        status.text = "OPTI CORE\n" + message
                    }
                }
            }
        }

        preview.cameraSurfaceOrNull()?.let { ctl.attachPreview(it) }

        // 双指捏合变焦；双击 1× / 2× 切换；单指短按对焦；长按锁 AE/AF
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val next = (zoom * d.scaleFactor).coerceIn(1f, caps?.maxZoom ?: 1f)
                if (abs(next - zoom) > 0.01f) setZoomSilently(next)
                return true
            }
        })

        preview.setOnTouchListener(object : View.OnTouchListener {
            private var downAt = 0L
            private var x0 = 0f
            private var y0 = 0f
            private var lastTapAt = 0L
            private val longPress = Runnable {
                afLock = !afLock
                ctl.lockAfAe(afLock)
                overlay.locked = afLock
                toast(if (afLock) "AE/AF 已锁定" else "已解除锁定")
                refreshStatus()
            }

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                scale.onTouchEvent(e)
                if (scale.isInProgress) { ui.removeCallbacks(longPress); return true }
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downAt = System.currentTimeMillis()
                        x0 = e.x; y0 = e.y
                        ui.postDelayed(longPress, 620)
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(e.x - x0) > dp(14) || abs(e.y - y0) > dp(14)) {
                            ui.removeCallbacks(longPress)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        ui.removeCallbacks(longPress)
                        val dt = System.currentTimeMillis() - downAt
                        if (dt < 400) {
                            val now = System.currentTimeMillis()
                            if (now - lastTapAt < 300) {
                                lastTapAt = 0
                                setZoom(if (zoom > 1.05f) 1f else 2f.coerceAtMost(caps?.maxZoom ?: 1f))
                            } else {
                                lastTapAt = now
                                val nx = (e.x / v.width).coerceIn(0f, 1f)
                                val ny = (e.y / v.height).coerceIn(0f, 1f)
                                overlay.setFocus(nx, ny)
                                ctl.tapFocus(nx, ny)
                                ui.postDelayed({ overlay.tick() }, 700)
                            }
                        }
                        return true
                    }
                }
                return false
            }
        })

        overlay.onResume()
        applyPreset()
        ui.postDelayed({
            if (!surfaceReady && !fallbackOn) {
                fallbackOn = true
                fallback.visibility = View.VISIBLE
                status.text = "OPTI CORE\nGL 取景器未就绪 · 兼容预览"
            }
        }, 2500)
        setMode(Mode.STD)
        refreshThumb()
        refreshStatus()
        ctl.updateRepeating()
    }

    private var lastStamp = -1L
    private var stallCount = 0

    /** 取景看门狗：2 秒没新帧就重建一次会话，宁可闪一下也别定格。 */
    private val stallWatch = object : Runnable {
        override fun run() {
            if (controller != null && controller?.recording != true && !isFinishing) {
                val st = preview.frameStamp
                if (st != lastStamp) {
                    lastStamp = st
                    stallCount = 0
                } else {
                    stallCount++
                    if (stallCount >= 2) {
                        stallCount = 0
                        runCatching { controller?.nudge() }
                    }
                }
            }
            ui.postDelayed(this, 2000)
        }
    }

    override fun onResume() {
        super.onResume()
        controller?.canOpen = true
        overlay.onResume()
        ui.removeCallbacks(stallWatch)
        ui.postDelayed(stallWatch, 2500)
        preview.cameraSurfaceOrNull()?.let { controller?.attachPreview(it) }
    }

    override fun onPause() {
        controller?.canOpen = false
        ui.removeCallbacks(stallWatch)
        overlay.onPause()
        ui.removeCallbacks(recTick)
        if (controller?.recording == true) {
            val f = controller?.stopRecording()
            shutterBtn.recording = false
            shutterBtn.invalidate()
            timer.text = "00:00"
            f?.let { Storage.publishVideo(this, it, "OC_${Storage.stamp()}.mp4"); it.delete() }
        }
        super.onPause()
    }

    override fun onDestroy() {
        controller?.release()
        super.onDestroy()
    }

    // ----------------------------------------------------------------- utils

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------
    // 版本自检
    // ------------------------------------------------------------------
    private var updateDialog: UpdateDialog? = null
    private var updateBusy = false

    private fun myVersionCode(): Int = try {
        packageManager.getPackageInfo(packageName, 0).let {
            @Suppress("DEPRECATION")
            it.versionCode
        }
    } catch (e: Throwable) {
        0
    }

    /**
     * 静默查一次。只有"比本机新、且不是被忽略的那一版"才弹；
     * 联网失败就当没事发生，绝不弹错误框打扰拍照。
     */
    private fun checkUpdate(manual: Boolean) {
        Thread {
            val info = UpdateClient.fetch()
            UpdateStore.markChecked(this)
            val mine = myVersionCode()
            val ignored = UpdateStore.ignoredCode(this)
            ui.post {
                when {
                    info == null -> if (manual) toast("检查失败，网络不通或服务未响应")
                    info.versionCode <= mine -> if (manual) toast("已是最新版本 ${BuildConfig.VERSION_NAME}")
                    info.versionCode <= ignored -> if (manual) toast("该版本已被忽略，下个版本会再提示")
                    else -> showUpdate(info)
                }
            }
        }.start()
    }

    private fun showUpdate(info: UpdateInfo) {
        val dlg = updateDialog ?: UpdateDialog(this).also {
            it.onUpdate = { startUpdateDownload() }
            it.onLater = { it.dismiss() }
            it.onIgnore = {
                UpdateStore.ignore(this, pendingUpdate?.versionCode ?: 0)
                toast("已忽略此版本")
                it.dismiss()
            }
            root.addView(it, FrameLayout.LayoutParams(-1, -1))
            updateDialog = it
        }
        pendingUpdate = info
        dlg.bind(info)
        dlg.showCard()
    }

    private var pendingUpdate: UpdateInfo? = null

    private fun startUpdateDownload() {
        val info = pendingUpdate ?: return
        if (updateBusy) return
        updateBusy = true
        val dlg = updateDialog ?: return
        dlg.startDownload()

        Thread {
            val apk = File(cacheDir, "opticore-${info.versionName}.apk")
            if (apk.exists() && info.sizeBytes > 0 && apk.length() == info.sizeBytes) {
                ui.post { installApk(apk) }
                return@Thread
            }
            val meter = FastDownload.Meter()
            val started = System.currentTimeMillis()
            var lastBytes = 0L
            var lastAt = started
            var speed = 0L
            val ticker = Thread {
                while (updateBusy) {
                    val now = System.currentTimeMillis()
                    val done = meter.done.get()
                    val dt = now - lastAt
                    if (dt >= 400) {
                        speed = ((done - lastBytes) * 1000 / dt)
                        lastBytes = done
                        lastAt = now
                    }
                    val d = done
                    val t = meter.total
                    ui.post { updateDialog?.setProgress(d, t, speed) }
                    try { Thread.sleep(180) } catch (e: InterruptedException) { break }
                }
            }
            ticker.start()

            val ok = FastDownload.download(info.apkUrl, apk, meter, 3)
            updateBusy = false
            ticker.interrupt()

            ui.post {
                if (ok && apk.length() > 0) {
                    updateDialog?.setProgress(apk.length(), apk.length(), speed)
                    updateDialog?.setStatus("下载完成，正在调起安装…")
                    installApk(apk)
                } else {
                    updateDialog?.failBack()
                    updateDialog?.setStatus("下载失败，换个网络再试")
                }
            }
        }.start()
    }

    private fun installApk(file: File) {
        try {
            val uri = ApkProvider.uriFor(packageName, file)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
            updateDialog?.dismiss()
        } catch (e: Throwable) {
            updateDialog?.setStatus("无法调起安装器：${e.message}")
        }
    }

    private fun navBarHeight(): Int {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(0)
    }

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    /** 闪光灯：外圈 + 闪电，关/自动/强制/常亮四种表现。 */
    private class FlashIcon(ctx: Context) : View(ctx) {
        var mode = 0
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.2f)
            color = Look.p.stroke
        }
        private val bolt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Look.p.text
        }
        private val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Look.p.text
            textSize = dp(8f)
            typeface = Typeface.MONOSPACE
        }

        private fun dp(v: Float) = v * resources.displayMetrics.density

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = kotlin.math.min(cx, cy)
            canvas.drawCircle(cx, cy, r - dp(5f), ring)

            val k = r / 12f
            val path = Path()
            path.moveTo(cx + 2.4f * k, cy - 6.4f * k)
            path.lineTo(cx - 3.2f * k, cy + 0.8f * k)
            path.lineTo(cx - 0.2f * k, cy + 0.8f * k)
            path.lineTo(cx - 1.6f * k, cy + 6.6f * k)
            path.lineTo(cx + 3.4f * k, cy - 1.4f * k)
            path.lineTo(cx + 0.4f * k, cy - 1.4f * k)
            path.close()

            when (mode) {
                0 -> {
                    bolt.style = Paint.Style.STROKE
                    bolt.strokeWidth = dp(1.2f)
                    bolt.color = Look.p.textDim
                }
                3 -> {
                    bolt.style = Paint.Style.FILL
                    bolt.color = Look.p.accent
                }
                else -> {
                    bolt.style = Paint.Style.FILL
                    bolt.color = Look.p.text
                }
            }
            canvas.drawPath(path, bolt)
            if (mode == 1) canvas.drawText("A", cx + r * 0.40f, cy + r * 0.74f, tag)
            if (mode == 2) canvas.drawText("F", cx + r * 0.40f, cy + r * 0.74f, tag)
        }
    }

    /** 前后摄切换：双向回转箭头。 */
    private class FlipIcon(ctx: Context, private val onTap: () -> Unit) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.4f)
            color = Look.p.text
            strokeCap = Paint.Cap.ROUND
        }

        private fun dp(v: Float) = v * resources.displayMetrics.density

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = kotlin.math.min(cx, cy) - dp(9f)
            val box = android.graphics.RectF(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(box, 205f, 130f, false, p)
            canvas.drawArc(box, 25f, 130f, false, p)

            val a = Math.toRadians(335.0)
            val ax = (cx + r * Math.cos(a)).toFloat()
            val ay = (cy + r * Math.sin(a)).toFloat()
            canvas.drawLine(ax, ay, ax - dp(5f), ay - dp(0.5f), p)
            canvas.drawLine(ax, ay, ax - dp(0.5f), ay - dp(5f), p)

            val b = Math.toRadians(155.0)
            val bx = (cx + r * Math.cos(b)).toFloat()
            val by = (cy + r * Math.sin(b)).toFloat()
            canvas.drawLine(bx, by, bx + dp(5f), by + dp(0.5f), p)
            canvas.drawLine(bx, by, bx + dp(0.5f), by + dp(5f), p)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_UP) { performClick(); onTap() }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    /** 设置入口：齿轮。 */
    private class GearIcon(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.3f)
            color = Look.p.textDim
            strokeCap = Paint.Cap.ROUND
        }

        private fun dp(v: Float) = v * resources.displayMetrics.density

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = kotlin.math.min(cx, cy) - dp(10f)
            canvas.drawCircle(cx, cy, r * 0.50f, p)
            for (i in 0 until 8) {
                val a = Math.toRadians(i * 45.0)
                val x0 = (cx + r * 0.70f * Math.cos(a)).toFloat()
                val y0 = (cy + r * 0.70f * Math.sin(a)).toFloat()
                val x1 = (cx + r * Math.cos(a)).toFloat()
                val y1 = (cy + r * Math.sin(a)).toFloat()
                canvas.drawLine(x0, y0, x1, y1, p)
            }
        }
    }

    private class ShutterButton(
        ctx: Context,
        private val onTap: () -> Unit,
        private val onLong: (() -> Unit)? = null
    ) : View(ctx) {
        var video = false
        var recording = false
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.6f)
            color = if (Look.p.isDark) 0x78FFFFFF else 0x661B1F22
        }
        private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // 浅色托盘是白的，快门必须是深色实体，否则整颗按钮溶进背景
            color = if (Look.p.isDark) 0xFFFFFFFF.toInt() else 0xFF1B1F22.toInt()
        }
        private var pressed = false

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = kotlin.math.min(cx, cy) - dp(3f)
            canvas.drawCircle(cx, cy, r, ring)
            if (video) {
                if (recording) {
                    val half = (r - dp(9f)) * 0.42f
                    canvas.drawRoundRect(
                        cx - half, cy - half, cx + half, cy + half, dp(4f), dp(4f), inner
                    )
                } else {
                    canvas.drawCircle(cx, cy, r - dp(6f), inner)
                }
            } else {
                canvas.drawCircle(cx, cy, r - dp(7f), inner)
            }
            if (pressed && !video) {
                canvas.drawCircle(cx, cy, r - dp(12f), ring)
            }
        }

        private var longFired = false
        private val longPress = Runnable {
            if (onLong != null) {
                longFired = true
                pressed = false
                invalidate()
                onLong.invoke()
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pressed = true
                    longFired = false
                    if (onLong != null) postDelayed(longPress, 550)
                }
                MotionEvent.ACTION_UP -> {
                    pressed = false
                    removeCallbacks(longPress)
                    if (!longFired) {
                        performClick()
                        onTap()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    pressed = false
                    removeCallbacks(longPress)
                }
            }
            invalidate()
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        private fun dp(v: Float): Float = v * resources.displayMetrics.density
    }
}