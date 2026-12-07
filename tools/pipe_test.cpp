// OptiCore 管线回归测试台（开发机本地跑，不参与 APK 构建）
// 用法：g++ -O2 -std=c++17 -include algorithm -I../app/src/main/cpp pipe_test.cpp \
//        ../app/src/main/cpp/oc_pipeline.cpp ../app/src/main/cpp/oc_dng.cpp -o pipe_test -lm
#include "oc_api.h"
#include "oc_common.h"
#include <cstdio>
#include <cstring>
#include <vector>
#include <cmath>
#include <cstdlib>
#include <algorithm>
using namespace oc;

static void stats(const char *tag, const uint8_t *rgba, int w, int h) {
    long sum = 0; int mn = 255, mx = 0; long dark = 0;
    std::vector<uint8_t> lum((size_t)w*h);
    double satSum = 0;
    for (int i = 0; i < w * h; ++i) {
        int r = rgba[i*4], g = rgba[i*4+1], b = rgba[i*4+2];
        int l = (r*3 + g*6 + b) / 10;
        lum[i] = (uint8_t)l;
        sum += l; if (l < mn) mn = l; if (l > mx) mx = l; if (l < 8) dark++;
        int hi = r > g ? (r > b ? r : b) : (g > b ? g : b);
        int lo = r < g ? (r < b ? r : b) : (g < b ? g : b);
        if (hi > 3) satSum += (double)(hi - lo) / hi;
    }
    std::sort(lum.begin(), lum.end());
    const int p1 = lum[(size_t)(w*h) * 1 / 100];
    const size_t s95 = (size_t)(w*h) * 95 / 100;
    // 饱和度 95 分位：重排太贵，改用直方图近似（0.01 一档）
    int hist[101] = {0};
    for (int i = 0; i < w * h; ++i) {
        int r = rgba[i*4], g = rgba[i*4+1], b = rgba[i*4+2];
        int hi = r > g ? (r > b ? r : b) : (g > b ? g : b);
        int lo = r < g ? (r < b ? r : b) : (g < b ? g : b);
        if (hi > 3) hist[(int)((double)(hi - lo) * 100 / hi)]++;
    }
    int acc = 0, sat95 = 0;
    for (int i = 0; i <= 100; ++i) { acc += hist[i]; if (acc >= (int)s95) { sat95 = i; break; } }
    double n = (double)(w*h);
    printf("%-22s mean=%6.1f min=%3d p1=%3d max=%3d darkR=%.3f sat95=%.2f\n",
           tag, sum/n, mn, p1, mx, dark/n, sat95 / 100.0);
    (void)satSum;
}

