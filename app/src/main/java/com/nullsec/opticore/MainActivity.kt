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
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
import com.nullsec.opticore.gl.PreviewView
import com.nullsec.opticore.ui.AboutView
import com.nullsec.opticore.ui.ArcSliderView
import com.nullsec.opticore.ui.HistogramView
import com.nullsec.opticore.ui.OverlayView
import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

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
    private lateinit var about: AboutView
    private var chipsBar: LinearLayout? = null
    private var manualMode = false

    private enum class Mode(val label: String) { STD("标准"), PRO("专业"), VID("录像") }
    private var mode = Mode.STD
    private lateinit var modeBar: LinearLayout
    private lateinit var chipsRow: HorizontalScrollView
    private lateinit var timer: TextView
    private lateinit var shutterBtn: ShutterButton
    private var arcOpen = false
    private var recStartAt = 0L
    private var crashFile: File? = null
    private var crashLine: String? = null

    private var controller: CameraController? = null
    private var caps: Caps? = null

    private var param = P.EV
    private var presetId = 0
    private var frames = 1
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
        installCrashHandler()
        immersive()
        buildUi()
        reportLastCrash()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            boot()
            askAudio()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 7)
        }
    }

    private fun immersive() {
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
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
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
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

        overlay = OverlayView(this)
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        // 顶部信息坞
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(38), dp(14), 0)
        }
        status = TextView(this).apply {
            setTextColor(Color.parseColor("#D8D8D8"))
            textSize = 10f
            letterSpacing = 0.16f
            typeface = Typeface.MONOSPACE
            text = "OPTI CORE\n正在初始化"
        }
        top.addView(status, LinearLayout.LayoutParams(0, -2, 1f))

        hist = HistogramView(this)
        top.addView(hist, LinearLayout.LayoutParams(dp(104), dp(42)).apply { marginEnd = dp(4) })
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))


        // 底部控制
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
        }

        // 模式切换：标准 / 专业 / 录像（贴底部，拇指区）
        modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(2), dp(14), dp(8))
        }
        Mode.values().forEach { m ->
            val v = chip(m.label) { setMode(m) }
            v.tag = m
            modeBar.addView(v)
        }
        bottom.addView(modeBar, LinearLayout.LayoutParams(-1, -2))

        arc = ArcSliderView(this)
        arc.visibility = View.GONE
        bottom.addView(arc, LinearLayout.LayoutParams(-1, dp(150)))

        val paramRow = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
        }
        chipsRow = paramRow
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(6), dp(14), dp(2))
        }
        P.values().forEach { p ->
            chips.addView(chip(p.label) { selectParam(p) }.also { it.tag = p })
        }
        chips.addView(chip("⋯") { togglePanel() })
        chips.addView(chip("AUTO") { toggleAuto() })
        chipsBar = chips
        paramRow.addView(chips)
        bottom.addView(paramRow, LinearLayout.LayoutParams(-1, -2))

        timer = TextView(this).apply {
            setTextColor(Color.parseColor("#FF5A5A"))
            textSize = 11f
            letterSpacing = 0.12f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            text = "00:00"
            visibility = View.GONE
            setPadding(0, 0, 0, dp(4))
        }
        bottom.addView(timer, LinearLayout.LayoutParams(-1, -2))

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(6), dp(22), dp(34))
        }
        presetChip = chip("NEUTRAL") { cyclePreset() }
        actionRow.addView(presetChip, LinearLayout.LayoutParams(0, -2, 1f).apply { gravity = Gravity.START })

        shutterBtn = ShutterButton(this) { onShutter() }
        actionRow.addView(shutterBtn, LinearLayout.LayoutParams(dp(76), dp(76)))

        val camChip = chip("1×") { switchCamera() }
        actionRow.addView(camChip, LinearLayout.LayoutParams(0, -2, 1f).apply { gravity = Gravity.END })
        camChip.gravity = Gravity.END or Gravity.CENTER_VERTICAL

        bottom.addView(actionRow, LinearLayout.LayoutParams(-1, -2))

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(30))
            setBackgroundColor(Color.argb(242, 8, 8, 8))
            visibility = View.GONE
        }
        bottom.addView(panel, LinearLayout.LayoutParams(-1, -2))

        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun chip(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor("#EDEDED"))
            textSize = 10f
            letterSpacing = 0.14f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(13), dp(7), dp(13), dp(7))
            background = pill(Color.argb(46, 255, 255, 255), 0)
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
                if (active) Color.argb(38, 0, 229, 255) else Color.argb(46, 255, 255, 255),
                if (active) Color.parseColor("#00E5FF") else 0
            )
            v.setTextColor(if (active) Color.parseColor("#00E5FF") else Color.parseColor("#EDEDED"))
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

    private fun updateArcText() {
        arc.valueText = when (param) {
            P.EV -> String.format("%+.1f EV", ev)
            P.ISO -> "$iso"
            P.SHUTTER -> fmtShutter(shutterNs)
            P.WB -> "$kelvin K"
            P.FOCUS -> fmtFocus()
        }
        arc.invalidate()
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
                if (controller?.recording == true) append(" · REC")
                return@buildString
            }
            append(c.lensLabel).append(" · ").append(if (rawMode) "RAW16" else "YUV")
            append(" · sRGB")
            append('\n')
            append(String.format("%.1fMP · %d×%d", mp, c.sensorW, c.sensorH))
            if (mode == Mode.PRO) {
                if (manualMode) append(" · M")
                if (afLock) append(" · LOCK")
                if (frames > 1) append(" · ${frames}F")
            }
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
            refreshStatus()
        }
    }

    private fun togglePanel() {
        panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (panel.childCount == 0) buildPanel()
    }

    private fun buildPanel() {
        panel.addView(sectionTitle("处理域"))
        val domainRow = row()
        domainRow.addView(toggle("RAW16", rawMode) { on -> toggleRaw(on) })
        domainRow.addView(toggle("DNG 直出", wantDng) { on -> wantDng = on })
        panel.addView(domainRow)

        panel.addView(sectionTitle("分辨率"))
        val resRow = row()
        val sizes = caps?.let { Capabilities.resolutionChoices(it, rawMode) } ?: emptyList()
        sizes.forEach { s ->
            val label = "${(s.width * s.height / 1_000_000.0).let { String.format("%.0f", it) }}MP"
            resRow.addView(toggle(label, false) {
                controller?.reconfigure(s, rawMode)
                refreshStatus()
            })
        }
        panel.addView(resRow)

        panel.addView(sectionTitle("多帧堆栈"))
        val frameRow = row()
        listOf(1, 3, 5).forEach { n ->
            frameRow.addView(toggle("${n}F", frames == n) { frames = n })
        }
        panel.addView(frameRow)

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
        panel.addView(auxRow)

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
        ioRow.addView(toggle("关于", false) { about.visibility = View.VISIBLE })
        panel.addView(ioRow)
    }

    private fun sectionTitle(t: String) = TextView(this).apply {
        text = t
        setTextColor(Color.argb(110, 255, 255, 255))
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

    private fun paintToggle(v: TextView, active: Boolean) {
        v.background = pill(
            if (active) Color.argb(38, 0, 229, 255) else Color.argb(46, 255, 255, 255),
            if (active) Color.parseColor("#00E5FF") else 0
        )
        v.setTextColor(if (active) Color.parseColor("#00E5FF") else Color.parseColor("#EDEDED"))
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
        hist.visibility = if (m == Mode.PRO) View.VISIBLE else View.GONE
        timer.visibility = if (m == Mode.VID) View.VISIBLE else View.GONE
        arc.visibility = if (m == Mode.PRO && arcOpen) View.VISIBLE else View.GONE
        shutterBtn.video = (m == Mode.VID)
        shutterBtn.invalidate()
        if (m != Mode.PRO) {
            manualMode = false
            afLock = false
            overlay.locked = false
            controller?.let { it.manual = false; it.afLocked = false }
            pushToController()
        }
        refreshStatus()
    }

    private fun styleModeBar() {
        for (i in 0 until modeBar.childCount) {
            val v = modeBar.getChildAt(i) as? TextView ?: continue
            val active = v.tag == mode
            v.background = pill(
                if (active) Color.argb(52, 0, 229, 255) else Color.argb(30, 255, 255, 255),
                if (active) Color.parseColor("#00E5FF") else 0
            )
            v.setTextColor(if (active) Color.parseColor("#00E5FF") else Color.parseColor("#B0B0B0"))
        }
    }

    private fun onShutter() {
        if (mode == Mode.VID) toggleVideo() else shoot()
    }

    private val recTick = object : Runnable {
        override fun run() {
            if (controller?.recording != true) return
            val s = (System.currentTimeMillis() - recStartAt) / 1000
            timer.text = String.format("● %02d:%02d", s / 60, s % 60)
            ui.postDelayed(this, 500)
        }
    }

    private fun toggleVideo() {
        val c = controller ?: return
        if (c.recording) {
            ui.removeCallbacks(recTick)
            val f = c.stopRecording()
            shutterBtn.recording = false
            shutterBtn.invalidate()
            timer.text = "00:00"
            if (f == null) { toast("录像未写入"); return }
            val ok = Storage.publishVideo(this, f, "OC_${Storage.stamp()}.mp4")
            f.delete()
            toast(if (ok) "录像已保存" else "写入相册失败")
            refreshStatus()
            return
        }
        val target = Storage.tempFile(this, "mp4")
        if (!c.startRecording(target)) {
            target.delete()
            toast("录像启动失败")
            return
        }
        shutterBtn.recording = true
        shutterBtn.invalidate()
        recStartAt = System.currentTimeMillis()
        timer.text = "● 00:00"
        ui.post(recTick)
        toast("录制中")
    }

    private fun shoot() {
        val c = controller ?: return
        val evScale = 2.0.pow((ev * 0.12).toDouble()).toFloat()
        c.shoot(
            frames, evScale, 0f, 1f, 0f, 0f, 0.55f,
            customLut ?: Presets.lutFor(presetId), wantDng,
            { msg -> ui.post { toast(msg) } },
            { err -> ui.post { toast(err) } }
        )
    }

    // --------------------------------------------------------------- lifecycle

    private fun boot() {
        cameraIds = Capabilities.listCameras(this)
        if (cameraIds.isEmpty()) { toast("无可用摄像头"); return }

        about = AboutView(this, Native.version())
        about.visibility = View.GONE
        root.addView(about, FrameLayout.LayoutParams(-1, -1))

        val mgr = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        cameraIndex = cameraIds.indexOfFirst {
            mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
        }.coerceAtLeast(0)

        val camId = cameraIds[cameraIndex]
        preview.previewSize = Capabilities.previewSize(this, camId)

        val ctl = CameraController(this)
        ctl.cameraId = camId
        controller = ctl
        ctl.callback = object : CameraController.Callback {
            override fun onCapabilities(c: Caps) {
                caps = c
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

        preview.setOnTouchListener(object : View.OnTouchListener {
            private var downAt = 0L
            private var x0 = 0f
            private var y0 = 0f
            private val longPress = Runnable {
                afLock = !afLock
                ctl.lockAfAe(afLock)
                overlay.locked = afLock
                toast(if (afLock) "AE/AF 已锁定" else "已解除锁定")
                refreshStatus()
            }

            override fun onTouch(v: View, e: MotionEvent): Boolean {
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
                        if (System.currentTimeMillis() - downAt < 400) {
                            val nx = (e.x / v.width).coerceIn(0f, 1f)
                            val ny = (e.y / v.height).coerceIn(0f, 1f)
                            overlay.setFocus(nx, ny)
                            ctl.tapFocus(nx, ny)
                            ui.postDelayed({ overlay.tick() }, 700)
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
        refreshStatus()
        ctl.updateRepeating()
    }

    override fun onResume() {
        super.onResume()
        overlay.onResume()
    }

    override fun onPause() {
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

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private class ShutterButton(ctx: Context, private val onTap: () -> Unit) : View(ctx) {
        var video = false
        var recording = false
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.6f)
            color = Color.argb(120, 255, 255, 255)
        }
        private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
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

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> pressed = true
                MotionEvent.ACTION_UP -> {
                    pressed = false
                    performClick()
                    onTap()
                }
                MotionEvent.ACTION_CANCEL -> pressed = false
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