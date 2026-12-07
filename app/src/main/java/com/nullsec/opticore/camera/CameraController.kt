package com.nullsec.opticore.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.RggbChannelVector
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.util.Rational
import android.util.Size
import android.view.Surface
import com.nullsec.opticore.core.Caps
import com.nullsec.opticore.core.Capabilities
import com.nullsec.opticore.core.Native
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.pow

/**
 * Camera2 会话管理。
 *
 * 三条路径共用一套会话：预览走 GL，静态帧走 YUV_420_888 或 RAW16，
 * 录像走 MediaRecorder 的 Surface。
 *
 * 关键点：Image 在监听里立刻拷贝并 close，原生层拿到的是自有缓冲；
 * 所有 CaptureRequest 走 [safeBuild]，设备拒绝某个键时只丢这个键，不抛到 UI 线程。
 */
class CameraController(private val ctx: Context) {

    interface Callback {
        fun onCapabilities(caps: Caps)
        fun onError(msg: String)
    }

    /** 已从 Image 拷出的帧；Image 在构造完成后就已 close。 */
    class Frame(
        val w: Int, val h: Int,
        val y: ByteBuffer, val u: ByteBuffer, val v: ByteBuffer,
        val yStride: Int, val uStride: Int, val uPixel: Int,
        val raw: ByteBuffer?, val rawStride: Int
    )

    var callback: Callback? = null
    var caps: Caps? = null
        private set

    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private val io: ExecutorService = Executors.newSingleThreadExecutor()

    var cameraId: String = "0"
    var stillSize: Size = Size(0, 0)
    var useRaw = false

    // 手动参数
    var manual = false
    var iso = 400
    var exposureNs = 8_000_000L
    var ev = 0
    var wbKelvin = 5200
    var manualWb = false
    var focusDiag = 0f
    var afLocked = false
    var zoom = 1f

    /** 成片裁切画幅（宽/高）。0 = 不裁。取景框看到的范围就是这里裁出来的范围。 */
    @Volatile var stillAspect = 0f
    var flash = 0        // 0 关 / 1 自动 / 2 强制 / 3 常亮

    /** 预览流的宽高比。裁剪区必须与它一致，否则 HAL 会把 4:3 的传感器区域
     *  横向压进 16:9 的输出——这就是"画面被拉伸"的根源。 */
    var outputAspect = 16f / 9f
    var deviceRotation = 0
    /** 照片方向手工补偿，0/90/180/270，给不同 HAL 的奇葩方向兜底。 */
    var photoRotOffset = 0
    /** HDR 包围：三帧 −1.5 / 0 / +1.5 EV 融合。手动曝光模式下不生效。 */
    var hdr = false
    /** 人像虚化强度 0..1，成片在原生层按肤色掩膜糊背景。 */
    var bokeh = 0f
    /** 人像强度：成片磨皮用，和取景器的 shader 是两个数（预览只负责"看见"） */
    var beauty = 0f
    /** 色度降噪强度 0..1，成片在原生层做亮度引导的 3×3 色度平均。 */
    var denoise = 0f
    /** 阴影提亮 0..1（base-detail 局部映射）。 */
    var shadow = 0f
    var faceCount = 0
        private set

    private var resultCcm: FloatArray? = null
    private var resultGains: FloatArray? = null
    /** 上一帧的实际 ISO，色度抑制的噪声先验用它。 */
    @Volatile var lastIso = 400
    private var lastExposure = 8_000_000L

    /** 当前实际曝光时间（纳秒），给状态栏算快门角用。 */
    val lastExposureNs: Long get() = lastExposure

    // 录像
    private var recorder: MediaRecorder? = null
    var recording = false
        private set
    private var recordFile: File? = null

    fun start() {
        handlerThread = HandlerThread("oc-camera").also { it.start() }
        handler = Handler(handlerThread!!.looper)
    }

    /** 关闭硬件句柄，但保留消息线程，便于切换到另一颗摄像头。 */
    fun stop() {
        runCatching { if (recording) recorder?.stop() }
        recording = false
        runCatching { recorder?.release() }
        recorder = null
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        session = null
        device = null
        reader = null
    }

    fun release() {
        stop()
        handlerThread?.quitSafely()
        handlerThread = null
        io.shutdown()
    }

    fun switchTo(id: String) {
        stop()
        cameraId = id
        stillSize = Size(0, 0)
        previewSurface?.let { open(it) }
    }

    fun attachPreview(surface: Surface) {
        // 窗口面重建（旋转、切回前台）时不能只改字段：老会话还挂在已废弃的面上，
        // 取景就停在最后一帧。换面必须重建会话。
        if (device != null) {
            if (previewSurface !== surface) {
                previewSurface = surface
                if (!recording) createSession(surface)
            }
            return
        }
        previewSurface = surface
        open(surface)
    }

    /** 取景卡死时的兜底：重建一次预览会话。 */
    fun nudge() {
        if (recording || !canOpen) return
        val now = System.currentTimeMillis()
        if (now - lastNudgeAt < 5000) return
        lastNudgeAt = now
        val s = previewSurface ?: return
        val d = device ?: return
        if (d == null) return
        createSession(s)
    }

    /** 换一条预览通路（GL 失败时切到兼容 SurfaceView）。 */
    fun rebind(surface: Surface) {
        stop()
        previewSurface = surface
        open(surface)
    }

