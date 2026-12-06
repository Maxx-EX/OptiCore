package com.nullsec.opticore.core

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Size
import kotlin.math.abs

data class Caps(
    val cameraId: String,
    val lensLabel: String,
    val sensorW: Int,
    val sensorH: Int,
    val isoMin: Int,
    val isoMax: Int,
    val shutterMinNs: Long,
    val shutterMaxNs: Long,
    val evMin: Int,
    val evMax: Int,
    val focusMax: Float,
    val yuvSizes: List<Size>,
    val rawSizes: List<Size>,
    val hasRaw: Boolean,
    val cfa: Int,
    val blackLevel: Int,
    val whiteLevel: Int,
    val focal: Float,
    val ccm: FloatArray,
    val gains: FloatArray,
    val supportsManualSensor: Boolean,
    val sensorOrientation: Int,
    val maxZoom: Float,
    val activeLeft: Int,
    val activeTop: Int,
    val hasFlash: Boolean
) {
    val pathLabel: String get() = if (hasRaw) "RAW16" else "YUV"
    val maxPixels: Int get() = yuvSizes.maxOfOrNull { it.width * it.height } ?: 0
}

object Capabilities {

    private val SRGB_TO_XYZ = floatArrayOf(
        0.4124f, 0.3576f, 0.1805f,
        0.2126f, 0.7152f, 0.0722f,
        0.0193f, 0.1192f, 0.9505f
    )

    fun probe(ctx: Context, cameraId: String): Caps {
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val c = mgr.getCameraCharacteristics(cameraId)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) as StreamConfigurationMap

        val yuv = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
        val raw = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList() ?: emptyList()

        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val shutter = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val act = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val capsList = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val manual = capsList.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
        )

        val facing = c.get(CameraCharacteristics.LENS_FACING)
        val label = when (facing) {
            CameraCharacteristics.LENS_FACING_BACK -> "MAIN"
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            else -> "EXT"
        }

        val ccm = identity()
        val gains = floatArrayOf(1f, 1f, 1f)

        return Caps(
            cameraId = cameraId,
            lensLabel = label,
            sensorW = act?.width() ?: (yuv.maxByOrNull { it.width * it.height }?.width ?: 0),
            sensorH = act?.height() ?: (yuv.maxByOrNull { it.width * it.height }?.height ?: 0),
            isoMin = iso?.lower ?: 100,
            isoMax = iso?.upper ?: 3200,
            shutterMinNs = shutter?.lower ?: 1_000_000L,
            shutterMaxNs = shutter?.upper ?: 200_000_000L,
            evMin = ev?.lower ?: -12,
            evMax = ev?.upper ?: 12,
            focusMax = if (focus > 0f) focus else 0f,
            yuvSizes = yuv.sortedByDescending { it.width * it.height },
            rawSizes = raw.sortedByDescending { it.width * it.height },
            hasRaw = raw.isNotEmpty() && manual,
            cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0,
            blackLevel = 64,
            whiteLevel = 1023,
            focal = fl?.firstOrNull() ?: 0f,
            ccm = ccm,
            gains = gains,
            supportsManualSensor = manual,
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            maxZoom = (c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
                .coerceIn(1f, 10f),
            activeLeft = act?.left ?: 0,
            activeTop = act?.top ?: 0,
            hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
        )
    }

    fun identity() = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    /** sensor→sRGB 的 CCM 转成 camera→XYZ，供 DNG ColorMatrix1 反推使用。 */
    fun toCameraToXyz(ccm: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0..2) for (c in 0..2) {
            var s = 0f
            for (k in 0..2) s += SRGB_TO_XYZ[r * 3 + k] * ccm[k * 3 + c]
            out[r * 3 + c] = s
        }
        return out
    }

    /**
     * 预览流尺寸：取长边不超过 1920 里最大的一档。
     *
     * 以前按"最接近 720p"挑，前置摄像头只有 4:3 档位时会落到 1280×960，
     * 再填进 720×1600 的竖屏要放大 1.25 倍，取景一眼就软。
     * 像素够了才能谈清晰，剩下的交给着色器里那层轻锐化。
     */
    fun previewSize(ctx: Context, cameraId: String, hi: Boolean = true): Size {
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val c = mgr.getCameraCharacteristics(cameraId)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) as StreamConfigurationMap
        @Suppress("DEPRECATION")
        val sizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList()
            ?: listOf(Size(1280, 720))
        if (!hi) {
            val near = sizes.filter { maxOf(it.width, it.height) <= 1280 }
            return near.maxByOrNull { it.width.toLong() * it.height } ?: Size(1280, 720)
        }
        val capped = sizes.filter { maxOf(it.width, it.height) <= 1920 }
        val pool = capped.ifEmpty { sizes }
        return pool.maxByOrNull { it.width.toLong() * it.height } ?: Size(1280, 720)
    }

    fun listCameras(ctx: Context): List<String> =
        (ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager).cameraIdList.toList()

    /** 从受支持尺寸里挑出主流档位，避免把 40 个尺寸全丢给用户。 */
    fun resolutionChoices(caps: Caps, raw: Boolean): List<Size> {
        val src = if (raw) caps.rawSizes else caps.yuvSizes
        if (src.isEmpty()) return emptyList()
        val picked = LinkedHashSet<Size>()
        val maxPix = src.first().width.toLong() * src.first().height
        for (target in listOf(1.0, 0.75, 0.5, 0.25, 0.12)) {
            val want = maxPix * target
            src.minByOrNull { abs(it.width.toLong() * it.height - want) }?.let { picked.add(it) }
        }
        return picked.sortedByDescending { it.width * it.height }
    }
}