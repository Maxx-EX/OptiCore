// OptiCore 光学核心 — shared declarations
// Apache-2.0 / 无定工作室 Null Sector
#ifndef OPTICORE_COMMON_H
#define OPTICORE_COMMON_H

#include <cstdint>
#include <string>
#include <cstddef>
#include <cmath>

namespace oc {

struct LinearImage {
    uint16_t *data = nullptr;   // interleaved RGB, 3 samples per pixel
    int width = 0;
    int height = 0;
    float colorMatrix[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    float asShotNeutral[3] = {1.f, 1.f, 1.f};
    int whiteLevel = 65535;
    int orientation = 1;        // TIFF 方向码，1/3/6/8
    double exposureSec = 0.0;   // 曝光时间（秒），给 33434
    int iso = 0;                // 34855
    std::string cameraModel;    // 50708 里带机型，读图软件才分得清是哪台机器
    bool fromYuv = true;        // true：数据来自 YUV 重建（已是 sRGB 显示域），不是真 CFA
    int cropX = 0, cropY = 0;   // DefaultCrop 窗口：让 DNG 与所选画幅同框
    int cropW = 0, cropH = 0;   // 0 表示不裁，整幅
};

// Holds the linear result of the most recent still-frame decode so that the
// DNG writer never needs to ship a 70 MB array back across JNI.
LinearImage &linearCache();

inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline float srgb_encode(float v) {
    v = clampf(v, 0.f, 1.f);
    return v <= 0.0031308f ? v * 12.92f : 1.055f * powf(v, 1.f / 2.4f) - 0.055f;
}

float fast_pow24(float x);

} // namespace oc

#endif // OPTICORE_COMMON_H