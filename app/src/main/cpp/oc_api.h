// OptiCore 光学核心 — flat native API surface used by the JNI bridge.
#ifndef OPTICORE_API_H
#define OPTICORE_API_H

#include <cstdint>

namespace oc {

struct OcTail {
    float gains[3];
    float ccm[9];
    float exposure;    // linear multiplier
    float contrast;    // -1..1
    float saturation;  // 0..2
    float temp;        // -1..1
    float tint;        // -1..1
    float sharpen;     // 0..2
    float denoise;     // 0..1 色度自适应抑制强度
    float iso;         // 实际 ISO，噪声先验
    float shadow;      // 0..1 阴影提亮（base-detail 局部映射）
    float haze;        // 0..1 雾天去雾强度
    const float *lut;
    int lutSize;
};

bool process_yuv(const uint8_t *Y, const uint8_t *U, const uint8_t *V,
                 int w, int h, int yStride, int uvStride, int uvPixelStride,
                 uint8_t *rgba, const OcTail &tail, bool keepLinear);

bool process_raw(const uint16_t *raw, int w, int h, int rowStrideBytes, int cfa,
                 float black, float white, uint8_t *rgba, const OcTail &tail,
                 bool keepLinear);

void histogram(const uint8_t *rgba, int w, int h, int32_t *bins);
// 只统计一块矩形：画幅裁切后，直方图不该把画幅外的黑边算进去
void histogram_rect(const uint8_t *rgba, int w, int h,
                    int rx, int ry, int rw, int rh, int32_t *bins);

void bake_preset(int id, int size, float *out);

void set_metadata(const float *colorMatrix, const float *asShotNeutral);

void set_dng_meta(int orientation, double exposureSec, int iso, const char *model);

void set_dng_crop(float aspect);   // 传 0 关闭裁剪

bool write_dng_cached(const char *path);

bool stack_begin(int w, int h);
void stack_add(const uint8_t *Y, const uint8_t *U, const uint8_t *V,
               int w, int h, int yStride, int uvStride, int uvPixelStride);
bool stack_finish(uint8_t *rgba, const OcTail &tail, bool keepLinear);

bool denoise_apply(uint8_t *rgba, int w, int h, float strength);

bool bokeh_apply(uint8_t *rgba, int w, int h, float strength);

bool beauty_apply(uint8_t *rgba, int w, int h, float strength);

void hdr_begin(int w, int h);
void hdr_add(const uint8_t *Y, const uint8_t *U, const uint8_t *V,
             int w, int h, int yStride, int uvStride, int uvPixelStride, float gain);
bool hdr_finish(uint8_t *rgba, const OcTail &tail, bool keepLinear);

} // namespace oc

#endif // OPTICORE_API_H