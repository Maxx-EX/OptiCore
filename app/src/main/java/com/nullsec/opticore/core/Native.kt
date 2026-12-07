package com.nullsec.opticore.core

import java.nio.ByteBuffer

/**
 * OptiCore 光学核心 — native 入口。
 * 所有像素级工作都在 C++ 侧完成，这里只负责搬运。
 */
object Native {

    init {
        System.loadLibrary("opticore")
    }

    external fun version(): String

    external fun bakePreset(id: Int, size: Int): FloatArray

    external fun processYuv(
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        width: Int, height: Int,
        yStride: Int, uvStride: Int, uvPixelStride: Int,
        out: ByteBuffer,
        gains: FloatArray, ccm: FloatArray,
        exposure: Float, contrast: Float, saturation: Float,
        temp: Float, tint: Float, sharpen: Float, denoise: Float, iso: Float, shadow: Float, haze: Float,
        lut: FloatArray?, keepLinear: Boolean
    ): Boolean

    external fun processRaw(
        raw: ByteBuffer, width: Int, height: Int, rowStrideBytes: Int, cfa: Int,
        black: Float, white: Float, out: ByteBuffer,
        gains: FloatArray, ccm: FloatArray,
        exposure: Float, contrast: Float, saturation: Float,
        temp: Float, tint: Float, sharpen: Float, denoise: Float, iso: Float, shadow: Float, haze: Float,
        lut: FloatArray?, keepLinear: Boolean
    ): Boolean

    external fun histogram(rgba: ByteBuffer, width: Int, height: Int, bins: IntArray)

    external fun histogramRect(
        rgba: java.nio.ByteBuffer, w: Int, h: Int,
        rx: Int, ry: Int, rw: Int, rh: Int, bins: IntArray
    )

    external fun setDngCrop(aspect: Float)

    external fun writeDng(
        path: String, ccm: FloatArray, asShotNeutral: FloatArray,
        orientation: Int, exposureSec: Double, iso: Int, model: String
    ): Boolean

    external fun stackBegin(width: Int, height: Int): Boolean

    external fun stackAdd(
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        width: Int, height: Int,
        yStride: Int, uvStride: Int, uvPixelStride: Int
    )

    external fun denoise(rgba: ByteBuffer, width: Int, height: Int, strength: Float): Boolean

    external fun beauty(rgba: ByteBuffer, width: Int, height: Int, strength: Float): Boolean

    external fun bokeh(rgba: ByteBuffer, width: Int, height: Int, strength: Float): Boolean

    external fun hdrBegin(width: Int, height: Int)

    external fun hdrAdd(
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        width: Int, height: Int,
        yStride: Int, uvStride: Int, uvPixelStride: Int, gain: Float
    )

    external fun hdrFinish(
        out: ByteBuffer,
        gains: FloatArray, ccm: FloatArray,
        exposure: Float, contrast: Float, saturation: Float,
        temp: Float, tint: Float, sharpen: Float, denoise: Float, iso: Float, shadow: Float, haze: Float,
        lut: FloatArray?, keepLinear: Boolean
    ): Boolean

    external fun stackFinish(
        out: ByteBuffer,
        gains: FloatArray, ccm: FloatArray,
        exposure: Float, contrast: Float, saturation: Float,
        temp: Float, tint: Float, sharpen: Float, denoise: Float, iso: Float, shadow: Float, haze: Float,
        lut: FloatArray?, keepLinear: Boolean
    ): Boolean
}