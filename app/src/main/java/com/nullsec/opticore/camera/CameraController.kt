package com.nullsec.opticore.camera

import android.content.Context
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
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import com.nullsec.opticore.core.Caps
import com.nullsec.opticore.core.Capabilities
import com.nullsec.opticore.core.Native
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.pow

/**
 * Camera2 会话管理。三条路径共用一套会话：
 * 预览走 GL，静态帧走 YUV 或 RAW16（取决于设备探测结果）。
 */
class CameraController(private val ctx: Context) {

    interface Callback {
        fun onCapabilities(caps: Caps)
        fun onError(msg: String)
    }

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
    private val io = Executors.newSingleThreadExecutor()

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

    private var resultCcm: FloatArray? = null
    private var resultGains: FloatArray? = null
    private var lastIso = 400
    private var lastExposure = 8_000_000L

    fun start() {
        handlerThread = HandlerThread("oc-camera").also { it.start() }
        handler = Handler(handlerThread!!.looper)
    }

    /** 关闭硬件句柄，但保留消息线程，便于切换到另一颗摄像头。 */
    fun stop() {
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
        previewSurface = surface
        open(surface)
    }

    /** 换一条预览通路（GL 失败时切到兼容 SurfaceView）。 */
    fun rebind(surface: Surface) {
        stop()
        previewSurface = surface
        open(surface)
    }

