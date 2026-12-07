// OptiCore 光学核心 — JNI bridge
// Apache-2.0 / 无定工作室 Null Sector
#include <jni.h>
#include <cmath>
#include <android/log.h>
#include "oc_api.h"

#define LOG_TAG "OptiCore"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

    void fill_tail(oc::OcTail &t, JNIEnv *env, jfloatArray gains, jfloatArray ccm,
                   jfloat exposure, jfloat contrast, jfloat saturation,
                   jfloat temp, jfloat tint, jfloat sharpen, jfloat denoise, jfloat iso, jfloat shadow,
                   jfloat haze,
                   jfloatArray lut, int *lutOut, float **lutBuf) {
        t.exposure = exposure;
        t.contrast = contrast;
        t.saturation = saturation;
        t.temp = temp;
        t.tint = tint;
        t.sharpen = sharpen;
    t.denoise = denoise;
    t.iso = iso > 1.f ? iso : 100.f;
    t.shadow = shadow;
    t.haze = haze;
        t.lut = nullptr;
        t.lutSize = 0;

        if (gains) {
            jfloat *g = env->GetFloatArrayElements(gains, nullptr);
            for (int i = 0; i < 3; ++i) t.gains[i] = g[i];
            env->ReleaseFloatArrayElements(gains, g, JNI_ABORT);
        } else {
            t.gains[0] = t.gains[1] = t.gains[2] = 1.f;
        }
        if (ccm) {
            jfloat *m = env->GetFloatArrayElements(ccm, nullptr);
            for (int i = 0; i < 9; ++i) t.ccm[i] = m[i];
            env->ReleaseFloatArrayElements(ccm, m, JNI_ABORT);
        } else {
            static const float ident[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
            for (int i = 0; i < 9; ++i) t.ccm[i] = ident[i];
        }
        if (lut) {
            jsize n = env->GetArrayLength(lut);
            int size = (int) lroundf(cbrtf((float) n / 3.f));
            *lutBuf = env->GetFloatArrayElements(lut, nullptr);
            if (*lutBuf) {
                t.lut = *lutBuf;
                t.lutSize = size;
                *lutOut = size;
            }
        }
    }

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_nullsec_opticore_core_Native_version(JNIEnv *env, jobject) {
    return env->NewStringUTF("OptiCore 1.0 / OC-Bayer · OC-Fuse · OC-Color · OC-Detail · OC-IO");
}

JNIEXPORT jfloatArray JNICALL
Java_com_nullsec_opticore_core_Native_bakePreset(JNIEnv *env, jobject, jint id, jint size) {
    if (size < 2 || size > 65) size = 33;
    jsize n = size * size * size * 3;
    jfloatArray out = env->NewFloatArray(n);
    if (!out) return nullptr;
    jfloat *buf = env->GetFloatArrayElements(out, nullptr);
    if (buf) {
        oc::bake_preset(id, size, buf);
        env->ReleaseFloatArrayElements(out, buf, 0);
    }
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_nullsec_opticore_core_Native_processYuv(
        JNIEnv *env, jobject,
        jobject yBuf, jobject uBuf, jobject vBuf,
        jint w, jint h, jint yStride, jint uvStride, jint uvPixelStride,
        jobject outBuf,
        jfloatArray gains, jfloatArray ccm,
        jfloat exposure, jfloat contrast, jfloat saturation,
        jfloat temp, jfloat tint, jfloat sharpen, jfloat denoise, jfloat iso, jfloat shadow,
                   jfloat haze,
        jfloatArray lut, jboolean keepLinear) {

    auto *Y = (const uint8_t *) env->GetDirectBufferAddress(yBuf);
    auto *U = (const uint8_t *) env->GetDirectBufferAddress(uBuf);
    auto *V = (const uint8_t *) env->GetDirectBufferAddress(vBuf);
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!Y || !U || !V || !out) {
        LOGE("processYuv: null direct buffer");
        return JNI_FALSE;
    }
    oc::OcTail t{};
    int lutSize = 0;
    float *lutBuf = nullptr;
    fill_tail(t, env, gains, ccm, exposure, contrast, saturation, temp, tint, sharpen,
              denoise, iso, shadow, haze, lut, &lutSize, &lutBuf);
    if (w <= 0 || h <= 0 || w > 20000 || h > 20000 || yStride < w || uvStride < 1) {
        LOGE("processYuv: bad geometry %dx%d stride %d/%d", w, h, yStride, uvStride);
        if (lutBuf) env->ReleaseFloatArrayElements(lut, lutBuf, JNI_ABORT);
        return JNI_FALSE;
    }
    const bool ok = oc::process_yuv(Y, U, V, w, h, yStride, uvStride, uvPixelStride,
                                    out, t, keepLinear == JNI_TRUE);
    if (lutBuf) env->ReleaseFloatArrayElements(lut, lutBuf, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_nullsec_opticore_core_Native_processRaw(
        JNIEnv *env, jobject,
        jobject rawBuf, jint w, jint h, jint rowStrideBytes, jint cfa,
        jfloat black, jfloat white, jobject outBuf,
        jfloatArray gains, jfloatArray ccm,
        jfloat exposure, jfloat contrast, jfloat saturation,
        jfloat temp, jfloat tint, jfloat sharpen, jfloat denoise, jfloat iso, jfloat shadow,
                   jfloat haze,
        jfloatArray lut, jboolean keepLinear) {

    auto *raw = (const uint16_t *) env->GetDirectBufferAddress(rawBuf);
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!raw || !out) {
        LOGE("processRaw: null direct buffer");
        return JNI_FALSE;
    }
    oc::OcTail t{};
    int lutSize = 0;
    float *lutBuf = nullptr;
    fill_tail(t, env, gains, ccm, exposure, contrast, saturation, temp, tint, sharpen,
              denoise, iso, shadow, haze, lut, &lutSize, &lutBuf);
    if (w <= 0 || h <= 0 || w > 20000 || h > 20000 || rowStrideBytes <= 0) {
        LOGE("processRaw: bad geometry %dx%d stride %d", w, h, rowStrideBytes);
        if (lutBuf) env->ReleaseFloatArrayElements(lut, lutBuf, JNI_ABORT);
        return JNI_FALSE;
    }
    const bool ok = oc::process_raw(raw, w, h, rowStrideBytes, cfa, black, white,
                                    out, t, keepLinear == JNI_TRUE);
    if (lutBuf) env->ReleaseFloatArrayElements(lut, lutBuf, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_nullsec_opticore_core_Native_histogram(JNIEnv *env, jobject,
                                                jobject rgba, jint w, jint h, jintArray bins) {
    auto *p = (const uint8_t *) env->GetDirectBufferAddress(rgba);
    if (!p || !bins) return;
    jint tmp[1024];
    oc::histogram(p, w, h, (int32_t *) tmp);
    env->SetIntArrayRegion(bins, 0, 1024, tmp);
}

JNIEXPORT void JNICALL
Java_com_nullsec_opticore_core_Native_histogramRect(JNIEnv *env, jobject,
                                                    jobject rgba, jint w, jint h,
                                                    jint rx, jint ry, jint rw, jint rh,
                                                    jintArray bins) {
    auto *p = (const uint8_t *) env->GetDirectBufferAddress(rgba);
    if (!p || !bins) return;
    jint tmp[1024];
    oc::histogram_rect(p, w, h, rx, ry, rw, rh, (int32_t *) tmp);
    env->SetIntArrayRegion(bins, 0, 1024, tmp);
}

JNIEXPORT jboolean JNICALL
Java_com_nullsec_opticore_core_Native_writeDng(JNIEnv *env, jobject,
                                               jstring path, jfloatArray ccm, jfloatArray asn,
                                               jint orientation, jdouble exposureSec, jint iso,
                                               jstring model) {
    const char *cpath = env->GetStringUTFChars(path, nullptr);
    if (!cpath) return JNI_FALSE;
    if (ccm) {
        jfloat *m = env->GetFloatArrayElements(ccm, nullptr);
        if (m) { oc::set_metadata(m, nullptr); env->ReleaseFloatArrayElements(ccm, m, JNI_ABORT); }
    }
    if (asn) {
        jfloat *a = env->GetFloatArrayElements(asn, nullptr);
        if (a) { oc::set_metadata(nullptr, a); env->ReleaseFloatArrayElements(asn, a, JNI_ABORT); }
    }
    const char *cmodel = model ? env->GetStringUTFChars(model, nullptr) : nullptr;
    oc::set_dng_meta(orientation, exposureSec, iso, cmodel ? cmodel : "");
    if (cmodel) env->ReleaseStringUTFChars(model, cmodel);
    bool ok = oc::write_dng_cached(cpath);
    env->ReleaseStringUTFChars(path, cpath);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_nullsec_opticore_core_Native_setDngCrop(JNIEnv *, jobject, jfloat aspect) {
    oc::set_dng_crop(aspect);
}

JNIEXPORT jboolean JNICALL
Java_com_nullsec_opticore_core_Native_stackBegin(JNIEnv *, jobject, jint w, jint h) {
    return oc::stack_begin(w, h) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_nullsec_opticore_core_Native_stackAdd(
        JNIEnv *env, jobject, jobject yBuf, jobject uBuf, jobject vBuf,
        jint w, jint h, jint yStride, jint uvStride, jint uvPixelStride) {
    auto *Y = (const uint8_t *) env->GetDirectBufferAddress(yBuf);
    auto *U = (const uint8_t *) env->GetDirectBufferAddress(uBuf);
    auto *V = (const uint8_t *) env->GetDirectBufferAddress(vBuf);
    if (!Y || !U || !V) return;
    if (w <= 0 || h <= 0 || yStride < w || uvStride < 1) return;
    oc::stack_add(Y, U, V, w, h, yStride, uvStride, uvPixelStride);
}

JNIEXPORT jboolean JNICALL
Java_com_nullsec_opticore_core_Native_stackFinish(
        JNIEnv *env, jobject, jobject outBuf,
        jfloatArray gains, jfloatArray ccm,
        jfloat exposure, jfloat contrast, jfloat saturation,
        jfloat temp, jfloat tint, jfloat sharpen, jfloat denoise, jfloat iso, jfloat shadow,
                   jfloat haze,
        jfloatArray lut, jboolean keepLinear) {
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!out) return JNI_FALSE;
    oc::OcTail t{};
    int lutSize = 0;
    float *lutBuf = nullptr;
    fill_tail(t, env, gains, ccm, exposure, contrast, saturation, temp, tint, sharpen,
              denoise, iso, shadow, haze, lut, &lutSize, &lutBuf);
    const bool ok = oc::stack_finish(out, t, keepLinear == JNI_TRUE);
    if (lutBuf) env->ReleaseFloatArrayElements(lut, lutBuf, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_nullsec_opticore_core_Native_hdrBegin(JNIEnv *, jobject, jint w, jint h) {
    oc::hdr_begin(w, h);
}

JNIEXPORT void JNICALL
Java_com_nullsec_opticore_core_Native_hdrAdd(
        JNIEnv *env, jobject, jobject yBuf, jobject uBuf, jobject vBuf,
        jint w, jint h, jint yStride, jint uvStride, jint uvPixelStride, jfloat gain) {
    auto *Y = (const uint8_t *) env->GetDirectBufferAddress(yBuf);
    auto *U = (const uint8_t *) env->GetDirectBufferAddress(uBuf);
    auto *V = (const uint8_t *) env->GetDirectBufferAddress(vBuf);
    if (!Y || !U || !V) return;
    if (w <= 0 || h <= 0 || yStride < w) return;
    oc::hdr_add(Y, U, V, w, h, yStride, uvStride, uvPixelStride, gain);
}

JNIEXPORT jboolean JNICALL
Java_com_nullsec_opticore_core_Native_hdrFinish(
        JNIEnv *env, jobject, jobject outBuf,
        jfloatArray gains, jfloatArray ccm,
        jfloat exposure, jfloat contrast, jfloat saturation,
        jfloat temp, jfloat tint, jfloat sharpen, jfloat denoise, jfloat iso, jfloat shadow,
                   jfloat haze,
        jfloatArray lut, jboolean keepLinear) {
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!out) return JNI_FALSE;
    oc::OcTail t{};
    int lutSize = 0;
    float *lutBuf = nullptr;
    fill_tail(t, env, gains, ccm, exposure, contrast, saturation, temp, tint, sharpen,
              denoise, iso, shadow, haze, lut, &lutSize, &lutBuf);
    bool ok = oc::hdr_finish(out, t, keepLinear == JNI_TRUE);
    if (lutBuf) env->ReleaseFloatArrayElements(lut, lutBuf, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_nullsec_opticore_core_Native_bokeh(
        JNIEnv *env, jobject, jobject rgbaBuf, jint w, jint h, jfloat strength) {
    auto *p = (uint8_t *) env->GetDirectBufferAddress(rgbaBuf);
    if (!p) return JNI_FALSE;
    return oc::bokeh_apply(p, w, h, strength) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_nullsec_opticore_core_Native_beauty(
        JNIEnv *env, jobject, jobject rgbaBuf, jint w, jint h, jfloat strength) {
    auto *p = (uint8_t *) env->GetDirectBufferAddress(rgbaBuf);
    if (!p) return JNI_FALSE;
    return oc::beauty_apply(p, w, h, strength) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_nullsec_opticore_core_Native_denoise(
        JNIEnv *env, jobject, jobject rgbaBuf, jint w, jint h, jfloat strength) {
    auto *p = (uint8_t *) env->GetDirectBufferAddress(rgbaBuf);
    if (!p) return JNI_FALSE;
    return oc::denoise_apply(p, w, h, strength) ? JNI_TRUE : JNI_FALSE;
}

} // extern "C"