int main() {
    const int w = 640, h = 480;
    std::vector<uint8_t> Y(w*h), U(w*h/4), V(w*h/4), rgba(w*h*4);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            float v = (y < h/4) ? 200 + 20*sinf(x*0.05f)
                    : (y < h*0.6f) ? 140 + 30*sinf((x+y)*0.08f)
                    : 90 + 40*sinf(x*0.12f);
            Y[(size_t)y*w+x] = (uint8_t)(v>255?255:(v<16?16:v));
        }
    for (int y = 0; y < h/2; ++y)
        for (int x = 0; x < w/2; ++x) {
            U[(size_t)y*(w/2)+x] = (uint8_t)(118 + 20*sinf(x*0.02f));
            V[(size_t)y*(w/2)+x] = (uint8_t)(140 + 20*cosf(y*0.02f));
        }

    OcTail tp; memset(&tp, 0, sizeof(tp));
    tp.gains[0] = tp.gains[1] = tp.gains[2] = 1.f;
    tp.ccm[0] = tp.ccm[4] = tp.ccm[8] = 1.f;
    tp.exposure = 1.f; tp.contrast = 0.f; tp.saturation = 1.f;
    tp.sharpen = 0.5f; tp.denoise = 0.3f; tp.iso = 400.f;
    tp.shadow = 0.f; tp.haze = 0.f;

    struct Case { const char *name; float haze, shadow, dn, iso; };
    Case cases[] = {
        {"单帧 中性",        0.f,  0.f, 0.3f, 400.f},
        {"单帧 动态70",      0.f,  0.7f, 0.3f, 400.f},
        {"单帧 去雾轻",     0.45f, 0.f, 0.3f, 400.f},
        {"单帧 去雾重",     0.80f, 0.f, 0.3f, 400.f},
        {"单帧 高ISO降噪",   0.f,  0.f, 0.9f, 3200.f},
        {"单帧 全开",       0.80f, 0.7f, 0.9f, 3200.f},
        {"阴天 户外",       0.75f, 0.2f, 0.35f, 200.f},
    };
    for (auto &c : cases) {
        OcTail t = tp;
        t.haze = c.haze; t.shadow = c.shadow; t.denoise = c.dn; t.iso = c.iso;
        bool ok = process_yuv(Y.data(), U.data(), V.data(), w, h, w, w/2, 2, rgba.data(), t, false);
        if (!ok) { printf("%-22s FAILED\n", c.name); continue; }
        stats(c.name, rgba.data(), w, h);
    }

    // 多帧堆栈
    {
        stack_begin(w, h);
        for (int k = 0; k < 3; ++k) stack_add(Y.data(), U.data(), V.data(), w, h, w, w/2, 2);
        OcTail t = tp; t.shadow = 0.f;
        bool ok = stack_finish(rgba.data(), t, false);
        if (ok) stats("多帧堆栈 3F", rgba.data(), w, h); else printf("stack FAILED\n");
    }

    // HDR 包围
    {
        hdr_begin(w, h);
        hdr_add(Y.data(), U.data(), V.data(), w, h, w, w/2, 2, 1.0f);
        hdr_add(Y.data(), U.data(), V.data(), w, h, w, w/2, 2, 0.25f);
        hdr_add(Y.data(), U.data(), V.data(), w, h, w, w/2, 2, 4.0f);
        OcTail t = tp;
        bool ok = hdr_finish(rgba.data(), t, false);
        if (ok) stats("HDR 包围", rgba.data(), w, h); else printf("hdr FAILED\n");
    }

    // 位图后处理：降噪 / 虚化
    {
        OcTail t = tp;
        process_yuv(Y.data(), U.data(), V.data(), w, h, w, w/2, 2, rgba.data(), t, false);
        denoise_apply(rgba.data(), w, h, 0.8f);
        stats("denoise_apply .8", rgba.data(), w, h);
        bokeh_apply(rgba.data(), w, h, 0.8f);
        stats("bokeh_apply .8", rgba.data(), w, h);
    }

    // RAW 十六位入口：合成 Bayer(RGGB)
    {
        int rw = 640, rh = 480;
        std::vector<uint16_t> raw((size_t) rw * rh);
        for (int y = 0; y < rh; ++y)
            for (int x = 0; x < rw; ++x) {
                float base = (y < rh/2) ? 0.55f : 0.30f;
                bool even = ((x & 1) == 0), evenY = ((y & 1) == 0);
                float g = 1.f;
                if (even && evenY) g = 1.0f;            // R
                else if (!even && !evenY) g = 0.7f;     // B
                else g = 0.85f;                         // G
                raw[(size_t)y*rw+x] = (uint16_t)clampf(base * g * 1023.f, 0.f, 1023.f);
            }
        OcTail t = tp;
        bool ok = process_raw(raw.data(), rw, rh, rw*2, 0, 64.f, 1023.f, rgba.data(), t, false);
        if (ok) stats("RAW 直读 RGGB", rgba.data(), rw, rh); else printf("raw FAILED\n");
    }

    // 光晕（halo）专项：竖直硬边界，左侧暗、右侧亮，开大阴影提亮，
    // 看边界附近的暗侧被"渗"亮了多少。数值越接近 0 越好。
    {
        std::vector<uint8_t> y2(w*h), u2(w*h/4), v2(w*h/4), out2(w*h*4);
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x)
                y2[(size_t)y*w+x] = (x < w/2) ? 62 : 210;
        for (size_t i = 0; i < u2.size(); ++i) { u2[i] = 128; v2[i] = 128; }
        OcTail t = tp; t.shadow = 0.7f; t.sharpen = 0.f; t.denoise = 0.f;
        process_yuv(y2.data(), u2.data(), v2.data(), w, h, w, w/2, 2, out2.data(), t, false);
        auto meanBand = [&](int x0, int x1) {
            long s2 = 0; int n2 = 0;
            for (int y = 100; y < 300; ++y)
                for (int x = x0; x < x1; ++x) { s2 += out2[(size_t)y*w*4 + (size_t)x*4]; n2++; }
            return (double)s2 / n2;
        };
        const double nearEdge = meanBand(w/2 - 20, w/2 - 2);
        const double farDark = meanBand(40, 120);
        printf("halo 边界内侧提亮差=%.1f (near=%.1f far=%.1f)\n",
               nearEdge - farDark, nearEdge, farDark);
    }

    // 多帧堆栈手持效果：三帧之间带小数像素的整体漂移（3.6, 2.4 / 7.2, 4.8），
    // 另有一个 40x40 的"车"在动。对齐够准的话，堆栈结果在静态区应该和单帧几乎一样。
    {
        auto base = [](float x, float y) {
            const unsigned hsh = (unsigned)((int)(x / 6) * 73856093) ^ (unsigned)((int)(y / 6) * 19349663);
            const float r = (float)((hsh * 2654435761u) % 1000u) / 1000.f;
            return clampf(60.f + 130.f * r, 16.f, 235.f);
        };
        auto makeFrame = [&](float shx, float shy, int carX, std::vector<uint8_t> &out) {
            out.assign((size_t)w*h, 20);
            for (int y = 0; y < h; ++y)
                for (int x = 0; x < w; ++x) {
                    const float fx = x + shx, fy = y + shy;
                    const int ix = (int)fx, iy = (int)fy;
                    const float ax = fx - ix, ay = fy - iy;
                    float v = base((float)ix, (float)iy) * (1-ax) * (1-ay)
                            + base((float)ix+1, (float)iy) * ax * (1-ay)
                            + base((float)ix, (float)iy+1) * (1-ax) * ay
                            + base((float)ix+1, (float)iy+1) * ax * ay;
                    if (x >= carX && x < carX + 40 && y >= 200 && y < 240) v = 240.f;
                    out[(size_t)y*w+x] = (uint8_t)v;
                }
        };
        std::vector<uint8_t> f0, f1, f2;
        makeFrame(0.f, 0.f, 200, f0);
        makeFrame(3.6f, 2.4f, 240, f1);
        makeFrame(7.2f, 4.8f, 280, f2);
        stack_begin(w, h);
        stack_add(f0.data(), U.data(), V.data(), w, h, w, w/2, 2);
        stack_add(f1.data(), U.data(), V.data(), w, h, w, w/2, 2);
        stack_add(f2.data(), U.data(), V.data(), w, h, w, w/2, 2);
        OcTail t = tp; t.sharpen = 0.f; t.denoise = 0.f; t.shadow = 0.f;
        stack_finish(rgba.data(), t, false);
        std::vector<uint8_t> gray3((size_t)w*h);
        for (int i = 0; i < w*h; ++i) gray3[i] = rgba[i*4];
        std::vector<uint8_t> ref((size_t)w*h*4);
        stack_begin(w, h);
        stack_add(f0.data(), U.data(), V.data(), w, h, w, w/2, 2);
        stack_finish(ref.data(), t, false);
        double diff = 0; long cnt = 0;
        for (int y = 260; y < h - 4; ++y)
            for (int x = 4; x < w - 4; ++x) {
                const int i = y*w + x;
                diff += fabs((double)gray3[i] - ref[i*4]);
                cnt++;
            }
        long ghost = 0;
        for (int y = 260; y < h - 4; ++y)
            for (int x = 4; x < w - 4; ++x) {
                const int i = y*w + x;
                if (fabs((double)gray3[i] - ref[i*4]) > 28) ghost++;
            }
        printf("手持堆栈 亚像素漂移 平均差=%.2f/255 重影像素=%.2f%%\n",
               diff / cnt, 100.0 * ghost / cnt);
    }

    return 0;
}