    private fun open(preview: Surface) {
        if (device != null) return
        val c = Capabilities.probe(ctx, cameraId)
        caps = c
        if (stillSize.width == 0) {
            stillSize = if (useRaw) (c.rawSizes.firstOrNull() ?: c.yuvSizes.first())
            else c.yuvSizes.first()
        }
        if (useRaw && !c.hasRaw) useRaw = false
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
                    d.close(); device = null
                    callback?.onError("CameraDevice error $error")
                }
            }, handler)
        } catch (t: Throwable) {
            callback?.onError("openCamera: ${t.message}")
        }
    }

    private fun createSession(preview: Surface) {
        val c = caps ?: return
        runCatching { session?.close() }
        session = null
        runCatching { reader?.close() }
        val format = if (useRaw) ImageFormat.RAW_SENSOR else ImageFormat.YUV_420_888
        reader = ImageReader.newInstance(stillSize.width, stillSize.height, format, 6)
        val surfaces = listOf(preview, reader!!.surface)
        @Suppress("DEPRECATION")
        device?.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                runCatching { s.setRepeatingRequest(buildPreviewRequest(), null, handler) }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                callback?.onError("会话配置失败：${stillSize.width}x${stillSize.height} 不被支持")
            }
        }, handler)
    }

    /** 分辨率或 RAW 开关变化后必须重建会话。 */
    fun reconfigure(size: Size, raw: Boolean) {
        stillSize = size
        useRaw = raw
        previewSurface?.let { createSession(it) }
    }

    private fun baseRequest(template: Int): CaptureRequest.Builder {
        val d = device ?: error("device null")
        val b = d.createCaptureRequest(template)
        previewSurface?.let { b.addTarget(it) }
        return b
    }

    private fun applyCommon(b: CaptureRequest.Builder) {
        val c = caps ?: return
        if (manual && c.supportsManualSensor) {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
            if (manualWb) {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.CONTROL_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinGains(wbKelvin))
            }
        } else {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
        }
        if (afLocked && c.focusMax > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiag * c.focusMax)
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
    }

    private fun buildPreviewRequest(): CaptureRequest {
        val b = baseRequest(CameraDevice.TEMPLATE_PREVIEW)
        applyCommon(b)
        return b.build()
    }

    fun updateRepeating() {
        val s = session ?: return
        runCatching { s.setRepeatingRequest(buildPreviewRequest(), resultCb, handler) }
    }

    private val resultCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult
        ) {
            result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { t ->
                val m = FloatArray(9)
                for (i in 0..8) m[i] = t.getElement(i, 0).toFloat()
                resultCcm = m
            }
            result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g ->
                resultGains = floatArrayOf(g.red, g.greenEven, g.blue)
            }
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExposure = it }
        }
    }

    /** 点按对焦：把屏幕坐标换算成 sensor 上的测光矩形。 */
    fun tapFocus(nx: Float, ny: Float) {
        val c = caps ?: return
        val s = session ?: return
        val w = c.sensorW
        val h = c.sensorH
        val box = (w * 0.12f).toInt().coerceAtLeast(40)
        val cx = (nx * w).toInt().coerceIn(box, w - box)
        val cy = (ny * h).toInt().coerceIn(box, h - box)
        val rect = android.graphics.Rect(cx - box, cy - box, cx + box, cy + box)
        val mr = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)
        runCatching {
            val b = baseRequest(CameraDevice.TEMPLATE_PREVIEW)
            applyCommon(b)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(mr))
            b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(mr))
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), resultCb, handler)
        }
    }

    fun lockAfAe(lock: Boolean) {
        afLocked = lock
        if (lock) {
            iso = lastIso
            exposureNs = lastExposure
        }
        updateRepeating()
    }

    /** 快门：单帧，走当前路径。结果回调在 IO 线程。 */
    fun capture(onImage: (Image, Boolean) -> Unit) {
        val s = session ?: run { callback?.onError("会话未就绪"); return }
        val r = reader ?: return
        reader?.setOnImageAvailableListener(null, null)
        r.setOnImageAvailableListener({ ir ->
            val img = runCatching { ir.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                onImage(img, useRaw)
            } finally {
                img.close()
            }
        }, handler)

        val b = baseRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        applyCommon(b)
        b.addTarget(r.surface)
        runCatching {
            s.capture(b.build(), resultCb, handler)
            s.setRepeatingRequest(buildPreviewRequest(), resultCb, handler)
        }.onFailure { callback?.onError("capture: ${it.message}") }
    }

    /** 多帧连拍：用于静态降噪堆栈。 */
    fun captureBurst(count: Int, onFrame: (Image, Int) -> Unit, onDone: () -> Unit) {
        val r = reader ?: return
        var left = count
        r.setOnImageAvailableListener({ ir ->
            val img = runCatching { ir.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                onFrame(img, count - left)
            } finally {
                img.close()
            }
            left--
            if (left <= 0) {
                ir.setOnImageAvailableListener(null, null)
                onDone()
            }
        }, handler)
        for (i in 0 until count) {
            val b = baseRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            applyCommon(b)
            b.addTarget(r.surface)
            runCatching { session?.capture(b.build(), resultCb, handler) }
        }
    }

    fun currentCcm(): FloatArray = resultCcm ?: caps?.ccm ?: Capabilities.identity()
    fun currentGains(): FloatArray = resultGains ?: floatArrayOf(1f, 1f, 1f)

    private fun kelvinGains(k: Int): RggbChannelVector {
        // 粗略的黑体近似，够手动白平衡预览用。
        val t = (k.coerceIn(2000, 9000)) / 100f
        var r: Float
        var b: Float
        if (t <= 66) {
            r = 255f
            b = 138.5177f * ln(t - 10f) - 305.0447f
        } else {
            r = (329.6987f * (t - 60.0).pow(-0.1332047592)).toFloat()
            b = 255f
        }
        r = (r.coerceIn(0f, 255f)) / 255f
        b = (b.coerceIn(0f, 255f)) / 255f
        val g = 1f
        return RggbChannelVector(r / g, g, g, b / g)
    }

    private fun ln(x: Float): Float = kotlin.math.ln(x.coerceAtLeast(1f))

    /** 位图旋转（sensor 方向）。 */
    fun orient(bitmap: Bitmap, sensorOrientation: Int, deviceRotation: Int): Bitmap {
        val deg = (sensorOrientation - deviceRotation + 360) % 360
        if (deg == 0) return bitmap
        val m = android.graphics.Matrix()
        m.postRotate(deg.toFloat())
        val out = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, false)
        if (out !== bitmap) bitmap.recycle()
        return out
    }

    fun directBuffer(size: Int): ByteBuffer =
        ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())

    fun processAndSave(
        image: Image, isRaw: Boolean, ccm: FloatArray, gains: FloatArray,
        evScale: Float, contrast: Float, saturation: Float, temp: Float, tint: Float,
        sharpen: Float, lut: FloatArray?, wantDng: Boolean,
        onDone: (String) -> Unit, onFail: (String) -> Unit
    ) = io.execute {
        try {
            val w = image.width
            val h = image.height
            val out = directBuffer(w * h * 4)
            val ok: Boolean
            if (isRaw) {
                val p = image.planes[0]
                ok = Native.processRaw(
                    p.buffer, w, h, p.rowStride, caps?.cfa ?: 0,
                    (caps?.blackLevel ?: 64).toFloat(), (caps?.whiteLevel ?: 1023).toFloat(),
                    out, gains, ccm, evScale, contrast, saturation, temp, tint, sharpen,
                    lut, wantDng
                )
            } else {
                val y = image.planes[0]
                val u = image.planes[1]
                val v = image.planes[2]
                ok = Native.processYuv(
                    y.buffer, u.buffer, v.buffer, w, h,
                    y.rowStride, u.rowStride, u.pixelStride,
                    out, gains, ccm, evScale, contrast, saturation, temp, tint, sharpen,
                    lut, wantDng
                )
            }
            if (!ok) { onFail("管线处理失败"); return@execute }
            saveRgba(out, w, h, wantDng, ccm, gains, onDone, onFail)
        } catch (t: Throwable) {
            onFail("处理异常：${t.message}")
        }
    }

    /**
     * 静态照片入口：frames > 1 时走 native 时域平均（无对齐，仅静止场景）。
     */
    fun shoot(
        frames: Int, evScale: Float, contrast: Float, saturation: Float, temp: Float,
        tint: Float, sharpen: Float, lut: FloatArray?, wantDng: Boolean,
        onDone: (String) -> Unit, onFail: (String) -> Unit
    ) {
        val ccm = currentCcm()
        val gains = currentGains()
        val pixels = stillSize.width.toLong() * stillSize.height
        val n = if (pixels > 8_000_000L) frames.coerceAtMost(3) else frames.coerceAtMost(5)
        if (n <= 1 || useRaw) {
            capture { img, raw ->
                processAndSave(
                    img, raw, ccm, gains, evScale, contrast, saturation, temp, tint,
                    sharpen, lut, wantDng, onDone, onFail
                )
            }
            return
        }
        var w = 0
        var h = 0
        var started = false
        captureBurst(n, { img, _ ->
            if (!started) {
                w = img.width; h = img.height
                Native.stackBegin(w, h)
                started = true
            }
            val y = img.planes[0]
            val u = img.planes[1]
            val v = img.planes[2]
            Native.stackAdd(
                y.buffer, u.buffer, v.buffer, img.width, img.height,
                y.rowStride, u.rowStride, u.pixelStride
            )
        }, {
            io.execute {
                try {
                    if (!started) { onFail("未取到帧"); return@execute }
                    val out = directBuffer(w * h * 4)
                    val ok = Native.stackFinish(
                        out, gains, ccm, evScale, contrast, saturation, temp, tint,
                        sharpen, lut, wantDng
                    )
                    if (!ok) { onFail("堆栈失败"); return@execute }
                    saveRgba(out, w, h, wantDng, ccm, gains, onDone, onFail)
                } catch (t: Throwable) {
                    onFail("堆栈异常：${t.message}")
                }
            }
        })
    }

    private fun saveRgba(
        out: ByteBuffer, w: Int, h: Int, wantDng: Boolean,
        ccm: FloatArray, gains: FloatArray,
        onDone: (String) -> Unit, onFail: (String) -> Unit
    ) {
        out.position(0)
        var bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(out)

        // 竖直锁定下，把 sensor 方向补回正立（DNG 保留原始像素排布）
        val deg = caps?.sensorOrientation ?: 0
        if (deg != 0) {
            bmp = runCatching {
                val m = android.graphics.Matrix().apply { postRotate(deg.toFloat()) }
                val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false)
                if (r !== bmp) bmp.recycle()
                r
            }.getOrDefault(bmp)
        }

        val jpeg = com.nullsec.opticore.core.Storage.tempFile(ctx, "jpg")
        jpeg.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 96, it) }
        val okJpg = com.nullsec.opticore.core.Storage.publish(
            ctx, jpeg, "OC_${com.nullsec.opticore.core.Storage.stamp()}.jpg", "image/jpeg"
        )
        jpeg.delete()

        if (wantDng) {
            val dng = com.nullsec.opticore.core.Storage.tempFile(ctx, "dng")
            val camToXyz = Capabilities.toCameraToXyz(ccm)
            val asn = floatArrayOf(
                1f / gains[0].coerceAtLeast(1e-4f),
                1f / gains[1].coerceAtLeast(1e-4f),
                1f / gains[2].coerceAtLeast(1e-4f)
            )
            Native.writeDng(dng.absolutePath, camToXyz, asn)
            com.nullsec.opticore.core.Storage.publish(
                ctx, dng, "OC_${com.nullsec.opticore.core.Storage.stamp()}.dng", "image/x-adobe-dng"
            )
            dng.delete()
        }
        bmp.recycle()
        onDone(if (okJpg) "已保存" else "写入相册失败")
    }

}