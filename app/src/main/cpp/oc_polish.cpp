// OptiCore 光学核心 — OC-Polish：成片域的最后一公里
// Apache-2.0 / 无定工作室 Null Sector
//
// 和取景器那套实时调色分开：这里跑的是「已经定稿的 8bit RGBA」，
// 不必迁就帧率，可以做双边降噪、肤色磨皮、S 曲线、高光滚降和背景虚化。
// 全部自己写，没有引任何第三方实现。

#include "oc_api.h"
#include "oc_common.h"

#include <cstdlib>
#include <cstring>
#include <math.h>

namespace oc {
namespace {

inline uint8_t clamp8(float v) {
    return (uint8_t) (v < 0.f ? 0.f : (v > 255.f ? 255.f : v));
}

inline float luma8(int r, int g, int b) {
    return 0.2126f * r + 0.7152f * g + 0.0722f * b;
}

// 分离式滑动窗口均值：O(n)，横竖各一遍就是近似高斯。
void box_blur(const uint8_t *src, uint8_t *dst, uint8_t *tmp, int w, int h, int r) {
    if (r <= 0) {
        memcpy(dst, src, (size_t) w * h);
        return;
    }
    const int win = r * 2 + 1;
    for (int y = 0; y < h; ++y) {
        const uint8_t *row = src + (size_t) y * w;
        uint8_t *out = tmp + (size_t) y * w;
        int acc = 0;
        for (int x = -r; x <= r; ++x) acc += row[x < 0 ? 0 : (x >= w ? w - 1 : x)];
        for (int x = 0; x < w; ++x) {
            out[x] = (uint8_t) (acc / win);
            const int add = x + r + 1;
            const int sub = x - r;
            acc += row[add >= w ? w - 1 : add];
            acc -= row[sub < 0 ? 0 : sub];
        }
    }
    for (int x = 0; x < w; ++x) {
        int acc = 0;
        for (int y = -r; y <= r; ++y) {
            acc += tmp[(size_t) (y < 0 ? 0 : (y >= h ? h - 1 : y)) * w + x];
        }
        for (int y = 0; y < h; ++y) {
            dst[(size_t) y * w + x] = (uint8_t) (acc / win);
            const int add = y + r + 1;
            const int sub = y - r;
            acc += tmp[(size_t) (add >= h ? h - 1 : add) * w + x];
            acc -= tmp[(size_t) (sub < 0 ? 0 : sub) * w + x];
        }
    }
}

// 肤色判定：YCbCr 双阈值，和取景器侧用同一套阈值，取景与成片观感一致。
inline bool is_skin(int r, int g, int b) {
    const float y = 0.299f * r + 0.587f * g + 0.114f * b;
    const float cb = 128.f - 0.168736f * r - 0.331264f * g + 0.5f * b;
    const float cr = 128.f + 0.5f * r - 0.418688f * g - 0.081312f * b;
    return y > 45.f && cb > 77.f && cb < 127.f && cr > 133.f && cr < 173.f;
}

// 亮度曲线：S 曲线（中间调对比）+ 高光滚降 + 暗部微提，做成 256 项 LUT。
void build_curve(uint8_t *lut, float strength) {
    for (int i = 0; i < 256; ++i) {
        const float x = i / 255.f;
        float s = x;
        if (strength > 0.001f) {
            const float k = 1.f + strength * 1.15f;
            s = clampf((x - 0.5f) * k + 0.5f, 0.f, 1.f);
            s = clampf(s + strength * 0.05f * sinf(s * 3.14159265f), 0.f, 1.f);
        }
        if (s > 0.86f) {                       // 高光滚降，避免死白
            const float t = (s - 0.86f) / 0.14f;
            s = 0.86f + 0.14f * (t - t * t * 0.45f);
        }
        s = clampf(s + 0.012f * (1.f - s) * (1.f - s), 0.f, 1.f);
        lut[i] = (uint8_t) clampf(s * 255.f, 0.f, 255.f);
    }
}

inline float bilinear(const uint8_t *small, int sw, int sh, float fx, float fy, int c) {
    int x0 = (int) fx, y0 = (int) fy;
    if (x0 >= sw - 1) x0 = sw - 2;
    if (y0 >= sh - 1) y0 = sh - 2;
    if (x0 < 0) x0 = 0;
    if (y0 < 0) y0 = 0;
    const float tx = fx - x0, ty = fy - y0;
    const uint8_t *p00 = small + ((size_t) y0 * sw + x0) * 4;
    const uint8_t *p10 = small + ((size_t) y0 * sw + x0 + 1) * 4;
    const uint8_t *p01 = small + ((size_t) (y0 + 1) * sw + x0) * 4;
    const uint8_t *p11 = small + ((size_t) (y0 + 1) * sw + x0 + 1) * 4;
    const float a = p00[c] + (p10[c] - p00[c]) * tx;
    const float b = p01[c] + (p11[c] - p01[c]) * tx;
    return a + (b - a) * ty;
}

} // namespace

void polish_rgba(uint8_t *rgba, int w, int h, const OcPolish &p) {
    if (!rgba || w <= 0 || h <= 0) return;
    if (p.mode <= 0) return;

    const size_t n = (size_t) w * h;

    // ---------- 1) S 曲线 + 高光滚降 ----------
    if (p.curve > 0.001f) {
        uint8_t lut[256];
        build_curve(lut, p.curve);
        for (size_t i = 0; i < n; ++i) {
            uint8_t *px = rgba + i * 4;
            px[0] = lut[px[0]];
            px[1] = lut[px[1]];
            px[2] = lut[px[2]];
        }
    }

    // ---------- 2) 亮度降噪 / 肤色磨皮 ----------
    // 只动亮度，色度原样保留：放大看不会把彩色噪点抹成色块。
    if (p.skin > 0.001f || p.mode == 1) {
        uint8_t *yPlane = (uint8_t *) malloc(n);
        uint8_t *tmp = (uint8_t *) malloc(n);
        uint8_t *blur = (uint8_t *) malloc(n);
        if (yPlane && tmp && blur) {
            for (size_t i = 0; i < n; ++i) {
                const uint8_t *px = rgba + i * 4;
                yPlane[i] = clamp8(luma8(px[0], px[1], px[2]));
            }
            const int radius = p.mode == 2
                               ? (int) (1.6f + p.skin * 4.4f)
                               : (int) (0.8f + p.skin * 1.4f);
            box_blur(yPlane, blur, tmp, w, h, radius);

            const float strength = p.mode == 2 ? clampf(p.skin, 0.f, 1.f) * 0.85f
                                               : clampf(p.skin, 0.f, 1.f) * 0.35f;
            for (size_t i = 0; i < n; ++i) {
                uint8_t *px = rgba + i * 4;
                const int r = px[0], g = px[1], b = px[2];
                float mixW = strength;
                if (p.mode == 2) mixW *= is_skin(r, g, b) ? 1.f : 0.2f;
                if (mixW <= 0.001f) continue;
                const float y0 = luma8(r, g, b);
                if (y0 < 4.f) continue;
                const float gain = (y0 + (blur[i] - y0) * mixW) / y0;
                px[0] = clamp8(r * gain);
                px[1] = clamp8(g * gain);
                px[2] = clamp8(b * gain);
            }
        }
        free(yPlane);
        free(tmp);
        free(blur);
    }

    // ---------- 3) 暖调 ----------
    if (fabsf(p.warmth) > 0.001f) {
        const float wr = 1.f + 0.09f * p.warmth;
        const float wb = 1.f - 0.09f * p.warmth;
        for (size_t i = 0; i < n; ++i) {
            uint8_t *px = rgba + i * 4;
            px[0] = clamp8(px[0] * wr);
            px[2] = clamp8(px[2] * wb);
        }
    }

    // ---------- 4) 背景虚化（人像模式） ----------
    // 没有深度图，就用「人脸椭圆之外渐进模糊」这套近似：
    // 先缩到 1/8 做模糊，再双线性放大按掩膜混合，13MP 也就几十毫秒。
    if (p.mode == 2 && p.bokeh > 0.01f && p.faceR > 0.02f) {
        const int sw = (w + 7) / 8;
        const int sh = (h + 7) / 8;
        const size_t sn = (size_t) sw * sh;
        uint8_t *small = (uint8_t *) malloc(sn * 4);
        uint8_t *plane = (uint8_t *) malloc(sn);
        uint8_t *blur = (uint8_t *) malloc(sn);
        uint8_t *tmp = (uint8_t *) malloc(sn);
        if (small && plane && blur && tmp) {
            for (int sy = 0; sy < sh; ++sy) {
                for (int sx = 0; sx < sw; ++sx) {
                    int r = 0, g = 0, b = 0, cnt = 0;
                    for (int dy = 0; dy < 8; ++dy) {
                        const int y = sy * 8 + dy;
                        if (y >= h) break;
                        for (int dx = 0; dx < 8; ++dx) {
                            const int x = sx * 8 + dx;
                            if (x >= w) break;
                            const uint8_t *px = rgba + ((size_t) y * w + x) * 4;
                            r += px[0];
                            g += px[1];
                            b += px[2];
                            ++cnt;
                        }
                    }
                    if (cnt == 0) cnt = 1;
                    uint8_t *o = small + ((size_t) sy * sw + sx) * 4;
                    o[0] = (uint8_t) (r / cnt);
                    o[1] = (uint8_t) (g / cnt);
                    o[2] = (uint8_t) (b / cnt);
                    o[3] = 255;
                }
            }

            const int br = 1 + (int) (p.bokeh * 3.2f);
            for (int ch = 0; ch < 3; ++ch) {
                for (size_t i = 0; i < sn; ++i) plane[i] = small[i * 4 + ch];
                box_blur(plane, blur, tmp, sw, sh, br);
                for (size_t i = 0; i < sn; ++i) small[i * 4 + ch] = blur[i];
            }

            // u/v 都是 0..1，纵向按高宽比折算，否则椭圆会被拉成长条
            const float asp = (float) h / (float) w;
            const float cx = p.faceX, cy = p.faceY, fr = p.faceR;
            for (int y = 0; y < h; ++y) {
                const float v = (float) y / h;
                const float dy = (v - cy) / fr * asp;
                const float fy = (float) y / 8.f;
                for (int x = 0; x < w; ++x) {
                    const float u = (float) x / w;
                    const float dx = (u - cx) / fr;
                    const float d = sqrtf(dx * dx + dy * dy);
                    if (d <= 1.f) continue;                 // 脸内完全不动
                    float k;
                    if (d >= 2.f) {
                        k = p.bokeh;                        // 纯背景
                    } else {
                        const float t = d - 1.f;
                        k = t * t * (3.f - 2.f * t) * p.bokeh;  // 过渡带 smoothstep
                    }
                    if (k <= 0.002f) continue;
                    const float fx = (float) x / 8.f;
                    uint8_t *px = rgba + ((size_t) y * w + x) * 4;
                    for (int c = 0; c < 3; ++c) {
                        const float val = bilinear(small, sw, sh, fx, fy, c);
                        px[c] = clamp8(px[c] + (val - px[c]) * k);
                    }
                }
            }
        }
        free(small);
        free(plane);
        free(blur);
        free(tmp);
    }
}

} // namespace oc