    private fun open(preview: Surface) {
        if (device != null) return
        if (!canOpen) return
        val c = runCatching { Capabilities.probe(ctx, cameraId) }.getOrNull()
        if (c == null) { callback?.onError("读取相机特性失败"); return }
        caps = c
        // 降档后按档位收敛配置：宁可少给功能，也要能出画面
        if (cfgLevel >= 3) {
            useRaw = false
        }
        if (useRaw && !c.hasRaw) useRaw = false
        if (stillSize.width == 0) {
            stillSize = if (useRaw) (c.rawSizes.firstOrNull() ?: c.yuvSizes.first())
            else c.yuvSizes.first()
        }
        if (cfgLevel >= 2) {
            val cap = c.yuvSizes.filter { it.width.toLong() * it.height <= 8_000_000L }
            cap.maxByOrNull { it.width.toLong() * it.height }?.let { stillSize = it }
        }
        callback?.onCapabilities(c)
        try {
            mgr.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    createSession(preview)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close(); device = null
                }

                override fun onError(d: CameraDevice, error: Int) {
                    // 顺序不能反：先停会话、再放 reader，最后才关设备。
                    // 早先没放 reader 就重开，缓冲还挂在旧设备上，第二次必然再报 3。
                    runCatching { session?.close() }
                    session = null
                    runCatching { reader?.close() }
                    reader = null
                    runCatching { d.close() }
                    device = null
                    sessionBuilding = false
                    errorStreak++
                    // 这一档配置连一帧都没出就报错，说明不是抖动，是配置本身吃不下，
                    // 立刻降档，别等第二次。
                    val early = lastResultAt == 0L
                    if ((errorStreak >= 2 || early) && cfgLevel < 3) {
                        cfgLevel++
                        prefs.edit().putInt("cfg_level", cfgLevel).apply()
                    }
                    // 第一次偶发错误静默重开：用户正在取景，弹一句"相机异常"只会吓人，
                    // 真正恢复不了的时候（第二次）才说话。
                    // 同一档位只提示一次。以前每报一次错就弹一次"最稳配置"，
                    // 正常取景时反复横跳的提示比错误本身还吵。
                    if (errorStreak >= 2 && lastNotifiedLevel != cfgLevel) {
                        lastNotifiedLevel = cfgLevel
                        callback?.onError(
                            if (cfgLevel >= 3) "相机不稳，已切到兼容配置并在重开"
                            else "相机不稳，已降到第 $cfgLevel 级配置并在重开"
                        )
                    }
                    // 退避：800 → 1600 → 3200 → 6400，上限 6 秒。
                    // 固定 800ms 重开太快，HAL 还没把传感器放掉，等于自己跟自己抢。
                    val delay = minOf(800L shl minOf(errorStreak, 3), 6000L)
                    handler?.postDelayed({
                        if (device == null && canOpen) previewSurface?.let { open(it) }
                    }, delay)
                }
            }, handler)
        } catch (t: Throwable) {
            callback?.onError("openCamera: ${t.message}")
        }
    }

    private var sessionBuilding = false

    // ---------------------------------------------------------- 错误 3 的处置
    // ERROR_CAMERA_DEVICE 基本都来自"这组 surface / 尺寸组合这台机器吃不下"，
    // 偶发一次能靠重开恢复；连着来就是配置问题，重开多少次都一样。
    // 所以先把次数记下来，第二次起降一档配置并落盘，下次开 App 直接用能跑的那档。
    private val prefs by lazy { ctx.getSharedPreferences("opticore", android.content.Context.MODE_PRIVATE) }
    @Volatile var cfgLevel: Int = 0
    private var errorStreak = 0
    private var lastNotifiedLevel = -1
    private var lastResultAt = 0L

    init {
        cfgLevel = prefs.getInt("cfg_level", 0)
    }

    /** 配置降级档：0 正常 / 1 预览降到 720p 级 / 2 再压静态尺寸 / 3 完全不用 RAW。 */
    fun resetConfigLevel() {
        cfgLevel = 0
        errorStreak = 0
        prefs.edit().putInt("cfg_level", 0).apply()
    }

    /** 前台才允许开/重开相机：后台 openCamera 会直接 CAMERA_DISABLED。 */
    @Volatile var canOpen = true
    private var lastNudgeAt = 0L

    private fun createSession(preview: Surface) {
        val c = caps ?: return
        // 会话正在配，再来一次就会撞出 CameraDevice error 3
        if (sessionBuilding) return
        sessionBuilding = true
        runCatching { session?.close() }
        session = null
        runCatching { reader?.close() }
        reader = null

        val format = if (useRaw) ImageFormat.RAW_SENSOR else ImageFormat.YUV_420_888
        val r = runCatching { ImageReader.newInstance(stillSize.width, stillSize.height, format, 6) }
            .getOrElse {
                // 部分机型全尺寸下不给 6 张缓冲，退到 2 张仍可单帧
                runCatching { ImageReader.newInstance(stillSize.width, stillSize.height, format, 2) }
                    .getOrNull()
            }
        if (r == null) {
            callback?.onError("无法创建静态帧缓冲 ${stillSize.width}×${stillSize.height}")
            return
        }
        reader = r
        val surfaces = listOf(preview, r.surface)
        @Suppress("DEPRECATION")
        runCatching {
            device?.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    sessionBuilding = false
                    session = s
                    requestPreview()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    sessionBuilding = false
                    // 该尺寸这组 surface 不吃，退最小可用尺寸再试一次
                    val fallback = caps?.yuvSizes?.lastOrNull()
                    if (!useRaw && fallback != null && fallback != stillSize) {
                        stillSize = fallback
                        createSession(preview)
                    } else {
                        callback?.onError("会话配置失败：${stillSize.width}×${stillSize.height}")
                    }
                }
            }, handler)
        }.onFailure {
            sessionBuilding = false
            callback?.onError("createCaptureSession: ${it.message}")
        }
    }

    private fun requestPreview() {
        val s = session ?: return
        val req = safeBuild(CameraDevice.TEMPLATE_PREVIEW, false) ?: return
        runCatching { s.setRepeatingRequest(req, resultCb, handler) }
    }

    /** 分辨率或 RAW 开关变化后必须重建会话。 */
    fun reconfigure(size: Size, raw: Boolean) {
        if (recording) return
        stillSize = size
        useRaw = raw
        previewSurface?.let { createSession(it) }
    }

    // ------------------------------------------------------------ 请求构建

    /**
     * 构建请求：逐键 set 各自 try，任何一个被设备拒绝就跳过，整体 build 再兜一次。
     * 宁可少一个参数，也不让异常冒到 UI 线程。
     */
    private fun safeBuild(template: Int, still: Boolean, evBias: Float = 0f): CaptureRequest? {
        val d = device ?: return null
        val built = runCatching {
            val b = d.createCaptureRequest(template)
            previewSurface?.let { b.addTarget(it) }
            if (still) reader?.let { b.addTarget(it.surface) }
            applyCommon(b, still, evBias)
            b.build()
        }
        if (built.isSuccess) return built.getOrNull()

        // 退了：模板默认值 + 目标面，保证预览/拍摄不断流
        val plain = runCatching {
            val b = d.createCaptureRequest(template)
            previewSurface?.let { b.addTarget(it) }
            if (still) reader?.let { b.addTarget(it.surface) }
            b.build()
        }
        callback?.onError("部分参数被设备拒绝，已回退默认")
        return plain.getOrNull()
    }

    private fun applyCommon(b: CaptureRequest.Builder, still: Boolean = false, evBias: Float = 0f) {
        val c = caps ?: return

        fun put(key: CaptureRequest.Key<Int>, v: Int) { runCatching { b.set(key, v) } }
        fun putLong(key: CaptureRequest.Key<Long>, v: Long) { runCatching { b.set(key, v) } }
        fun putF(key: CaptureRequest.Key<Float>, v: Float) { runCatching { b.set(key, v) } }

        if (manual && c.supportsManualSensor) {
            // CONTROL_MODE=OFF 时 AE / AWB 必须 OFF，否则 camera3 直接抛
            // IllegalArgumentException —— 这就是专业模式调参闪退的根因。
            put(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
            put(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            put(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            put(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(c.isoMin, c.isoMax))
            putLong(
                CaptureRequest.SENSOR_EXPOSURE_TIME,
                exposureNs.coerceIn(c.shutterMinNs, c.shutterMaxNs)
            )
            // 手动白平衡：TRANSFORM_MATRIX 要求 GAINS 与 TRANSFORM 同时在场
            val gv = if (manualWb) kelvinGains(wbKelvin) else gainVector(resultGains ?: floatArrayOf(1f, 1f, 1f))
            runCatching {
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS, gv)
                b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, colorTransform(currentCcm()))
            }
            put(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            putF(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                if (afLocked && c.focusMax > 0f) focusDiag * c.focusMax else 0f
            )
            // 手动曝光下 AE 已关，AE 闪光不会触发，只能直接给 FLASH_MODE
            if (flash == 3) {
                runCatching { b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH) }
            } else if (flash == 2 && still) {
                runCatching { b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE) }
            }
        } else {
            put(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            // HDR 三帧里只闪一次会让后两帧发黑，所以包围期间强制不闪
            val ae = if (hdr) CaptureRequest.CONTROL_AE_MODE_ON else when (flash) {
                1 -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                2 -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CaptureRequest.CONTROL_AE_MODE_ON
            }
            put(CaptureRequest.CONTROL_AE_MODE, ae)
            // 只有手电筒态需要显式给 FLASH_MODE；其余交给 AE 控制。
            // 之前无条件写 FLASH_MODE_OFF，天玑这颗 HAL 会据此跳过闪光。
            if (flash == 3) {
                runCatching { b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH) }
            } else if (flash == 2 && still && !hdr) {
                runCatching { b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE) }
            }
            put(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            put(
                CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                Math.round(ev + evBias).coerceIn(c.evMin, c.evMax)
            )
            runCatching {
                b.set(
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
                )
            }
            if (afLocked && c.focusMax > 0f) {
                put(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                putF(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiag * c.focusMax)
            } else {
                put(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
        }

        // 数字变焦走 SCALER_CROP_REGION。裁剪矩形必须与输出流同比例：
        // 直接把 4:3 有效阵列当成裁剪框交给 16:9 预览流，画面一定被横向压扁。
        if (c.sensorW > 0 && c.sensorH > 0) {
            val z = zoom.coerceIn(1f, c.maxZoom)
            val want = if (still && stillSize.width > 0)
                stillSize.width.toFloat() / stillSize.height.toFloat()
            else outputAspect
            val aa = c.sensorW.toFloat() / c.sensorH.toFloat()
            var bw: Float
            var bh: Float
            if (aa > want) { bh = c.sensorH.toFloat(); bw = bh * want }
            else { bw = c.sensorW.toFloat(); bh = bw / want }
            val cw = (bw / z).toInt().coerceAtLeast(16)
            val chh = (bh / z).toInt().coerceAtLeast(16)
            val cx = (c.activeLeft + (c.sensorW - cw) / 2f).toInt()
            val cy = (c.activeTop + (c.sensorH - chh) / 2f).toInt()
            runCatching {
                b.set(CaptureRequest.SCALER_CROP_REGION, android.graphics.Rect(cx, cy, cx + cw, cy + chh))
            }
        }
        // 反馈给 UI 的实际 ISO/曝光值，便于手动模式显示
        lastRequestIso = if (manual) iso else lastIso
    }

    var lastRequestIso: Int = 0
        private set

    fun updateRepeating() {
        if (recording) return
        requestPreview()
    }

    private val resultCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult
        ) {
            runCatching {
                result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { t ->
                    val m = FloatArray(9)
                    for (i in 0..8) m[i] = t.getElement(i, 0).toFloat()
                    resultCcm = m
                }
                result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g ->
                    resultGains = floatArrayOf(g.red, g.greenEven, g.blue)
                }
                result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
                result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExposure = it }
                // 4 秒内没有结果说明是新会话：旧计数作废；连续有结果就清零
                val now = System.currentTimeMillis()
                if (now - lastResultAt > 4000L) errorStreak = 0
                lastResultAt = now
                result.get(CaptureResult.STATISTICS_FACES)?.let { faceCount = it.size }
            }
        }
    }

    /** 点按对焦/测光。 */
    fun tapFocus(nx: Float, ny: Float) {
        val c = caps ?: return
        val s = session ?: return
        if (recording) return
        val w = c.sensorW
        val h = c.sensorH
        if (w <= 0 || h <= 0) return
        val box = (w * 0.12f).toInt().coerceAtLeast(40)
        val cx = (nx * w).toInt().coerceIn(box, (w - box).coerceAtLeast(box))
        val cy = (ny * h).toInt().coerceIn(box, (h - box).coerceAtLeast(box))
        val rect = android.graphics.Rect(cx - box, cy - box, cx + box, cy + box)
        runCatching {
            val d = device ?: return
            val mr = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            previewSurface?.let { b.addTarget(it) }
            applyCommon(b)
            runCatching { b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(mr)) }
            runCatching { b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(mr)) }
            runCatching { b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO) }
            runCatching { b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START) }
            s.capture(b.build(), resultCb, handler)
            handler?.postDelayed({ requestPreview() }, 900)
        }
    }

    fun applyZoom(z: Float) {
        zoom = z.coerceIn(1f, caps?.maxZoom ?: 1f)
        updateRepeating()
    }

    fun lockAfAe(lock: Boolean) {
        afLocked = lock
        if (lock) {
            iso = lastIso
            exposureNs = lastExposure
        }
        updateRepeating()
    }

    // ------------------------------------------------------------ 静态帧

    /** 把 Image 像素拷进自有缓冲，随后调用方 close 也不影响后续处理。 */
    private fun copyFrame(img: Image): Frame? = runCatching {
        val w = img.width
        val h = img.height
        if (useRaw) {
            val p = img.planes[0]
            val rowStride = p.rowStride
            val dst = ByteBuffer.allocateDirect(rowStride * h).order(ByteOrder.nativeOrder())
            val src = p.buffer
            var row = 0
            while (row < h) {
                val off = row * rowStride
                if (off >= src.capacity()) break
                src.position(off)
                val n = minOf(rowStride, src.capacity() - off)
                val tmp = ByteArray(n)
                src.get(tmp, 0, n)
                dst.put(tmp, 0, n)
                row++
            }
            dst.position(0)
            Frame(w, h, dst, dst, dst, rowStride, rowStride, 1, dst, rowStride)
        } else {
            val yp = img.planes[0]
            val up = img.planes[1]
            val vp = img.planes[2]
            val cw = (w + 1) / 2
            val ch = (h + 1) / 2
            val y = ByteBuffer.allocateDirect(w * h).order(ByteOrder.nativeOrder())
            val u = ByteBuffer.allocateDirect(cw * ch).order(ByteOrder.nativeOrder())
            val v = ByteBuffer.allocateDirect(cw * ch).order(ByteOrder.nativeOrder())
            pack(yp.buffer, yp.rowStride, yp.pixelStride, w, h, y)
            pack(up.buffer, up.rowStride, up.pixelStride, cw, ch, u)
            pack(vp.buffer, vp.rowStride, vp.pixelStride, cw, ch, v)
            y.position(0); u.position(0); v.position(0)
            Frame(w, h, y, u, v, w, cw, 1, null, 0)
        }
    }.getOrNull()

    /**
     * 按行拷进自有缓冲。用 capacity 而不是 limit 判断边界：
     * 部分 HAL 的 plane buffer limit 会比 rowStride×h 小一截，按 limit 截断就会
     * 只拷到前几行，剩下的直接是 0——成片看起来就是"一张黑图加几块亮斑"。
     * 真的读不满时，用最后一行可用的数据补齐，宁可轻微失真也不出一张黑片。
     */
    private fun pack(src: ByteBuffer, rowStride: Int, pixelStride: Int, w: Int, h: Int, dst: ByteBuffer) {
        val base = src.position()
        val cap = src.capacity()
        if (pixelStride == 1) {
            var lastRow: ByteArray? = null
            var row = 0
            while (row < h) {
                val off = base + row * rowStride
                if (off + w > cap) break
                src.position(off)
                val tmp = ByteArray(w)
                src.get(tmp, 0, w)
                dst.put(tmp, 0, w)
                lastRow = tmp
                row++
            }
            // 剩下的行用最后一行补齐，避免整片黑
            val fill = lastRow ?: ByteArray(w)
            while (row < h) {
                dst.put(fill, 0, w)
                row++
            }
        } else {
            val rowCap = minOf(rowStride, (cap - base).coerceAtLeast(w * pixelStride))
            val rowBuf = ByteArray(rowCap)
            val out = ByteArray(w)
            var last: ByteArray? = null
            var row = 0
            while (row < h) {
                val off = base + row * rowStride
                if (off >= cap) break
                src.position(off)
                val n = minOf(rowBuf.size, cap - off)
                src.get(rowBuf, 0, n)
                for (x in 0 until w) out[x] = rowBuf[x * pixelStride]
                dst.put(out, 0, w)
                last = out.copyOf()
                row++
            }
            val fill = last ?: ByteArray(w)
            while (row < h) {
                dst.put(fill, 0, w)
                row++
            }
        }
    }

    /**
     * 静态照片入口：frames > 1 时走 native 时域平均（无对齐，仅静止场景）。
     */
    fun shoot(
        frames: Int, evScale: Float, contrast: Float, saturation: Float, temp: Float,
        tint: Float, sharpen: Float, haze: Float, lut: FloatArray?, wantDng: Boolean,
        onDone: (String) -> Unit, onFail: (String) -> Unit
    ) {
        if (recording) { onFail("录像中不能拍照"); return }
        val r = reader ?: run { onFail("静态帧通路未就绪"); return }
        val s = session ?: run { onFail("会话未就绪"); return }

        val ccm = currentCcm()
        val gains = currentGains()
        val pixels = stillSize.width.toLong() * stillSize.height
        // 夜景要吃到 8 帧；12MP 以上降到 4 帧，否则单次拍摄时间过长手会晃
        val cap = if (pixels > 8_000_000L) 4 else 8
        val n = frames.coerceAtMost(cap)

        if (n <= 1 || useRaw) {
            captureOne(r, s, ccm, gains, evScale, contrast, saturation, temp, tint, sharpen, haze, lut, wantDng, onDone, onFail)
            return
        }

        // HDR 包围：AE 补偿要在自动曝光下才有意义。
        // 帧数多于 3 时按 [-1.5, 0, +1.5] 循环分组，等于把"夜景连拍"和"HDR 包围"
        // 合成一条通路：同曝光的帧互相平均压噪，不同曝光的帧互相补高光与暗部。
        if (hdr && !manual && !useRaw) {
            val biases = FloatArray(n) { i -> floatArrayOf(-1.5f, 0f, 1.5f)[i % 3] }
            captureBracket(r, s, biases, ccm, gains, evScale, contrast, saturation, temp, tint,
                sharpen, haze, lut, wantDng, onDone, onFail)
            return
        }

        var accW = 0
        var accH = 0
        var started = false
        var stackOk = true
        var firstFrame: Frame? = null      // 堆栈分配失败时的降级用帧
        var left = n
        var got = 0                        // 真正进了累加器的帧数
        var failures = 0                   // 取帧/累加失败的次数：坏了不占名额，但要封顶
        var finished = false
        runCatching {
            r.setOnImageAvailableListener({ ir ->
                if (finished) { ir.acquireNextImage()?.close(); return@setOnImageAvailableListener }
                val img = runCatching { ir.acquireNextImage() }.getOrNull()
                var added = false
                if (img != null) {
                    val f = copyFrame(img)
                    img.close()
                    if (f != null) {
                        if (!started) {
                            accW = f.w; accH = f.h
                            // 大图先算内存：一帧 13MP 的累加器 157MB，不够就降级单帧，
                            // 而不是让 native 分配失败把进程带走。
                            stackOk = runCatching { Native.stackBegin(f.w, f.h) }.getOrDefault(false)
                            started = true
                            if (!stackOk) {
                                // 分配失败：这一帧就够了，不必再等后面三帧白跑
                                firstFrame = f
                                left = 0
                            }
                            // 大图少堆几帧：13MP 上 4 帧的降噪已经到位，8 帧只是多花三倍时间
                            if (f.w * f.h > 10_000_000 && left > 4) left = 4
                        }
                        if (stackOk) {
                            added = runCatching {
                                Native.stackAdd(f.y, f.u, f.v, f.w, f.h, f.yStride, f.uStride, f.uPixel)
                            }.isSuccess
                        }
                    }
                }
                if (stackOk) {
                    // 坏的帧不占名额：以前无论加没加上都 left--，丢两帧就等于只堆了 2 帧，
                    // 降噪效果打折却没有任何提示。现在按"真进了几帧"计数，
                    // 连续坏 3 次才放弃，避免设一个永远等不到的帧。
                    if (added) got++ else failures++
                    if (failures > 3) left = 0 else if (left > 1) left--
                    if (left <= 1) left = 0
                }
                if (left > 0) {
                    // 串行下发：一次性排 8 个请求会超过 HAL 的管线深度，后面的帧直接丢
                    val req = safeBuild(CameraDevice.TEMPLATE_STILL_CAPTURE, true)
                    if (req != null) runCatching { s.capture(req, resultCb, handler) }
                    return@setOnImageAvailableListener
                }
                if (finished) return@setOnImageAvailableListener
                finished = true
                ir.setOnImageAvailableListener(null, null)
                io.execute {
                    try {
                        if (!started) { onFail("未取到帧"); return@execute }
                        val out = directBuffer(accW * accH * 4)
                        if (!stackOk) {
                            // 降级：只处理第一帧，功能不残缺，只是少一点降噪
                            val f0 = firstFrame
                            if (f0 == null) { onFail("内存不足且无可用帧"); return@execute }
                            val ok1 = Native.processYuv(
                                f0.y, f0.u, f0.v, f0.w, f0.h, f0.yStride, f0.uStride, f0.uPixel,
                                out, neutralGains, neutralCcm, evScale, contrast, saturation,
                                temp, tint, sharpen, denoise, lastIso.toFloat(), shadow, haze, lut, wantDng
                            )
                            if (!ok1) { onFail("单帧处理失败"); return@execute }
                            saveRgba(out, f0.w, f0.h, wantDng, ccm, gains, onDone, onFail)
                            return@execute
                        }
                        if (got <= 0) { onFail("一帧都没取到"); return@execute }
                        // YUV 堆栈同样是 ISP 成品帧，颜色校正用中性值，避免二次白平衡
                        val ok = Native.stackFinish(
                            out, neutralGains, neutralCcm, evScale, contrast, saturation, temp, tint,
                            sharpen, denoise, lastIso.toFloat(), shadow, haze, lut, wantDng
                        )
                        if (!ok) { onFail("堆栈失败"); return@execute }
                        saveRgba(out, accW, accH, wantDng, ccm, gains, onDone, onFail)
                    } catch (t: Throwable) {
                        onFail("堆栈异常：${t.message}")
                    }
                }
            }, handler)
        }.onFailure { onFail("连拍监听注册失败：${it.message}"); return }

        val first = safeBuild(CameraDevice.TEMPLATE_STILL_CAPTURE, true)
        if (first == null) { onFail("请求构建失败"); return }
        runCatching { s.capture(first, resultCb, handler) }
        requestPreview()
    }

    /** 包围曝光：每帧按 biases 里的 AE 补偿取景，按曝光适中度加权融合。 */
    private fun captureBracket(
        r: ImageReader, s: CameraCaptureSession, biases: FloatArray,
        ccm: FloatArray, gains: FloatArray, evScale: Float, contrast: Float, saturation: Float,
        temp: Float, tint: Float, sharpen: Float, haze: Float, lut: FloatArray?, wantDng: Boolean,
        onDone: (String) -> Unit, onFail: (String) -> Unit
    ) {
        var accW = 0
        var accH = 0
        var started = false
        var got = 0
        runCatching {
            r.setOnImageAvailableListener({ ir ->
                val img = runCatching { ir.acquireNextImage() }.getOrNull()
                var f: Frame? = null
                if (img != null) {
                    f = copyFrame(img)
                    img.close()
                }
                val bias = biases.getOrElse(got) { 0f }
                if (f != null) {
                    if (!started) {
                        accW = f.w; accH = f.h
                        Native.hdrBegin(f.w, f.h)
                        started = true
                    }
                    // 补偿 +1.5EV 的帧更亮，融合前按 2^-1.5 归一
                    val gain = Math.pow(2.0, -bias.toDouble()).toFloat()
                    Native.hdrAdd(f.y, f.u, f.v, f.w, f.h, f.yStride, f.uStride, f.uPixel, gain)
                }
                // 丢帧也要往前走，否则一次拷贝失败就再也不下发下一张，整个流程挂死
                got++
                // 串行下发，避免一次排满超出 HAL 管线深度
                if (got < biases.size) {
                    val req = safeBuild(CameraDevice.TEMPLATE_STILL_CAPTURE, true, biases[got])
                    if (req != null) runCatching { s.capture(req, resultCb, handler) }
                }
                if (got >= biases.size) {
                    ir.setOnImageAvailableListener(null, null)
                    io.execute {
                        try {
                            if (!started) { onFail("HDR 未取到帧"); return@execute }
                            val out = directBuffer(accW * accH * 4)
                            val ok = Native.hdrFinish(
                                out, neutralGains, neutralCcm, evScale, contrast, saturation, temp, tint,
                                sharpen, denoise, lastIso.toFloat(), shadow, haze, lut, wantDng
                            )
                            if (!ok) { onFail("HDR 融合失败"); return@execute }
                            saveRgba(out, accW, accH, wantDng, ccm, gains, onDone, onFail)
                        } catch (t: Throwable) {
                            onFail("HDR 异常：${t.message}")
                        }
                    }
                }
            }, handler)
        }.onFailure { onFail("HDR 监听注册失败：${it.message}"); return }

        val firstReq = safeBuild(CameraDevice.TEMPLATE_STILL_CAPTURE, true, biases[0])
        if (firstReq == null) { onFail("请求构建失败"); return }
        runCatching { s.capture(firstReq, resultCb, handler) }
        requestPreview()
    }

    private fun captureOne(
        r: ImageReader, s: CameraCaptureSession,
        ccm: FloatArray, gains: FloatArray, evScale: Float, contrast: Float, saturation: Float,
        temp: Float, tint: Float, sharpen: Float, haze: Float, lut: FloatArray?, wantDng: Boolean,
        onDone: (String) -> Unit, onFail: (String) -> Unit
    ) {
        val req = safeBuild(CameraDevice.TEMPLATE_STILL_CAPTURE, true)
        if (req == null) { onFail("拍照请求构建失败"); return }

        runCatching {
            r.setOnImageAvailableListener({ ir ->
                val img = runCatching { ir.acquireNextImage() }.getOrNull()
                if (img == null) { onFail("未取到帧"); return@setOnImageAvailableListener }
                val f = copyFrame(img)
                img.close()
                if (f == null) { onFail("帧拷贝失败"); return@setOnImageAvailableListener }
                io.execute {
                    try {
                        val out = directBuffer(f.w * f.h * 4)
                        val ok = if (f.raw != null) {
                            Native.processRaw(
                                f.raw, f.w, f.h, f.rawStride, caps?.cfa ?: 0,
                                (caps?.blackLevel ?: 64).toFloat(), (caps?.whiteLevel ?: 1023).toFloat(),
                                out, gains, ccm, evScale, contrast, saturation, temp, tint, sharpen,
                                denoise, lastIso.toFloat(), shadow, haze, lut, wantDng
                            )
                        } else {
                            Native.processYuv(
                                f.y, f.u, f.v, f.w, f.h,
                                f.yStride, f.uStride, f.uPixel,
                                out, neutralGains, neutralCcm, evScale, contrast, saturation, temp, tint, sharpen,
                                denoise, lastIso.toFloat(), shadow, haze, lut, wantDng
                            )
                        }
                        if (!ok) { onFail("管线处理失败"); return@execute }
                        // 自恢复：去雾把画面压成黑底时，立刻退回中性基底重跑一次，
                        // 宁可少一分"通透"，也不能交出一张只有描边的黑图。
                        if (haze > 0.01f && looksDead(out, f.w, f.h)) {
                            out.position(0)
                            runCatching { f.y.position(0); f.u.position(0); f.v.position(0) }
                            runCatching { f.raw?.position(0) }
                            if (f.raw != null) {
                                Native.processRaw(
                                    f.raw, f.w, f.h, f.rawStride, caps?.cfa ?: 0,
                                    (caps?.blackLevel ?: 64).toFloat(), (caps?.whiteLevel ?: 1023).toFloat(),
                                    out, gains, ccm, evScale, contrast, saturation, temp, tint, sharpen,
                                    denoise, lastIso.toFloat(), shadow, 0f, lut, wantDng
                                )
                            } else {
                                Native.processYuv(
                                    f.y, f.u, f.v, f.w, f.h,
                                    f.yStride, f.uStride, f.uPixel,
                                    out, neutralGains, neutralCcm, evScale, contrast, saturation, temp, tint, sharpen,
                                    denoise, lastIso.toFloat(), shadow, 0f, lut, wantDng
                                )
                            }
                        }
                        saveRgba(out, f.w, f.h, wantDng, ccm, gains, onDone, onFail)
                    } catch (t: Throwable) {
                        onFail("处理异常：${t.message}")
                    }
                }
            }, handler)
            s.capture(req, resultCb, handler)
        }.onFailure { onFail("capture: ${it.message}") }
        requestPreview()
    }

    // ------------------------------------------------------------ 录像
    //
    // 相机不再为录像重建会话：画面始终进 GL，由 GL 把带滤镜的帧推到
    // MediaRecorder 的 Surface 上，所以录像和取景器看到的是同一套调色。

    fun currentRecordSize(): Size = recordSize()

    /**
     * 录像面里该按什么比例裁。方向码 90/270 时，编码帧是"横着"的，
     * 而 UI 的画幅是拿在手里看到的，两者互为倒数——这跟 DNG 那边是同一个坑。
     */
    fun recordFrameAspect(): Float {
        val a = if (stillAspect > 0.01f) stillAspect else 9f / 16f
        val d = orientationHint()
        return if (d == 90 || d == 270) 1f / a else a
    }

    private fun recordSize(): Size {
        val sizes = runCatching {
            val ch = mgr.getCameraCharacteristics(cameraId)
            ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(MediaRecorder::class.java)?.toList() ?: emptyList()
        }.getOrDefault(emptyList())
        if (sizes.isEmpty()) return Size(1280, 720)
        val want = recordFrameAspect()
        // 先按比例挑：比例对不上的话，GL 只能裁出一条黑边，录进文件就洗不掉了。
        // 同比例里取面积最大、且不低于 720p 的那个。
        val ok = sizes.filter { s ->
            s.width >= 1280 && s.height >= 720 &&
                kotlin.math.abs(s.width.toFloat() / s.height / want - 1f) < 0.02f
        }
        ok.maxByOrNull { it.width.toLong() * it.height }?.let { return it }
        // 没有完全对得上的，就挑比例最接近的；宁可 GL 裁一点，也别整幅拉伸。
        val near = sizes.filter { it.width >= 1280 && it.height >= 720 }
            .ifEmpty { sizes }
        return near.minByOrNull {
            kotlin.math.abs(kotlin.math.ln(it.width.toFloat() / it.height / want))
        } ?: Size(1280, 720)
    }

    /** 配置并 prepare 录像器，返回它接收帧的输入 Surface（交给 GL）。 */
    fun prepareRecording(target: File): Surface? {
        if (recording) return null
        val c = caps ?: return null
        val size = recordSize()
        val hasAudio = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

        val rec = MediaRecorder()
        var surf: Surface? = null
        val prep = runCatching {
            if (hasAudio) rec.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setOutputFile(target.absolutePath)
            rec.setVideoEncodingBitRate(if (size.width >= 1920) 18_000_000 else 9_000_000)
            rec.setVideoFrameRate(30)
            rec.setVideoSize(size.width, size.height)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (hasAudio) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioEncodingBitRate(128_000)
                rec.setAudioSamplingRate(44_100)
            }
            rec.setOrientationHint(orientationHint())
            rec.prepare()
            surf = rec.surface
        }
        if (prep.isFailure || surf == null) {
            runCatching { rec.release() }
            callback?.onError("录像器初始化失败：${prep.exceptionOrNull()?.message}")
            return null
        }
        recorder = rec
        recordFile = target
        recordSurface = surf
        return surf
    }

    fun startRecording(): Boolean {
        val rec = recorder ?: return false
        val ok = runCatching { rec.start() }
        recording = ok.isSuccess
        if (!ok.isSuccess) {
            callback?.onError("录像启动失败：${ok.exceptionOrNull()?.message}")
        }
        return recording
    }

    fun stopRecording(): File? {
        val rec = recorder ?: return null
        val file = recordFile
        runCatching { if (recording) rec.stop() }
        runCatching { rec.reset() }
        runCatching { rec.release() }
        recorder = null
        recording = false
        recordFile = null
        recordSurface = null
        return file?.takeIf { it.exists() && it.length() > 1024 }
    }

    private var recordSurface: Surface? = null

    /** 录像容器的方向提示：屏幕转了多少就写多少。 */
    private fun orientationHint(): Int {
        val sensor = caps?.sensorOrientation ?: 90
        val front = caps?.lensLabel == "FRONT"
        return if (front) (sensor + deviceRotation) % 360
        else (sensor - deviceRotation + 360) % 360
    }

    // ------------------------------------------------------------ 输出

    /**
     * YUV 是 ISP 的成品帧：白平衡与颜色矩阵在 HAL 里已经做过一遍。
     * 我们再叠一次就是双重校正，出来的就是青偏、屋顶发蓝、路面色调发假。
     * 所以 YUV 路径传中性值，RAW 路径（DNG）仍用真实 gains/CCM。
     */
    private val neutralGains = floatArrayOf(1f, 1f, 1f)
    private val neutralCcm = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    fun currentCcm(): FloatArray = resultCcm ?: caps?.ccm ?: Capabilities.identity()
    fun currentGains(): FloatArray = resultGains ?: floatArrayOf(1f, 1f, 1f)

    private fun gainVector(g: FloatArray): RggbChannelVector {
        val r = g[0].coerceIn(0.2f, 8f)
        val gg = g[1].coerceIn(0.2f, 8f)
        val b = g[2].coerceIn(0.2f, 8f)
        return RggbChannelVector(r, gg, gg, b)
    }

    private fun colorTransform(ccm: FloatArray): android.hardware.camera2.params.ColorSpaceTransform {
        val arr = Array(9) { i ->
            val n = kotlin.math.round(ccm[i] * 512f).toInt()
            Rational(if (i == 0 || i == 4 || i == 8) n.coerceAtLeast(1) else n, 512)
        }
        return android.hardware.camera2.params.ColorSpaceTransform(arr)
    }

    private fun kelvinGains(k: Int): RggbChannelVector {
        val t = (k.coerceIn(2000, 9000)) / 100f
        var r: Float
        var b: Float
        if (t <= 66) {
            r = 255f
            b = 138.5177f * kotlin.math.ln((t - 10f).coerceAtLeast(1f)) - 305.0447f
        } else {
            r = (329.6987f * (t - 60.0).pow(-0.1332047592)).toFloat()
            b = 255f
        }
        r = r.coerceIn(0f, 255f) / 255f
        b = b.coerceIn(0f, 255f) / 255f
        return RggbChannelVector(r.coerceIn(0.2f, 8f), 1f, 1f, b.coerceIn(0.2f, 8f))
    }

    fun directBuffer(size: Int): ByteBuffer =
        ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())

    /** 成片自检：黑帧、通道错位、全白这类废片不该写进相册。抽 1/16 像素统计。 */

    /** 快速判废：抽样看是不是"整体被压成黑底、只剩零星亮边"。 */
    private fun looksDead(out: ByteBuffer, w: Int, h: Int): Boolean {
        val b = out.duplicate()
        b.position(0)
        var dark = 0
        var n = 0
        var sum = 0L
        val row = ByteArray(w * 4)
        var y = 0
        while (y < h) {
            b.position(y * w * 4)
            val len = minOf(row.size, b.remaining())
            if (len <= 0) break
            b.get(row, 0, len)
            var x = 0
            while (x < w) {
                val i = x * 4
                if (i + 2 < len) {
                    val l = (row[i].toInt() and 255) * 3 + (row[i + 1].toInt() and 255) * 6 +
                            (row[i + 2].toInt() and 255)
                    if (l / 10 < 8) dark++
                    sum += (l / 10).toLong()
                    n++
                }
                x += 16
            }
            y += 16
        }
        if (n < 64) return false
        return dark.toDouble() / n > 0.80 && sum.toDouble() / n < 26.0
    }

    private fun frameLooksBroken(buf: ByteBuffer, w: Int, h: Int): String? {
        val b = buf.duplicate()
        b.position(0)
        var dark = 0
        var bright = 0
        var n = 0
        var sum = 0L
        val row = ByteArray(w * 4)
        var y = 0
        while (y < h) {
            b.position(y * w * 4)
            val len = minOf(row.size, b.remaining())
            b.get(row, 0, len)
            var x = 0
            while (x < w) {
                val i = x * 4
                if (i + 2 < len) {
                    val l = (row[i].toInt() and 255) * 3 + (row[i + 1].toInt() and 255) * 6 +
                            (row[i + 2].toInt() and 255)
                    val l8 = l / 10
                    if (l8 < 8) dark++ else if (l8 > 247) bright++
                    sum += l8.toLong()
                    n++
                }
                x += 16
            }
            y += 16
        }
        if (n < 64) return null
        val mean = sum.toDouble() / n
        val darkR = dark.toDouble() / n
        val brightR = bright.toDouble() / n
        if (darkR > 0.55 && brightR < 0.08) return "画面几乎全黑"
        // 只剩边缘白线、主体全灭，是去雾/提亮参数把画面压死时的典型形态
        if (darkR > 0.80 && mean < 26.0) return "画面绝大部分被压成黑"
        if (brightR > 0.85 && darkR < 0.03) return "画面几乎全白"
        if (mean < 6.0) return "整体曝光缺失"
        return null
    }

    private fun saveRgba(
        out: ByteBuffer, w: Int, h: Int, wantDng: Boolean,
        ccm: FloatArray, gains: FloatArray,
        onDone: (String) -> Unit, onFail: (String) -> Unit
    ) {
        // 顺序有讲究：先进管线降噪 → 再磨皮 → 最后虚化。
        // 磨皮放在虚化前，是因为虚化会把背景摊开，肤色掩膜在原始分辨率上判得最准；
        // 反过来的话，脸上会先被圆盘采样混进背景色，再去磨就磨成一团。
        // 两者都只作用于 8 位 RGBA 预览成片，DNG 走的是另一条线性缓存，不受影响。
        if (beauty > 0.005f) {
            // 大图先降到"够用"的强度：13MP 上 0.4 和 0.6 肉眼差不太多，
            // 但半径跟着短边走，图越大半径越大，强度要收着给。
            val sc = if (w * h > 8_000_000) 0.85f else 1f
            runCatching { Native.beauty(out, w, h, (beauty * sc).coerceIn(0f, 1f)) }
        }
        if (bokeh > 0.001f) runCatching { Native.bokeh(out, w, h, bokeh) }
        runCatching { frameLooksBroken(out, w, h) }.getOrNull()?.let {
            onFail("成片异常（$it），已丢弃，请重拍")
            return
        }
        out.position(0)
        var bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(out)

        // 竖直锁定下把 sensor 方向补回正立（DNG 保留原始像素排布）
        val sensor = caps?.sensorOrientation ?: 0
        val front = caps?.lensLabel == "FRONT"
        val base = if (front) (sensor + deviceRotation) % 360
        else (sensor - deviceRotation + 360) % 360
        val deg = ((base + photoRotOffset) % 360 + 360) % 360
        if (deg != 0 || front) {
            bmp = runCatching {
                val m = android.graphics.Matrix().apply {
                    postRotate(deg.toFloat())
                    if (front) postScale(-1f, 1f)
                }
                val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false)
                if (r !== bmp) bmp.recycle()
                r
            }.getOrDefault(bmp)
        }

        // 按取景画幅中心裁切：取景器里看到哪一块，成片就是哪一块
        if (stillAspect > 0.01f) {
            val cur = bmp.width.toFloat() / bmp.height.toFloat()
            val r = when {
                cur > stillAspect + 0.004f -> {
                    val nw = (bmp.height * stillAspect).toInt().coerceAtLeast(2)
                    val x = (bmp.width - nw) / 2
                    Bitmap.createBitmap(bmp, x, 0, nw, bmp.height)
                }
                cur < stillAspect - 0.004f -> {
                    val nh = (bmp.width / stillAspect).toInt().coerceAtLeast(2)
                    val y = (bmp.height - nh) / 2
                    Bitmap.createBitmap(bmp, 0, y, bmp.width, nh)
                }
                else -> null
            }
            if (r != null) {
                if (r !== bmp) bmp.recycle()
                bmp = r
            }
        }

        val jpeg = com.nullsec.opticore.core.Storage.tempFile(ctx, "jpg")
        val wrote = runCatching {
            jpeg.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 96, it) }
        }.getOrDefault(false)
        bmp.recycle()
        if (!wrote) { onFail("JPEG 编码失败"); return }

        val okJpg = com.nullsec.opticore.core.Storage.publish(
            ctx, jpeg, "OC_${com.nullsec.opticore.core.Storage.stamp()}.jpg", "image/jpeg"
        )
        jpeg.delete()

        if (wantDng) {
            runCatching {
                val dng = com.nullsec.opticore.core.Storage.tempFile(ctx, "dng")
                val camToXyz = Capabilities.toCameraToXyz(ccm)
                val asn = floatArrayOf(
                    1f / gains[0].coerceAtLeast(1e-4f),
                    1f / gains[1].coerceAtLeast(1e-4f),
                    1f / gains[2].coerceAtLeast(1e-4f)
                )
                // 方向码按 deg 换算成 TIFF：0°→1、90°→6、180°→3、270°→8
                val orient = when (deg) {
                    90 -> 6
                    180 -> 3
                    270 -> 8
                    else -> 1
                }
                // 让 DNG 的 DefaultCrop 跟成片同一个画幅，否则 RAW 出来是满框、
                // JPEG 是裁过的，同一张照片两个比例，后期根本对不上。
                runCatching { Native.setDngCrop(stillAspect) }
                Native.writeDng(
                    dng.absolutePath, camToXyz, asn,
                    orient, lastExposure / 1_000_000_000.0, lastIso,
                    android.os.Build.MODEL ?: ""
                )
                com.nullsec.opticore.core.Storage.publish(
                    ctx, dng, "OC_${com.nullsec.opticore.core.Storage.stamp()}.dng", "image/x-adobe-dng"
                )
                dng.delete()
            }
        }
        onDone(if (okJpg) "已保存" else "写入相册失败")
    }
}