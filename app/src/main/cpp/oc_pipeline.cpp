// OptiCore 光学核心 — 像素管线
// OC-Bayer / OC-Color / OC-Detail 的公共实现
// Apache-2.0 / 无定工作室 Null Sector
#include "oc_common.h"
#include "oc_api.h"
#include "oc_dng.h"

#include <cmath>
#include <cstring>
#include <chrono>
#include <cstdlib>
#include <mutex>
#include <thread>
#include <algorithm>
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
        float splitHi;      // 0..1 高光偏金（金色时刻）
        float splitLo;      // 0..1 暗部偏青（冷暖分离）
    };

    // Shared look evaluator, used both by presets and by the GPU-side LUT baker.
    static inline void apply_look(float &r, float &g, float &b, const LookParams &p) {
        // shadow lift / highlight roll-off
        r = r + p.shadowLift * (1.f - r);
        g = g + p.shadowLift * (1.f - g);
        b = b + p.shadowLift * (1.f - b);
        // 高光滚降用"只压肩、不动顶点"的形状：以前是减 r³，白色会被压成 0.9 灰，
        // 整张图随之发闷。改成 r³(1−r) 归一化后，0 和 1 都不动，只在肩上收。
        auto shoulder = [&](float v) {
            float t = clampf(v, 0.f, 1.f);
            return v - p.highlightPull * (t * t * t * (1.f - t)) * 9.48f;
        };
        r = shoulder(r);
        g = shoulder(g);
        b = shoulder(b);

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

        // 分离调色：暗部往青蓝推、高光往金橙推。这是"金色时刻"的骨架——
        // 整体加暖只会让整张图发黄，冷暖分开才有体积和空气感。
        if (p.splitHi > 0.f || p.splitLo > 0.f) {
            const float y0 = clampf(luma709(r, g, b), 0.f, 1.f);
            // 接近纯白的地方要把调色收回来：太阳本体、云的高光一旦被染成橙色，
            // 整张片子就假了。0.88 以上线性退到 0。
            const float white = clampf((y0 - 0.72f) / 0.20f, 0.f, 1.f);
            const float hiW = p.splitHi * clampf((y0 - 0.42f) * 2.1f, 0.f, 1.f) * (1.f - white);
            const float loW = p.splitLo * clampf(1.f - y0 * 2.3f, 0.f, 1.f);
            // 高光：R 抬、B 收、G 微抬 —— 金橙，不往黄绿跑
            r += hiW * 0.042f;
            g += hiW * 0.012f;
            b -= hiW * 0.030f;
            // 暗部：B 抬、R 收 —— 青蓝，和暖高光互相衬
            r -= loW * 0.022f;
            g += loW * 0.006f;
            b += loW * 0.034f;
            r = clampf(r, 0.f, 1.6f);
            g = clampf(g, 0.f, 1.6f);
            b = clampf(b, 0.f, 1.6f);
        }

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
        LookParams p{0.f, 0.f, 0.f, 0.f, 1.f, 0.f, 0.f, 1.f, 0.f, 0.f};
        switch (id) {
            case 1: // Portra 400 — warm, lifted, gentle
                p = {0.035f, 0.06f, 0.10f, -0.02f, 0.92f, -0.08f, 0.f, 1.02f, 0.f, 0.f};
                break;
            case 2: // Superia — cool shadows, punchy greens
                p = {0.012f, 0.03f, -0.10f, 0.05f, 1.12f, 0.12f, 0.f, 0.98f, 0.f, 0.f};
                break;
            case 3: // Acros — mono, deep
                p = {0.02f, 0.05f, 0.f, 0.f, 0.f, 0.18f, 1.f, 1.04f, 0.f, 0.f};
                break;
            case 4: // Teal & Orange — cinema
                p = {0.02f, 0.10f, 0.14f, -0.03f, 1.05f, 0.16f, 0.f, 1.f, 0.f, 0.f};
                break;
            case 5: // Fade — matte, low contrast
                p = {0.10f, 0.02f, 0.02f, 0.02f, 0.82f, -0.18f, 0.f, 1.06f, 0.f, 0.f};
                break;
            case 6: // Vivid — clean, saturated
                p = {0.f, 0.f, 0.f, 0.f, 1.16f, 0.13f, 0.f, 0.96f, 0.f, 0.f};
                break;
            case 7: // Night — shadow lift, blue protection
                p = {0.06f, 0.14f, -0.05f, 0.f, 0.90f, 0.02f, 0.f, 1.08f, 0.f, 0.f};
                break;
            case 8: // Portrait — 低反差、holds highlights, skin 不被推饱和
                p = {0.045f, 0.16f, 0.035f, 0.015f, 1.03f, -0.06f, 0.f, 0.99f, 0.f, 0.f};
                break;
            case 9: // Object — 静物/物体：饱和度与局部反差推高，色相不动
                p = {0.015f, 0.07f, 0.015f, 0.f, 1.14f, 0.10f, 0.f, 1.0f, 0.f, 0.f};
                break;
            case 10: // Mist — 雾光灰：抬暗部、降饱和、略偏冷，雾天有层次不发死
                p = {0.042f, 0.08f, -0.02f, 0.02f, 0.90f, -0.08f, 0.f, 1.05f, 0.f, 0.f};
                break;
            case 11: // Urban — 冷调都市：钢铁玻璃的颜色，压暖调
                p = {0.010f, 0.05f, -0.14f, 0.04f, 1.10f, 0.10f, 0.f, 0.98f, 0.f, 0.f};
                break;
            case 12: // Sunlit — 暖阳胶片：暖而得体，阴影不脏
                p = {0.030f, 0.08f, 0.16f, -0.01f, 1.02f, 0.06f, 0.f, 1.02f, 0.f, 0.f};
                break;
            case 13: // Sunrise — 日出：粉金天空，暗部留一点冷的空气感
                p = {0.030f, 0.10f, 0.10f, 0.02f, 1.08f, 0.02f, 0.f, 1.00f,
                     0.75f, 0.55f};
                break;
            case 15: // Rain — 雨天：湿面反光多、整体发灰，抬一点中间调、压蓝、护高光
                p = {0.020f, 0.06f, -0.06f, 0.02f, 0.96f, 0.02f, 0.f, 1.03f, 0.f, 0.f};
                break;
            case 14: // Sunset — 日落：橙红更浓，暗部压青做冷暖分离
                p = {0.015f, 0.08f, 0.20f, 0.06f, 1.16f, 0.10f, 0.f, 0.99f,
                     1.00f, 0.85f};
                break;
            default: // Neutral
                p = {0.f, 0.f, 0.f, 0.f, 1.f, 0.f, 0.f, 1.f, 0.f, 0.f};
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

    // ---------------------------------------------------- OC-CNA 色度自适应抑制
    // 线性域做，落在色调映射之前：色噪在曲线拉升前压掉，才不会被一起放大成色带。
    // 三点原创：
    //   1) 噪声强度从画面本身估（1/4 分辨率色度拉普拉斯的平均绝对值），不靠手调；
    //      U、V 分别估，因为两个通道的噪声特性本来就不同。
    //   2) 混合权重按局部亮度方差自适应：平坦区全量压，纹理区收着，避免把纹理磨平。
    //   3) 迭代到残差能量收敛，而不是写死迭代次数。
    static inline void lin2ycc(float r, float g, float b, float &y, float &cb, float &cr) {
        y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        cb = (b - y) / 1.8556f;
        cr = (r - y) / 1.5748f;
    }

    static inline void ycc2lin(float y, float cb, float cr, float &r, float &g, float &b) {
        r = y + 1.5748f * cr;
        b = y + 1.8556f * cb;
        g = (y - 0.2126f * r - 0.0722f * b) / 0.7152f;
    }

    // ------------------------------------------------------- 阴影提亮（base-detail）
    // 直接抬曲线会把高光一起推爆、还会在明暗交界留一圈光晕。这里只压"基底"：
    // base 用 1/4 分辨率大核盒式模糊拿（只含低频），每像素乘 base^(−p)，p 随强度。
    // 因为增益只依赖低频，边缘两侧的增益几乎一样，不会出现描边式光晕。
    // 大图上每个像素要走六遍盒式平均，单线程就是 13M 像素 × 12 次带宽往返，
    // 时间全花在等内存。切行/列带最省事：两条轴上的滑动和彼此独立，不用锁，
    // 也不会出现浮点累加顺序不一致（同一带内的加法次序和单线程完全相同）。
    static int oc_worker_count(int nElem) {
        // 小于 4MP 起线程不值：调度 + 唤醒比省下的还多。天玑 700 是 2+6，
        // 只用 4 个已经能把内存带宽喂满，再多只是互相抢缓存。
        if (nElem < 4000000) return 1;
        // OC_WORKERS 只给台架用（1 就是单线程基线），产品里不设这个变量
        if (const char *e = std::getenv("OC_WORKERS")) {
            const int v = std::atoi(e);
            if (v >= 1 && v <= 8) return v;
        }
        int hw = (int) std::thread::hardware_concurrency();
        if (hw < 2) return 1;
        return hw > 4 ? 4 : hw;
    }

    template <typename Fn>
    static void oc_parallel_lines(int n, int parts, Fn fn) {
        if (parts <= 1 || n < parts * 8) { fn(0, n); return; }
        const int chunk = (n + parts - 1) / parts;
        std::vector<std::thread> th;
        for (int p = 1; p < parts; ++p) {
            const int b = p * chunk;
            const int e = std::min(n, b + chunk);
            if (b >= e) break;
            th.emplace_back([&fn, b, e] { fn(b, e); });
        }
        fn(0, std::min(n, chunk));
        for (auto &t : th) t.join();
    }

    // 单通道盒式均值（可分离滑动和），引导滤波与透射率精化共用
    static void box_mean_1(const std::vector<float> &src, int w, int h, int r,
                           std::vector<float> &dst) {
        dst.assign(src.size(), 0.f);
        std::vector<float> tmp(src.size(), 0.f);
        const int parts = oc_worker_count(w * h);
        oc_parallel_lines(h, parts, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                const float *sr = src.data() + (size_t) y * w;
                float *tr = tmp.data() + (size_t) y * w;
                float acc = 0.f;
                int cnt = 0;
                for (int x = 0; x <= r && x < w; ++x) { acc += sr[x]; cnt++; }
                for (int x = 0; x < w; ++x) {
                    tr[x] = acc / (float) cnt;
                    const int add = x + r + 1, sub = x - r;
                    if (add < w) { acc += sr[add]; cnt++; }
                    if (sub >= 0) { acc -= sr[sub]; cnt--; }
                }
            }
        });
        // 纵向那一遍按列切：每条列在自己的带里是连续访问，切行带反而会跨步。
        oc_parallel_lines(w, parts, [&](int x0, int x1) {
            for (int x = x0; x < x1; ++x) {
                float acc = 0.f;
                int cnt = 0;
                for (int y = 0; y <= r && y < h; ++y) { acc += tmp[(size_t) y * w + x]; cnt++; }
                for (int y = 0; y < h; ++y) {
                    dst[(size_t) y * w + x] = acc / (float) cnt;
                    const int add = y + r + 1, sub = y - r;
                    if (add < h) { acc += tmp[(size_t) add * w + x]; cnt++; }
                    if (sub >= 0) { acc -= tmp[(size_t) sub * w + x]; cnt--; }
                }
            }
        });
    }

    static void build_base_luma(const uint16_t *linear, int w, int h, const OcTail &tp,
                                std::vector<float> &base, int &bw, int &bh) {
        bw = w / 4;
        bh = h / 4;
        if (bw < 8 || bh < 8) { bw = 0; bh = 0; return; }
        base.assign((size_t) bw * bh, 0.f);
        const float inv = 1.f / 65535.f;
        for (int y = 0; y < bh; ++y) {
            for (int x = 0; x < bw; ++x) {
                double sum = 0.0;
                for (int dy = 0; dy < 4; ++dy) {
                    const uint16_t *row = linear + (size_t) (y * 4 + dy) * w * 3;
                    for (int dx = 0; dx < 4; ++dx) {
                        const uint16_t *p = row + (size_t) (x * 4 + dx) * 3;
                        const float r = p[0] * inv * tp.gains[0];
                        const float g = p[1] * inv * tp.gains[1];
                        const float b = p[2] * inv * tp.gains[2];
                        sum += 0.2126 * r + 0.7152 * g + 0.0722 * b;
                    }
                }
                base[(size_t) y * bw + x] = (float) (sum / 16.0);
            }
        }
        // 局部色调映射的基底改用引导滤波（guided filter）：以未平滑的 1/4 亮度为引导，
        // 让基底在强边缘处跟着边缘走。原来的两遍 5×5 盒式会把亮天空的亮度渗进旁边的
        // 暗屋顶，抬暗部时屋顶边缘就浮出一圈灰边（halo）——这正是上一版被点出的问题。
        // r=6、eps=0.006：平坦区域照常抹平，边缘处 a→1、基底≈原亮度，不跨界。
        {
            std::vector<float> guide(base);
            std::vector<float> mI, mP, mII, mIP, mA, mB, vII(base.size()), vIP(base.size());
            box_mean_1(guide, bw, bh, 6, mI);
            box_mean_1(base, bw, bh, 6, mP);
            for (size_t i = 0; i < base.size(); ++i) {
                vII[i] = guide[i] * guide[i];
                vIP[i] = guide[i] * base[i];
            }
            box_mean_1(vII, bw, bh, 6, mII);
            box_mean_1(vIP, bw, bh, 6, mIP);
            std::vector<float> va(base.size(), 0.f), vb(base.size(), 0.f);
            const float eps = 0.006f;
            for (size_t i = 0; i < base.size(); ++i) {
                const float varI = mII[i] - mI[i] * mI[i];
                const float cov = mIP[i] - mI[i] * mP[i];
                va[i] = cov / (varI + eps);
                vb[i] = mP[i] - va[i] * mI[i];
            }
            box_mean_1(va, bw, bh, 6, mA);
            box_mean_1(vb, bw, bh, 6, mB);
            for (size_t i = 0; i < base.size(); ++i) {
                base[i] = clampf(mA[i] * guide[i] + mB[i], 0.f, 1.f);
            }
            // 再走一次极轻的 3 点平均，消掉引导滤波留下的块状边界
            std::vector<float> sm(base.size());
            for (int y = 0; y < bh; ++y) {
                for (int x = 0; x < bw; ++x) {
                    float sum = base[(size_t) y * bw + x];
                    int cnt = 1;
                    if (x > 0) { sum += base[(size_t) y * bw + x - 1]; cnt++; }
                    if (x + 1 < bw) { sum += base[(size_t) y * bw + x + 1]; cnt++; }
                    if (y > 0) { sum += base[(size_t) (y - 1) * bw + x]; cnt++; }
                    if (y + 1 < bh) { sum += base[(size_t) (y + 1) * bw + x]; cnt++; }
                    sm[(size_t) y * bw + x] = sum / (float) cnt;
                }
            }
            base.swap(sm);
        }
    }

    static inline float bilin_f(const std::vector<float> &im, int w, int h, float x, float y) {
        if (x < 0.f) x = 0.f; else if (x > w - 1.001f) x = w - 1.001f;
        if (y < 0.f) y = 0.f; else if (y > h - 1.001f) y = h - 1.001f;
        const int x0 = (int) x, y0 = (int) y;
        const float fx = x - x0, fy = y - y0;
        const float *p0 = im.data() + (size_t) y0 * w + x0;
        const float *p1 = p0 + w;
        const float v0 = p0[0] * (1.f - fx) + p0[1] * fx;
        const float v1 = p1[0] * (1.f - fx) + p1[1] * fx;
        return v0 * (1.f - fy) + v1 * fy;
    }

    // 8 位量化抖动：线性 16 位降到 sRGB 8 位，大面积渐变（天空、墙面、暗部）会起色带。
    // TPDF（两个均匀分布相加）比单次均匀抖动更干净，不会把噪声堆成花纹；
    // 幅度按 1 LSB 的三角分布，肉眼看不到颗粒，色带却断了。
    static inline uint32_t oc_hash(uint32_t x) {
        x ^= x >> 16;
        x *= 0x7feb352du;
        x ^= x >> 15;
        x *= 0x846ca68bu;
        x ^= x >> 16;
        return x;
    }

    static inline float dither1(int x, int y, uint32_t salt) {
        const uint32_t h = oc_hash((uint32_t) x * 73856093u ^ (uint32_t) y * 19349663u ^ salt);
        const uint32_t h2 = oc_hash(h ^ 0x9e3779b9u);
        const float u1 = (h & 0xffffu) * (1.f / 65535.f);
        const float u2 = (h2 & 0xffffu) * (1.f / 65535.f);
        return (u1 + u2 - 1.f) * 0.72f;   // ±0.62 LSB，三角分布
    }

    struct ChromaGuide {
        int w = 0, h = 0;
        std::vector<float> cb, cr, var, yl;
        float sigU = 0.f, sigV = 0.f;
        float kU = 0.f, kV = 0.f;   // 实际生效的混合上限（含 ISO 增益）
        // 逐格 σ：整张图一个 σ 会让暗部欠压、亮部过压
        int tw = 0, th = 0;
        std::vector<float> tileU, tileV;

        inline float sig_at(int qx, int qy, bool chV) const {
            if (tw <= 0) return chV ? sigV : sigU;
            int tx = qx / 8, ty = qy / 8;
            if (tx >= tw) tx = tw - 1;
            if (ty >= th) ty = th - 1;
            return chV ? tileV[(size_t) ty * tw + tx] : tileU[(size_t) ty * tw + tx];
        }
    };

    static void build_chroma_guide(const uint16_t *linear, int w, int h,
                                   const OcTail &tp, float strength, ChromaGuide &g) {
        const int qw = w / 4, qh = h / 4;
        if (qw < 8 || qh < 8) return;
        g.w = qw;
        g.h = qh;
        const size_t n = (size_t) qw * qh;
        g.cb.assign(n, 0.f);
        g.cr.assign(n, 0.f);
        g.var.assign(n, 0.f);
        g.yl.assign(n, 0.f);

        const float inv = 1.f / 65535.f;
        for (int y = 0; y < qh; ++y) {
            for (int x = 0; x < qw; ++x) {
                double sr = 0, sg = 0, sb = 0, sy2 = 0;
                for (int dy = 0; dy < 4; ++dy) {
                    const uint16_t *row = linear + (size_t) (y * 4 + dy) * w * 3;
                    for (int dx = 0; dx < 4; ++dx) {
                        const uint16_t *p = row + (size_t) (x * 4 + dx) * 3;
                        const float r = p[0] * inv * tp.gains[0];
                        const float gg = p[1] * inv * tp.gains[1];
                        const float b = p[2] * inv * tp.gains[2];
                        sr += r; sg += gg; sb += b;
                        const double yy = 0.2126 * r + 0.7152 * gg + 0.0722 * b;
                        sy2 += yy * yy;
                    }
                }
                const float r = (float) (sr / 16.0), gg = (float) (sg / 16.0), b = (float) (sb / 16.0);
                float yy, cb, cr;
                lin2ycc(r, gg, b, yy, cb, cr);
                const size_t i = (size_t) y * qw + x;
                g.cb[i] = cb;
                g.cr[i] = cr;
                g.yl[i] = yy;
                const double my = (0.2126 * r + 0.7152 * gg + 0.0722 * b);
                double v = sy2 / 16.0 - my * my;
                if (v < 0) v = 0;
                g.var[i] = (float) v;
            }
        }

        // 噪声估计：色度拉普拉斯的平均绝对值，边缘处也被计入，所以取中位数偏保守
        auto estimate = [&](const std::vector<float> &pl) {
            std::vector<float> lap;
            lap.reserve(n / 8 + 16);
            for (int y = 1; y < qh - 1; ++y) {
                for (int x = 1; x < qw - 1; x += 2) {
                    const size_t i = (size_t) y * qw + x;
                    const float L = 4.f * pl[i] - pl[i - 1] - pl[i + 1] - pl[i - qw] - pl[i + qw];
                    lap.push_back(std::fabs(L));
                }
            }
            if (lap.empty()) return 0.f;
            const size_t mid = lap.size() / 2;
            std::nth_element(lap.begin(), lap.begin() + mid, lap.end());
            // 拉普拉斯核的噪声增益约 sqrt(20)，中位数→标准差的换算 1.4826 已被 0.9 吸收
            return lap[mid] * 0.40f;
        };
        g.sigU = estimate(g.cb);
        g.sigV = estimate(g.cr);

        // ISO 先验：4×4 平均已经把高频噪点抹掉一层，实测值偏小；
        // 暗光下要兜一个下限，不然降噪强度会随着画面"看起来很干净"而失效。
        const float isoRef = tp.iso > 1.f ? tp.iso : 100.f;
        const float sigPrior = 0.0022f * std::sqrt(isoRef / 100.f);
        if (g.sigU < sigPrior) g.sigU = sigPrior;
        if (g.sigV < sigPrior) g.sigV = sigPrior;
        // Cr 的噪声普遍高于 Cb，同一传感器实测约 1.15–1.3 倍，这里做保守补偿
        if (g.sigV < g.sigU * 1.15f) g.sigV = g.sigU * 1.15f;

        // 逐格 σ：8×8 个 1/4 像素算一格（对应 32×32 源像素）。
        // 亮部散粒噪声小、暗部大，用一个全局 σ 会把亮部细节白磨、暗部又压不干净。
        // 每格仍受全局 σ 的 0.55–1.8 倍约束——格子太小很容易把纹理当成噪声。
        {
            const int TS = 8;
            g.tw = (qw + TS - 1) / TS;
            g.th = (qh + TS - 1) / TS;
            const size_t tn = (size_t) g.tw * g.th;
            g.tileU.assign(tn, g.sigU);
            g.tileV.assign(tn, g.sigV);
            std::vector<float> lap;
            for (int ty = 0; ty < g.th; ++ty) {
                for (int tx = 0; tx < g.tw; ++tx) {
                    const int x0 = tx * TS, y0 = ty * TS;
                    const int x1 = std::min(qw - 2, x0 + TS - 1);
                    const int y1 = std::min(qh - 2, y0 + TS - 1);
                    double sy = 0.0;
                    double svar = 0.0;
                    int cnt = 0;
                    lap.clear();
                    for (int y = std::max(1, y0); y <= y1; ++y) {
                        for (int x = std::max(1, x0); x <= x1; ++x) {
                            const size_t i = (size_t) y * qw + x;
                            lap.push_back(std::fabs(4.f * g.cb[i] - g.cb[i - 1] - g.cb[i + 1]
                                                    - g.cb[i - qw] - g.cb[i + qw]));
                            sy += g.yl[i];
                            svar += g.var[i];
                            cnt++;
                        }
                    }
                    if (cnt < 8) continue;
                    const size_t mid = lap.size() / 2;
                    std::nth_element(lap.begin(), lap.begin() + mid, lap.end());
                    const float meas = lap[mid] * 0.40f;
                    const float meanY = (float) (sy / cnt);
                    // 散粒噪声先验随信号回落：越暗越多噪（线性域 0.18 视作参考点）
                    const float dark = clampf(1.f - meanY / 0.18f, 0.f, 1.f);
                    const float prior = sigPrior * (1.f + 1.6f * dark);
                    float su = std::max(meas, prior);
                    float sv = su * 1.18f;

                    // 内容感知：同一张图里，雾、天空、墙面是"平坦低反差"，噪点全暴露；
                    // 招牌字、屋瓦缝、织物是"高反差结构"，一压就糊。
                    // 用这一格的局部方差和噪声方差比来判断属于哪一类，再缩放 σ：
                    // 平坦 → 多降（×1.45），有结构 → 少降（×0.62）。
                    const float meanVar = (float) (svar / cnt);
                    const float noiseVar = su * su * 4.f + 1e-9f;
                    const float ratio = meanVar / noiseVar;
                    const float flatK = clampf((6.0f - ratio) / 4.8f, 0.f, 1.f);
                    const float structGain = 0.62f + 0.83f * flatK;
                    su *= structGain;
                    sv *= structGain;

                    su = clampf(su, g.sigU * 0.45f, g.sigU * 2.0f);
                    sv = clampf(sv, g.sigV * 0.45f, g.sigV * 2.0f);
                    g.tileU[(size_t) ty * g.tw + tx] = su;
                    g.tileV[(size_t) ty * g.tw + tx] = sv;
                }
            }
        }

        // 核尺寸随噪声走：噪得厉害才敢开 5×5，干净的画面用 3×3 少动细节
        const float sigAvg = 0.5f * (g.sigU + g.sigV);
        const int radius = sigAvg > 0.010f ? 2 : 1;

        // 引导平滑：亮度越接近权重越大。容许差 σy 随局部方差收紧——
        // 平坦区放开来糊，纹理区只敢在很接近的亮度之间平均，彩色边缘因此不被抹灰。
        const float sigmaY0 = 0.055f;
        std::vector<float> tcb(n), tcr(n);
        const int maxIter = sigAvg > 0.010f ? 3 : 2;
        for (int it = 0; it < maxIter; ++it) {
            double resid = 0.0;
            for (int y = 0; y < qh; ++y) {
                const int y0 = std::max(0, y - radius), y1 = std::min(qh - 1, y + radius);
                for (int x = 0; x < qw; ++x) {
                    const int x0 = std::max(0, x - radius), x1 = std::min(qw - 1, x + radius);
                    const size_t ci = (size_t) y * qw + x;
                    const float syl = sigmaY0 / (1.f + 4.f * g.var[ci] / (g.var[ci] + 0.0008f));
                    const float inv2 = 1.f / (2.f * syl * syl);
                    float scb = 0.f, scr = 0.f, sw = 0.f;
                    for (int yy = y0; yy <= y1; ++yy) {
                        for (int xx = x0; xx <= x1; ++xx) {
                            const size_t ni = (size_t) yy * qw + xx;
                            const float dy = g.yl[ni] - g.yl[ci];
                            const float wv = expf(-dy * dy * inv2);
                            scb += g.cb[ni] * wv;
                            scr += g.cr[ni] * wv;
                            sw += wv;
                        }
                    }
                    if (sw < 1e-6f) { tcb[ci] = g.cb[ci]; tcr[ci] = g.cr[ci]; continue; }
                    const float ncb = scb / sw, ncr = scr / sw;
                    resid += std::fabs(ncb - g.cb[ci]) + std::fabs(ncr - g.cr[ci]);
                    tcb[ci] = ncb;
                    tcr[ci] = ncr;
                }
            }
            g.cb.swap(tcb);
            g.cr.swap(tcr);
            // 收敛判据：残差能量低于阈值就停，跑满次数只会把细节一点点磨掉
            if (resid / (double) n < 0.0012 * (double) strength) break;
        }
    }

    // ---------------------------------------- 1/2 分辨率精修（粗→细第二层）
    // 1/4 那一层负责"压多少"：σ 估计、局部方差、大范围平均都在那儿，代价是 4 像素一格，
    // 色块交界被摊平，大面积交界容易发灰。这里回到 1/2，把粗层当基线，
    // 只补回它丢掉的低频偏差 d = 实测 − 粗层：高频色斑仍然被抹掉，低频错位被修正。
    // 逐条带处理（96 行），峰值内存几 MB，12MP 也不会把 native 堆顶穿。
    static void refine_chroma_half(const uint16_t *linear, int w, int h, const OcTail &tp,
                                   const ChromaGuide &cg,
                                   std::vector<int16_t> &out, int &rw, int &rh) {
        rw = w / 2;
        rh = h / 2;
        if (cg.w < 8 || rw < 8 || rh < 8) { rw = 0; rh = 0; return; }
        const size_t total = (size_t) rw * rh;
        // 32MP 以上不精修：多占 16MB 换不到对应收益，低端机也不该为此冒 OOM 风险
        if (total > 8000000u) { rw = 0; rh = 0; return; }
        out.assign(total * 2, 0);

        // 亮度差的权重查表：内层 9 抽样，直接 expf 在 12MP 上要几百毫秒
        const float sigY = 0.030f;
        const float inv2 = 1.f / (2.f * sigY * sigY);
        float wtab[129];
        for (int k = -64; k <= 64; ++k) {
            const float t = k / 64.f;
            wtab[k + 64] = expf(-t * t * inv2);
        }

        const float inv = 1.f / 65535.f;
        const int band = 96;
        std::vector<float> dcb, dcr, yl, tcb, tcr;
        for (int y0 = 0; y0 < rh; y0 += band) {
            const int y1 = std::min(rh, y0 + band);
            const int ry0 = std::max(0, y0 - 1);
            const int ry1 = std::min(rh, y1 + 1);
            const int bn = ry1 - ry0;
            const size_t sz = (size_t) bn * rw;
            dcb.assign(sz, 0.f);
            dcr.assign(sz, 0.f);
            yl.assign(sz, 0.f);
            tcb.resize(sz);
            tcr.resize(sz);

            for (int yy = 0; yy < bn; ++yy) {
                const int hy = ry0 + yy;
                for (int x = 0; x < rw; ++x) {
                    double sr = 0, sg = 0, sb = 0;
                    for (int dy = 0; dy < 2; ++dy) {
                        const uint16_t *row = linear + (size_t) (hy * 2 + dy) * w * 3;
                        for (int dx = 0; dx < 2; ++dx) {
                            const uint16_t *p = row + (size_t) (x * 2 + dx) * 3;
                            sr += p[0] * inv * tp.gains[0];
                            sg += p[1] * inv * tp.gains[1];
                            sb += p[2] * inv * tp.gains[2];
                        }
                    }
                    float yv, cbv, crv;
                    lin2ycc((float) (sr / 4.0), (float) (sg / 4.0), (float) (sb / 4.0), yv, cbv, crv);
                    const float sx = x * 0.5f - 0.25f;
                    const float sy = hy * 0.5f - 0.25f;
                    const size_t i = (size_t) yy * rw + x;
                    dcb[i] = cbv - bilin_f(cg.cb, cg.w, cg.h, sx, sy);
                    dcr[i] = crv - bilin_f(cg.cr, cg.w, cg.h, sx, sy);
                    yl[i] = yv;
                }
            }

            for (int it = 0; it < 2; ++it) {
                for (int yy = 0; yy < bn; ++yy) {
                    const int a0 = std::max(0, yy - 1), a1 = std::min(bn - 1, yy + 1);
                    for (int x = 0; x < rw; ++x) {
                        const int b0 = std::max(0, x - 1), b1 = std::min(rw - 1, x + 1);
                        const size_t ci = (size_t) yy * rw + x;
                        float scb = 0.f, scr = 0.f, sw = 0.f;
                        for (int aj = a0; aj <= a1; ++aj) {
                            for (int bi = b0; bi <= b1; ++bi) {
                                const size_t ni = (size_t) aj * rw + bi;
                                int q = (int) ((yl[ni] - yl[ci]) * 64.f);
                                if (q < -64) q = -64; else if (q > 64) q = 64;
                                const float wv = wtab[q + 64];
                                scb += dcb[ni] * wv;
                                scr += dcr[ni] * wv;
                                sw += wv;
                            }
                        }
                        if (sw < 1e-6f) { tcb[ci] = dcb[ci]; tcr[ci] = dcr[ci]; continue; }
                        tcb[ci] = scb / sw;
                        tcr[ci] = scr / sw;
                    }
                }
                dcb.swap(tcb);
                dcr.swap(tcr);
            }

            for (int yy = y0; yy < y1; ++yy) {
                const int ly = yy - ry0;
                for (int x = 0; x < rw; ++x) {
                    const size_t si = (size_t) ly * rw + x;
                    const size_t di = (size_t) yy * rw + x;
                    const float sx = x * 0.5f - 0.25f;
                    const float sy = yy * 0.5f - 0.25f;
                    const float cbv = bilin_f(cg.cb, cg.w, cg.h, sx, sy) + dcb[si];
                    const float crv = bilin_f(cg.cr, cg.w, cg.h, sx, sy) + dcr[si];
                    // 量化到 1/8192：色度 |cb|,|cr| 本来就小于 0.5，精度远超 8 位输出需要
                    int qa = (int) lrintf(clampf(cbv, -2.f, 2.f) * 8192.f);
                    int qb = (int) lrintf(clampf(crv, -2.f, 2.f) * 8192.f);
                    out[di * 2 + 0] = (int16_t) qa;
                    out[di * 2 + 1] = (int16_t) qb;
                }
            }
        }
    }

    // 感知反差的粗估：把 luma 开方后分 64 桶，取 6% 与 94% 分位的跨度。
    // 雾天、阴天的这个值会明显偏低，用它来判断"该不该放开动态增益"。
    static float scene_contrast(const uint16_t *linear, int w, int h) {
        int hist[64] = {0};
        long n = 0;
        const int step = std::max(1, std::min(w, h) / 96);
        const float inv = 1.f / 65535.f;
        for (int y = 0; y < h; y += step) {
            const uint16_t *row = linear + (size_t) y * w * 3;
            for (int x = 0; x < w; x += step) {
                const uint16_t *p = row + (size_t) x * 3;
                const float v = 0.2126f * p[0] * inv + 0.7152f * p[1] * inv + 0.0722f * p[2] * inv;
                int b = (int) (sqrtf(clampf(v, 0.f, 1.f)) * 63.f);
                if (b < 0) b = 0; else if (b > 63) b = 63;
                hist[b]++;
                n++;
            }
        }
        if (n < 512) return 1.f;
        const long loT = (long) (n * 0.06), hiT = (long) (n * 0.94);
        long acc = 0;
        int lo = 0, hi = 63;
        for (int i = 0; i < 64; ++i) { acc += hist[i]; if (acc >= loT) { lo = i; break; } }
        acc = 0;
        for (int i = 0; i < 64; ++i) { acc += hist[i]; if (acc >= hiT) { hi = i; break; } }
        return (float) (hi - lo) / 63.f;
    }



    /**
     * 传感器噪声模型（泊松-高斯混合）：
     *   σ²(x) = a·x + b ，x 为线性归一化信号
     * a 是散粒噪声项（等效满阱电子数的倒数），b 是读出噪声的方差。
     * 满阱按 ISO100 的 8000e- 估，读出噪声按 2e- 估，于是
     *   a = ISO / (100 · 8000)，b = (2 · ISO / (100 · 8000))²
     * 这个模型比"整幅一个 σ"准得多：暗部 σ 小，亮部 σ 大，
     * 门限跟着走，暗部能多抹、亮部不多抹。
     */
    static inline float noise_sigma(float iso, float x) {
        const float ne = 8000.f * 100.f / fmaxf(iso, 50.f);   // 等效满阱电子数
        const float a = 1.f / ne;
        const float b = (2.f / ne) * (2.f / ne);
        const float v = a * fmaxf(x, 0.f) + b;
        return sqrtf(v);
    }

    // ---------------------------------------------------------- 夜间专项
    // 盒式模糊（分离式，边界钳位），只用于 1/16 的辉光场，代价可以忽略。
    static void oc_box_blur(std::vector<float> &a, int w, int h, int r) {
        if (r < 1 || w < 2 || h < 2) return;
        std::vector<float> t(a.size());
        const float norm = 1.f / (float) (2 * r + 1);
        for (int y = 0; y < h; ++y) {
            const float *row = &a[(size_t) y * w];
            float *out = &t[(size_t) y * w];
            float acc = 0.f;
            for (int x = -r; x <= r; ++x) acc += row[std::min(w - 1, std::max(0, x))];
            for (int x = 0; x < w; ++x) {
                out[x] = acc * norm;
                const int xa = std::min(w - 1, x + r + 1);
                const int xr = std::max(0, x - r);
                acc += row[xa] - row[xr];
            }
        }
        for (int x = 0; x < w; ++x) {
            float acc = 0.f;
            for (int y = -r; y <= r; ++y) acc += t[(size_t) std::min(h - 1, std::max(0, y)) * w + x];
            for (int y = 0; y < h; ++y) {
                a[(size_t) y * w + x] = acc * norm;
                const int ya = std::min(h - 1, y + r + 1);
                const int yr = std::max(0, y - r);
                acc += t[(size_t) ya * w + x] - t[(size_t) yr * w + x];
            }
        }
    }

    /**
     * 夜间"面纱"抑制。
     * 强光源（路灯、招牌、收费站的顶灯）会把整片空气照亮，画面里出现一大团
     * 低频的蓝白雾。它既不是噪点（降噪降不掉），也不是雾（去雾是抠细节，
     * 而且会把灯芯一起压掉）。做法是把亮部抽成 1/16 的辉光场、糊成"面纱形状"，
     * 再按与 ISO 相关的比例从原图上扣回去；扣的上限锁在局部亮度的 55%，
     * 灯芯和中亮区域不会被扣穿。
     */
    static void suppress_veil(uint16_t *lin, int w, int h, float iso) {
        float kMax = clampf((iso - 400.f) / 1600.f, 0.f, 1.f) * 0.72f;
        if (kMax < 0.02f) return;
        const int TW = 16;
        const int gw = (w + TW - 1) / TW, gh = (h + TW - 1) / TW;
        std::vector<float> acc((size_t) gw * gh, 0.f), cnt((size_t) gw * gh, 0.f);
        // 面纱不是灰的：蓝白 LED 摊出来的雾本身带色，只按亮度扣，剩下的偏色会全留在画面上。
        // 顺手记一份每个格的"辉光颜色"，扣的时候按颜色比例扣。
        std::vector<float> accR((size_t) gw * gh, 0.f), accG((size_t) gw * gh, 0.f),
                           accB((size_t) gw * gh, 0.f);
        const float inv = 1.f / 65535.f;
        double sumL = 0.0;
        long nL = 0;
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                const uint16_t *p = lin + ((size_t) y * w + x) * 3;
                const float L = (0.2126f * p[0] + 0.7152f * p[1] + 0.0722f * p[2]) * inv;
                sumL += L; nL++;
                float e = L - 0.10f;
                if (e <= 0.f) continue;
                const size_t ti = (size_t) (y / TW) * gw + (x / TW);
                acc[ti] += e;
                accR[ti] += p[0] * inv * e;
                accG[ti] += p[1] * inv * e;
                accB[ti] += p[2] * inv * e;
                cnt[ti] += 1.f;
            }
        }
        // 夜感门控：白天/高调场景里"亮部抽场"会把整幅画面当成面纱，扣下去就是平白变暗。
        // 全场线性均值高于 0.16 视为白天，0.16→0.04 之间线性放开。
        if (nL > 0) {
            const float meanL = (float) (sumL / (double) nL);
            kMax *= clampf((0.16f - meanL) / 0.12f, 0.f, 1.f);
            if (kMax < 0.02f) return;
        }
        const float invAcc = 1.f / 65535.f;
        (void) invAcc;
        // 辉光场：每个格取"该格里最亮的辉光贡献"，再用带衰减的最大值扩散做出光晕。
        // 之前用平均 + 盒式模糊，远处直接摊成 0，等于没做；最大值扩散才符合
        // 真实眩光"离光源越远越弱、但不会断"的形态。
        std::vector<float> field((size_t) gw * gh, 0.f);
        for (size_t i = 0; i < acc.size(); ++i) {
            if (cnt[i] > 0.f) {
                field[i] = acc[i] / cnt[i];
                accR[i] /= cnt[i];
                accG[i] /= cnt[i];
                accB[i] /= cnt[i];
            }
        }
        // 10 轮 3×3 最大值扩散，每格衰减 0.84：大约 20 格（=320px）外降到 3%
        for (int it = 0; it < 10; ++it) {
            std::vector<float> nf(field);
            for (int y = 0; y < gh; ++y) {
                for (int x = 0; x < gw; ++x) {
                    float mx = field[(size_t) y * gw + x];
                    for (int dy = -1; dy <= 1; ++dy) {
                        const int yy = y + dy;
                        if (yy < 0 || yy >= gh) continue;
                        for (int dx = -1; dx <= 1; ++dx) {
                            const int xx = x + dx;
                            if (xx < 0 || xx >= gw) continue;
                            const float v = field[(size_t) yy * gw + xx] * 0.84f;
                            if (v > mx) mx = v;
                        }
                    }
                    nf[(size_t) y * gw + x] = mx;
                }
            }
            field.swap(nf);
        }
        // 颜色：同样按最大值扩散取"最亮那处光源的颜色"
        auto spread_color = [&](std::vector<float> &c) {
            for (int it = 0; it < 10; ++it) {
                std::vector<float> nf(c);
                for (int y = 0; y < gh; ++y) {
                    for (int x = 0; x < gw; ++x) {
                        float mx = c[(size_t) y * gw + x];
                        for (int dy = -1; dy <= 1; ++dy) {
                            const int yy = y + dy;
                            if (yy < 0 || yy >= gh) continue;
                            for (int dx = -1; dx <= 1; ++dx) {
                                const int xx = x + dx;
                                if (xx < 0 || xx >= gw) continue;
                                const float v = c[(size_t) yy * gw + xx];
                                if (v > mx) mx = v;
                            }
                        }
                        nf[(size_t) y * gw + x] = mx;
                    }
                }
                c.swap(nf);
            }
        };
        spread_color(accR);
        spread_color(accG);
        spread_color(accB);
        for (size_t i = 0; i < acc.size(); ++i) {
            const float lr = 0.2126f * accR[i] + 0.7152f * accG[i] + 0.0722f * accB[i];
            if (lr < 1e-6f) { accR[i] = accG[i] = accB[i] = 1.f; continue; }
            accR[i] = clampf(accR[i] / lr, 0.40f, 1.70f);
            accG[i] = clampf(accG[i] / lr, 0.40f, 1.70f);
            accB[i] = clampf(accB[i] / lr, 0.40f, 1.70f);
        }
        acc.swap(field);

        for (int y = 0; y < h; ++y) {
            const float gy = (float) y / (float) TW - 0.5f;
            int y0 = (int) floorf(gy);
            const float fy = gy - y0;
            const int y1 = y0 + 1;
            const int ya = std::min(gh - 1, std::max(0, y0));
            const int yb = std::min(gh - 1, std::max(0, y1));
            uint16_t *row = lin + (size_t) y * w * 3;
            for (int x = 0; x < w; ++x) {
                const float gx = (float) x / (float) TW - 0.5f;
                int x0 = (int) floorf(gx);
                const float fx = gx - x0;
                const int x1 = x0 + 1;
                const int xa = std::min(gw - 1, std::max(0, x0));
                const int xb = std::min(gw - 1, std::max(0, x1));
                const float v00 = acc[(size_t) ya * gw + xa], v10 = acc[(size_t) ya * gw + xb];
                const float v01 = acc[(size_t) yb * gw + xa], v11 = acc[(size_t) yb * gw + xb];
                const float gv = (v00 * (1.f - fx) + v10 * fx) * (1.f - fy)
                               + (v01 * (1.f - fx) + v11 * fx) * fy;
                if (gv < 1e-5f) continue;
                auto samp = [&](const std::vector<float> &f) {
                    const float a0 = f[(size_t) ya * gw + xa], a1 = f[(size_t) ya * gw + xb];
                    const float b0 = f[(size_t) yb * gw + xa], b1 = f[(size_t) yb * gw + xb];
                    return (a0 * (1.f - fx) + a1 * fx) * (1.f - fy) + (b0 * (1.f - fx) + b1 * fx) * fy;
                };
                const float kr = samp(accR), kg = samp(accG), kb = samp(accB);
                uint16_t *p = row + (size_t) x * 3;
                const float R = p[0] * inv, G = p[1] * inv, B = p[2] * inv;
                const float L = 0.2126f * R + 0.7152f * G + 0.0722f * B;
                // 光源本体（局部亮度已经逼近 1）不再扣：那不是面纱，是灯本身。
                const float srcProt = clampf((0.86f - L) / 0.41f, 0.f, 1.f);
                float d = kMax * gv * srcProt;
                const float lim = L * 0.62f + 1e-4f;
                if (d > lim) d = lim;
                // 只扣不补：按辉光自身的颜色比例扣，偏色和亮度一起收
                p[0] = (uint16_t) clampf((R - d * kr) * 65535.f, 0.f, 65535.f);
                p[1] = (uint16_t) clampf((G - d * kg) * 65535.f, 0.f, 65535.f);
                p[2] = (uint16_t) clampf((B - d * kb) * 65535.f, 0.f, 65535.f);
            }
        }
    }

    /**
     * 夜间暗部亮度降噪：两个方向各一次的边缘感知平均（权重 1/(1+(Δ/τ)²)），
     * 只在"暗且平"的地方动手——线性亮度 0.10 以下、与邻域亮度差小才参与。
     * 色度有 ChromaGuide 管，这里专治天上一层一层的颗粒。
     */
    /**
     * 噪声先验：整幅噪声强度的下限。
     * 从 CaptureResult.SENSOR_SENSITIVITY 拿真实 ISO，σ_prior = 0.0022·√(ISO/100)。
     * ISO3200 → 0.0124，ISO400 → 0.0044，与实拍量级吻合。
     * 它只是保底，不是主控：实测值更高时以实测为准。
     */
    static inline float noise_prior(float iso) {
        return 0.0022f * sqrtf(fmaxf(iso, 100.f) / 100.f);
    }

    /**
     * 估计整幅噪声：在 4×4 平均后的亮度格上做一阶差分，取中位数。
     * 差分是两个样本相减，方差翻倍，故 σ = median|Δ| / (0.6745·√2)。
     * 注意：4×4 平均本身已经把噪声压掉约 4 倍，这个值是"偏小"的估计——
     * 所以要和 noise_prior 取 max，否则画面越暗、噪点越重，算法反而判定"这帧挺干净"。
     */
    static void night_sigma_stats(const uint16_t *lin, int w, int h, float *outMeas, float *outCap) {
        *outMeas = 0.f;
        *outCap = 0.f;
        const int bw = w / 4, bh = h / 4;
        if (bw < 8 || bh < 8) return;
        // 13MP 全采样要 81 万个格，抽样到 4 万以内就够统计了
        const int stepX = bw * bh > 40000 ? 2 : 1;
        const int stepY = stepX;
        std::vector<float> g((size_t) bw * bh, 0.f);
        for (int y = 0; y < bh; ++y) {
            for (int x = 0; x < bw; ++x) {
                float acc = 0.f;
                for (int dy = 0; dy < 4; ++dy) {
                    const uint16_t *r = lin + ((size_t) (y * 4 + dy) * w + x * 4) * 3;
                    for (int dx = 0; dx < 4; ++dx) {
                        acc += 0.2126f * r[dx * 3] + 0.7152f * r[dx * 3 + 1] + 0.0722f * r[dx * 3 + 2];
                    }
                }
                g[(size_t) y * bw + x] = acc * (1.f / 16.f) * (1.f / 65535.f);
            }
        }
        std::vector<float> du, dv;
        du.reserve((size_t) (bw * bh) / 8 + 16);
        dv.reserve((size_t) (bw * bh) / 8 + 16);
        float maxL = 0.f;
        for (int y = 1; y < bh - 1; y += stepY) {
            for (int x = 1; x < bw - 1; x += stepX) {
                const float c = g[(size_t) y * bw + x];
                if (c > maxL) maxL = c;
                du.push_back(fabsf(g[(size_t) y * bw + x + 1] - c));
                dv.push_back(fabsf(g[(size_t) (y + 1) * bw + x] - c));
            }
        }
        if (du.size() < 16) return;
        const size_t mu = du.size() / 2, mv = dv.size() / 2;
        std::nth_element(du.begin(), du.begin() + mu, du.end());
        std::nth_element(dv.begin(), dv.begin() + mv, dv.end());
        const float k = 1.f / (0.6745f * 1.41421356f);
        *outMeas = 0.5f * (du[mu] + dv[mv]) * k;
        *outCap = maxL;
    }


    /**
     * 夜间暗部亮度降噪：边缘感知平均，只在"暗且平"的地方动手。
     * 强度、核尺寸、迭代轮次全部跟着噪声走：
     *   σ = max(σ_meas, σ_prior)，σ>0.010（约 ISO2000 以上）用 5×5、最多 3 轮，
     *   否则 3×3、2 轮。噪点尺度大，小核盖不住；干净画面用大核只会白抹细节。
     */
    /**
     * 夜间亮度降噪的半分辨率实现（NS-OR-6）。
     *
     * 全分辨率做边缘感知平均，13MP 上是 1.7s，手机 4–5s。但降噪本身是"低频操作"：
     * 输出的梯度几乎全在 1/2 尺度以内，所以把亮度抽成 1/2 网格、在 1/2 上平滑，
     * 再把**修正量 Δ = L' − L** 双线性插回全分辨率，成本降到 1/4（抽头数不变，像素少 4 倍）。
     *
     * 只回填"暗部"，而夜间要处理的正是暗部；亮部由色度降噪和后续管线负责。
     * 关键点：插回的是差值而不是亮度。直接插亮度会得到一张 1/2 尺度的糊图，
     * 插差值则保留了全分辨率的原始纹理，只把低频的那部分修正铺上去。
     */
    static void night_luma_half(uint16_t *lin, int w, int h, float iso, float denoise,
                                float sig, float ratio) {
        const int hw = w / 2, hh = h / 2;
        if (hw < 8 || hh < 8) return;
        const float inv = 1.f / 65535.f;
        std::vector<float> L((size_t) hw * hh, 0.f), T((size_t) hw * hh, 0.f);
        for (int y = 0; y < hh; ++y) {
            const uint16_t *r0 = lin + (size_t) (y * 2) * w * 3;
            const uint16_t *r1 = lin + (size_t) (y * 2 + 1) * w * 3;
            for (int x = 0; x < hw; ++x) {
                float acc = 0.f;
                for (int dy = 0; dy < 2; ++dy) {
                    const uint16_t *row = dy ? r1 : r0;
                    for (int dx = 0; dx < 2; ++dx) {
                        const uint16_t *q = row + (size_t) (x * 2 + dx) * 3;
                        acc += 0.2126f * q[0] + 0.7152f * q[1] + 0.0722f * q[2];
                    }
                }
                L[(size_t) y * hw + x] = acc * 0.25f * inv;
            }
        }
        const float gain = clampf((iso - 400.f) / 2000.f, 0.f, 1.f) * (0.62f + 0.34f * denoise);
        const float tau = 0.045f;
        // 1/2 网格上的噪声是 2×2 平均后的，σ 减半；门限跟着缩，否则半分辨率下会把整幅当平区
        const float gateTh = (2.2f * sig * 0.5f + 0.0025f) * ratio;
        const int rad = sig > 0.010f ? 2 : 1;
        const int passes = sig > 0.010f ? 3 : 2;
        for (int pass = 0; pass < passes; ++pass) {
            for (int y = 0; y < hh; ++y) {                    // 横向
                for (int x = 0; x < hw; ++x) {
                    const float c = L[(size_t) y * hw + x];
                    const float dark = clampf((0.10f - c) / 0.10f, 0.f, 1.f);
                    if (dark <= 0.01f) { T[(size_t) y * hw + x] = c; continue; }
                    float ws = 0.f, sr = 0.f, mx = 0.f;
                    for (int d = -rad; d <= rad; ++d) {
                        int xx = x + d;
                        if (xx < 0) xx = 0;
                        if (xx >= hw) xx = hw - 1;
                        const float q = L[(size_t) y * hw + xx];
                        const float dl = fabsf(q - c);
                        if (dl > mx) mx = dl;
                        const float wg = 1.f / (1.f + (dl / tau) * (dl / tau));
                        ws += wg; sr += q * wg;
                    }
                    const float edgeGate = clampf((gateTh - mx) / (gateTh * 0.42f), 0.f, 1.f);
                    const float k = gain * dark * 0.72f * edgeGate;
                    T[(size_t) y * hw + x] = c + (sr / ws - c) * k;
                }
            }
            for (int y = 0; y < hh; ++y) {                    // 纵向
                for (int x = 0; x < hw; ++x) {
                    const float c = T[(size_t) y * hw + x];
                    const float dark = clampf((0.10f - c) / 0.10f, 0.f, 1.f);
                    if (dark <= 0.01f) { L[(size_t) y * hw + x] = c; continue; }
                    float ws = 0.f, sr = 0.f, mx = 0.f;
                    for (int d = -rad; d <= rad; ++d) {
                        int yy = y + d;
                        if (yy < 0) yy = 0;
                        if (yy >= hh) yy = hh - 1;
                        const float q = T[(size_t) yy * hw + x];
                        const float dl = fabsf(q - c);
                        if (dl > mx) mx = dl;
                        const float wg = 1.f / (1.f + (dl / tau) * (dl / tau));
                        ws += wg; sr += q * wg;
                    }
                    const float edgeGate = clampf((gateTh - mx) / (gateTh * 0.42f), 0.f, 1.f);
                    const float k = gain * dark * 0.72f * edgeGate;
                    L[(size_t) y * hw + x] = c + (sr / ws - c) * k;
                }
            }
        }
        // 第三级：1/2 网格上 ±2（＝原图 ±4）稀疏平均，只补极平的暗区
        for (int y = 0; y < hh; ++y) {
            for (int x = 0; x < hw; ++x) {
                const float c = L[(size_t) y * hw + x];
                const float dark = clampf((0.10f - c) / 0.10f, 0.f, 1.f);
                if (dark <= 0.01f) continue;
                float ws = 0.f, sr = 0.f, mx = 0.f;
                for (int d = -2; d <= 2; d += 2) {
                    int yy = y + d; if (yy < 0) yy = 0; if (yy >= hh) yy = hh - 1;
                    for (int e = -2; e <= 2; e += 2) {
                        int xx = x + e; if (xx < 0) xx = 0; if (xx >= hw) xx = hw - 1;
                        const float q = L[(size_t) yy * hw + xx];
                        const float dl = fabsf(q - c);
                        if (dl > mx) mx = dl;
                        const float wg = 1.f / (1.f + (dl / tau) * (dl / tau));
                        ws += wg; sr += q * wg;
                    }
                }
                const float flatTh = (1.15f * sig * 0.5f + 0.0016f) * ratio;
                const float flat = clampf((flatTh - mx) / (flatTh * 0.55f), 0.f, 1.f);
                if (flat > 0.02f) L[(size_t) y * hw + x] = c + (sr / ws - c) * (0.64f * flat);
            }
        }
        // 差值双线性插回：只在暗部动手，修正量本身是平滑的
        for (int y = 0; y < h; ++y) {
            const float fy = (float) y * 0.5f - 0.25f;
            int y0 = (int) floorf(fy); float ty = fy - (float) y0;
            if (y0 < 0) { y0 = 0; ty = 0.f; }
            int y1 = y0 + 1 >= hh ? hh - 1 : y0 + 1;
            for (int x = 0; x < w; ++x) {
                uint16_t *p = lin + ((size_t) y * w + x) * 3;
                const float Lc = (0.2126f * p[0] + 0.7152f * p[1] + 0.0722f * p[2]) * inv;
                const float dark = clampf((0.10f - Lc) / 0.10f, 0.f, 1.f);
                if (dark <= 0.01f) continue;
                const float fx = (float) x * 0.5f - 0.25f;
                int x0 = (int) floorf(fx); float tx = fx - (float) x0;
                if (x0 < 0) { x0 = 0; tx = 0.f; }
                int x1 = x0 + 1 >= hw ? hw - 1 : x0 + 1;
                const float a = L[(size_t) y0 * hw + x0], b = L[(size_t) y0 * hw + x1];
                const float c2 = L[(size_t) y1 * hw + x0], d2 = L[(size_t) y1 * hw + x1];
                const float s = (a * (1 - tx) + b * tx) * (1 - ty) + (c2 * (1 - tx) + d2 * tx) * ty;
                // 半分辨率上的修正量按 4 个原像素的平均折算回单像素
                const float dl = (s - Lc) * dark;
                const float add = dl * 65535.f;
                for (int c = 0; c < 3; ++c) {
                    float v = (float) p[c] + add;
                    p[c] = (uint16_t) clampf(v, 0.f, 65535.f);
                }
            }
        }
    }

    /**
     * 半分辨率降噪的补丁：全分辨率上再走一遍极轻的"颗粒梳理"。
     *
     * 半分辨率只能去掉 1/2 尺度以下的噪声，细颗粒会留下来（合成夜景 σ 4.69 对 3.01）。
     * 这里用一次 3 点可分离平均，只在"暗且平"的像素上开，权重 0.45：
     * 它补的正是半分辨率漏掉的那部分高频，成本约 0.35s，比全分辨率三轮便宜一个数量级。
     */
    static void night_grain_polish(uint16_t *lin, int w, int h, float sig, float ratio) {
        const float inv = 1.f / 65535.f;
        const float gate = (1.15f * sig * 0.5f + 0.0025f) * ratio;   // 半分辨率尺度的平区门限
        std::vector<float> L((size_t) w * h, 0.f);
        for (size_t i = 0, n = (size_t) w * h; i < n; ++i) {
            const uint16_t *q = lin + i * 3;
            L[i] = (0.2126f * q[0] + 0.7152f * q[1] + 0.0722f * q[2]) * inv;
        }
        std::vector<float> T(L.size());
        for (int y = 0; y < h; ++y) {                        // 横向
            for (int x = 0; x < w; ++x) {
                const size_t i = (size_t) y * w + x;
                const float c = L[i];
                const float dark = clampf((0.10f - c) / 0.10f, 0.f, 1.f);
                if (dark <= 0.01f) { T[i] = c; continue; }
                const float l = L[i - (x > 0 ? 1 : 0)];
                const float r = L[i + (x + 1 < w ? 1 : 0)];
                const float mx = fmaxf(fabsf(l - c), fabsf(r - c));
                const float flat = clampf((gate - mx) / gate, 0.f, 1.f);
                T[i] = c + ((l + r + c) * (1.f / 3.f) - c) * (0.45f * flat * dark);
            }
        }
        for (int y = 0; y < h; ++y) {                        // 纵向
            for (int x = 0; x < w; ++x) {
                const size_t i = (size_t) y * w + x;
                const float c = T[i];
                const float dark = clampf((0.10f - c) / 0.10f, 0.f, 1.f);
                float o = c;
                if (dark > 0.01f) {
                    const float u = T[i - (y > 0 ? (size_t) w : 0)];
                    const float d = T[i + (y + 1 < h ? (size_t) w : 0)];
                    const float mx = fmaxf(fabsf(u - c), fabsf(d - c));
                    const float flat = clampf((gate - mx) / gate, 0.f, 1.f);
                    o = c + ((u + d + c) * (1.f / 3.f) - c) * (0.45f * flat * dark);
                }
                uint16_t *p = lin + i * 3;
                const float add = (o - c) * 65535.f;
                for (int k = 0; k < 3; ++k)
                    p[k] = (uint16_t) clampf((float) p[k] + add, 0.f, 65535.f);
            }
        }
    }

    static void night_luma_smooth(uint16_t *lin, int w, int h, float iso, float denoise) {
        const float gain = clampf((iso - 400.f) / 2000.f, 0.f, 1.f) * (0.62f + 0.34f * denoise);
        if (gain < 0.03f) return;
        float sigMeas = 0.f, cap = 0.f;
        night_sigma_stats(lin, w, h, &sigMeas, &cap);
        const float prior = noise_prior(iso);
        const float sig = fmaxf(sigMeas, prior);
        // 门限随之放宽，但封顶 1.45 倍：再宽就等于放行细节被抹
        const float ratio = clampf(sig / fmaxf(prior, 1e-5f), 1.f, 1.45f);
        const long long px = (long long) w * (long long) h;
        const int radBase = sig > 0.010f ? 2 : 1;
        // 5×5 是 25 抽头、每轮横竖各一遍。13MP 上整段夜间降噪约 1.7s（桌面），
        // 大图降到 3×3：总抽头 50 → 12，实测 7.33s → 6.98s。省得不多，但这一档在
        // 手机上是 0.4–0.6s，而且是唯一一处"降一圈几乎看不出"的省法。
#ifdef OC_FORCE_HALF
        const bool useHalf = true;
#else
        // ISO<2000 且大图走半分辨率：这一档目标本来就是"轻磨"，半分辨率反而更干净
        // （ISO1600 合成实测 σ 5.84 → 4.75），还省 1/3 时间。
        // 更暗的画面必须全分辨率：细颗粒在半分辨率下根本看不见，抹不掉。
        const bool useHalf = px > 2000000LL && iso < 2000.f;
#endif
        if (useHalf) {
            night_luma_half(lin, w, h, iso, denoise, sig, ratio);
            night_grain_polish(lin, w, h, sig, ratio);
            return;
        }
        const int rad = px > 8000000LL ? 1 : radBase;
        int passes = sig > 0.010f ? 3 : 2;
        if (px > 4000000LL && passes > 2) passes = 2;
        const float inv = 1.f / 65535.f;
        const size_t n = (size_t) w * h * 3;
        // 只留一份整幅浮点（a）。横向那一遍的中间结果 t 不需要整幅常驻：
        // 纵向每一行只读上下 rad 行，所以把它做成按块滚动的环形行缓冲。
        // 13MP 上这一项把常驻内存从 314MB 压到 157MB + 3MB。
        std::vector<float> a(n);
        for (size_t i = 0; i < n; ++i) a[i] = lin[i] * inv;
        const float tau = 0.045f;
        auto lum = [](const float *p) { return 0.2126f * p[0] + 0.7152f * p[1] + 0.0722f * p[2]; };

        const int parts = oc_worker_count(w * h);
        // 块 = 64 行；环里保留 BLK + 2rad + 1 行，保证"写入新行时被覆盖的那一行"早已用完。
        const int BLK = 64;
        const int ringRows = BLK + 2 * rad + 1;
        std::vector<float> tring((size_t) ringRows * w * 3);
        auto tslot = [&](int yy) { return tring.data() + (size_t) (yy % ringRows) * w * 3; };
        auto arow = [&](int yy) { return a.data() + (size_t) yy * w * 3; };

        for (int pass = 0; pass < passes; ++pass) {
            for (int b = 0; b < h; b += BLK) {
                const int y0 = b;
                const int y1 = std::min(h, b + BLK);
                const int ta = std::max(0, y0 - rad);
                const int tb = std::min(h - 1, y1 - 1 + rad);
                // 块内横向行：只读 a，各写各的环槽，可以并行
                oc_parallel_lines(tb - ta + 1, parts, [&](int i0, int i1) {
                    for (int i = i0; i < i1; ++i) {
                        const int y = ta + i;
                        const float *ar = arow(y);
                        float *o = tslot(y);
                        for (int x = 0; x < w; ++x) {
                            const float *c = ar + (size_t) x * 3;
                            const float Lc = lum(c);
                            const float dark = clampf((0.10f - Lc) / 0.10f, 0.f, 1.f);
                            if (dark <= 0.01f) { o[x * 3] = c[0]; o[x * 3 + 1] = c[1]; o[x * 3 + 2] = c[2]; continue; }
                            float ws = 0.f, sr = 0.f, sg = 0.f, sb = 0.f, mx = 0.f;
                            for (int d = -rad; d <= rad; ++d) {
                                int xx = x + d;
                                if (xx < 0) xx = 0;
                                if (xx >= w) xx = w - 1;
                                const float *q = ar + (size_t) xx * 3;
                                const float dl = fabsf(lum(q) - Lc);
                                if (dl > mx) mx = dl;
                                const float wg = 1.f / (1.f + (dl / tau) * (dl / tau));
                                ws += wg; sr += q[0] * wg; sg += q[1] * wg; sb += q[2] * wg;
                            }
                            const float gateTh = (2.2f * noise_sigma(iso, Lc) + 0.004f) * ratio;
                            const float edgeGate = clampf((gateTh - mx) / (gateTh * 0.42f), 0.f, 1.f);
                            const float k = gain * dark * 0.72f * edgeGate;
                            o[x * 3] = c[0] + (sr / ws - c[0]) * k;
                            o[x * 3 + 1] = c[1] + (sg / ws - c[1]) * k;
                            o[x * 3 + 2] = c[2] + (sb / ws - c[2]) * k;
                        }
                    }
                });
                // 块内纵向行：读环里已算好的 t，写回 a 的同一行（原位，先读后写同一行）
                oc_parallel_lines(y1 - y0, parts, [&](int i0, int i1) {
                    for (int i = i0; i < i1; ++i) {
                        const int y = y0 + i;
                        float *dst = arow(y);
                        for (int x = 0; x < w; ++x) {
                            const float *c = tslot(y) + (size_t) x * 3;
                            const float Lc = lum(c);
                            const float dark = clampf((0.10f - Lc) / 0.10f, 0.f, 1.f);
                            if (dark <= 0.01f) { dst[x * 3] = c[0]; dst[x * 3 + 1] = c[1]; dst[x * 3 + 2] = c[2]; continue; }
                            float ws = 0.f, sr = 0.f, sg = 0.f, sb = 0.f, mx = 0.f;
                            for (int d = -rad; d <= rad; ++d) {
                                int yy = y + d;
                                if (yy < 0) yy = 0;
                                if (yy >= h) yy = h - 1;
                                const float *q = tslot(yy) + (size_t) x * 3;
                                const float dl = fabsf(lum(q) - Lc);
                                if (dl > mx) mx = dl;
                                const float wg = 1.f / (1.f + (dl / tau) * (dl / tau));
                                ws += wg; sr += q[0] * wg; sg += q[1] * wg; sb += q[2] * wg;
                            }
                            const float gateTh = (2.2f * noise_sigma(iso, Lc) + 0.004f) * ratio;
                            const float edgeGate = clampf((gateTh - mx) / (gateTh * 0.42f), 0.f, 1.f);
                            const float k = gain * dark * 0.72f * edgeGate;
                            dst[x * 3] = c[0] + (sr / ws - c[0]) * k;
                            dst[x * 3 + 1] = c[1] + (sg / ws - c[1]) * k;
                            dst[x * 3 + 2] = c[2] + (sb / ws - c[2]) * k;
                        }
                    }
                });
            }
        }
        // 第三级：极平的暗区再做一次 ±4 像素稀疏平均（9 点），只补天空、幕布、大墙面。
        oc_parallel_lines(h, parts, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            for (int x = 0; x < w; ++x) {
                const float *c = &a[((size_t) y * w + x) * 3];
                const float Lc = lum(c);
                const float dark = clampf((0.10f - Lc) / 0.10f, 0.f, 1.f);
                if (dark <= 0.01f) {
                    lin[((size_t) y * w + x) * 3 + 0] = (uint16_t) clampf(c[0] * 65535.f, 0.f, 65535.f);
                    lin[((size_t) y * w + x) * 3 + 1] = (uint16_t) clampf(c[1] * 65535.f, 0.f, 65535.f);
                    lin[((size_t) y * w + x) * 3 + 2] = (uint16_t) clampf(c[2] * 65535.f, 0.f, 65535.f);
                    continue;
                }
                float mxv = 0.f, sr2 = 0.f, sg2 = 0.f, sb2 = 0.f, ws2 = 0.f;
                for (int d = -4; d <= 4; d += 4) {
                    int yy = y + d; if (yy < 0) yy = 0; if (yy >= h) yy = h - 1;
                    for (int e = -4; e <= 4; e += 4) {
                        int xx = x + e; if (xx < 0) xx = 0; if (xx >= w) xx = w - 1;
                        const float *q = &a[((size_t) yy * w + xx) * 3];
                        const float dl = fabsf(lum(q) - Lc);
                        if (dl > mxv) mxv = dl;
                        const float wg = 1.f / (1.f + (dl / tau) * (dl / tau));
                        ws2 += wg; sr2 += q[0] * wg; sg2 += q[1] * wg; sb2 += q[2] * wg;
                    }
                }
                float o0 = c[0], o1 = c[1], o2 = c[2];
                const float flatTh = (1.15f * noise_sigma(iso, Lc) + 0.0025f) * ratio;
                const float flat = clampf((flatTh - mxv) / (flatTh * 0.55f), 0.f, 1.f);
                if (flat > 0.02f) {
                    const float kk = 0.64f * flat;
                    o0 = c[0] + (sr2 / ws2 - c[0]) * kk;
                    o1 = c[1] + (sg2 / ws2 - c[1]) * kk;
                    o2 = c[2] + (sb2 / ws2 - c[2]) * kk;
                }
                lin[((size_t) y * w + x) * 3 + 0] = (uint16_t) clampf(o0 * 65535.f, 0.f, 65535.f);
                lin[((size_t) y * w + x) * 3 + 1] = (uint16_t) clampf(o1 * 65535.f, 0.f, 65535.f);
                lin[((size_t) y * w + x) * 3 + 2] = (uint16_t) clampf(o2 * 65535.f, 0.f, 65535.f);
            }
        }
        });
    }

    static void run_tail(uint16_t *linear, int w, int h, const OcTail &tp,
                         uint8_t *rgba) {
#ifdef OC_TIME_STAGES
        auto now = []{ return (double) std::chrono::duration_cast<std::chrono::microseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count() / 1000.0; };
        double t0 = now(), tPrev = t0;
#define STAGE(name) do { double t = now(); fprintf(stderr, "%-22s %.0f ms\n", name, t - tPrev); tPrev = t; } while (0)
#else
#define STAGE(name) do {} while (0)
#endif
        // 夜间两步放在最前面：先把面纱扣掉、再把暗部颗粒理顺，
        // 后面的去马赛克/降噪/锐化看到的都是干净一点的底片。
#ifndef OC_NO_NIGHT
        if (tp.iso > 400.f) {
#ifndef OC_NO_VEIL
            suppress_veil(linear, w, h, tp.iso);
#endif
            night_luma_smooth(linear, w, h, tp.iso, tp.denoise);
        }
#endif
        const float inv = 1.f / 65535.f;
        const float ex = tp.exposure;
        const float *m = tp.ccm;

        ChromaGuide cg;
        std::vector<int16_t> refine;
        int rw = 0, rh = 0;
        if (tp.denoise > 0.001f) {
            build_chroma_guide(linear, w, h, tp, tp.denoise, cg);
            // 精修层只在强度起来时才做：低档位本来就没抹多少，省这 100 多毫秒
            if (tp.denoise > 0.30f) refine_chroma_half(linear, w, h, tp, cg, refine, rw, rh);
        }

        // ------------------------------------------------------ 中灰锚定
        // 真机上曝光建议经常偏保守，整片压得很暗；这时再抬阴影，抬起来的只是噪点。
        // 这里在进入完整管线前做一次极轻的全局中灰对齐：把画面均值往 0.42 靠，
        // 指数只有 0.30，属于"微调曝光"而不是"重曝"，并设了 0.80–1.85 的硬限位，
        // 白天高光密集的场景不会被这张网拽到过曝。
        float exK = 1.f;
        {
            double acc = 0.0;
            long cnt = 0;
            for (int y = 0; y < h; y += 8) {
                const uint16_t *row = linear + (size_t) y * w * 3;
                for (int x = 0; x < w; x += 8) {
                    const uint16_t *p = row + (size_t) x * 3;
                    const float r = p[0] * inv * tp.gains[0];
                    const float g = p[1] * inv * tp.gains[1];
                    const float b = p[2] * inv * tp.gains[2];
                    acc += (double) (0.2126f * (m[0] * r + m[1] * g + m[2] * b)
                                   + 0.7152f * (m[3] * r + m[4] * g + m[5] * b)
                                   + 0.0722f * (m[6] * r + m[7] * g + m[8] * b));
                    cnt++;
                }
            }
            if (cnt > 0) {
                const float meanL = (float) (acc / (double) cnt);
                // 抬曝光这件事必须看高光：夜里满地的路灯、招牌已经在顶部了，
                // 再把整体往上推 1.85 倍，天幕会被顶成中灰——颗粒跟着放大七八倍，
                // 画面就成了"一片发亮的脏灰"。所以先量 97 分位：顶部已经有光，
                // 就只允许很小的修正；顶部确实是空的（阴天、严重欠曝）才放开。
                int hist[64] = {0};
                for (int y = 0; y < h; y += 8) {
                    const uint16_t *row = linear + (size_t) y * w * 3;
                    for (int x = 0; x < w; x += 8) {
                        const uint16_t *p = row + (size_t) x * 3;
                        const float r = p[0] * inv * tp.gains[0];
                        const float g = p[1] * inv * tp.gains[1];
                        const float b = p[2] * inv * tp.gains[2];
                        float yv = 0.2126f * (m[0] * r + m[1] * g + m[2] * b)
                                 + 0.7152f * (m[3] * r + m[4] * g + m[5] * b)
                                 + 0.0722f * (m[6] * r + m[7] * g + m[8] * b);
                        yv = clampf(yv * ex, 0.f, 1.f);
                        hist[(int) (yv * 63.f)]++;
                    }
                }
                // 用"高光占了多少面积"而不是 97 分位：夜里的路灯、招牌只占千分之几，
                // 分位数在它们上面根本落不下来（实测 97 分位只有 0.055，一片黑），
                // 而决定"能不能再抬"的正是这几千分之一的像素有没有贴到顶。
                long long total = 0;
                for (int i = 0; i < 64; ++i) total += hist[i];
                long long hi = 0;
                for (int i = 51; i < 64; ++i) hi += hist[i];   // yv > 0.80
                const float hiFrac = total > 0 ? (float) hi / (float) total : 0.f;
#ifdef OC_DEBUG_NOISE
                fprintf(stderr, "[hist] total=%lld hi=%lld b58=%d b0=%d ex=%.2f\n",
                        total, hi, hist[58], hist[0], ex);
#endif
                if (meanL > 0.002f && meanL < 0.98f) {
                    const float capLift = (hiFrac > 0.0020f) ? 1.45f
                                        : (hiFrac > 0.0005f ? 1.65f : 1.85f);
                    exK = clampf(powf(0.42f / meanL, 0.30f), 0.80f, capLift);
#ifdef OC_DEBUG_NOISE
                    fprintf(stderr, "[anchor] meanL=%.4f hiFrac=%.4f exK=%.3f\n", meanL, hiFrac, exK);
#endif
                }
            }
        }
        const float exA = ex * exK;
        STAGE("veil+nr+anchor");

        std::vector<float> base;
        int bw = 0, bh = 0;
        // 这张表只有 shadowEff 真正生效时才会被填。但"自动暗部恢复"同样会构建 base，
        // 于是下面的阴影提亮分支只凭 bw>0 就会进 —— 拿着没初始化的表去乘，
        // 整幅画面被乘成 0，成片就是黑底加一圈锐化出来的描边。默认置 1 兜底。
        float gainLut[256];
        for (int i = 0; i < 256; ++i) gainLut[i] = 1.f;
        // 动态范围做场景自适应：低反差（雾、阴天、灰白天空）里抬阴影，
        // 抬起来的全是噪点和灰雾，观感只会更脏。反差低于阈值就按比例收增益。
        float shadowEff = tp.shadow;
        if (tp.shadow > 0.01f) {
            const float con = scene_contrast(linear, w, h);
            if (con < 0.34f) {
                const float k = clampf(con / 0.34f, 0.f, 1.f);
                shadowEff = tp.shadow * (0.30f + 0.70f * k);
            }
            if (shadowEff < 0.01f) shadowEff = 0.f;
        }

        // 暗部恢复不再依赖"动态"档位：默认就带一层很轻的局部提亮。
        // 高 ISO 往下收，否则提起来的是噪点不是纹理。
        float autoLift = 0.f;
        if (shadowEff <= 0.01f) {
            autoLift = 0.18f
                     * clampf(1.f - tp.iso / 2000.f, 0.f, 1.f)
                     * (0.55f + 0.45f * clampf(tp.denoise, 0.f, 1.f));
            if (autoLift > 0.01f) build_base_luma(linear, w, h, tp, base, bw, bh);
        }

        if (shadowEff > 0.01f) {
            build_base_luma(linear, w, h, tp, base, bw, bh);
            // p 越大阴影抬得越狠；用 256 级查表替代逐像素 pow
            const float p = -0.34f * shadowEff;
            for (int i = 0; i < 256; ++i) {
                const float b = (i + 0.5f) / 256.f;
                float g = powf(b, p);
                if (g > 5.f) g = 5.f;
                gainLut[i] = g;
            }
        }

        // ---------------------------------------------------------- 雾天去雾
        // 雾的本质是"一层常数光叠加"：I = J·t + A·(1−t)。t 是透射率，雾越厚越小。
        // 用暗通道估 t：有雾的块里总有一个通道接近 A，清透的块里至少一个通道很低。
        // 全程在 1/8 分辨率做，再双线性拉回，代价可以忽略。
        std::vector<float> veil;
        int vw = 0, vh = 0;
        float hazeA = 0.90f;
        if (tp.haze > 0.01f) {
            vw = w / 8;
            vh = h / 8;
            if (vw >= 8 && vh >= 8) {
                std::vector<float> dark((size_t) vw * vh, 1.f);
                std::vector<float> guide((size_t) vw * vh, 0.f);
                for (int y = 0; y < vh; ++y) {
                    for (int x = 0; x < vw; ++x) {
                        float mn = 1.f;
                        for (int dy = 0; dy < 8; dy += 4) {
                            const uint16_t *row = linear + (size_t) (y * 8 + dy) * w * 3;
                            for (int dx = 0; dx < 8; dx += 4) {
                                const uint16_t *p = row + (size_t) (x * 8 + dx) * 3;
                                const float r = p[0] * inv * tp.gains[0];
                                const float g = p[1] * inv * tp.gains[1];
                                const float b = p[2] * inv * tp.gains[2];
                                // 暗通道必须在"施加增益与 CCM 之后"的同一个域里算。
                                // 早先这里只乘增益、后面却在 CCM 之后的像素上做减法，
                                // 两个域差一截，估算出的 A 对不上，去雾直接把画面压成黑底。
                                const float tr = m[0] * r + m[1] * g + m[2] * b;
                                const float tg = m[3] * r + m[4] * g + m[5] * b;
                                const float tb = m[6] * r + m[7] * g + m[8] * b;
                                float mnv = tr < tg ? tr : tg;
                                if (tb < mnv) mnv = tb;
                                if (mnv < mn) mn = mnv;
                            }
                        }
                        dark[(size_t) y * vw + x] = mn;
                        // 引导图另存一张 1/8 灰度（同一色彩域），给透射率精化用
                        {
                            const uint16_t *p = linear + (size_t) (y * 8) * w * 3 + (size_t) (x * 8) * 3;
                            const float r = p[0] * inv * tp.gains[0];
                            const float g = p[1] * inv * tp.gains[1];
                            const float b = p[2] * inv * tp.gains[2];
                            const float tr = m[0] * r + m[1] * g + m[2] * b;
                            const float tg = m[3] * r + m[4] * g + m[5] * b;
                            const float tb = m[6] * r + m[7] * g + m[8] * b;
                            guide[(size_t) y * vw + x] = 0.2126f * tr + 0.7152f * tg + 0.0722f * tb;
                        }
                    }
                }
                // 大气光：暗通道里最亮的那一小撮的均值。直接用全图最亮像素会被灯光带偏。
                std::vector<float> cp(dark);
                const size_t nv = cp.size();
                const size_t k = std::max<size_t>(1, nv / 500);
                std::nth_element(cp.begin(), cp.begin() + (long) (nv - k), cp.end());
                float aSum = 0.f;
                for (size_t i = nv - k; i < nv; ++i) aSum += cp[i];
                // A 就是"雾最亮那一层"的实测值，不该被人为抬到 0.45：
                // 场景本身偏暗时，抬上去的 A 会把所有像素都减成负数。
                hazeA = clampf(aSum / (float) k, 0.08f, 0.95f);

                veil.assign((size_t) vw * vh, 1.f);
                // 雾浓度分层：暗通道均值相对大气光越高，说明整幅都糊在同一层雾里。
                // 浓雾多给一点力度，薄雾少给一点，同一个"轻/重"在两天的天气里都讲得通。
                float meanDark = 0.f;
                for (size_t i = 0; i < nv; ++i) meanDark += dark[i];
                meanDark = (nv > 0) ? (meanDark / (float) nv) / std::max(hazeA, 1e-3f) : 0.35f;
                const float density = clampf((meanDark - 0.22f) / 0.55f, 0.f, 1.f);
                const float omega = 0.42f + 0.20f * density;   // 0.42（薄雾）→ 0.62（浓雾）
                // 旧值 0.58→0.90 会把阴天真实的空气感一起刮掉：远景被抬饱和成霓虹、近景压成黑，
                // 阴天出片忽白忽浓就是这么来的。真实的雾是光学现象，不该全清。
                for (size_t i = 0; i < nv; ++i) {
                    float t = 1.f - omega * tp.haze * (dark[i] / hazeA);
                    veil[i] = clampf(t, 0.42f, 1.f);
                }
                // 3×3 取小再取均值：先把透射率压一档（去白边），再抹平块状
                std::vector<float> tmpv(veil);
                for (int y = 1; y < vh - 1; ++y) {
                    for (int x = 1; x < vw - 1; ++x) {
                        float m = 1.f;
                        for (int dy = -1; dy <= 1; ++dy)
                            for (int dx = -1; dx <= 1; ++dx) {
                                const float v2 = veil[(size_t) (y + dy) * vw + x + dx];
                                if (v2 < m) m = v2;
                            }
                        tmpv[(size_t) y * vw + x] = m;
                    }
                }
                // 透射率精化：用同域灰度图做引导滤波（He et al. 的快速版）。
                // 盒式均值抹平会把建筑边缘的 t 拖过去，成片边上就挂一圈白气 —— 也就是"光晕"。
                // 引导滤波让 t 跟着灰度边缘走，边缘处不被平滑，光晕基本消失。
                {
                    const int rr = 4;
                    auto boxMean = [](const std::vector<float> &src, int ww, int hh, int r,
                                      std::vector<float> &dst) {
                        dst.assign(src.size(), 0.f);
                        std::vector<float> tmp(src.size(), 0.f);
                        for (int yy = 0; yy < hh; ++yy) {
                            float acc = 0.f;
                            int cnt = 0;
                            for (int xx = 0; xx <= r && xx < ww; ++xx) { acc += src[(size_t) yy * ww + xx]; cnt++; }
                            for (int xx = 0; xx < ww; ++xx) {
                                tmp[(size_t) yy * ww + xx] = acc / (float) cnt;
                                const int add = xx + r + 1, sub = xx - r;
                                if (add < ww) { acc += src[(size_t) yy * ww + add]; cnt++; }
                                if (sub >= 0) { acc -= src[(size_t) yy * ww + sub]; cnt--; }
                            }
                        }
                        for (int xx = 0; xx < ww; ++xx) {
                            float acc = 0.f;
                            int cnt = 0;
                            for (int yy = 0; yy <= r && yy < hh; ++yy) { acc += tmp[(size_t) yy * ww + xx]; cnt++; }
                            for (int yy = 0; yy < hh; ++yy) {
                                dst[(size_t) yy * ww + xx] = acc / (float) cnt;
                                const int add = yy + r + 1, sub = yy - r;
                                if (add < hh) { acc += tmp[(size_t) add * ww + xx]; cnt++; }
                                if (sub >= 0) { acc -= tmp[(size_t) sub * ww + xx]; cnt--; }
                            }
                        }
                    };
                    std::vector<float> mI, mP, mII, mIP, mA, mB;
                    boxMean(guide, vw, vh, rr, mI);
                    boxMean(tmpv, vw, vh, rr, mP);
                    std::vector<float> vII(nv), vIP(nv);
                    for (size_t i = 0; i < nv; ++i) {
                        vII[i] = guide[i] * guide[i];
                        vIP[i] = guide[i] * tmpv[i];
                    }
                    boxMean(vII, vw, vh, rr, mII);
                    boxMean(vIP, vw, vh, rr, mIP);
                    std::vector<float> va(nv, 0.f), vb(nv, 0.f);
                    const float eps = 0.0025f;
                    for (size_t i = 0; i < nv; ++i) {
                        const float varI = mII[i] - mI[i] * mI[i];
                        const float cov = mIP[i] - mI[i] * mP[i];
                        va[i] = cov / (varI + eps);
                        vb[i] = mP[i] - va[i] * mI[i];
                    }
                    boxMean(va, vw, vh, rr, mA);
                    boxMean(vb, vw, vh, rr, mB);
                    for (size_t i = 0; i < nv; ++i) {
                        veil[i] = clampf(mA[i] * guide[i] + mB[i], 0.30f, 1.f);
                    }
                }
            }
        }

        // luma plane for unsharp mask
        std::vector<float> luma;
        // luma 现在两件事都要用：锐化的高频层，以及"噪声有多少"的估计。
        // 只按 sharpen 分配的话，锐化关掉时降噪也一起失效（实测色度 σ 从 1.0 回弹到 5.6）。
        if (tp.sharpen > 0.01f || tp.denoise > 0.01f) luma.resize((size_t) w * h);

        // 一行一套完整变换，抽成 lambda 才能按"行带"并行。多线程的唯一障碍是
        // 抖动幅度要看上一行的输出亮度：每带第一行的上邻属于上一带，所以那一行
        // 在这里单独再算一遍（只取亮度，不写像素），代价是每带一行。
        auto do_row = [&](int y, const float *upRow, uint8_t *drow, float *lumOut) {
            const uint16_t *srow = linear + (size_t) y * w * 3;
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

                // 自动暗部恢复：同样只用低频基底算增益，所以不出光晕；
                // 基底越暗提得越多，中间调以上完全不动。
                if (autoLift > 0.f && bw > 0) {
                    const float sx = (x + 0.5f) * 0.25f - 0.5f;
                    const float sy = (y + 0.5f) * 0.25f - 0.5f;
                    float b0 = clampf(bilin_f(base, bw, bh, sx, sy), 0.f, 1.f);
                    float t = clampf((0.28f - b0) / 0.26f, 0.f, 1.f);
                    const float w2 = t * t * (3.f - 2.f * t);
                    // 结构调制：平坦暗区（方差低）里抬起来的基本是噪点，
                    // 有纹理的暗部才值得救。权重 0.55–1.0，抬亮总量不变。
                    float structW = 1.f;
                    if (cg.w > 0) {
                        const int cx2 = (int) clampf((x + 0.5f) * 0.25f, 0.f, cg.w - 1.f);
                        const int cy2 = (int) clampf((y + 0.5f) * 0.25f, 0.f, cg.h - 1.f);
                        const float vn3 = clampf(cg.var[(size_t) cy2 * cg.w + cx2] * 3000.f, 0.f, 1.f);
                        structW = 0.55f + 0.45f * vn3;
                    }
                    const float ag = 1.f + autoLift * w2 * structW;
                    nr *= ag; ng *= ag; nb *= ag;
                }

                // 阴影提亮：增益只来自低频基底，边缘两侧增益一致，不出光晕
                if (shadowEff > 0.01f && bw > 0) {
                    const float sx = (x + 0.5f) * 0.25f - 0.5f;
                    const float sy = (y + 0.5f) * 0.25f - 0.5f;
                    float b0 = bilin_f(base, bw, bh, sx, sy);
                    b0 = clampf(b0, 0.f, 0.999f);
                    const int gi = (int) (b0 * 256.f);
                    const float gg = gainLut[gi < 0 ? 0 : (gi > 255 ? 255 : gi)];
                    nr *= gg; ng *= gg; nb *= gg;
                }

                // 色度抑制：只改 Cb/Cr，亮度原样保留，所以锐度不受影响
                if (cg.w > 0) {
                    const float sx = (x + 0.5f) * 0.25f - 0.5f;
                    const float sy = (y + 0.5f) * 0.25f - 0.5f;
                    float scb, scr;
                    if (rw > 8) {
                        // 1/2 精修层：双线性读量化值；边缘对齐比 1/4 网格准一档
                        float hx = x * 0.5f - 0.25f;
                        float hy = y * 0.5f - 0.25f;
                        if (hx < 0.f) hx = 0.f; else if (hx > rw - 1.001f) hx = rw - 1.001f;
                        if (hy < 0.f) hy = 0.f; else if (hy > rh - 1.001f) hy = rh - 1.001f;
                        const int ix = (int) hx, iy = (int) hy;
                        const float fx = hx - ix, fy = hy - iy;
                        const size_t i00 = ((size_t) iy * rw + ix) * 2;
                        const size_t i10 = i00 + rw * 2;
                        const float c00b = refine[i00], c00r = refine[i00 + 1];
                        const float c10b = refine[i00 + 2], c10r = refine[i00 + 3];
                        const float c01b = refine[i10], c01r = refine[i10 + 1];
                        const float c11b = refine[i10 + 2], c11r = refine[i10 + 3];
                        const float t0b = c00b * (1.f - fx) + c10b * fx;
                        const float t0r = c00r * (1.f - fx) + c10r * fx;
                        const float t1b = c01b * (1.f - fx) + c11b * fx;
                        const float t1r = c01r * (1.f - fx) + c11r * fx;
                        scb = (t0b * (1.f - fy) + t1b * fy) * (1.f / 8192.f);
                        scr = (t0r * (1.f - fy) + t1r * fy) * (1.f / 8192.f);
                    } else {
                        scb = bilin_f(cg.cb, cg.w, cg.h, sx, sy);
                        scr = bilin_f(cg.cr, cg.w, cg.h, sx, sy);
                    }
                    const int vx = (int) clampf(sx + 0.5f, 0.f, cg.w - 1.f);
                    const int vy = (int) clampf(sy + 0.5f, 0.f, cg.h - 1.f);
                    const float vn = clampf(cg.var[(size_t) vy * cg.w + vx] * 3000.f, 0.f, 1.f);
                    const float flat = 1.f / (1.f + 3.f * vn);
                    // σ 逐格取：暗角压得狠一点，亮部收着，细节留住
                    const float sU = cg.sig_at(vx, vy, false);
                    const float sV = cg.sig_at(vx, vy, true);
                    const float kU = clampf(tp.denoise * clampf(sU / 0.012f, 0.f, 1.f) * flat, 0.f, 0.95f);
                    const float kV = clampf(tp.denoise * clampf(sV / 0.012f, 0.f, 1.f) * flat, 0.f, 0.95f);
                    if (kU > 0.002f || kV > 0.002f) {
                        float y0, cb0, cr0;
                        lin2ycc(nr, ng, nb, y0, cb0, cr0);
                        cb0 += (scb - cb0) * kU;
                        cr0 += (scr - cr0) * kV;
                        ycc2lin(y0, cb0, cr0, nr, ng, nb);
                    }
                }

                // 去雾反解：J = (I − A(1−t)) / t，只减那一层"雾"，不动结构
                if (vw > 0) {
                    const float sx = (x + 0.5f) * 0.125f - 0.5f;
                    const float sy = (y + 0.5f) * 0.125f - 0.5f;
                    float t = bilin_f(veil, vw, vh, sx, sy);
                    if (t < 0.30f) t = 0.30f;
                    // 高光保护：亮度已经逼近雾色 A 的区域，本来就是"雾后面最亮的那层"，
                    // 再往里灌增益只会把天空、白墙推成脏灰。这里让 t 向 1 靠，
                    // 也就是在这个亮度带里主动减弱去雾，越亮减得越狠。
                    {
                        const float lum0 = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb;
                        float hp = (lum0 - 0.72f * hazeA) / (0.28f * hazeA + 1e-4f);
                        hp = clampf(hp, 0.f, 1.f);
                        hp = hp * hp * (3.f - 2.f * hp);
                        t = t + (1.f - t) * hp;
                    }
                    float a1 = hazeA * (1.f - t);
                    if (a1 > 0.55f) a1 = 0.55f;   // 雾层扣除上限：再厚也不许把底片抹平
                    const float invt = 1.f / t;
                    // 分区：远景雾区（局部方差小）才全力恢复，近景招牌、路面这类
                    // 高方差区域只给 35%，避免去雾把招牌推爆、把路面色块拉脏。
                    float wgt = 1.f;
                    if (cg.w > 0) {
                        const float qx = (x + 0.5f) * 0.25f - 0.5f;
                        const float qy = (y + 0.5f) * 0.25f - 0.5f;
                        const int vx2 = (int) clampf(qx + 0.5f, 0.f, cg.w - 1.f);
                        const int vy2 = (int) clampf(qy + 0.5f, 0.f, cg.h - 1.f);
                        const float vn2 = clampf(cg.var[(size_t) vy2 * cg.w + vx2] * 3000.f, 0.f, 1.f);
                        wgt = 0.35f + 0.65f * (1.f - vn2);
                    }
                    float cr2 = (nr - a1) * invt;
                    float cg2 = (ng - a1) * invt;
                    float cb2 = (nb - a1) * invt;
                    // 保底：去雾只能"提对比"，不能把像素压到接近 0。
                    // 下限 45% 原值、上限 3 倍原值，超出范围的都不认。
                    const float loR = nr * 0.45f, loG = ng * 0.45f, loB = nb * 0.45f;
                    const float hiR = nr * 3.f + 0.05f, hiG = ng * 3.f + 0.05f, hiB = nb * 3.f + 0.05f;
                    cr2 = clampf(cr2, loR, hiR);
                    cg2 = clampf(cg2, loG, hiG);
                    cb2 = clampf(cb2, loB, hiB);

                    // 色偏约束：去雾本质是"减一个常数再除一个系数"，三通道一起动手，
                    // 稍有偏差就会把整片远景推向青或紫。这里盯住色度矢量的长度，
                    // 超过原图 1.55 倍的按比例收回来，色相不动、只收彩度。
                    {
                        const float gO = 0.299f * nr + 0.587f * ng + 0.114f * nb;
                        const float gN = 0.299f * cr2 + 0.587f * cg2 + 0.114f * cb2;
                        const float d0r = nr - gO, d0g = ng - gO, d0b = nb - gO;
                        const float d1r = cr2 - gN, d1g = cg2 - gN, d1b = cb2 - gN;
                        const float m0sq = d0r * d0r + d0g * d0g + d0b * d0b;
                        const float m1sq = d1r * d1r + d1g * d1g + d1b * d1b;
                        const float cap = 1.55f * sqrtf(m0sq) + 0.03f;
                        if (m1sq > cap * cap && m1sq > 1e-8f) {
                            const float k2 = cap / sqrtf(m1sq);
                            cr2 = gN + d1r * k2;
                            cg2 = gN + d1g * k2;
                            cb2 = gN + d1b * k2;
                        }
                    }
                    nr += (cr2 - nr) * wgt;
                    ng += (cg2 - ng) * wgt;
                    nb += (cb2 - nb) * wgt;
                }

                nr = tone_map(nr * exA, tp.contrast);
                ng = tone_map(ng * exA, tp.contrast);
                nb = tone_map(nb * exA, tp.contrast);

                // 肤色保护：重预设最容易把脸推成橙红块。判断很简单——
                // R 最大、G 居中、B 最小，且红绿差落在肤色区间里，就是一个软权重。
                // 权重范围内饱和度按 60% 折回中性，皮肤不会跟着墙一起烧起来。
                float skinW = 0.f;
                {
                    const float sum = nr + ng + nb + 1e-6f;
                    const float rg = nr - ng;
                    const float gb = ng - nb;
                    if (rg > 0.012f && gb > 0.004f && (nr / sum) > 0.34f && (nr / sum) < 0.58f) {
                        skinW = clampf((rg - 0.012f) / 0.05f, 0.f, 1.f)
                              * clampf((0.58f - nr / sum) / 0.10f, 0.f, 1.f)
                              * clampf(gb / 0.02f, 0.f, 1.f);
                        skinW *= 0.95f;
                    }
                }

                if (tp.saturation != 1.f) {
                    const float sat = tp.saturation + (1.f - tp.saturation) * 0.55f * skinW;
                    float yl = luma709(nr, ng, nb);
                    nr = yl + (nr - yl) * sat;
                    ng = yl + (ng - yl) * sat;
                    nb = yl + (nb - yl) * sat;
                }

                // 高光去色：三个通道各自走曲线，剪裁点不一样，屋檐与天空交界会泛青、泛紫。
                // 只把接近剪裁的那一段往亮度收，中间调色相不动，画面不会整体变灰。
                {
                    const float yh = luma709(nr, ng, nb);
                    const float mn = std::min(nr, std::min(ng, nb));
                    if (yh > 0.80f && mn > 0.72f) {
                        float t = (yh - 0.80f) * 5.f;
                        if (t > 1.f) t = 1.f;
                        const float k = t * t * (3.f - 2.f * t) * 0.55f;
                        nr += (yh - nr) * k;
                        ng += (yh - ng) * k;
                        nb += (yh - nb) * k;
                    }
                }

                // 高光肩部：0.90 以上不再线性冲顶，改用指数收敛逼近 1.0。
                // 屋檐、天空这类接近过曝的区域能留住一层渐变，而不是一刀切成白块。
                {
                    const float knee = 0.90f;
                    auto shoulder = [knee](float v) {
                        if (v <= knee) return v;
                        return knee + (1.f - knee) * (1.f - expf(-(v - knee) / (1.f - knee) * 2.4f));
                    };
                    nr = shoulder(nr);
                    ng = shoulder(ng);
                    nb = shoulder(nb);
                }

                if (tp.lut) {
                    float lr, lg, lb;
                    lut_sample(tp.lut, tp.lutSize, nr, ng, nb, lr, lg, lb);
                    nr = lr; ng = lg; nb = lb;
                }

                // 色彩衰减：饱和度或 LUT 把某个通道推到接近剪裁点时，硬切会让
                // 色相突变（红块变橙）并丢掉层次。余量越少越把颜色往亮度收，
                // 亮度本身不动，所以砖缝、瓦楞这些细节还在。
                {
                    const float mx = std::max(nr, std::max(ng, nb));
                    const float mn = std::min(nr, std::min(ng, nb));
                    if (mx > 0.86f || mn < 0.02f) {
                        const float ym = luma709(nr, ng, nb);
                        float keep = 1.f;
                        if (mx > 0.86f) {
                            float k = (mx - 0.86f) / 0.14f;
                            if (k > 1.f) k = 1.f;
                            keep *= 1.f - 0.85f * k;
                        }
                        if (mn < 0.02f && mx > 0.25f) {
                            float k = (0.02f - mn) / 0.02f;
                            if (k > 1.f) k = 1.f;
                            keep *= 1.f - 0.45f * k;
                        }
                        nr = ym + (nr - ym) * keep;
                        ng = ym + (ng - ym) * keep;
                        nb = ym + (nb - ym) * keep;
                    }
                    // 仍然越界的部分按色相整体缩回去，而不是逐通道硬切
                    const float m2 = std::max(nr, std::max(ng, nb));
                    if (m2 > 1.f) {
                        const float s2 = 1.f / m2;
                        nr *= s2; ng *= s2; nb *= s2;
                    }
                }

                nr = clampf(nr, 0.f, 1.f);
                ng = clampf(ng, 0.f, 1.f);
                nb = clampf(nb, 0.f, 1.f);
                if (lumOut) lumOut[x] = luma709(nr, ng, nb);
                else if (luma.empty() == false) luma[(size_t) y * w + x] = luma709(nr, ng, nb);

                // 三个通道共用同一次抖动偏移，色带一起断，彩色边上不会散出彩噪。
                // 平滑区（渐变天空、落日晕圈）梯度本来就小于 1 级，±0.62 LSB 压不住断带，
                // 这里对左右上和当前像素亮度几乎相等的像素把抖动放大到 1.36 LSB——
                // 只影响本来就没有细节的地方，纹理区一律按原幅度走。
                float flatBoost = 1.f;
                if (x > 0 && upRow && !luma.empty()) {
                    const float lc = luma[(size_t) y * w + x];
                    const float ll = luma[(size_t) y * w + x - 1];
                    const float lu = upRow[x];
                    if (fabsf(lc - ll) < 0.0045f && fabsf(lc - lu) < 0.0045f) flatBoost = 2.2f;
                }
                const float dv = dither1(x, y, 0x5bd1e995u) * flatBoost;
                float vr = srgb_encode(nr), vg = srgb_encode(ng), vb = srgb_encode(nb);
                // 黑位不压死。阴天户外的暗部（沥青、树影、铁皮背光面）本来就有细节，
                // 直接 clamp 到 0 会把它们连成一块死黑。按亮度给 0–0.031 的抬升，
                // 只作用在暗部四分之一；夜景只给三分之一，夜间要保黑。
                {
                    const float yv0 = 0.299f * vr + 0.587f * vg + 0.114f * vb;
                    float ttt = (yv0 - 0.02f) / 0.28f;
                    ttt = ttt < 0.f ? 0.f : (ttt > 1.f ? 1.f : ttt);
                    const float lift = (tp.iso > 1600.f ? 0.011f : 0.031f)
                                       * (1.f - ttt * ttt * (3.f - 2.f * ttt));
                    vr += lift; vg += lift; vb += lift;
                }
                // 色度软膝：|C−Y| 超过 0.12 的部分按 1/(1+x/0.34) 收，饱和上限约 0.46
                // （原相机同场景的 95 分位约 0.47）。低饱和区完全线性、不动色相。
                {
                    const float yv1 = 0.299f * vr + 0.587f * vg + 0.114f * vb;
                    float d0 = vr - yv1, d1 = vg - yv1, d2 = vb - yv1;
                    if (d0 > 0.12f) d0 = 0.12f + (d0 - 0.12f) / (1.f + (d0 - 0.12f) / 0.34f);
                    else if (d0 < -0.12f) d0 = -0.12f + (d0 + 0.12f) / (1.f + (-d0 - 0.12f) / 0.34f);
                    if (d1 > 0.12f) d1 = 0.12f + (d1 - 0.12f) / (1.f + (d1 - 0.12f) / 0.34f);
                    else if (d1 < -0.12f) d1 = -0.12f + (d1 + 0.12f) / (1.f + (-d1 - 0.12f) / 0.34f);
                    if (d2 > 0.12f) d2 = 0.12f + (d2 - 0.12f) / (1.f + (d2 - 0.12f) / 0.34f);
                    else if (d2 < -0.12f) d2 = -0.12f + (d2 + 0.12f) / (1.f + (-d2 - 0.12f) / 0.34f);
                    vr = yv1 + d0; vg = yv1 + d1; vb = yv1 + d2;
                }
                drow[x * 4 + 0] = (uint8_t) clampf(vr * 255.f + 0.5f + dv, 0.f, 255.f);
                drow[x * 4 + 1] = (uint8_t) clampf(vg * 255.f + 0.5f + dv, 0.f, 255.f);
                drow[x * 4 + 2] = (uint8_t) clampf(vb * 255.f + 0.5f + dv, 0.f, 255.f);
                drow[x * 4 + 3] = 255;
            }
        };
        {
            const int cparts = oc_worker_count(w * h);
            oc_parallel_lines(h, cparts, [&](int y0, int y1) {
                std::vector<float> upBuf;
                std::vector<uint8_t> scratch;
                const float *up = nullptr;
                if (y0 > 0 && !luma.empty()) {
                    // 本带第一行的上邻：独立算一遍，只要亮度
                    upBuf.assign((size_t) w, 0.f);
                    scratch.assign((size_t) w * 4, 0);
                    do_row(y0 - 1, nullptr, scratch.data(), upBuf.data());
                    up = upBuf.data();
                }
                for (int y = y0; y < y1; ++y) {
                    do_row(y, up, rgba + (size_t) y * w * 4, nullptr);
                    if (!luma.empty()) up = luma.data() + (size_t) y * w;
                }
            });
        }

        STAGE("color+tonemap+8bit");
        // ---------------------------------------------------------- 紫边抑制
        // 高反差边缘（窗框对着亮天空、路灯对着夜）常有一圈紫/品红晕：
        // 镜头色差让 R、B 的成像尺寸和 G 略有不同，去马赛克又把边缘判错。
        // 判据：G 通道在 2 像素尺度上有强梯度，同时 (R+B)/2 明显高于 G。
        for (int y = 2; y < h - 2; ++y) {
            uint8_t *row = rgba + (size_t) y * w * 4;
            const uint8_t *up = rgba + (size_t) (y - 2) * w * 4;
            const uint8_t *dn = rgba + (size_t) (y + 2) * w * 4;
            for (int x = 2; x < w - 2; ++x) {
                uint8_t *p = row + (size_t) x * 4;
                const int G = p[1];
                const int gU = up[(size_t) x * 4 + 1];
                const int gD = dn[(size_t) x * 4 + 1];
                const int gL = row[(size_t) (x - 1) * 4 + 1];
                const int gR = row[(size_t) (x + 1) * 4 + 1];
                const int edge = abs(gD - gU) + abs(gR - gL);
                const int mag = ((int) p[0] + (int) p[2]) / 2 - G;
                if (edge < 16 || mag < 5) continue;
                // 紫边只在细边缘上出现，mag 相对 edge 不能太大，否则是本来就有颜色的物体
                const float k = clampf((float) (mag - 4) / 26.f, 0.f, 1.f)
                              * clampf((float) edge / 60.f, 0.f, 1.f);
                const float pull = 0.65f * k;
                p[0] = (uint8_t) ((int) p[0] - (int) ((p[0] - G) * pull));
                p[2] = (uint8_t) ((int) p[2] - (int) ((p[2] - G) * pull));
            }
        }

        // ---------------------------------------------------------- 输出域噪声基准
        // 噪声在传感器上是线性域的绝对值 σ_lin，但在成片上肉眼看到的颗粒，
        // 是它被曲线放大之后的振幅：σ_out = C'(x)·exA·σ_lin。
        // 夜里那片被抬起来的天空，x 很小、曲线斜率很大，颗粒会被放大好几倍，
        // 而门限还停在原来的数上——锐化于是把颗粒整片当成纹理顶了出来。
        // 所以先把"这一帧到底有多少噪声"量出来，后面一律用输出域的 σ。
        float sigN = 0.f;   // 噪声：|L| 的低尾，纹理污染不到
        float sigE = 0.f;   // 高频能量：|L| 的中位，含纹理
        const float priorS = 0.0022f * sqrtf(fmaxf(tp.iso, 100.f) / 100.f);
        float sigR = 0.f;   // 全量 RMS，含孤立尖峰
        auto estimate_noise = [&](float &sN, float &sE, float &sR) {
            sN = 0.f; sE = 0.f; sR = 0.f;
            if (luma.empty()) return;
            std::vector<float> lap;
            lap.reserve((size_t) (w / 8 + 1) * (size_t) (h / 8 + 1));
            for (int y = 8; y < h - 8; y += 8) {
                for (int x = 8; x < w - 8; x += 8) {
                    const size_t i = (size_t) y * w + x;
                    const float L = 4.f * luma[i] - luma[i - 8] - luma[i + 8]
                                    - luma[i - (size_t) 8 * w] - luma[i + (size_t) 8 * w];
                    lap.push_back(fabsf(L));
                }
            }
            const size_t cnt = lap.size();
            if (cnt <= 16) return;
            std::sort(lap.begin(), lap.end());
            // L = 4I - 四个邻居，对白噪声增益 √(4²+4) = √20。
            // |L| 服从半正态：中位 0.6745σ_L，10 分位 0.1257σ_L。
            // 纹理只往高处推分布，抬的是中位，低尾几乎不动——这就是为什么
            // 用 10 分位数当噪声、中位数当"噪声+纹理"。
            sE = lap[cnt / 2] * 0.3316f;
            sN = lap[cnt / 10] * 1.779f;
            // 全量 RMS：把孤立尖峰也算进去的能量。中位数和低尾都看不见尖峰
            // （它们只占百分之几），可眼睛看见的正是这批"满天星"。
            double acc2 = 0.0;
            for (size_t i = 0; i < cnt; ++i) acc2 += (double) lap[i] * lap[i];
            sR = (float) sqrt(acc2 / (double) cnt) / 4.4721f;
            if (sN < priorS) sN = priorS;
            if (sN < 0.004f) sN = 0.004f;   // 1 LSB 的硬地板，eps 不能到 0
            if (sE < sN) sE = sN;
        };
        estimate_noise(sigN, sigE, sigR);
        if (sigN <= 0.f) sigN = 0.004f, sigE = sigN;

        if (sigN > 0.f) {
            // 亮度降噪：整条管线以前只降色度，亮度噪声原样穿过去，
            // 锐化又把它一起放大——高 ISO 的"沙"就是这么来的。
            // 自引导滤波（r 跟 σ 走，eps 就是噪声方差）：平坦区被抹平，
            // 边缘因为引导图自己有阶跃，几乎不会被拉过去。
            if (tp.denoise > 0.01f) {
                // σ 取"低尾"与"全量能量"折中：只信低尾会漏掉尖峰（剩下的都是满天星），
                // 只信 RMS 又会把远处纹理当噪声一并抹平。0.55 是折中系数。
                const float sigEps = fmaxf(sigN, 0.55f * sigR);
                const int r = sigEps > 0.020f ? 4 : (sigEps > 0.011f ? 3 : 2);
                // 缓冲复用：引导滤波要 a、b 两张图去模糊，加上均值、方差、两个结果，
                // 原来 13MP 上会同时立着 7 张 52MB 的浮点（364MB），是整条管线的峰值。
                // 现在让中间量互相顶替，并在一张用完就立刻还回去，压到 5 张（260MB）。
                const float eps = fmaxf((1.35f * sigEps) * (1.35f * sigEps), 1e-5f);
                std::vector<float> mI, mA, mB;
                std::vector<float> s1((size_t) w * h);   // 先装 luma²，再装 a
                std::vector<float> s2;                   // 先装 E[luma²]，再装 b
                box_mean_1(luma, w, h, r, mI);
                for (size_t i = 0; i < s1.size(); ++i) s1[i] = luma[i] * luma[i];
                box_mean_1(s1, w, h, r, s2);
                for (size_t i = 0; i < s1.size(); ++i) {
                    const float var = s2[i] - mI[i] * mI[i];
                    s1[i] = var / (var + eps);
                }
                for (size_t i = 0; i < s1.size(); ++i) s2[i] = mI[i] - s1[i] * mI[i];
                std::vector<float>().swap(mI);           // b 已经算完，均值那张可以还了
                box_mean_1(s1, w, h, r, mA);
                std::vector<float>().swap(s1);
                box_mean_1(s2, w, h, r, mB);
                // 噪声重的时候做两遍：一遍引导滤波只能把平坦区压到 1/2~1/3，
                // 第二遍以第一遍的结果当引导图，边缘仍在，平坦区再降一档。
                // 只在 σ 明显偏大时做，正常白天插不进来。
                // 第二遍只给中小图：13MP 上它值 0.5s，换来的 σ 改善不到 1 级，不值。
                const long long npx = (long long) w * h;
                const bool twice = sigEps > 0.020f && r >= 4 && npx <= 8000000LL;
                const float blend = clampf(tp.denoise, 0.f, 1.f) * 0.92f;
                for (int pass2 = 0; pass2 < (twice ? 2 : 1); ++pass2) {
                for (int y = 0; y < h; ++y) {
                    uint8_t *drow = rgba + (size_t) y * w * 4;
                    for (int x = 0; x < w; ++x) {
                        const size_t i = (size_t) y * w + x;
                        float gd = mA[i] * luma[i] + mB[i];
                        if (gd < 0.f) gd = 0.f; else if (gd > 1.f) gd = 1.f;
                        const float nl = luma[i] + (gd - luma[i]) * blend;
                        const float dl = nl - luma[i];
                        luma[i] = nl;
                        if (dl != 0.f) {
                            const int dv = (int) (dl * 255.f);
                            for (int c = 0; c < 3; ++c) {
                                int v = drow[x * 4 + c] + dv;
                                drow[x * 4 + c] = (uint8_t) (v < 0 ? 0 : (v > 255 ? 255 : v));
                            }
                        }
                    }
                }
                }
            }

            // ---------------------------------------------------------- 平场复抹
            // 引导滤波在平坦区留下的残余约 0.6σ：blend 只吃到 0.92·denoise，
            // guided 本身在 var≈σ² 处也只把残差压到 1/(1+1.82)≈0.35。
            // 白天纹理把这层沙盖住了，阴天的大片灰天空、白墙、湿地面没有纹理，
            // 这层沙就原样摊给人看。这里对"真实平坦"的像素再做一遍大半径平均。
            //
            // 判据用局部方差而不是梯度：梯度只看一阶差分，周期 5px 的低对比纹理
            // 在波峰波谷处梯度接近 0，会被误判成平坦；方差看整块能量，纹理方差
            // 比噪声方差高一个量级，不会漏。
            // 全流程放半分辨率：噪声经 2×2 平均后方差降到 1/4，纹理同样降到 1/4，
            // 比值不变，判据照用；代价只有 1/4 像素、1/4 的盒式半径。
            // 13MP 上这一段的耗时因此从 405ms 压到 220ms 左右。
#ifndef OC_NO_FLAT
            if (tp.denoise > 0.01f && !luma.empty() && w >= 32 && h >= 32) {
                const float sigP = fmaxf(sigN, priorS);
                const int hw = (w + 1) / 2, hh = (h + 1) / 2;
                std::vector<float> hl((size_t) hw * hh), hv((size_t) hw * hh);
                std::vector<float> hm((size_t) hw * hh);
                for (int y = 0; y < h; y += 2) {
                    const int yy = y >> 1;
                    for (int x = 0; x < w; x += 2) {
                        float v = luma[(size_t) y * w + x];
                        if (x + 1 < w) v += luma[(size_t) y * w + x + 1];
                        if (y + 1 < h) v += luma[(size_t) (y + 1) * w + x]
                                              + ((x + 1 < w) ? luma[(size_t) (y + 1) * w + x + 1] : 0.f);
                        const int nv = (x + 1 < w ? 1 : 0) + (y + 1 < h ? 1 : 0) + 1
                                       + ((y + 1 < h && x + 1 < w) ? 1 : 0);
                        hl[(size_t) yy * hw + (x >> 1)] = v / (float) nv;
                    }
                }
                box_mean_1(hl, hw, hh, 2, hv);          // 半幅 r=2 ≈ 原图 10×10：当本底
                for (size_t i = 0; i < hl.size(); ++i) hm[i] = hl[i] * hl[i];
                box_mean_1(hm, hw, hh, 2, hl);          // E[x²]，hl 已用完
                const float varNoiseH = 0.25f * sigP * sigP;
                const float varGate = varNoiseH * 2.2f;
                const float invGate = 1.f / varGate;
                const int fparts = oc_worker_count(w * h);
                const float kFlat = clampf(tp.denoise, 0.f, 1.f) * 0.60f;
                oc_parallel_lines(h, fparts, [&](int y0, int y1) {
                    for (int y = y0; y < y1; ++y) {
                        uint8_t *drow = rgba + (size_t) y * w * 4;
                        const size_t hr = (size_t) (y >> 1) * hw;
                        for (int x = 0; x < w; ++x) {
                            const size_t i = (size_t) y * w + x;
                            const size_t hi = hr + (x >> 1);
                            const float mu = hv[hi];
                            const float v = hl[hi] - mu * mu;
                            if (v > varGate) continue;                   // 有结构：不动
                            const float wf = 1.f - clampf(v * invGate, 0.f, 1.f);  // 越平越敢抹
                            const float nl = luma[i] + (mu - luma[i]) * kFlat * wf;
                            const float dl = nl - luma[i];
                            if (dl == 0.f) continue;
                            luma[i] = nl;
                            const int dv = (int) (dl * 255.f);
                            for (int c = 0; c < 3; ++c) {
                                int v2 = drow[x * 4 + c] + dv;
                                drow[x * 4 + c] = (uint8_t) (v2 < 0 ? 0 : (v2 > 255 ? 255 : v2));
                            }
                        }
                    }
                });
                estimate_noise(sigN, sigE, sigR);
            }
#endif
            // ---------------------------------------------------------- 孤立噪点
            // 降噪是按"局部梯度"判边缘的：一个比 3σ 还高的单点，梯度很大，
            // 会被当成细节保护下来。于是夜里满天星——统计上 σ 只有三四个码值，
            // 眼睛却看见一片闪。这里单独处理这一类：中心明显偏离、而四个邻居
            // 彼此一致（说明不是边），才替换成邻居的中值。1 像素粗的线、发丝
            // 的邻居并不一致，因此不会被动到。
            if (tp.denoise > 0.01f && !luma.empty()) {
                const float th = 2.9f * fmaxf(sigE, priorS);
                for (int y = 1; y < h - 1; ++y) {
                    for (int x = 1; x < w - 1; ++x) {
                        const size_t i = (size_t) y * w + x;
                        const float c = luma[i];
                        const float u = luma[i - w], d = luma[i + w];
                        const float l = luma[i - 1], r = luma[i + 1];
                        const float lo1 = fminf(u, d), hi1 = fmaxf(u, d);
                        const float lo2 = fminf(l, r), hi2 = fmaxf(l, r);
                        const float m = 0.5f * (fmaxf(lo1, lo2) + fminf(hi1, hi2));
                        const float spread = fmaxf(hi1, hi2) - fminf(lo1, lo2);
                        if (spread > 2.2f * th) continue;   // 邻居彼此不一致：是边
                        const float dev = c - m;
                        if (fabsf(dev) < th) continue;
                        luma[i] = m;
                        const int dv = (int) (-dev * 255.f);
                        uint8_t *p = rgba + ((size_t) y * w + x) * 4;
                        for (int ch = 0; ch < 3; ++ch) {
                            int v = p[ch] + dv;
                            p[ch] = (uint8_t) (v < 0 ? 0 : (v > 255 ? 255 : v));
                        }
                    }
                }
                // 去完孤立点再量一次：刚才那批尖峰会把中位数和 RMS 一起抬高
                estimate_noise(sigN, sigE, sigR);
            }

            STAGE("luma-nr+despeckle");
            // 色度颗粒：亮度颗粒再重也只是"脏"，彩色颗粒是"花"，夜里最刺眼。
            // 只在亮度平坦处抹 R-G / B-G，亮度一像素不动，所以纹理不会被糊；
            // 权重由亮度梯度给，跃到一条边上就自动收手，真实色边不会被抹平。
            // 计算放在半分辨率：色度本来就是低频，人眼对它的空间分辨力只有亮度的
            // 1/4 左右；13MP 全分辨率要四个 52MB 的浮点缓冲，半分辨率只剩 26MB，
            // 顺带省掉将近一秒——两个理由指向同一个做法。
            if (tp.denoise > 0.01f) {
                const int cw = (w + 1) / 2, chh = (h + 1) / 2;
                std::vector<float> cr((size_t) cw * chh), cb((size_t) cw * chh);
                std::vector<float> scr, scb;
                for (int y = 0; y < h; ++y) {
                    const uint8_t *row = rgba + (size_t) y * w * 4;
                    float *crr = cr.data() + (size_t) (y >> 1) * cw;
                    float *cbr = cb.data() + (size_t) (y >> 1) * cw;
                    for (int x = 0; x < w; x += 2) {
                        const float g = row[x * 4 + 1];
                        const float g2 = (x + 1 < w) ? row[x * 4 + 5] : g;
                        crr[x >> 1] = row[x * 4 + 0] - g;
                        cbr[x >> 1] = row[x * 4 + 2] - g;
                        if (x + 1 < w) {   // 2×2 内取平均，降采样本身就是一次 2 抽头
                            crr[x >> 1] = 0.5f * (crr[x >> 1] + (row[x * 4 + 4] - g2));
                            cbr[x >> 1] = 0.5f * (cbr[x >> 1] + (row[x * 4 + 6] - g2));
                        }
                    }
                }
                // 半径跟噪声走：色噪在低码值处常是亮噪的两三倍，半幅上 r=2 只抵
                // 半幅 5×5（原幅 10×10），σ 大了不够用；r=3/4 分别是原幅 15×15/20×20。
                const int rc = sigN > 0.016f ? 4 : (sigN > 0.009f ? 3 : 2);
                box_mean_1(cr, cw, chh, rc, scr);
                box_mean_1(cb, cw, chh, rc, scb);
                const float thrC = (2.2f * sigN + 0.004f) * 255.f;
                const float kC = clampf(tp.denoise, 0.f, 1.f) * 0.90f;
                for (int y = 1; y < h - 1; ++y) {
                    uint8_t *row = rgba + (size_t) y * w * 4;
                    const int cy = y >> 1;
                    for (int x = 1; x < w - 1; ++x) {
                        const size_t i = (size_t) y * w + x;
                        const float gy = fabsf(luma[i + w] - luma[i - w]);
                        const float gx = fabsf(luma[i + 1] - luma[i - 1]);
                        const float gr = fmaxf(gx, gy);
                        if (gr > thrC) continue;
                        const float wt = (1.f - gr / thrC) * kC;
                        const size_t ci = (size_t) cy * cw + (x >> 1);
                        const float dr = (scr[ci] - cr[ci]) * wt;
                        const float db = (scb[ci] - cb[ci]) * wt;
                        if (fabsf(dr) < 0.5f && fabsf(db) < 0.5f) continue;
                        const int g = row[x * 4 + 1];
                        int r2 = (int) (g + cr[ci] + dr + 0.5f);
                        int b2 = (int) (g + cb[ci] + db + 0.5f);
                        row[x * 4 + 0] = (uint8_t) (r2 < 0 ? 0 : (r2 > 255 ? 255 : r2));
                        row[x * 4 + 2] = (uint8_t) (b2 < 0 ? 0 : (b2 > 255 ? 255 : b2));
                    }
                }
            }
        }

        STAGE("chroma-nr");
        // luma 只在锐化>0 时才分配（省 13MP×4B 的内存）。这一段以前无条件执行，
        // 把锐化滑到 0 再按快门，就是空指针读 —— 加一道门。
        if (!luma.empty()) {
            // 门限和增益一起随噪声走：只抬门限，弱边缘会被整段砍掉；只降增益，噪声边缘仍在。
            // 上限从 0.022 放到 0.075：原先这个上限等于假设"最大噪声 5.6 级"，
            // 可夜里抬起来的天空颗粒能到 16 级，门限被削平后形同虚设。
            const float thr = clampf(0.0016f + 1.15f * sigN, 0.0016f, 0.075f);
            // 高 ISO 上锐化会把颗粒一起顶出来，"塑料味"多半是这时候来的。
            // 1000 以上逐步收力，到 3000 收掉四成半，纹理还在，噪点不冒头。
            const float isoK = clampf(1.f - 0.42f * clampf((tp.iso - 800.f) / 2200.f, 0.f, 1.f),
                                      0.68f, 1.f);
            // 噪声-纹理解离度（NTS，本工程原创）：
            //   T = (σ_meas² - σ_noise²) / (σ_meas² + σ_noise²) ∈ [0,1]
            // 高频方差里被噪声解释掉的那部分剔除，剩下的才是纹理。T=0 全是噪声，
            // T=1 全是纹理。锐化增益按 T 分配，比"1.30-9σ"这种线性压更贴合物理：
            // 噪声比纹理强时 T 归零，增益掉到 0.30 的底，颗粒不会被顶出来。
            // 噪声方差用低尾估计：它量的是"这一帧真有多少噪声"，
            // 而不是常数 0.0022——那个常数在暗部抬亮之后小了三十倍，
            // NTS 于是判成"全是纹理"，锐化按满增益放行，颗粒就是那时顶出来的。
            const float vMeas = sigE * sigE;
            const float vNoise = sigN * sigN;
            const float nts = clampf((vMeas - vNoise) / (vMeas + vNoise + 1e-9f), 0.f, 1.f);
            const float amt = tp.sharpen * (0.30f + 1.05f * nts) * isoK;
#ifdef OC_DEBUG_NOISE
            fprintf(stderr, "[noise] sigN=%.4f sigE=%.4f thr=%.4f nts=%.3f amt=%.3f isoK=%.2f\n",
                    sigN, sigE, thr, nts, amt, isoK);
#endif
            // 中尺度层：1/4 降采样 → 盒式平滑 → 双线性插回。
            // 等价于大半径模糊，但只在一帧 1/16 的像素上算，几乎不花时间。
            // 单靠 3×3 小半径锐化，线条只会变得"硬"而不"实"，这就是塑料味的来源。
            std::vector<float> midBlur;
            std::vector<float> smallFar;
            int mbw = 0, mbh = 0, fw = 0, fh = 0;
            if (amt > 0.05f) {
                mbw = w / 4;
                mbh = h / 4;
                if (mbw >= 4 && mbh >= 4) {
                    std::vector<float> small((size_t) mbw * mbh, 0.f);
                    for (int y = 0; y < mbh; ++y) {
                        for (int x = 0; x < mbw; ++x) {
                            float sum = 0.f;
                            for (int dy = 0; dy < 4; ++dy) {
                                const float *r2 = luma.data() + (size_t) (y * 4 + dy) * w;
                                for (int dx = 0; dx < 4; ++dx) sum += r2[x * 4 + dx];
                            }
                            small[(size_t) y * mbw + x] = sum * (1.f / 16.f);
                        }
                    }
                    // 两遍 3×3 盒式，半径≈1/4 图上的 3 像素＝原图 12 像素
                    std::vector<float> tmpS(small.size());
                    for (int pass = 0; pass < 2; ++pass) {
                        for (int y = 0; y < mbh; ++y) {
                            for (int x = 0; x < mbw; ++x) {
                                float sum = 0.f;
                                int cnt = 0;
                                for (int dy = -1; dy <= 1; ++dy) {
                                    const int yy = y + dy;
                                    if (yy < 0 || yy >= mbh) continue;
                                    for (int dx = -1; dx <= 1; ++dx) {
                                        const int xx = x + dx;
                                        if (xx < 0 || xx >= mbw) continue;
                                        sum += small[(size_t) yy * mbw + xx];
                                        cnt++;
                                    }
                                }
                                tmpS[(size_t) y * mbw + x] = sum / (float) cnt;
                            }
                        }
                        small.swap(tmpS);
                    }
                    // 远景层：1/16 降采样 + 两遍 3×3盒式，半径≈原图 96 像素。
                    // 这一层专门伺候远处：雾、霾、长焦压缩会把远山的层次抹成一片灰，
                    // 大尺度局部反差补回来，"看得远"才成立。小数组，不进全幅内存。
                    fw = w / 16;
                    fh = h / 16;
                    if (fw >= 4 && fh >= 4) {
                        smallFar.assign((size_t) fw * fh, 0.f);
                        for (int yy = 0; yy < fh; ++yy) {
                            for (int xx = 0; xx < fw; ++xx) {
                                float sum = 0.f;
                                for (int dy = 0; dy < 16; ++dy) {
                                    const float *r2 = luma.data() + (size_t) (yy * 16 + dy) * w;
                                    for (int dx = 0; dx < 16; ++dx) sum += r2[xx * 16 + dx];
                                }
                                smallFar[(size_t) yy * fw + xx] = sum * (1.f / 256.f);
                            }
                        }
                        std::vector<float> t2(smallFar.size());
                        for (int pass = 0; pass < 2; ++pass) {
                            for (int yy = 0; yy < fh; ++yy) {
                                for (int xx = 0; xx < fw; ++xx) {
                                    float sum = 0.f; int cnt = 0;
                                    for (int dy = -1; dy <= 1; ++dy) {
                                        const int y2 = yy + dy;
                                        if (y2 < 0 || y2 >= fh) continue;
                                        for (int dx = -1; dx <= 1; ++dx) {
                                            const int x2 = xx + dx;
                                            if (x2 < 0 || x2 >= fw) continue;
                                            sum += smallFar[(size_t) y2 * fw + x2]; cnt++;
                                        }
                                    }
                                    t2[(size_t) yy * fw + xx] = sum / (float) cnt;
                                }
                            }
                            smallFar.swap(t2);
                        }
                    }

                    midBlur.assign((size_t) w * h, 0.f);
                    for (int y = 0; y < h; ++y) {
                        const float sy2 = clampf((y + 0.5f) * 0.25f - 0.5f, 0.f, mbh - 1.001f);
                        for (int x = 0; x < w; ++x) {
                            const float sx2 = clampf((x + 0.5f) * 0.25f - 0.5f, 0.f, mbw - 1.001f);
                            midBlur[(size_t) y * w + x] = bilin_f(small, mbw, mbh, sx2, sy2);
                        }
                    }
                }
            }

            std::vector<float> tmp(luma);
            for (int y = 1; y < h - 1; ++y) {
                for (int x = 1; x < w - 1; ++x) {
                    size_t i = (size_t) y * w + x;
                    float blur = (luma[i - w - 1] + luma[i - w] + luma[i - w + 1] +
                                  luma[i - 1] + luma[i] + luma[i + 1] +
                                  luma[i + w - 1] + luma[i + w] + luma[i + w + 1]) * (1.f / 9.f);
                    // 噪声门限 + 幅度钳制：3x3 高频里低于门限的部分当作传感器噪声，
                    // 不放大；超过 0.11 的当作真边缘，也不无限加强。
                    float hp = luma[i] - blur;
                    float a = fabsf(hp) - thr;
                    if (a < 0.f) a = 0.f;
                    // 暗部收着：低亮度处噪声相对更强，拉满只会把颗粒推出来
                    const float lw = 0.40f + 0.60f * clampf(luma[i] * 3.f, 0.f, 1.f);
                    float detail = copysignf(a, hp) * amt * lw;
                    // 过冲抑制：允许的加强量跟着局部反差走。
                    // 平坦区（range 很小）几乎没有加强空间，就不会在亮暗交界处
                    // 拉出一圈白边/黑边；真边缘 range 大，仍然给足锐度。
                    const float l0 = luma[i - 1], l1 = luma[i + 1];
                    const float l2 = luma[i - w], l3 = luma[i + w];
                    const float mx = std::max(std::max(l0, l1), std::max(l2, l3));
                    const float mn = std::min(std::min(l0, l1), std::min(l2, l3));
                    // 中尺度：只补偿"该实但被雾/降噪摊平"的层次，强度只有细层的三成
                    if (!midBlur.empty()) {
                        const float hm = luma[i] - midBlur[i];
                        // 远景的细节主要落在这一层：细纹理有几个像素宽，
                        // 在 1/4 尺度上还看得出来。门槛放到 thr*1.3，
                        // 让"看得见但很淡"的远处纹理也能被提起来。
                        float am = fabsf(hm) - thr * 1.20f;
                        if (am > 0.f) {
                            // 中尺度层在硬边上收手：这一层半径大，过冲会拖出十几像素的光边。
                            const float rngM = std::max(std::max(l0, l1), std::max(l2, l3))
                                             - std::min(std::min(l0, l1), std::min(l2, l3));
                            const float edgeM = clampf(rngM / 0.22f, 0.f, 1.f);
                            float dmid = copysignf(am, hm) * amt * 0.48f * lw * (1.f - 0.75f * edgeM);
                            if (dmid > 0.06f) dmid = 0.06f;
                            if (dmid < -0.06f) dmid = -0.06f;
                            detail += dmid;
                        }
                    }
                    // 强边缘附近：细层钳制收紧（0.11 → 0.05），
                    // 以前这里给到 28 级，硬边上就是一道白线。
                    const float rng = mx - mn;
                    const float edgeW = clampf(rng / 0.22f, 0.f, 1.f);
                    if (!smallFar.empty()) {
                        const float fsx = clampf((x + 0.5f) * 0.0625f - 0.5f, 0.f, fw - 1.001f);
                        const float fsy = clampf((y + 0.5f) * 0.0625f - 0.5f, 0.f, fh - 1.001f);
                        const float lb = bilin_f(smallFar, fw, fh, fsx, fsy);
                        const float hf = luma[i] - lb;
                        float af = fabsf(hf) - thr * 1.7f;
                        if (af > 0.f) {
                            // 纹理门：局部反差落在"细碎纹理"的区间时才是远景，
                            // 极平坦处（纯墙面/天空）不加，真边缘交给 edgeW 收。
                            const float texW = clampf((rng - 0.010f) / 0.05f, 0.f, 1.f)
                                             * (1.f - clampf((rng - 0.20f) / 0.12f, 0.f, 1.f));
                            float dfar = copysignf(af, hf) * amt * (0.98f + 0.58f * texW) * (1.f - 0.85f * edgeW);
                            float fcap = 0.048f + 0.028f * texW;
                            if (dfar > fcap) dfar = fcap;
                            if (dfar < -fcap) dfar = -fcap;
                            detail += dfar;
                        }
                    }
                    // 允许的加强量：跟局部反差成正比（平坦区按比例也就小），
                    // 再乘一个随边缘强度下降的系数——这正是"远景能提、硬边不出白线"。
                    float cap = (0.010f + 0.62f * rng) * (1.f - 0.78f * edgeW);
                    if (cap > 0.085f) cap = 0.085f;
                    if (cap < 0.004f) cap = 0.004f;
                    if (detail > cap) detail = cap;
                    if (detail < -cap) detail = -cap;
                    // 终极防线：结果不许越过邻域极值太多。
                    // 光晕的本质就是"加完之后比周围最亮还亮"，直接把它夹回邻域范围，
                    // 白边/黑边从构造上就不可能出现——这样前面才敢把增益开大。
                    // 只在"真边缘"上启用：平坦区的细纹理本来就贴着邻域极值，
                    // 一夹就把细节按死（远景 RMS 会从 1.70 掉到 1.30），
                    // 而那里的加锐根本不会产生光晕。
                    if (edgeW > 0.55f) {
                        const float allow = 0.006f + 0.05f * rng;
                        float nv = luma[i] + detail;
                        const float lo2 = mn - allow, hi2 = mx + allow;
                        if (nv > hi2) nv = hi2;
                        if (nv < lo2) nv = lo2;
                        detail = nv - luma[i];
                    }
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
    static void cache_linear(const uint16_t *src, int w, int h, bool fromYuv = true) {
        std::lock_guard<std::mutex> lock(gLock);
        size_t n = (size_t) w * h * 3;
        if (!gLinear.data) gLinear.data = (uint16_t *) malloc(n * sizeof(uint16_t));
        if (gLinear.data) {
            memcpy(gLinear.data, src, n * sizeof(uint16_t));
            gLinear.width = w;
            gLinear.height = h;
            gLinear.fromYuv = fromYuv;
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
            cache_linear(lin.data(), w, h, false);
            std::lock_guard<std::mutex> lock(gLock);
            gLinear.whiteLevel = 65535;
        }
        return true;
    }

    void histogram(const uint8_t *rgba, int w, int h, int32_t *bins) {
        histogram_rect(rgba, w, h, 0, 0, w, h, bins);
    }

    void histogram_rect(const uint8_t *rgba, int w, int h,
                        int rx, int ry, int rw, int rh, int32_t *bins) {
        memset(bins, 0, sizeof(int32_t) * 1024);
        if (rx < 0) rx = 0;
        if (ry < 0) ry = 0;
        if (rx + rw > w) rw = w - rx;
        if (ry + rh > h) rh = h - ry;
        if (rw <= 0 || rh <= 0) return;
        for (int y = ry; y < ry + rh; ++y) {
            const uint8_t *p = rgba + ((size_t) y * w + rx) * 4;
            for (int x = 0; x < rw; ++x) {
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

    void set_dng_meta(int orientation, double exposureSec, int iso, const char *model) {
        std::lock_guard<std::mutex> lock(gLock);
        gLinear.orientation = orientation > 0 ? orientation : 1;
        gLinear.exposureSec = exposureSec;
        gLinear.iso = iso;
        gLinear.cameraModel = model ? model : "";
    }

    // 只记下画幅，真正的裁切在写盘时算——那时方向码才刚由 set_dng_meta 写进 gLinear，
    // 而方向码决定这里该不该把宽高倒过来（竖拍时 640x480 显示出来是 480x640）。
    static float gCropAspect = 0.f;
    static void apply_dng_crop_locked() {
        const float aspect = gCropAspect;
        gLinear.cropW = 0; gLinear.cropH = 0;
        gLinear.cropX = 0; gLinear.cropY = 0;
        if (aspect <= 0.01f) return;
        const int w = gLinear.width, h = gLinear.height;
        if (w < 8 || h < 8) return;
        // DNG 里的像素还停在传感器方向，而 UI 的画幅是"拿在手里看到的"方向：
        // 方向码 6/8 时两者宽高互换，比例取倒数。
        const bool rot = (gLinear.orientation == 6 || gLinear.orientation == 8);
        const float a = rot ? (1.f / aspect) : aspect;
        int cx = 0, cy = 0, cw = w, ch = h;
        const float cur = (float) w / (float) h;
        if (cur > a + 1e-4f) {
            cw = (int) std::lround((float) h * a);
            if (cw < 2) cw = 2;
            if (cw > w) cw = w;
            cx = (w - cw) / 2;
        } else if (cur < a - 1e-4f) {
            ch = (int) std::lround((float) w / a);
            if (ch < 2) ch = 2;
            if (ch > h) ch = h;
            cy = (h - ch) / 2;
        }
        // 偶数对齐：多数解码器对奇数尺寸的 LinearRaw 会直接判非法
        cw &= ~1; ch &= ~1; cx &= ~1; cy &= ~1;
        if (cw < 2 || ch < 2) return;
        gLinear.cropX = cx; gLinear.cropY = cy;
        gLinear.cropW = cw; gLinear.cropH = ch;
    }

    void set_dng_crop(float aspect) { gCropAspect = aspect; }

    bool write_dng_cached(const char *path) {
        std::lock_guard<std::mutex> lock(gLock);
        if (!gLinear.data) return false;
        apply_dng_crop_locked();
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
            // 运动掩膜：以 1/4 分辨率的格子为单位记"这一格本帧动没动"，
            // 动过的格子本帧不参与累加，等 finish 时按实际参与帧数归一。
            std::vector<uint16_t> cnt;
            int qw = 0, qh = 0;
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
        // 某个整数位移下的平均绝对差，用来给亚像素做抛物线拟合
        static long sad_at(const std::vector<uint8_t> &ref, const std::vector<uint8_t> &cur,
                           int hw, int hh, int range, int dx, int dy) {
            long sad = 0; int cnt = 0;
            for (int y = range; y < hh - range; y += 2) {
                const uint8_t *a = ref.data() + (size_t) y * hw;
                const uint8_t *b = cur.data() + (size_t) (y + dy) * hw;
                for (int x = range; x < hw - range; x += 2) {
                    int v = (int) a[x] - (int) b[x + dx];
                    sad += v < 0 ? -v : v;
                    cnt++;
                }
            }
            return cnt ? sad * 100 / cnt : -1;
        }

        static void best_shift(const std::vector<uint8_t> &ref, const std::vector<uint8_t> &cur,
                               int hw, int hh, int range, float &bx, float &by) {
            int ibx = 0, iby = 0;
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
                    if (best < 0 || sc < best) { best = sc; ibx = dx; iby = dy; }
                }
            }
            // 在粗结果周围再走一遍 ±1
            int cx = ibx, cy = iby;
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
                    if (sc < best) { best = sc; ibx = dx; iby = dy; }
                }
            }
            // 整数对齐只能到 1 像素，手持抖动绝大多数落在半像素内，留着这半个像素
            // 的残差，堆栈就会把细纹理糊成两层。对 SAD 曲面做抛物线插值补出小数位。
            bx = (float) ibx; by = (float) iby;
            const long s0 = sad_at(ref, cur, hw, hh, range, ibx, iby);
            if (s0 > 0) {
                if (ibx - 1 >= -range && ibx + 1 <= range) {
                    const long sm = sad_at(ref, cur, hw, hh, range, ibx - 1, iby);
                    const long sp = sad_at(ref, cur, hw, hh, range, ibx + 1, iby);
                    const double den = (double) sm - 2.0 * s0 + (double) sp;
                    if (sm > 0 && sp > 0 && den > 1e-6)
                        bx += (float) clampf((float) (0.5 * ((double) sm - (double) sp) / den), -0.5f, 0.5f);
                }
                if (iby - 1 >= -range && iby + 1 <= range) {
                    const long sm = sad_at(ref, cur, hw, hh, range, ibx, iby - 1);
                    const long sp = sad_at(ref, cur, hw, hh, range, ibx, iby + 1);
                    const double den = (double) sm - 2.0 * s0 + (double) sp;
                    if (sm > 0 && sp > 0 && den > 1e-6)
                        by += (float) clampf((float) (0.5 * ((double) sm - (double) sp) / den), -0.5f, 0.5f);
                }
            }
        }
    }

        // ---- 相似变换对齐（平移 + 旋转 + 缩放）----
        // 纯平移在转手腕、前后挪时会留下错位。这里用金字塔 LK 估一个
        // 4 参数相似变换：q = A·(p−c) + c + t，A = [[1+a, −b], [b, 1+a]]。
        struct Sim {
            float a = 0.f, b = 0.f, tx = 0.f, ty = 0.f;
            bool ok = false;
        };

        static void down2(const std::vector<uint8_t> &in, int w, int h,
                          std::vector<uint8_t> &out, int &ow, int &oh) {
            ow = w / 2;
            oh = h / 2;
            if (ow < 8 || oh < 8) { ow = 0; oh = 0; return; }
            out.resize((size_t) ow * oh);
            for (int y = 0; y < oh; ++y) {
                const uint8_t *r0 = in.data() + (size_t) (y * 2) * w;
                const uint8_t *r1 = in.data() + (size_t) (y * 2 + 1) * w;
                uint8_t *o = out.data() + (size_t) y * ow;
                for (int x = 0; x < ow; ++x) {
                    o[x] = (uint8_t) ((r0[x * 2] + r0[x * 2 + 1] + r1[x * 2] + r1[x * 2 + 1]) >> 2);
                }
            }
        }

        static inline float bilv(const std::vector<uint8_t> &im, int w, int h, float x, float y) {
            if (x < 0.f) x = 0.f; else if (x > w - 1.001f) x = w - 1.001f;
            if (y < 0.f) y = 0.f; else if (y > h - 1.001f) y = h - 1.001f;
            int x0 = (int) x, y0 = (int) y;
            float fx = x - x0, fy = y - y0;
            const uint8_t *p = im.data() + (size_t) y0 * w + x0;
            float v0 = p[0] * (1.f - fx) + p[1] * fx;
            float v1 = p[w] * (1.f - fx) + p[w + 1] * fx;
            return v0 * (1.f - fy) + v1 * fy;
        }

        static inline float bilp(const uint8_t *base, int stride, float x, float y,
                                 int clampW, int clampH) {
            if (x < 0.f) x = 0.f; else if (x > clampW - 1.001f) x = clampW - 1.001f;
            if (y < 0.f) y = 0.f; else if (y > clampH - 1.001f) y = clampH - 1.001f;
            int x0 = (int) x, y0 = (int) y;
            float fx = x - x0, fy = y - y0;
            const uint8_t *r0 = base + (size_t) y0 * stride + x0;
            const uint8_t *r1 = r0 + stride;
            float v0 = r0[0] * (1.f - fx) + r0[1] * fx;
            float v1 = r1[0] * (1.f - fx) + r1[1] * fx;
            return v0 * (1.f - fy) + v1 * fy;
        }

        static bool solve4(float H[4][4], float g[4], float x[4]) {
            float m[4][5];
            for (int i = 0; i < 4; ++i) {
                for (int j = 0; j < 4; ++j) m[i][j] = H[i][j];
                m[i][4] = g[i];
                m[i][i] += 1e-3f;          // 阻尼，避免纹理单一处矩阵病态
            }
            for (int c = 0; c < 4; ++c) {
                int piv = c;
                for (int r = c + 1; r < 4; ++r)
                    if (std::fabs(m[r][c]) > std::fabs(m[piv][c])) piv = r;
                if (std::fabs(m[piv][c]) < 1e-6f) return false;
                if (piv != c) for (int j = 0; j < 5; ++j) std::swap(m[c][j], m[piv][j]);
                const float inv = 1.f / m[c][c];
                for (int j = c; j < 5; ++j) m[c][j] *= inv;
                for (int r = 0; r < 4; ++r) {
                    if (r == c) continue;
                    const float f = m[r][c];
                    if (f == 0.f) continue;
                    for (int j = c; j < 5; ++j) m[r][j] -= f * m[c][j];
                }
            }
            for (int i = 0; i < 4; ++i) x[i] = m[i][4];
            return true;
        }

        // 输入是 1/4 分辨率亮度，输出参数也在该尺度
        static Sim estimate_sim(const std::vector<uint8_t> &ref0,
                                const std::vector<uint8_t> &cur0, int w, int h) {
            Sim s;
            if (w < 32 || h < 32) return s;

            std::vector<uint8_t> rp[3], cp[3];
            int rw[3] = {w, 0, 0}, rh[3] = {h, 0, 0};
            rp[0] = ref0;
            cp[0] = cur0;
            int levels = 1;
            for (int l = 1; l < 3; ++l) {
                int nw = 0, nh = 0, nw2 = 0, nh2 = 0;
                std::vector<uint8_t> tr, tc;
                down2(rp[l - 1], rw[l - 1], rh[l - 1], tr, nw, nh);
                if (nw == 0) break;
                down2(cp[l - 1], rw[l - 1], rh[l - 1], tc, nw2, nh2);
                if (nw2 != nw || nh2 != nh) break;
                rp[l] = std::move(tr);
                cp[l] = std::move(tc);
                rw[l] = nw;
                rh[l] = nh;
                levels = l + 1;
            }

            float a = 0.f, b = 0.f, tx = 0.f, ty = 0.f;
            for (int l = levels - 1; l >= 0; --l) {
                if (l != levels - 1) { tx *= 2.f; ty *= 2.f; }
                const std::vector<uint8_t> &R = rp[l];
                const std::vector<uint8_t> &C = cp[l];
                const int LW = rw[l], LH = rh[l];
                const float cx = LW * 0.5f, cy = LH * 0.5f;
                const int margin = 8;
                const int step = (int) std::max(2.0, std::sqrt((double) LW * LH / 6000.0));
                for (int it = 0; it < 10; ++it) {
                    float H[4][4] = {{0.f}};
                    float g[4] = {0.f, 0.f, 0.f, 0.f};
                    int used = 0;
                    for (int y = margin; y < LH - margin; y += step) {
                        const uint8_t *rrow = R.data() + (size_t) y * LW;
                        for (int x = margin; x < LW - margin; x += step) {
                            const float px = x - cx, py = y - cy;
                            const float qx = (1.f + a) * px - b * py + cx + tx;
                            const float qy = b * px + (1.f + a) * py + cy + ty;
                            if (qx < 1.f || qy < 1.f || qx > LW - 2.f || qy > LH - 2.f) continue;
                            const float ic = bilv(C, LW, LH, qx, qy);
                            const float r = rrow[x] - ic;
                            const float gx = (bilv(C, LW, LH, qx + 1.f, qy) - bilv(C, LW, LH, qx - 1.f, qy)) * 0.5f;
                            const float gy = (bilv(C, LW, LH, qx, qy + 1.f) - bilv(C, LW, LH, qx, qy - 1.f)) * 0.5f;
                            if (std::fabs(gx) + std::fabs(gy) < 2.f) continue;   // 平坦区不给约束
                            const float J[4] = {
                                    -(gx * px + gy * py),      // ∂r/∂a
                                    gx * py - gy * px,         // ∂r/∂b
                                    -gx,                       // ∂r/∂tx
                                    -gy                        // ∂r/∂ty
                            };
                            // Huber 权重，抑制运动物体与高光边缘的离群点
                            const float ar = std::fabs(r);
                            const float wt = ar < 12.f ? 1.f : 12.f / ar;
                            for (int i = 0; i < 4; ++i) {
                                for (int j = 0; j < 4; ++j) H[i][j] += wt * J[i] * J[j];
                                g[i] += wt * J[i] * r;
                            }
                            used++;
                        }
                    }
                    if (used < 200) break;
                    float d[4];
                    if (!solve4(H, g, d)) break;
                    a -= d[0];
                    b -= d[1];
                    tx -= d[2];
                    ty -= d[3];
                    if (std::fabs(d[0]) < 1e-4f && std::fabs(d[1]) < 1e-4f &&
                        std::fabs(d[2]) < 0.02f && std::fabs(d[3]) < 0.02f)
                        break;
                }
            }

            // 离谱就丢掉：宁可只做平移，也不能把画面撕开
            if (std::fabs(a) > 0.22f || std::fabs(b) > 0.22f ||
                std::fabs(tx) > w * 0.25f || std::fabs(ty) > h * 0.25f) {
                return s;
            }
            s.a = a; s.b = b; s.tx = tx; s.ty = ty;
            s.ok = true;
            return s;
        }


        // 双线性取 Y、最近邻取 UV，返回线性化前的 0..1 sRGB
        static inline void sample_yuv(const uint8_t *Y, const uint8_t *U, const uint8_t *V,
                                      int w, int h, int yStride, int uvStride, int uvPix,
                                      float qx, float qy, float o[3]) {
            const float yy = bilp(Y, yStride, qx, qy, w, h);
            int cxp = (int) (qx * 0.5f);
            int cyp = (int) (qy * 0.5f);
            const int cw = w / 2, ch = h / 2;
            if (cxp < 0) cxp = 0; else if (cxp >= cw) cxp = cw - 1;
            if (cyp < 0) cyp = 0; else if (cyp >= ch) cyp = ch - 1;
            const int ui = cxp * uvPix;
            const float u = U[(size_t) cyp * uvStride + ui] - 128.f;
            const float v = V[(size_t) cyp * uvStride + ui] - 128.f;
            o[0] = clampf((yy - 16.f) * 1.164f + 1.793f * v, 0.f, 255.f) / 255.f;
            o[1] = clampf((yy - 16.f) * 1.164f - 0.213f * u - 0.533f * v, 0.f, 255.f) / 255.f;
            o[2] = clampf((yy - 16.f) * 1.164f + 2.112f * u, 0.f, 255.f) / 255.f;
        }

    /** 内存预算：一帧 13MP 的 float 累加器就是 157MB，8 帧的中间量会直接把进程打穿。
     *  这里在分配前做一次硬检查，超预算返回 false，由 Kotlin 侧降级成单帧拍摄。 */
    bool stack_begin(int w, int h) {
        std::lock_guard<std::mutex> lock(gLock);
        if (w <= 0 || h <= 0 || w > 20000 || h > 20000) return false;
        const double accBytes = (double) w * (double) h * 3.0 * sizeof(float);
        if (accBytes > 176.0 * 1024.0 * 1024.0) return false;   // 单次分配上限 176MB
        // 再看一眼系统还剩多少：Android 的 native 堆没有硬上限，真正的失败方式是
        // malloc 拿到 nullptr → vector 直接 abort。宁可提前拒绝，降级成单帧。
        {
            FILE *f = fopen("/proc/meminfo", "r");
            if (f) {
                char line[128];
                long long avail = 0;
                while (fgets(line, sizeof(line), f)) {
                    if (strncmp(line, "MemAvailable:", 13) == 0) {
                        avail = atoll(line + 13) * 1024LL;
                        break;
                    }
                }
                fclose(f);
                // 上一版这里只比 accBytes × 2.2（13MP = 345MB），可管线自己要 463MB，
                // 再加累加器 157MB，真实峰值 620MB。门槛比实际低了一半，
                // 内存紧的机器照样放行，然后在下一次 malloc 上 abort。
                // 现在按"累加器 + 管线峰值（实测 35B/px，留 8% 余量）+ 48MB 富余"算。
                const double pipeBytes = (double) w * (double) h * 38.0;
                const double need = accBytes + pipeBytes + 48.0 * 1024.0 * 1024.0;
                if (avail > 0 && (double) avail < need) return false;
            }
        }
        gStack.w = w;
        gStack.h = h;
        gStack.n = 0;
        gStack.acc.assign((size_t) w * h * 3, 0.f);
        gStack.refLuma.clear();
        gStack.hw = w / 2;
        gStack.hh = h / 2;
        gStack.lastDx = 0;
        gStack.lastDy = 0;
        gStack.qw = w / 4;
        gStack.qh = h / 4;
        gStack.cnt.assign((size_t) gStack.qw * gStack.qh, 0);
        return true;
    }

    void stack_add(const uint8_t *Y, const uint8_t *U, const uint8_t *V,
                   int w, int h, int yStride, int uvStride, int uvPixelStride) {
        std::lock_guard<std::mutex> lock(gLock);
        if ((int) gStack.acc.size() != w * h * 3) return;

        // 第一帧当参考；之后每帧先找平移量，再按位移累加。
        // 不带对齐的时域平均在手持连拍下只会把重影一起平均掉。
        std::vector<uint8_t> curLuma;
        int hw = 0, hh = 0;
        float dx = 0.f, dy = 0.f;      // 全分辨率、带小数的位移
        quarter_luma(Y, w, h, yStride, curLuma, hw, hh);
        float sa = 0.f, sb = 0.f, stx = 0.f, sty = 0.f;
        bool useSim = false;
        if (hw > 0) {
            if (gStack.refLuma.size() != curLuma.size()) {
                gStack.refLuma = curLuma;
                gStack.hw = hw;
                gStack.hh = hh;
            } else {
                best_shift(gStack.refLuma, curLuma, hw, hh, 4, dx, dy);
                dx *= 4.f; dy *= 4.f;                 // 1/4 分辨率 → 全分辨率
                // 在平移结果之上估旋转与缩放；纯平移能覆盖时就不多付双线性的钱
                Sim sim = estimate_sim(gStack.refLuma, curLuma, hw, hh);
                if (sim.ok) {
                    useSim = std::fabs(sim.a) > 0.0015f || std::fabs(sim.b) > 0.0015f;
                    sa = sim.a;
                    sb = sim.b;
                    stx = sim.tx * 4.f;
                    sty = sim.ty * 4.f;
                    if (!useSim) { dx = stx; dy = sty; }
                    else { dx = 0.f; dy = 0.f; }
                }
                gStack.lastDx = (int) std::lround(dx);
                gStack.lastDy = (int) std::lround(dy);
            }
        }

        // 运动掩膜：厂区路上跑车、树梢被风吹，这些地方多帧平均就是重影。
        // 只对"帧间没怎么变"的格子做平均，动过的格子留第一帧的内容。
        const int qw = gStack.qw, qh = gStack.qh;
        static const int kMotionTh = 18;   // 0..255 亮度差，低于此视为噪声抖动
        std::vector<uint8_t> moving;
        if (qw > 0 && qh > 0 && !gStack.refLuma.empty() && gStack.refLuma.size() == curLuma.size()) {
            moving.assign((size_t) qw * qh, 0);
            const float cxq = qw * 0.5f, cyq = qh * 0.5f;
            for (int y = 0; y < qh; ++y) {
                for (int x = 0; x < qw; ++x) {
                    int sx, sy;
                    if (useSim) {
                        const float px = x - cxq, py = y - cyq;
                        sx = (int) std::lround((1.f + sa) * px - sb * py + cxq + stx * 0.25f);
                        sy = (int) std::lround(sb * px + (1.f + sa) * py + cyq + sty * 0.25f);
                    } else {
                        sx = (int) std::lround(x + dx * 0.25f);
                        sy = (int) std::lround(y + dy * 0.25f);
                    }
                    if (sx < 0 || sx >= qw || sy < 0 || sy >= qh) continue;
                    int dv = (int) curLuma[(size_t) sy * qw + sx] - (int) gStack.refLuma[(size_t) y * qw + x];
                    if (dv < 0) dv = -dv;
                    if (dv > kMotionTh) moving[(size_t) y * qw + x] = 1;
                }
            }
        }
        const bool hasMask = !moving.empty();
        const uint8_t *mbase = hasMask ? moving.data() : nullptr;

        const float cx = w * 0.5f, cy = h * 0.5f;
        for (int y = 0; y < h; ++y) {
            float *orow = gStack.acc.data() + (size_t) y * w * 3;
            const uint8_t *mrow = hasMask ? (mbase + (size_t) (y >> 2) * qw) : nullptr;
            if (useSim) {
                const float py = y - cy;
                for (int x = 0; x < w; ++x) {
                    if (mrow && mrow[x >> 2]) continue;
                    const float px = x - cx;
                    const float qx = (1.f + sa) * px - sb * py + cx + stx;
                    const float qy = sb * px + (1.f + sa) * py + cy + sty;
                    float c[3];
                    sample_yuv(Y, U, V, w, h, yStride, uvStride, uvPixelStride, qx, qy, c);
                    orow[x * 3 + 0] += srgb_decode(c[0]);
                    orow[x * 3 + 1] += srgb_decode(c[1]);
                    orow[x * 3 + 2] += srgb_decode(c[2]);
                }
            } else {
                const float fy = y + dy;
                for (int x = 0; x < w; ++x) {
                    if (mrow && mrow[x >> 2]) continue;
                    float c[3];
                    sample_yuv(Y, U, V, w, h, yStride, uvStride, uvPixelStride, x + dx, fy, c);
                    orow[x * 3 + 0] += srgb_decode(c[0]);
                    orow[x * 3 + 1] += srgb_decode(c[1]);
                    orow[x * 3 + 2] += srgb_decode(c[2]);
                }
            }
        }
        // 记下每格真正参与了累加的帧数，finish 时按它归一
        if (qw > 0 && qh > 0 && gStack.cnt.size() == (size_t) qw * qh) {
            if (hasMask) {
                for (size_t i = 0; i < gStack.cnt.size(); ++i)
                    if (!moving[i]) gStack.cnt[i]++;
            } else {
                for (size_t i = 0; i < gStack.cnt.size(); ++i) gStack.cnt[i]++;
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

    // --------------------------------------------------------- 色度降噪
    // 4:2:0 采样出来的色噪是低频大块彩斑，比亮度噪点更扎眼，但它几乎不带
    // 细节信息，可以放心糊。用亮度做引导：亮度差大的邻居不参与，避免把
    // 彩色边缘（红花、蓝衣）一起抹成灰。
    static inline void rgb2ycc(float r, float g, float b, float &y, float &cb, float &cr) {
        y = 0.299f * r + 0.587f * g + 0.114f * b;
        cb = -0.168736f * r - 0.331264f * g + 0.5f * b;
        cr = 0.5f * r - 0.418688f * g - 0.081312f * b;
    }

    static inline void ycc2rgb(float y, float cb, float cr, float &r, float &g, float &b) {
        r = y + 1.402f * cr;
        g = y - 0.344136f * cb - 0.714136f * cr;
        b = y + 1.772f * cb;
    }

    void denoise_pass(uint8_t *rgba, int w, int h, float sigma) {
        if (sigma <= 0.f || w < 3 || h < 3) return;
        std::vector<uint8_t> src((size_t) w * h * 4);
        std::memcpy(src.data(), rgba, src.size());
        const float inv2s2 = 1.f / (2.f * sigma * sigma);
        for (int y = 0; y < h; ++y) {
            const int y0 = y > 0 ? y - 1 : 0;
            const int y1 = y + 1 < h ? y + 1 : h - 1;
            uint8_t *orow = rgba + (size_t) y * w * 4;
            for (int x = 0; x < w; ++x) {
                const int x0 = x > 0 ? x - 1 : 0;
                const int x1 = x + 1 < w ? x + 1 : w - 1;
                const uint8_t *p = src.data() + ((size_t) y * w + x) * 4;
                float py, pcb, pcr;
                rgb2ycc(p[0] / 255.f, p[1] / 255.f, p[2] / 255.f, py, pcb, pcr);
                float scb = 0.f, scr = 0.f, sw = 0.f;
                for (int yy = y0; yy <= y1; ++yy) {
                    const uint8_t *row = src.data() + (size_t) yy * w * 4;
                    for (int xx = x0; xx <= x1; ++xx) {
                        const uint8_t *q = row + (size_t) xx * 4;
                        float qy, qcb, qcr;
                        rgb2ycc(q[0] / 255.f, q[1] / 255.f, q[2] / 255.f, qy, qcb, qcr);
                        const float dy = qy - py;
                        const float wgt = expf(-dy * dy * inv2s2);
                        scb += qcb * wgt;
                        scr += qcr * wgt;
                        sw += wgt;
                    }
                }
                if (sw < 1e-6f) continue;
                const float ncb = scb / sw, ncr = scr / sw;
                float r, g, b;
                ycc2rgb(py, ncb, ncr, r, g, b);
                orow[x * 4 + 0] = (uint8_t) clampf(r * 255.f, 0.f, 255.f);
                orow[x * 4 + 1] = (uint8_t) clampf(g * 255.f, 0.f, 255.f);
                orow[x * 4 + 2] = (uint8_t) clampf(b * 255.f, 0.f, 255.f);
            }
        }
    }

    // 亮度降噪：只在"局部几乎均匀"的地方动。
    // 色度那边是 3×3 双边，亮度一律不动——因为一动就把远处的细纹理一起抹了。
    // 但小底在 ISO 400 以上，亮度噪点会在天空、墙面、雾里堆成一片脏点，
    // 这些地方结构本来就没有，全部抹平最好；而纹理区局部标准差本来就大，
    // 用阈值把它们整体排除，纹理一根不动。
    // 噪声估计：全图水平相邻差的中位数。median|x(i+1)-x(i)| ≈ 0.6745·√2·σ，
    // 于是 σ ≈ 1.0486·median。采样步长 3，13MP 只跑 150 万次比较，1ms 级。
    float estimate_noise(const uint8_t *rgba, int w, int h) {
        std::vector<uint16_t> d;
        d.reserve((size_t) (w / 3) * (h / 3));
        for (int y = 0; y < h; y += 3) {
            const uint8_t *row = rgba + (size_t) y * w * 4;
            for (int x = 0; x + 1 < w; x += 3) {
                const int a = (int) row[x * 4] + row[x * 4 + 1] + row[x * 4 + 2];
                const int b = (int) row[(x + 1) * 4] + row[(x + 1) * 4 + 1] + row[(x + 1) * 4 + 2];
                d.push_back((uint16_t) std::abs(a - b));
            }
        }
        if (d.empty()) return 0.f;
        const size_t mid = d.size() / 2;
        std::nth_element(d.begin(), d.begin() + mid, d.end());
        // 三通道之和的差，再除以 3 折回单通道量级
        return (float) d[mid] / 3.f * 1.0486f / 255.f;
    }

    // 亮度降噪：只在"局部几乎均匀"的地方动。
    // 色度那边是 3×3 双边，亮度一律不动——一动就把远处的细纹理一起抹了。
    // 但小底在 ISO 400 以上，亮度噪点会在天空、墙面、雾里堆成一片脏点，
    // 这些地方结构本来就没有，抹平最好；有结构的地方整块放过，纹理一根不动。
    // 判定阈值不写死，按本帧实测噪声给（2 倍 σ），ISO 越高放行越多，
    // 低 ISO 时几乎不触发。
    void denoise_luma(uint8_t *rgba, int w, int h, float k, float noise) {
        if (k <= 0.001f || w < 5 || h < 5 || noise < 0.004f) return;
        std::vector<uint8_t> src((size_t) w * h * 4);
        std::memcpy(src.data(), rgba, src.size());
        const float flatThr = noise * (1.2f + 0.6f * k);   // 1.2σ–1.8σ
        const float sig = noise * (0.9f + 0.7f * k);
        const float inv2s2 = 1.f / (2.f * sig * sig);
        const int R = k > 0.5f ? 3 : 2;
        for (int y = 0; y < h; ++y) {
            const int y0 = y > 0 ? y - 1 : 0, y1 = y + 1 < h ? y + 1 : h - 1;
            uint8_t *orow = rgba + (size_t) y * w * 4;
            for (int x = 0; x < w; ++x) {
                const uint8_t *p = src.data() + ((size_t) y * w + x) * 4;
                const float pl = (0.299f * p[0] + 0.587f * p[1] + 0.114f * p[2]) * (1.f / 255.f);
                float m = 0.f, m2 = 0.f;
                for (int yy = y0; yy <= y1; ++yy) {
                    const uint8_t *row = src.data() + (size_t) yy * w * 4;
                    for (int xx = (x > 0 ? x - 1 : 0); xx <= (x + 1 < w ? x + 1 : w - 1); ++xx) {
                        const uint8_t *q = row + (size_t) xx * 4;
                        const float l = (0.299f * q[0] + 0.587f * q[1] + 0.114f * q[2]) * (1.f / 255.f);
                        m += l; m2 += l * l;
                    }
                }
                m /= 9.f; m2 /= 9.f;
                const float sd = std::sqrt(std::max(0.f, m2 - m * m));
                if (sd > flatThr) continue;   // 有结构，整块放过
                float sl = 0.f, sw = 0.f;
                for (int yy = std::max(0, y - R); yy <= std::min(h - 1, y + R); ++yy) {
                    const uint8_t *row = src.data() + (size_t) yy * w * 4;
                    for (int xx = std::max(0, x - R); xx <= std::min(w - 1, x + R); ++xx) {
                        const uint8_t *q = row + (size_t) xx * 4;
                        const float l = (0.299f * q[0] + 0.587f * q[1] + 0.114f * q[2]) * (1.f / 255.f);
                        const float d = l - pl;
                        const float wgt = expf(-d * d * inv2s2);
                        sl += l * wgt; sw += wgt;
                    }
                }
                if (sw < 1e-6f) continue;
                const int dl = (int) std::lround((sl / sw - pl) * 255.f * k);
                if (dl == 0) continue;
                int rr = p[0] + dl, gg = p[1] + dl, bb = p[2] + dl;
                orow[x * 4 + 0] = (uint8_t) (rr < 0 ? 0 : (rr > 255 ? 255 : rr));
                orow[x * 4 + 1] = (uint8_t) (gg < 0 ? 0 : (gg > 255 ? 255 : gg));
                orow[x * 4 + 2] = (uint8_t) (bb < 0 ? 0 : (bb > 255 ? 255 : bb));
            }
        }
    }

    bool denoise_apply(uint8_t *rgba, int w, int h, float strength) {
        std::lock_guard<std::mutex> lock(gLock);
        if (!rgba || strength <= 0.001f) return false;
        const float k = strength > 1.f ? 1.f : strength;
        // 强度换 sigma：越强越容许亮度差大的邻居参与，色块抹得越平
        const float sigma = 0.012f + 0.075f * k;
        denoise_pass(rgba, w, h, sigma);
        if (k > 0.6f) denoise_pass(rgba, w, h, sigma);
        denoise_luma(rgba, w, h, k, estimate_noise(rgba, w, h));
        return true;
    }

    // ------------------------------------------------------- 单摄分层虚化
    // 没有深度图，只有肤色掩膜 + 圆盘采样。边缘一定会破，所以强度可调、
    // 混合上限压到 0.92，宁可虚化不够也不出"贴纸感"。
    static inline float smoothstep01(float e0, float e1, float x) {
        float t = (x - e0) / (e1 - e0);
        t = t < 0.f ? 0.f : (t > 1.f ? 1.f : t);
        return t * t * (3.f - 2.f * t);
    }

    // 肤色概率：给的是一个软值，不是 0/1 的硬判定。
    // 硬判定会在脸颊与背景之间拉出一条刀切边，虚化权重跟着台阶跳变，
    // 出片就是"脸边上糊一圈、再外面一圈清楚的块"。
    static inline float skin_prob(float r, float g, float b) {
        const float y = 0.299f * r + 0.587f * g + 0.114f * b;
        const float cb = -0.168736f * r - 0.331264f * g + 0.5f * b + 0.5f;
        const float cr = 0.5f * r - 0.418688f * g - 0.081312f * b + 0.5f;
        float dcb = (cb - 0.400f) / 0.115f;
        float dcr = (cr - 0.600f) / 0.095f;
        const float d = dcb * dcb + dcr * dcr;
        float chroma = 1.f - smoothstep01(0.55f, 1.15f, d);
        float luma = smoothstep01(0.09f, 0.15f, y) * (1.f - smoothstep01(0.90f, 0.98f, y));
        return chroma * luma;
    }

    // 人像磨皮（成片方向）——预览里那套 shader 只管取景，成片以前完全没做。
    // 预览是 720p，镜头里毛孔本来就看不清；成片 13MP 上，痘印、色块、油光都是
    // 5–15px 的低频，必须按真实尺度抹，否则"看不见"和"抹掉了"是两回事。
    // 做法：全分辨率算细节，低频在 1/2 分辨率上用大核盒式拿（省 3/4 内存），
    // 再放大回来，只把"低中频"这一段按肤色权重收掉，高频原样留着。
    // 保护项是细节落差：眉毛、睫毛、唇线、鼻翼、发丝本来就有落差，一律不动。
    bool beauty_apply(uint8_t *rgba, int w, int h, float strength) {
        std::lock_guard<std::mutex> lock(gLock);
        if (!rgba || strength <= 0.01f || w < 64 || h < 64) return false;
        const float k0 = clampf(strength, 0.f, 1.f);
        const int hw = (w + 1) / 2, hh = (h + 1) / 2;
        const size_t hn = (size_t) hw * hh;
        if (hn < 4096) return false;

        std::vector<float> sY(hn), sCb(hn), sCr(hn), bY, bCb, bCr;
        for (int y = 0; y < hh; ++y) {
            const int y0 = std::min(h - 1, y * 2), y1 = std::min(h - 1, y0 + 1);
            for (int x = 0; x < hw; ++x) {
                const int x0 = std::min(w - 1, x * 2), x1 = std::min(w - 1, x0 + 1);
                const uint8_t *p0 = rgba + ((size_t) y0 * w + x0) * 4;
                const uint8_t *p1 = rgba + ((size_t) y0 * w + x1) * 4;
                const uint8_t *p2 = rgba + ((size_t) y1 * w + x0) * 4;
                const uint8_t *p3 = rgba + ((size_t) y1 * w + x1) * 4;
                const float r = (p0[0] + p1[0] + p2[0] + p3[0]) * 0.25f;
                const float g = (p0[1] + p1[1] + p2[1] + p3[1]) * 0.25f;
                const float b = (p0[2] + p1[2] + p2[2] + p3[2]) * 0.25f;
                const size_t i = (size_t) y * hw + x;
                sY[i] = 0.299f * r + 0.587f * g + 0.114f * b;
                sCb[i] = -0.1687f * r - 0.3313f * g + 0.5f * b + 128.f;
                sCr[i] = 0.5f * r - 0.4187f * g - 0.0813f * b + 128.f;
            }
        }
        // 半径跟图走：短边 1.2%，13MP 上约 4–5 个半幅像素（≈ 8–10 全幅像素），
        // 正好盖住痘印与色块，又不至于把鼻影、法令纹一起推平。
        const int rb = std::max(3, (int) std::lround(std::min(hw, hh) * 0.012f));
        box_mean_1(sY, hw, hh, rb, bY);
        box_mean_1(sCb, hw, hh, rb, bCb);
        box_mean_1(sCr, hw, hh, rb, bCr);
        std::vector<float>().swap(sY);
        std::vector<float>().swap(sCb);
        std::vector<float>().swap(sCr);

        // 逐行独立，直接按行带并行：13MP 上单线程 632ms，四线程能砍掉六成。
        // 每个线程只写自己那一带的行，读的是相邻行（opencv 式共享读），没有写冲突。
        const int pparts = oc_worker_count(w * h);
        oc_parallel_lines(h, pparts, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t *row = rgba + (size_t) y * w * 4;
            const float sy = (y + 0.5f) * 0.5f - 0.25f;
            for (int x = 0; x < w; ++x) {
                const uint8_t *p = row + (size_t) x * 4;
                const float r = p[0], g = p[1], b = p[2];
                const float yv = 0.299f * r + 0.587f * g + 0.114f * b;
                const float cb = -0.1687f * r - 0.3313f * g + 0.5f * b + 128.f;
                const float cr = 0.5f * r - 0.4187f * g - 0.0813f * b + 128.f;
                const float sx = (x + 0.5f) * 0.5f - 0.25f;
                const float B = bilin_f(bY, hw, hh, sx, sy);
                const float dy = yv - B;
                // 保护项看的是"陡不陡"，不是"差多少"。眉毛、唇线、发丝是 1–3px 的陡坎，
                // 痘印是 8–15px 的缓坡：拿大尺度落差当保护，缓坡也会被整段放过（第一版就栽在这）。
                const int xl = x > 0 ? x - 1 : 0, xr = x < w - 1 ? x + 1 : w - 1;
                const int yu = y > 0 ? y - 1 : 0, yd = y < h - 1 ? y + 1 : h - 1;
                const uint8_t *pl = row + (size_t) xl * 4, *pr = row + (size_t) xr * 4;
                const uint8_t *pu = rgba + ((size_t) yu * w + x) * 4, *pd = rgba + ((size_t) yd * w + x) * 4;
                const float lx = std::fabs((0.299f * pr[0] + 0.587f * pr[1] + 0.114f * pr[2])
                                         - (0.299f * pl[0] + 0.587f * pl[1] + 0.114f * pl[2]));
                const float ly = std::fabs((0.299f * pd[0] + 0.587f * pd[1] + 0.114f * pd[2])
                                         - (0.299f * pu[0] + 0.587f * pu[1] + 0.114f * pu[2]));
                const float protect = smoothstep01(17.f, 46.f, lx + ly);   // 孔隙只有几级梯度，真边缘是几十上百级
                // 亮度带：太暗是头发眉毛、太亮是反光，都不参与
                const float band = smoothstep01(0.22f, 0.30f, yv / 255.f) * (1.f - smoothstep01(0.82f, 0.92f, yv / 255.f));
                const float skin = skin_prob(r / 255.f, g / 255.f, b / 255.f);
                const float kk = std::min(1.f, k0 * 1.25f) * skin * band * (1.f - protect);  // 0.4 档也有明显效果，1.0 收得住
                if (kk <= 0.004f) continue;
                const float Bcb = bilin_f(bCb, hw, hh, sx, sy);
                const float Bcr = bilin_f(bCr, hw, hh, sx, sy);
                const float ny = yv - dy * kk * 0.90f;
                const float ncb = cb - (cb - Bcb) * kk * 0.70f;
                const float ncr = cr - (cr - Bcr) * kk * 0.70f;
                const float rr = ny + 1.402f * (ncr - 128.f);
                const float gg = ny - 0.344f * (ncb - 128.f) - 0.714f * (ncr - 128.f);
                const float bb = ny + 1.772f * (ncb - 128.f);
                row[x * 4 + 0] = (uint8_t) clampf(rr, 0.f, 255.f);
                row[x * 4 + 1] = (uint8_t) clampf(gg, 0.f, 255.f);
                row[x * 4 + 2] = (uint8_t) clampf(bb, 0.f, 255.f);
            }
        }
        });
        return true;
    }

    // 人像虚化 v3
    // 旧版三个毛病：①权重图固定 1/4 分辨率，13MP 上一格 4px，发丝只有 1–2px，
    // 插值后权重变成一条 4px 宽的带，出片就是"块状"；②16 个环点从整幅图上取，
    // 前景像素被一起平均进背景，主体边缘必然拖一圈灰边；③点采样稀疏，
    // 亮处留笔触、斜边留星芒。
    // 现在：掩膜按图给 1/2 或 1/3 分辨率 + 引导滤波；背景用 α 归一化卷积
    // （只在背景像素上取平均，前景一像素都不许渗进来）；两遍盒式近似高斯，
    // 亮点自然摊成柔斑，不再有笔触。
    bool bokeh_apply(uint8_t *rgba, int w, int h, float strength) {
        std::lock_guard<std::mutex> lock(gLock);
        if (!rgba || strength <= 0.001f || w < 32 || h < 32) return false;
        const float k = strength > 1.f ? 1.f : strength;
        // 半径是短边的 0.25%–1.35%，跟真实镜头的弥散圆一样随开孔线性长。
        int R = (int) std::lround((double) std::min(w, h) * (0.0025 + 0.011 * k));
        if (R < 3) R = 3;

        std::vector<uint8_t> src((size_t) w * h * 4);
        std::memcpy(src.data(), rgba, src.size());

        const int S = ((long long) w * h <= 6000000LL) ? 2 : 3;
        const int hw = (w + S - 1) / S, hh = (h + S - 1) / S;
        const size_t hn = (size_t) hw * hh;
        if (hn < 64) return false;

        // 掩膜：块平均的亮度 + 肤色概率 + 细节保护
        std::vector<float> a(hn), g(hn), base;
        for (int y = 0; y < hh; ++y) {
            for (int x = 0; x < hw; ++x) {
                float sr = 0, sg = 0, sb = 0, sc = 0;
                const int y1 = std::min(h, (y + 1) * S), x1 = std::min(w, (x + 1) * S);
                for (int sy = y * S; sy < y1; ++sy) {
                    const uint8_t *row = src.data() + (size_t) sy * w * 4;
                    for (int sx = x * S; sx < x1; ++sx) {
                        const uint8_t *p = row + (size_t) sx * 4;
                        sr += p[0]; sg += p[1]; sb += p[2]; sc += 1.f;
                    }
                }
                const size_t i = (size_t) y * hw + x;
                const float nr = sr / sc, ng = sg / sc, nb = sb / sc;
                g[i] = (0.299f * nr + 0.587f * ng + 0.114f * nb) * (1.f / 255.f);
                const float sp = skin_prob(nr / 255.f, ng / 255.f, nb / 255.f);
                // 先存肤色概率，等拿到细节图再合并（省一个数组）
                a[i] = sp;
            }
        }
        const int rHalf = std::max(2, R / S);
        box_mean_1(g, hw, hh, rHalf, base);
        // 细节保护只能长在"人"这一圈上。旧版把纹理保护铺满全图，
        // 结果背景本身的花纹把 alpha 压到 0.1，虚化等于没做（背景高频一点没降）。
        // 先把肤色掩膜膨胀成一圈"主体带"，只在带内才认细结构。
        std::vector<float> sd;
        {
            const int rs = std::max(4, (int) std::lround(std::min(hw, hh) * 0.035));
            box_mean_1(a, hw, hh, rs, sd);
        }
        for (size_t i = 0; i < a.size(); ++i) {
            const float subject = smoothstep01(0.03f, 0.16f, sd[i]);
            const float det = std::fabs(g[i] - base[i]);
            const float protect = 0.85f * subject * smoothstep01(0.030f, 0.100f, det);
            const float keep = a[i] > protect ? a[i] : protect;
            a[i] = k * (1.f - keep);
        }
        std::vector<float>().swap(base);
        std::vector<float>().swap(sd);

        // 引导滤波精化：平坦处抹匀，真正的前后景分界跟着亮度边走
        {
            const int r = 3;
            const float eps = 0.0025f;
            std::vector<float> mI, mP, mII, mIP;
            box_mean_1(g, hw, hh, r, mI);
            box_mean_1(a, hw, hh, r, mP);
            std::vector<float> tmp(hn);
            for (size_t i = 0; i < hn; ++i) tmp[i] = g[i] * g[i];
            box_mean_1(tmp, hw, hh, r, mII);
            for (size_t i = 0; i < hn; ++i) tmp[i] = g[i] * a[i];
            box_mean_1(tmp, hw, hh, r, mIP);
            std::vector<float>().swap(tmp);
            std::vector<float> va(hn), vb(hn);
            for (size_t i = 0; i < hn; ++i) {
                const float var = mII[i] - mI[i] * mI[i];
                const float cov = mIP[i] - mI[i] * mP[i];
                va[i] = cov / (var + eps);
                vb[i] = mP[i] - va[i] * mI[i];
            }
            std::vector<float>().swap(mII);
            std::vector<float>().swap(mIP);
            std::vector<float>().swap(mP);
            std::vector<float> mA, mB;
            box_mean_1(va, hw, hh, r, mA);
            box_mean_1(vb, hw, hh, r, mB);
            std::vector<float>().swap(va);
            std::vector<float>().swap(vb);
            for (size_t i = 0; i < hn; ++i) {
                float v = mA[i] * g[i] + mB[i];
                a[i] = v < 0.f ? 0.f : (v > k ? k : v);
            }
            std::vector<float>().swap(mA);
            std::vector<float>().swap(mB);
            std::vector<float>().swap(mI);
        }
        std::vector<float>().swap(g);

        // 背景卷积：分子带颜色 × 背景权重，分母单独卷一遍。
        // 权重为 0 的前景像素在除回来时被抹掉，主体的亮边不会渗进背景。
        std::vector<float> nr(hn), ng(hn), nb(hn), nw(hn);
        for (int y = 0; y < hh; ++y) {
            for (int x = 0; x < hw; ++x) {
                float sr = 0, sg = 0, sb = 0, sc = 0;
                const int y1 = std::min(h, (y + 1) * S), x1 = std::min(w, (x + 1) * S);
                for (int sy = y * S; sy < y1; ++sy) {
                    const uint8_t *row = src.data() + (size_t) sy * w * 4;
                    for (int sx = x * S; sx < x1; ++sx) {
                        const uint8_t *p = row + (size_t) sx * 4;
                        sr += p[0]; sg += p[1]; sb += p[2]; sc += 1.f;
                    }
                }
                const size_t i = (size_t) y * hw + x;
                // 背景权重：前景越强越不参与。留 0.03 的下限，避免纯前景处除零。
                const float bw = clampf(1.f - a[i], 0.03f, 1.f);
                nr[i] = sr / sc * bw;
                ng[i] = sg / sc * bw;
                nb[i] = sb / sc * bw;
                nw[i] = bw;
            }
        }
        const int rb = std::max(1, (int) std::lround(R / (double) S * 0.80));
        std::vector<float> t(hn);
        for (int pass = 0; pass < 2; ++pass) {
            box_mean_1(nr, hw, hh, rb, t); std::vector<float>().swap(nr); nr.swap(t);
            box_mean_1(ng, hw, hh, rb, t); std::vector<float>().swap(ng); ng.swap(t);
            box_mean_1(nb, hw, hh, rb, t); std::vector<float>().swap(nb); nb.swap(t);
            box_mean_1(nw, hw, hh, rb, t); std::vector<float>().swap(nw); nw.swap(t);
        }

        auto alpha_at = [&](int x, int y) -> float {
            const float inv_s = 1.f / (float) S;
            const float fx = (x + 0.5f) * inv_s - 0.5f, fy = (y + 0.5f) * inv_s - 0.5f;
            int x0 = (int) std::floor(fx), y0 = (int) std::floor(fy);
            const float tx = fx - x0, ty = fy - y0;
            if (x0 < 0) x0 = 0;
            if (y0 < 0) y0 = 0;
            const int x1 = std::min(hw - 1, x0 + 1), y1 = std::min(hh - 1, y0 + 1);
            const float a00 = a[(size_t) y0 * hw + x0], a10 = a[(size_t) y0 * hw + x1];
            const float a01 = a[(size_t) y1 * hw + x0], a11 = a[(size_t) y1 * hw + x1];
            return (a00 * (1 - tx) + a10 * tx) * (1 - ty) + (a01 * (1 - tx) + a11 * tx) * ty;
        };
        auto bg_at = [&](const std::vector<float> &v, int x, int y) -> float {
            const float inv_s = 1.f / (float) S;
            const float fx = (x + 0.5f) * inv_s - 0.5f, fy = (y + 0.5f) * inv_s - 0.5f;
            int x0 = (int) std::floor(fx), y0 = (int) std::floor(fy);
            const float tx = fx - x0, ty = fy - y0;
            if (x0 < 0) x0 = 0;
            if (y0 < 0) y0 = 0;
            const int x1 = std::min(hw - 1, x0 + 1), y1 = std::min(hh - 1, y0 + 1);
            const float v00 = v[(size_t) y0 * hw + x0], v10 = v[(size_t) y0 * hw + x1];
            const float v01 = v[(size_t) y1 * hw + x0], v11 = v[(size_t) y1 * hw + x1];
            return (v00 * (1 - tx) + v10 * tx) * (1 - ty) + (v01 * (1 - tx) + v11 * tx) * ty;
        };

        for (int y = 0; y < h; ++y) {
            uint8_t *orow = rgba + (size_t) y * w * 4;
            for (int x = 0; x < w; ++x) {
                const float mw = alpha_at(x, y);
                if (mw <= 0.004f) continue;
                const uint8_t *p = src.data() + ((size_t) y * w + x) * 4;
                const float den = bg_at(nw, x, y);
                if (den <= 0.05f) continue;
                const float inv = 1.f / den;
                const float br = bg_at(nr, x, y) * inv;
                const float bg = bg_at(ng, x, y) * inv;
                const float bb = bg_at(nb, x, y) * inv;
                orow[x * 4 + 0] = (uint8_t) clampf(p[0] + (br - p[0]) * mw, 0.f, 255.f);
                orow[x * 4 + 1] = (uint8_t) clampf(p[1] + (bg - p[1]) * mw, 0.f, 255.f);
                orow[x * 4 + 2] = (uint8_t) clampf(p[2] + (bb - p[2]) * mw, 0.f, 255.f);
            }
        }
        return true;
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

    // 亮度归一：不同曝光的帧直接算 SAD 会把"曝光差"当成"位移"，
    // 先拉到同一均值与标准差，匹配只反映结构。
    static void norm_luma(std::vector<uint8_t> &v) {
        if (v.empty()) return;
        double sum = 0, sum2 = 0;
        for (uint8_t p : v) { sum += p; sum2 += (double) p * p; }
        const double n = (double) v.size();
        const double mean = sum / n;
        double var = sum2 / n - mean * mean;
        if (var < 1.0) var = 1.0;
        const double sd = std::sqrt(var);
        const double k = 48.0 / sd;
        for (uint8_t &p : v) {
            int q = (int) std::lround(128.0 + (p - mean) * k);
            p = (uint8_t) (q < 0 ? 0 : (q > 255 ? 255 : q));
        }
    }

    void hdr_add(const uint8_t *Y, const uint8_t *U, const uint8_t *V,
                 int w, int h, int yStride, int uvStride, int uvPixelStride, float gain) {
        std::lock_guard<std::mutex> lock(gLock);
        if ((int) gHdr.acc.size() != w * h * 3) return;

        std::vector<uint8_t> curLuma;
        int qw = 0, qh = 0;
        float dx = 0.f, dy = 0.f;
        float sa = 0.f, sb = 0.f, stx = 0.f, sty = 0.f;
        bool useSim = false;
        quarter_luma(Y, w, h, yStride, curLuma, qw, qh);
        if (qw > 0) norm_luma(curLuma);
        if (qw > 0) {
            if (gHdr.refLuma.size() != curLuma.size()) {
                gHdr.refLuma = curLuma;
                gHdr.qw = qw;
                gHdr.qh = qh;
            } else {
                best_shift(gHdr.refLuma, curLuma, qw, qh, 4, dx, dy);
                dx *= 4.f; dy *= 4.f;
                Sim sim = estimate_sim(gHdr.refLuma, curLuma, qw, qh);
                if (sim.ok) {
                    useSim = std::fabs(sim.a) > 0.0015f || std::fabs(sim.b) > 0.0015f;
                    sa = sim.a; sb = sim.b;
                    stx = sim.tx * 4.f; sty = sim.ty * 4.f;
                    if (!useSim) { dx = stx; dy = sty; }
                    else { dx = 0.f; dy = 0.f; }
                }
            }
        }

        // 逐帧局部对比度：在 1/4 亮度上算就够了，用来给"纹理清楚的帧"多一点话语权。
        // 对齐后的亚像素偏移不做补偿——位移本来只有几个像素，对比度没有这么精细的意义。
        std::vector<float> cont;
        if (qw > 2 && qh > 2) {
            cont.assign((size_t) qw * qh, 0.f);
            for (int y = 1; y < qh - 1; ++y) {
                for (int x = 1; x < qw - 1; ++x) {
                    const size_t i = (size_t) y * qw + x;
                    const float l = curLuma[i];
                    const float lap = std::fabs(4.f * l - curLuma[i - 1] - curLuma[i + 1]
                                                - curLuma[i - qw] - curLuma[i + qw]);
                    cont[i] = lap > 48.f ? 1.f : lap * (1.f / 48.f);
                }
            }
        }

        const float g = gain <= 0.f ? 1.f : gain;
        const float cx = w * 0.5f, cy = h * 0.5f;
        for (int y = 0; y < h; ++y) {
            float *orow = gHdr.acc.data() + (size_t) y * w * 3;
            float *wrow = gHdr.wsum.data() + (size_t) y * w;
            const float py = y - cy;
            for (int x = 0; x < w; ++x) {
                float c[3];
                if (useSim) {
                    const float px = x - cx;
                    const float qx = (1.f + sa) * px - sb * py + cx + stx;
                    const float qy = sb * px + (1.f + sa) * py + cy + sty;
                    sample_yuv(Y, U, V, w, h, yStride, uvStride, uvPixelStride, qx, qy, c);
                } else {
                    sample_yuv(Y, U, V, w, h, yStride, uvStride, uvPixelStride, x + dx, y + dy, c);
                }
                const float lr = srgb_decode(c[0]) * g;
                const float lg = srgb_decode(c[1]) * g;
                const float lb = srgb_decode(c[2]) * g;
                const float L = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;
                // 钟形权重：0.18 中灰附近最高，0 与 1 两端几乎为 0
                const float t = (L - 0.18f) / 0.30f;
                float wgt = expf(-t * t) + 0.015f;
                // 通道已经贴顶的像素不可信：钟形只是"偏爱中灰"，对 0.99 还留着一点权重，
                // 而 0.99 和 1.00 在 8 位里根本分不出谁裁了。这里直接砍掉，让短曝光帧接手高光。
                if (c[0] > 0.985f || c[1] > 0.985f || c[2] > 0.985f) wgt *= 0.18f;
                // 同一块暗部，亮帧的信噪比高得多；按亮度给一个温和的下限，不把暗帧判死
                wgt *= clampf(L * 20.f, 0.25f, 1.f);
                if (!cont.empty()) {
                    float cq;
                    if (useSim) {
                        const float px = x - cx;
                        const float qx2 = ((1.f + sa) * px - sb * (y - cy) + cx + stx) * 0.25f;
                        const float qy2 = (sb * px + (1.f + sa) * (y - cy) + cy + sty) * 0.25f;
                        cq = bilin_f(cont, qw, qh, qx2, qy2);
                    } else {
                        cq = bilin_f(cont, qw, qh, (x + dx) * 0.25f, (y + dy) * 0.25f);
                    }
                    wgt *= 1.f + 0.9f * cq;
                }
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
        const float invAll = 1.f / (float) gStack.n;
        const int qw = gStack.qw, qh = gStack.qh;
        const bool hasCnt = qw > 0 && qh > 0 && gStack.cnt.size() == (size_t) qw * qh;
        std::vector<uint16_t> lin((size_t) w * h * 3);
        for (int y = 0; y < h; ++y) {
            const uint16_t *crow = hasCnt ? gStack.cnt.data() + (size_t) (y >> 2) * qw : nullptr;
            float *arow = gStack.acc.data() + (size_t) y * w * 3;
            uint16_t *lrow = lin.data() + (size_t) y * w * 3;
            for (int x = 0; x < w; ++x) {
                // 运动格只用到了第一帧，按实际帧数归一就不会被"平均"糊掉
                float inv = invAll;
                if (crow) {
                    const uint16_t c = crow[x >> 2];
                    if (c > 0) inv = 1.f / (float) c;
                }
                const size_t i = (size_t) x * 3;
                lrow[i + 0] = (uint16_t) (clampf(arow[i + 0] * inv, 0.f, 1.f) * 65535.f);
                lrow[i + 1] = (uint16_t) (clampf(arow[i + 1] * inv, 0.f, 1.f) * 65535.f);
                lrow[i + 2] = (uint16_t) (clampf(arow[i + 2] * inv, 0.f, 1.f) * 65535.f);
            }
        }
        run_tail(lin.data(), w, h, tp, rgba);
        if (keepLinear) cache_linear(lin.data(), w, h);
        return true;
    }

} // namespace oc
