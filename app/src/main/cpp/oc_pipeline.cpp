// OptiCore 光学核心 — 像素管线
// OC-Bayer / OC-Color / OC-Detail 的公共实现
// Apache-2.0 / 无定工作室 Null Sector
#include "oc_common.h"
#include "oc_api.h"
#include "oc_dng.h"

#include <cmath>
#include <cstring>
#include <cstdlib>
#include <mutex>
#include <vector>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace oc {

    static LinearImage gLinear;
    static std::mutex gLock;

    LinearImage &linearCache() { return gLinear; }

    float fast_pow24(float x) {
        // x^2.4 for x in [0,1]; good enough for 8-bit display encode.
        float x2 = x * x;
        return x2 * powf(x, 0.4f);
    }

    static inline float srgb_decode(float v) {
        if (v <= 0.04045f) return v / 12.92f;
        return powf((v + 0.055f) / 1.055f, 2.4f);
    }

    static inline float luma709(float r, float g, float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    // Filmic tone curve: Narkowicz ACES fit, then contrast pivot around 0.5.
    static inline float tone_map(float x, float contrast) {
        if (x < 0.f) x = 0.f;
        const float a = 2.51f, b = 0.03f, c = 2.43f, d = 0.59f, e = 0.14f;
        float y = (x * (a * x + b)) / (x * (c * x + d) + e);
        y = clampf(y, 0.f, 1.f);
        y = 0.5f + (y - 0.5f) * (1.f + contrast);
        return clampf(y, 0.f, 1.f);
    }

    struct LookParams {
        float shadowLift;   // 0..0.25
        float highlightPull;// 0..0.5
        float temp;         // -1..1  (blue -> orange)
        float tint;         // -1..1  (green -> magenta)
        float sat;          // 0..2
        float contrast;     // -1..1
        float mono;         // 0..1
        float gamma;        // 0.7..1.4
    };

    // Shared look evaluator, used both by presets and by the GPU-side LUT baker.
    static inline void apply_look(float &r, float &g, float &b, const LookParams &p) {
        // shadow lift / highlight roll-off
        r = r + p.shadowLift * (1.f - r);
        g = g + p.shadowLift * (1.f - g);
        b = b + p.shadowLift * (1.f - b);
        r = r - p.highlightPull * r * r * r;
        g = g - p.highlightPull * g * g * g;
        b = b - p.highlightPull * b * b * b;

        // temperature / tint (simple, monotonic, invertible-ish)
        r = clampf(r * (1.f + 0.18f * p.temp), 0.f, 2.f);
        b = clampf(b * (1.f - 0.18f * p.temp), 0.f, 2.f);
        g = clampf(g * (1.f + 0.12f * p.tint), 0.f, 2.f);

        // contrast around 0.5
        r = clampf(0.5f + (r - 0.5f) * (1.f + p.contrast), 0.f, 1.5f);
        g = clampf(0.5f + (g - 0.5f) * (1.f + p.contrast), 0.f, 1.5f);
        b = clampf(0.5f + (b - 0.5f) * (1.f + p.contrast), 0.f, 1.5f);

        // saturation
        float y = luma709(r, g, b);
        r = y + (r - y) * p.sat;
        g = y + (g - y) * p.sat;
        b = y + (b - y) * p.sat;

        if (p.mono > 0.f) {
            float m = luma709(r, g, b);
            r = r + (m - r) * p.mono;
            g = g + (m - g) * p.mono;
            b = b + (m - b) * p.mono;
        }

        if (fabsf(p.gamma - 1.f) > 1e-4f) {
            r = powf(clampf(r, 0.f, 1.f), p.gamma);
            g = powf(clampf(g, 0.f, 1.f), p.gamma);
            b = powf(clampf(b, 0.f, 1.f), p.gamma);
        }
    }

    static LookParams preset_params(int id) {
        // Defaults: a clean, slightly filmic base curve.
        LookParams p{0.f, 0.f, 0.f, 0.f, 1.f, 0.f, 0.f, 1.f};
        switch (id) {
            case 1: // Portra 400 — warm, lifted, gentle
                p = {0.035f, 0.06f, 0.10f, -0.02f, 0.92f, -0.08f, 0.f, 1.02f};
                break;
            case 2: // Superia — cool shadows, punchy greens
                p = {0.012f, 0.03f, -0.10f, 0.05f, 1.12f, 0.12f, 0.f, 0.98f};
                break;
            case 3: // Acros — mono, deep
                p = {0.02f, 0.05f, 0.f, 0.f, 0.f, 0.18f, 1.f, 1.04f};
                break;
            case 4: // Teal & Orange — cinema
                p = {0.02f, 0.10f, 0.14f, -0.03f, 1.05f, 0.16f, 0.f, 1.f};
                break;
            case 5: // Fade — matte, low contrast
                p = {0.10f, 0.02f, 0.02f, 0.02f, 0.82f, -0.18f, 0.f, 1.06f};
                break;
            case 6: // Vivid — clean, saturated
                p = {0.f, 0.f, 0.f, 0.f, 1.35f, 0.20f, 0.f, 0.96f};
                break;
            case 7: // Night — shadow lift, blue protection
                p = {0.06f, 0.14f, -0.05f, 0.f, 0.90f, 0.02f, 0.f, 1.08f};
                break;
            case 8: // Portrait — 低反差、holds highlights, skin 不被推饱和
                p = {0.045f, 0.16f, 0.035f, 0.015f, 1.03f, -0.06f, 0.f, 0.99f};
                break;
            case 9: // Object — 静物/物体：饱和度与局部反差推高，色相不动
                p = {0.015f, 0.07f, 0.015f, 0.f, 1.26f, 0.14f, 0.f, 1.0f};
                break;
            default: // Neutral
                p = {0.f, 0.f, 0.f, 0.f, 1.f, 0.f, 0.f, 1.f};
                break;
        }
        return p;
    }

    // Bake a preset into a display-referred 3D LUT (size^3 * 3 floats).
    void bake_preset(int id, int size, float *out) {
        LookParams p = preset_params(id);
        const float inv = 1.f / (float) (size - 1);
        int i = 0;
        for (int b = 0; b < size; ++b) {
            for (int g = 0; g < size; ++g) {
                for (int r = 0; r < size; ++r) {
                    float fr = r * inv, fg = g * inv, fb = b * inv;
                    apply_look(fr, fg, fb, p);
                    out[i++] = clampf(fr, 0.f, 1.f);
                    out[i++] = clampf(fg, 0.f, 1.f);
                    out[i++] = clampf(fb, 0.f, 1.f);
                }
            }
        }
    }

    static inline void lut_sample(const float *lut, int size, float r, float g, float b,
                                  float &orr, float &og, float &ob) {
        if (!lut || size < 2) { orr = r; og = g; ob = b; return; }
        float sr = clampf(r, 0.f, 1.f) * (size - 1);
        float sg = clampf(g, 0.f, 1.f) * (size - 1);
        float sb = clampf(b, 0.f, 1.f) * (size - 1);
        int r0 = (int) sr, g0 = (int) sg, b0 = (int) sb;
        int r1 = r0 + 1 < size ? r0 + 1 : r0;
        int g1 = g0 + 1 < size ? g0 + 1 : g0;
        int b1 = b0 + 1 < size ? b0 + 1 : b0;
        float dr = sr - r0, dg = sg - g0, db = sb - b0;
        const int s3 = size * size * 3;
        const int strideG = size * 3;
        const int strideR = 3;
        const float *p000 = lut + b0 * s3 + g0 * strideG + r0 * strideR;
        const float *p100 = lut + b0 * s3 + g0 * strideG + r1 * strideR;
        const float *p010 = lut + b0 * s3 + g1 * strideG + r0 * strideR;
        const float *p110 = lut + b0 * s3 + g1 * strideG + r1 * strideR;
        const float *p001 = lut + b1 * s3 + g0 * strideG + r0 * strideR;
        const float *p101 = lut + b1 * s3 + g0 * strideG + r1 * strideR;
        const float *p011 = lut + b1 * s3 + g1 * strideG + r0 * strideR;
        const float *p111 = lut + b1 * s3 + g1 * strideG + r1 * strideR;
        for (int c = 0; c < 3; ++c) {
            float c00 = p000[c] + (p100[c] - p000[c]) * dr;
            float c10 = p010[c] + (p110[c] - p010[c]) * dr;
            float c01 = p001[c] + (p101[c] - p001[c]) * dr;
            float c11 = p011[c] + (p111[c] - p011[c]) * dr;
            float c0 = c00 + (c10 - c00) * dg;
            float c1 = c01 + (c11 - c01) * dg;
            float v = c0 + (c1 - c0) * db;
            if (c == 0) orr = v; else if (c == 1) og = v; else ob = v;
        }
    }

    // ---------------------------------------------------------------- RAW path

    // Edge-aware demosaic, two passes: green plane first, then colour
    // differences. Produces 16-bit linear RGB. cfa: 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR.
    static void demosaic_ha(const uint16_t *raw, int w, int h, int strideSamples,
                            int cfa, float black, float white,
                            uint16_t *rgb) {
        const float scale = 65535.f / fmaxf(white - black, 1.f);
        std::vector<float> gplane((size_t) w * h);
        auto S = [&](int x, int y) -> float {
            if (x < 0) x = 0; if (y < 0) y = 0;
            if (x >= w) x = w - 1; if (y >= h) y = h - 1;
            return ((float) raw[(size_t) y * strideSamples + x] - black) * scale;
        };
        auto is_green = [&](int x, int y) {
            int px = x & 1, py = y & 1;
            // green sits at (0,1)/(1,0) for RGGB(0) and BGGR(3), at (1,1)/(0,0) for GRBG(1)/GBRG(2)
            bool even = (cfa == 1 || cfa == 2);
            return even ? (px == py) : (px != py);
        };
        auto is_red = [&](int x, int y) {
            int px = x & 1, py = y & 1;
            switch (cfa) {
                case 0: return px == 0 && py == 0;
                case 1: return px == 1 && py == 0;
                case 2: return px == 0 && py == 1;
                default: return px == 1 && py == 1;
            }
        };

        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                float v = S(x, y);
                if (is_green(x, y)) { gplane[(size_t) y * w + x] = v; continue; }
                float l = S(x - 1, y), r = S(x + 1, y);
                float u = S(x, y - 1), d = S(x, y + 1);
                float dh = fabsf(l - r), dv = fabsf(u - d);
                float gh = (l + r) * 0.5f, gv = (u + d) * 0.5f;
                float gpred = (dh < dv) ? gh : (dv < dh ? gv : (gh + gv) * 0.5f);
                // laplacian correction against the same-colour ring
                float lap = 4.f * v - (S(x - 2, y) + S(x + 2, y) + S(x, y - 2) + S(x, y + 2));
                gplane[(size_t) y * w + x] = clampf(gpred + lap * 0.125f, 0.f, 65535.f);
            }
        }

        auto G = [&](int x, int y) -> float {
            if (x < 0) x = 0; if (y < 0) y = 0;
            if (x >= w) x = w - 1; if (y >= h) y = h - 1;
            return gplane[(size_t) y * w + x];
        };

        for (int y = 0; y < h; ++y) {
            uint16_t *row = rgb + (size_t) y * w * 3;
            for (int x = 0; x < w; ++x) {
                float v = S(x, y);
                float cc = G(x, y);
                float R, B;
                bool green = is_green(x, y);
                bool red = is_red(x, y);
                if (green) {
                    // one colour horizontally, the other vertically
                    bool r_horiz = is_red((x + 1 < w) ? x + 1 : x - 1, y);
                    float h1 = S(x - 1, y), h2 = S(x + 1, y);
                    float v1 = S(x, y - 1), v2 = S(x, y + 1);
                    float hdiff = (h1 + h2) * 0.5f + cc - (G(x - 1, y) + G(x + 1, y)) * 0.5f;
                    float vdiff = (v1 + v2) * 0.5f + cc - (G(x, y - 1) + G(x, y + 1)) * 0.5f;
                    if (r_horiz) { R = hdiff; B = vdiff; } else { B = hdiff; R = vdiff; }
                } else if (red) {
                    float d1 = S(x - 1, y - 1), d2 = S(x + 1, y - 1);
                    float d3 = S(x - 1, y + 1), d4 = S(x + 1, y + 1);
                    B = (d1 + d2 + d3 + d4) * 0.25f + cc -
                        (G(x - 1, y - 1) + G(x + 1, y - 1) + G(x - 1, y + 1) + G(x + 1, y + 1)) * 0.25f;
                    R = v;
                } else {
                    float d1 = S(x - 1, y - 1), d2 = S(x + 1, y - 1);
                    float d3 = S(x - 1, y + 1), d4 = S(x + 1, y + 1);
                    R = (d1 + d2 + d3 + d4) * 0.25f + cc -
                        (G(x - 1, y - 1) + G(x + 1, y - 1) + G(x - 1, y + 1) + G(x + 1, y + 1)) * 0.25f;
                    B = v;
                }
                row[x * 3 + 0] = (uint16_t) clampf(R, 0.f, 65535.f);
                row[x * 3 + 1] = (uint16_t) clampf(cc, 0.f, 65535.f);
                row[x * 3 + 2] = (uint16_t) clampf(B, 0.f, 65535.f);
            }
        }
    }

    // --------------------------------------------------------- shared tail pass

    static void run_tail(const uint16_t *linear, int w, int h, const OcTail &tp,
                         uint8_t *rgba) {
        const float inv = 1.f / 65535.f;
        const float ex = tp.exposure;
        const float *m = tp.ccm;

        // luma plane for unsharp mask
        std::vector<float> luma;
        if (tp.sharpen > 0.01f) luma.resize((size_t) w * h);

        for (int y = 0; y < h; ++y) {
            const uint16_t *srow = linear + (size_t) y * w * 3;
            uint8_t *drow = rgba + (size_t) y * w * 4;
            for (int x = 0; x < w; ++x) {
                float r = srow[x * 3 + 0] * inv * tp.gains[0];
                float g = srow[x * 3 + 1] * inv * tp.gains[1];
                float b = srow[x * 3 + 2] * inv * tp.gains[2];

                // white balance trim (temp/tint) before matrix
                r *= (1.f + 0.15f * tp.temp);
                b *= (1.f - 0.15f * tp.temp);
                g *= (1.f + 0.10f * tp.tint);

                float nr = m[0] * r + m[1] * g + m[2] * b;
                float ng = m[3] * r + m[4] * g + m[5] * b;
                float nb = m[6] * r + m[7] * g + m[8] * b;

                nr = tone_map(nr * ex, tp.contrast);
                ng = tone_map(ng * ex, tp.contrast);
                nb = tone_map(nb * ex, tp.contrast);

                if (tp.saturation != 1.f) {
                    float yl = luma709(nr, ng, nb);
                    nr = yl + (nr - yl) * tp.saturation;
                    ng = yl + (ng - yl) * tp.saturation;
                    nb = yl + (nb - yl) * tp.saturation;
                }

                if (tp.lut) {
                    float lr, lg, lb;
                    lut_sample(tp.lut, tp.lutSize, nr, ng, nb, lr, lg, lb);
                    nr = lr; ng = lg; nb = lb;
                }

                nr = clampf(nr, 0.f, 1.f);
                ng = clampf(ng, 0.f, 1.f);
                nb = clampf(nb, 0.f, 1.f);
                if (luma.empty() == false) luma[(size_t) y * w + x] = luma709(nr, ng, nb);

                drow[x * 4 + 0] = (uint8_t) (srgb_encode(nr) * 255.f + 0.5f);
                drow[x * 4 + 1] = (uint8_t) (srgb_encode(ng) * 255.f + 0.5f);
                drow[x * 4 + 2] = (uint8_t) (srgb_encode(nb) * 255.f + 0.5f);
                drow[x * 4 + 3] = 255;
            }
        }

        if (!luma.empty()) {
            const float amt = tp.sharpen;
            std::vector<float> tmp(luma);
            for (int y = 1; y < h - 1; ++y) {
                for (int x = 1; x < w - 1; ++x) {
                    size_t i = (size_t) y * w + x;
                    float blur = (luma[i - w - 1] + luma[i - w] + luma[i - w + 1] +
                                  luma[i - 1] + luma[i] + luma[i + 1] +
                                  luma[i + w - 1] + luma[i + w] + luma[i + w + 1]) * (1.f / 9.f);
                    // 噪声门限 + 幅度钳制：3x3 高频里低于门限的部分当作传感器噪声，
                    // 不放大；超过 0.12 的当作真边缘，也不无限加强。这样暗部不会出颗粒。
                    float hp = luma[i] - blur;
                    float a = fabsf(hp) - 0.0032f;
                    if (a < 0.f) a = 0.f;
                    float detail = copysignf(a, hp) * amt;
                    if (detail > 0.11f) detail = 0.11f;
                    if (detail < -0.11f) detail = -0.11f;
                    int dr = (int) (detail * 255.f);
                    tmp[i] = luma[i];
                    uint8_t *p = rgba + ((size_t) y * w + x) * 4;
                    int rr = p[0] + dr, gg = p[1] + dr, bb = p[2] + dr;
                    p[0] = (uint8_t) (rr < 0 ? 0 : (rr > 255 ? 255 : rr));
                    p[1] = (uint8_t) (gg < 0 ? 0 : (gg > 255 ? 255 : gg));
                    p[2] = (uint8_t) (bb < 0 ? 0 : (bb > 255 ? 255 : bb));
                }
            }
        }
    }

    // Fill the DNG cache from a 16-bit linear RGB buffer.
    static void cache_linear(const uint16_t *src, int w, int h) {
        std::lock_guard<std::mutex> lock(gLock);
        size_t n = (size_t) w * h * 3;
        if (!gLinear.data) gLinear.data = (uint16_t *) malloc(n * sizeof(uint16_t));
        if (gLinear.data) {
            memcpy(gLinear.data, src, n * sizeof(uint16_t));
            gLinear.width = w;
            gLinear.height = h;
        }
    }

    void set_linear_metadata(const float *cm, const float *asn) {
        std::lock_guard<std::mutex> lock(gLock);
        if (cm) memcpy(gLinear.colorMatrix, cm, 9 * sizeof(float));
        if (asn) memcpy(gLinear.asShotNeutral, asn, 3 * sizeof(float));
    }

    // ------------------------------------------------------------------ public

    bool process_yuv(const uint8_t *Y, const uint8_t *U, const uint8_t *V,
                     int w, int h, int yStride, int uvStride, int uvPixelStride,
                     uint8_t *rgba, const OcTail &tp, bool keepLinear) {
        if (!Y || !rgba) return false;
        std::vector<uint16_t> lin((size_t) w * h * 3);

        for (int y = 0; y < h; ++y) {
            const uint8_t *yrow = Y + (size_t) y * yStride;
            const uint8_t *urow = U + (size_t) (y >> 1) * uvStride;
            const uint8_t *vrow = V + (size_t) (y >> 1) * uvStride;
            uint16_t *orow = lin.data() + (size_t) y * w * 3;
            for (int x = 0; x < w; ++x) {
                int ui = (x >> 1) * uvPixelStride;
                float yv = (yrow[x] - 16.f) * (1.164f / 255.f);
                float uu = (urow[ui] - 128.f) * (1.793f / 255.f);
                float vv = (vrow[ui] - 128.f) * (1.793f / 255.f);
                float rr = yv + vv * 1.0f;
                float gg = yv - 0.2133f * uu * 1.0f - 0.5332f * vv * 1.0f;
                float bb = yv + uu * 1.0f * 1.0f;
                (void) uu;
                // BT.709 limited range
                float R = clampf((yrow[x] - 16.f) * 1.164f + 1.793f * (vrow[ui] - 128.f), 0.f, 255.f) / 255.f;
                float G = clampf((yrow[x] - 16.f) * 1.164f - 0.213f * (urow[ui] - 128.f) - 0.533f * (vrow[ui] - 128.f), 0.f, 255.f) / 255.f;
                float B = clampf((yrow[x] - 16.f) * 1.164f + 2.112f * (urow[ui] - 128.f), 0.f, 255.f) / 255.f;
                (void) rr; (void) gg; (void) bb;
                orow[x * 3 + 0] = (uint16_t) (clampf(srgb_decode(R), 0.f, 1.f) * 65535.f);
                orow[x * 3 + 1] = (uint16_t) (clampf(srgb_decode(G), 0.f, 1.f) * 65535.f);
                orow[x * 3 + 2] = (uint16_t) (clampf(srgb_decode(B), 0.f, 1.f) * 65535.f);
            }
        }
        run_tail(lin.data(), w, h, tp, rgba);
        if (keepLinear) cache_linear(lin.data(), w, h);
        return true;
    }

    bool process_raw(const uint16_t *raw, int w, int h, int rowStrideBytes,
                     int cfa, float black, float white,
                     uint8_t *rgba, const OcTail &tp, bool keepLinear) {
        if (!raw || !rgba) return false;
        std::vector<uint16_t> lin((size_t) w * h * 3);
        demosaic_ha(raw, w, h, rowStrideBytes / 2, cfa, black, white, lin.data());
        run_tail(lin.data(), w, h, tp, rgba);
        if (keepLinear) {
            cache_linear(lin.data(), w, h);
            std::lock_guard<std::mutex> lock(gLock);
            gLinear.whiteLevel = 65535;
        }
        return true;
    }

    void histogram(const uint8_t *rgba, int w, int h, int32_t *bins) {
        memset(bins, 0, sizeof(int32_t) * 1024);
        for (int y = 0; y < h; ++y) {
            const uint8_t *p = rgba + (size_t) y * w * 4;
            for (int x = 0; x < w; ++x) {
                int r = p[x * 4 + 0], g = p[x * 4 + 1], b = p[x * 4 + 2];
                int l = (r * 54 + g * 183 + b * 19) >> 8;
                bins[r]++;
                bins[256 + g]++;
                bins[512 + b]++;
                bins[768 + l]++;
            }
        }
    }

    void set_metadata(const float *cm, const float *asn) {
        set_linear_metadata(cm, asn);
    }

    bool write_dng_cached(const char *path) {
        std::lock_guard<std::mutex> lock(gLock);
        if (!gLinear.data) return false;
        return write_dng(path, gLinear);
    }


    // ------------------------------------------------------- MFNR accumulator
    // 无对齐的时域平均：只对静止场景有效，UI 侧会明确提示手持稳定。
    namespace {
        struct StackBuf {
            std::vector<float> acc;
            int w = 0, h = 0, n = 0;
            std::vector<uint8_t> refLuma;   // 半分辨率参考帧亮度
            int hw = 0, hh = 0;
            int lastDx = 0, lastDy = 0;     // 上一帧对齐位移（全分辨率像素）
        };
        StackBuf gStack;

        // 1/4 分辨率亮度：位移搜索只要 1/16 的像素量，手机上几十毫秒能跑完
        static void quarter_luma(const uint8_t *Y, int w, int h, int yStride,
                                 std::vector<uint8_t> &out, int &qw, int &qh) {
            qw = w / 4;
            qh = h / 4;
            if (qw <= 0 || qh <= 0) return;
            out.resize((size_t) qw * qh);
            for (int y = 0; y < qh; ++y) {
                const uint8_t *r0 = Y + (size_t) (y * 4) * yStride;
                const uint8_t *r1 = Y + (size_t) (y * 4 + 1) * yStride;
                const uint8_t *r2 = Y + (size_t) (y * 4 + 2) * yStride;
                const uint8_t *r3 = Y + (size_t) (y * 4 + 3) * yStride;
                uint8_t *o = out.data() + (size_t) y * qw;
                for (int x = 0; x < qw; ++x) {
                    int s = r0[x * 4] + r0[x * 4 + 1] + r0[x * 4 + 2] + r0[x * 4 + 3]
                          + r1[x * 4] + r1[x * 4 + 1] + r1[x * 4 + 2] + r1[x * 4 + 3]
                          + r2[x * 4] + r2[x * 4 + 1] + r2[x * 4 + 2] + r2[x * 4 + 3]
                          + r3[x * 4] + r3[x * 4 + 1] + r3[x * 4 + 2] + r3[x * 4 + 3];
                    o[x] = (uint8_t) (s >> 4);
                }
            }
        }

        // 粗到细的平移搜索：ref(x,y) ≈ cur(x+dx, y+dy)
        static void best_shift(const std::vector<uint8_t> &ref, const std::vector<uint8_t> &cur,
                               int hw, int hh, int range, int &bx, int &by) {
            bx = 0; by = 0;
            if (hw < range * 4 || hh < range * 4) return;
            long best = -1;
            const int coarse = 2;
            for (int dy = -range; dy <= range; dy += coarse) {
                for (int dx = -range; dx <= range; dx += coarse) {
                    long sad = 0;
                    int cnt = 0;
                    for (int y = range; y < hh - range; y += 2) {
                        const uint8_t *a = ref.data() + (size_t) y * hw;
                        const uint8_t *b = cur.data() + (size_t) (y + dy) * hw;
                        for (int x = range; x < hw - range; x += 2) {
                            int v = (int) a[x] - (int) b[x + dx];
                            sad += v < 0 ? -v : v;
                            cnt++;
                        }
                    }
                    if (cnt == 0) continue;
                    long sc = sad * 100 / cnt;
                    if (best < 0 || sc < best) { best = sc; bx = dx; by = dy; }
                }
            }
            // 在粗结果周围再走一遍 ±1
            int cx = bx, cy = by;
            for (int dy = cy - 1; dy <= cy + 1; ++dy) {
                for (int dx = cx - 1; dx <= cx + 1; ++dx) {
                    if (dx < -range || dx > range || dy < -range || dy > range) continue;
                    long sad = 0;
                    int cnt = 0;
                    for (int y = range; y < hh - range; y += 2) {
                        const uint8_t *a = ref.data() + (size_t) y * hw;
                        const uint8_t *b = cur.data() + (size_t) (y + dy) * hw;
                        for (int x = range; x < hw - range; x += 2) {
                            int v = (int) a[x] - (int) b[x + dx];
                            sad += v < 0 ? -v : v;
                            cnt++;
                        }
                    }
                    if (cnt == 0) continue;
                    long sc = sad * 100 / cnt;
                    if (sc < best) { best = sc; bx = dx; by = dy; }
                }
            }
        }
    }

    void stack_begin(int w, int h) {
        std::lock_guard<std::mutex> lock(gLock);
        gStack.w = w;
        gStack.h = h;
        gStack.n = 0;
        gStack.acc.assign((size_t) w * h * 3, 0.f);
        gStack.refLuma.clear();
        gStack.hw = w / 2;
        gStack.hh = h / 2;
        gStack.lastDx = 0;
        gStack.lastDy = 0;
    }

    void stack_add(const uint8_t *Y, const uint8_t *U, const uint8_t *V,
                   int w, int h, int yStride, int uvStride, int uvPixelStride) {
        std::lock_guard<std::mutex> lock(gLock);
        if ((int) gStack.acc.size() != w * h * 3) return;

        // 第一帧当参考；之后每帧先找平移量，再按位移累加。
        // 不带对齐的时域平均在手持连拍下只会把重影一起平均掉。
        std::vector<uint8_t> curLuma;
        int hw = 0, hh = 0;
        int dx = 0, dy = 0;
        quarter_luma(Y, w, h, yStride, curLuma, hw, hh);
        if (hw > 0) {
            if (gStack.refLuma.size() != curLuma.size()) {
                gStack.refLuma = curLuma;
                gStack.hw = hw;
                gStack.hh = hh;
            } else {
                best_shift(gStack.refLuma, curLuma, hw, hh, 4, dx, dy);
                dx *= 4; dy *= 4;                 // 1/4 分辨率 → 全分辨率
                gStack.lastDx = dx;
                gStack.lastDy = dy;
            }
        }

        for (int y = 0; y < h; ++y) {
            int sy = y + dy;
            if (sy < 0) sy = 0; else if (sy >= h) sy = h - 1;
            const uint8_t *yrow = Y + (size_t) sy * yStride;
            const uint8_t *urow = U + (size_t) (sy >> 1) * uvStride;
            const uint8_t *vrow = V + (size_t) (sy >> 1) * uvStride;
            float *orow = gStack.acc.data() + (size_t) y * w * 3;
            for (int x = 0; x < w; ++x) {
                int sx = x + dx;
                if (sx < 0) sx = 0; else if (sx >= w) sx = w - 1;
                int ui = (sx >> 1) * uvPixelStride;
                int yy = yrow[sx];
                float R = clampf((yy - 16.f) * 1.164f + 1.793f * (vrow[ui] - 128.f), 0.f, 255.f) / 255.f;
                float G = clampf((yy - 16.f) * 1.164f - 0.213f * (urow[ui] - 128.f) - 0.533f * (vrow[ui] - 128.f), 0.f, 255.f) / 255.f;
                float B = clampf((yy - 16.f) * 1.164f + 2.112f * (urow[ui] - 128.f), 0.f, 255.f) / 255.f;
                orow[x * 3 + 0] += srgb_decode(R);
                orow[x * 3 + 1] += srgb_decode(G);
                orow[x * 3 + 2] += srgb_decode(B);
            }
        }
        gStack.n++;
    }

    // ------------------------------------------------------------- HDR 包围
    // 三帧不同曝光按"曝光适中度"加权融合，权重用亮度的钟形曲线，
    // 过暗与过亮的部分自动让位给另一帧，比单帧拉曲线干净。
    namespace {
        struct HdrBuf {
            std::vector<float> acc;
            std::vector<float> wsum;
            int w = 0, h = 0, n = 0;
            std::vector<uint8_t> refLuma;
            int qw = 0, qh = 0;
        };
        HdrBuf gHdr;
    }

    void hdr_begin(int w, int h) {
        std::lock_guard<std::mutex> lock(gLock);
        gHdr.w = w;
        gHdr.h = h;
        gHdr.n = 0;
        gHdr.acc.assign((size_t) w * h * 3, 0.f);
        gHdr.wsum.assign((size_t) w * h, 0.f);
        gHdr.refLuma.clear();
        gHdr.qw = w / 4;
        gHdr.qh = h / 4;
    }

    void hdr_add(const uint8_t *Y, const uint8_t *U, const uint8_t *V,
                 int w, int h, int yStride, int uvStride, int uvPixelStride, float gain) {
        std::lock_guard<std::mutex> lock(gLock);
        if ((int) gHdr.acc.size() != w * h * 3) return;

        std::vector<uint8_t> curLuma;
        int qw = 0, qh = 0;
        int dx = 0, dy = 0;
        quarter_luma(Y, w, h, yStride, curLuma, qw, qh);
        if (qw > 0) {
            if (gHdr.refLuma.size() != curLuma.size()) {
                gHdr.refLuma = curLuma;
                gHdr.qw = qw;
                gHdr.qh = qh;
            } else {
                best_shift(gHdr.refLuma, curLuma, qw, qh, 4, dx, dy);
                dx *= 4; dy *= 4;
            }
        }

        const float g = gain <= 0.f ? 1.f : gain;
        for (int y = 0; y < h; ++y) {
            int sy = y + dy;
            if (sy < 0) sy = 0; else if (sy >= h) sy = h - 1;
            const uint8_t *yrow = Y + (size_t) sy * yStride;
            const uint8_t *urow = U + (size_t) (sy >> 1) * uvStride;
            const uint8_t *vrow = V + (size_t) (sy >> 1) * uvStride;
            float *orow = gHdr.acc.data() + (size_t) y * w * 3;
            float *wrow = gHdr.wsum.data() + (size_t) y * w;
            for (int x = 0; x < w; ++x) {
                int sx = x + dx;
                if (sx < 0) sx = 0; else if (sx >= w) sx = w - 1;
                int ui = (sx >> 1) * uvPixelStride;
                int yy = yrow[sx];
                float R = clampf((yy - 16.f) * 1.164f + 1.793f * (vrow[ui] - 128.f), 0.f, 255.f) / 255.f;
                float G = clampf((yy - 16.f) * 1.164f - 0.213f * (urow[ui] - 128.f) - 0.533f * (vrow[ui] - 128.f), 0.f, 255.f) / 255.f;
                float B = clampf((yy - 16.f) * 1.164f + 2.112f * (urow[ui] - 128.f), 0.f, 255.f) / 255.f;
                float lr = srgb_decode(R) * g;
                float lg = srgb_decode(G) * g;
                float lb = srgb_decode(B) * g;
                float L = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;
                // 钟形权重：0.18 中灰附近最高，0 与 1 两端几乎为 0
                float t = (L - 0.18f) / 0.30f;
                float wgt = expf(-t * t) + 0.015f;
                orow[x * 3 + 0] += lr * wgt;
                orow[x * 3 + 1] += lg * wgt;
                orow[x * 3 + 2] += lb * wgt;
                wrow[x] += wgt;
            }
        }
        gHdr.n++;
    }

    bool hdr_finish(uint8_t *rgba, const OcTail &tp, bool keepLinear) {
        std::lock_guard<std::mutex> lock(gLock);
        if (gHdr.n <= 0 || gHdr.acc.empty()) return false;
        const int w = gHdr.w, h = gHdr.h;
        std::vector<uint16_t> lin((size_t) w * h * 3);
        for (size_t i = 0; i < (size_t) w * h; ++i) {
            float ws = gHdr.wsum[i];
            float inv = ws > 1e-6f ? 1.f / ws : 0.f;
            for (int c = 0; c < 3; ++c) {
                float v = gHdr.acc[i * 3 + c] * inv;
                lin[i * 3 + c] = (uint16_t) (clampf(v, 0.f, 1.f) * 65535.f);
            }
        }
        run_tail(lin.data(), w, h, tp, rgba);
        if (keepLinear) cache_linear(lin.data(), w, h);
        return true;
    }

    bool stack_finish(uint8_t *rgba, const OcTail &tp, bool keepLinear) {
        std::lock_guard<std::mutex> lock(gLock);
        if (gStack.n <= 0 || gStack.acc.empty()) return false;
        const int w = gStack.w, h = gStack.h;
        const float inv = 1.f / (float) gStack.n;
        std::vector<uint16_t> lin((size_t) w * h * 3);
        for (size_t i = 0; i < lin.size(); ++i) {
            float v = gStack.acc[i] * inv;
            lin[i] = (uint16_t) clampf(v, 0.f, 1.f) * 65535;
        }
        run_tail(lin.data(), w, h, tp, rgba);
        if (keepLinear) cache_linear(lin.data(), w, h);
        return true;
    }

} // namespace oc
