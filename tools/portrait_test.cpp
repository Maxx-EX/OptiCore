// OptiCore 人像回归台（开发机本地跑，不参与 APK 构建）
//
// 编译：
//   g++ -O2 -std=c++17 -include algorithm -include array -I../app/src/main/cpp \
//       portrait_test.cpp ../app/src/main/cpp/oc_pipeline.cpp ../app/src/main/cpp/oc_dng.cpp \
//       -o portrait_test -lm -pthread
//
// 三项指标：痘印落差、毛孔高频、大尺度明暗；虚化另测背景高频、主体外一圈亮度、脸部中心。
#include "oc_api.h"
#include "oc_common.h"
#include <cstdio>
#include <cstdlib>
#include <cmath>
#include <random>
#include <vector>
#include <array>
using namespace oc;

static double lumAt(const std::vector<unsigned char> &v, int W, int x, int y) {
    size_t i = ((size_t) y * W + x) * 4;
    return 0.299 * v[i] + 0.587 * v[i + 1] + 0.114 * v[i + 2];
}

int main() {
    // ---------------------------------------------------------- 磨皮
    {
        const int W = 1600, H = 1200;
        std::vector<unsigned char> img((size_t) W * H * 4, 255);
        std::mt19937 rng(7);
        std::vector<std::array<int, 3>> spots;
        for (int i = 0; i < 24; ++i)
            spots.push_back({200 + (i % 6) * 200, 250 + (i / 6) * 250, 4 + (int) (rng() % 4)});
        for (int y = 0; y < H; ++y)
            for (int x = 0; x < W; ++x) {
                const size_t i = ((size_t) y * W + x) * 4;
                float shade = 0.88f + 0.12f * (1.f - (float) y / H) + 0.03f * std::sin(x * 0.006f);
                float blot = 0.f;
                for (auto &s : spots) {
                    float dx = (x - s[0]) / (float) s[2], dy = (y - s[1]) / (float) s[2];
                    blot += 0.078f * std::exp(-(dx * dx + dy * dy) * 0.5f);
                }
                std::normal_distribution<float> n(0, 3.0f);
                float k = (shade - blot) + n(rng) / 255.f;
                img[i + 0] = (unsigned char) clampf(205.f * k, 0.f, 255.f);
                img[i + 1] = (unsigned char) clampf(163.f * k, 0.f, 255.f);
                img[i + 2] = (unsigned char) clampf(143.f * k, 0.f, 255.f);
            }
        std::vector<unsigned char> src = img;
        beauty_apply(img.data(), W, H, 0.6f);

        double before = 0, after = 0;
        for (auto &s : spots) {
            before += lumAt(src, W, s[0] + s[2] * 3, s[1]) - lumAt(src, W, s[0], s[1]);
            after += lumAt(img, W, s[0] + s[2] * 3, s[1]) - lumAt(img, W, s[0], s[1]);
        }
        printf("痘印落差   %.1f -> %.1f 级（抹掉 %.0f%%）\n",
               before / spots.size(), after / spots.size(), 100 * (1 - after / before));

        auto band = [&](const std::vector<unsigned char> &v, int y0) {
            double s = 0; int n = 0;
            for (int y = y0; y < y0 + 100; ++y)
                for (int x = 100; x < W - 100; ++x) { s += lumAt(v, W, x, y); n++; }
            return s / n;
        };
        printf("大尺度明暗 上 %.1f / 下 %.1f -> 上 %.1f / 下 %.1f\n",
               band(src, 60), band(src, H - 160), band(img, 60), band(img, H - 160));

        auto hf = [&](const std::vector<unsigned char> &v) {
            double m = 0, m2 = 0; int n = 0;
            for (int y = 300; y < 500; ++y)
                for (int x = 400; x < 600; ++x) {
                    double l = lumAt(v, W, x, y)
                               - (lumAt(v, W, x - 1, y) + lumAt(v, W, x + 1, y)
                                  + lumAt(v, W, x, y - 1) + lumAt(v, W, x, y + 1)) / 4.0;
                    m += l; m2 += l * l; n++;
                }
            m /= n;
            return std::sqrt(m2 / n - m * m);
        };
        printf("毛孔高频   %.2f -> %.2f（保留 %.0f%%）\n", hf(src), hf(img), 100 * hf(img) / hf(src));
    }

    // ---------------------------------------------------------- 虚化
    {
        const int W = 1600, H = 1200;
        std::vector<unsigned char> img((size_t) W * H * 4, 255);
        const int cx = W / 2, cy = H / 2 + 60, rx = 200, ry = 300;
        std::mt19937 rng(3);
        for (int y = 0; y < H; ++y)
            for (int x = 0; x < W; ++x) {
                const size_t i = ((size_t) y * W + x) * 4;
                float v = 92 + 30.f * std::sin(x * 0.012f) + 16.f * std::sin(y * 0.006f);
                v += 26.f * (((x / 3 + y / 3) % 2) ? 1.f : -1.f) + 8.f * std::sin((x + 3 * y) * 0.45f);
                float dx = (x - W / 4.f) / 24.f, dy = (y - H / 4.f) / 24.f;
                v += 120.f * std::exp(-(dx * dx + dy * dy) * 0.5f);
                img[i + 0] = (unsigned char) clampf(v * 0.85f, 0.f, 255.f);
                img[i + 1] = (unsigned char) clampf(v * 0.95f, 0.f, 255.f);
                img[i + 2] = (unsigned char) clampf(v, 0.f, 255.f);
            }
        for (int y = 0; y < H; ++y)
            for (int x = 0; x < W; ++x) {
                const float ex = (x - cx) / (float) rx, ey = (y - cy) / (float) ry;
                if (ex * ex + ey * ey <= 1.f) {
                    const size_t i = ((size_t) y * W + x) * 4;
                    const float e = ex * ex + ey * ey;
                    if (e > 0.94f) { img[i] = 250; img[i + 1] = 248; img[i + 2] = 245; }
                    else { img[i] = 206; img[i + 1] = 166; img[i + 2] = 148; }
                }
            }
        std::vector<unsigned char> a = img;
        bokeh_apply(img.data(), W, H, 0.85f);

        auto hf = [&](const std::vector<unsigned char> &v, int x0, int y0) {
            double m = 0, m2 = 0; int n = 0;
            for (int y = y0; y < y0 + 160; ++y)
                for (int x = x0; x < x0 + 160; ++x) {
                    double d = lumAt(v, W, x, y)
                               - (lumAt(v, W, x - 1, y) + lumAt(v, W, x + 1, y)
                                  + lumAt(v, W, x, y - 1) + lumAt(v, W, x, y + 1)) / 4.0;
                    m += d; m2 += d * d; n++;
                }
            m /= n;
            return std::sqrt(m2 / n - m * m);
        };
        printf("背景高频   %.2f -> %.2f\n", hf(a, W - 420, 120), hf(img, W - 420, 120));

        auto ring = [&](const std::vector<unsigned char> &v) {
            double s = 0; int n = 0;
            for (int t = 0; t < 720; ++t) {
                double th = t * 3.14159265 / 360.0;
                int x = (int) (cx + (rx + 9) * std::cos(th)), y = (int) (cy + (ry + 9) * std::sin(th));
                if (x < 1 || y < 1 || x >= W - 1 || y >= H - 1) continue;
                s += lumAt(v, W, x, y); n++;
            }
            return s / n;
        };
        printf("主体外 9px 一圈 %.1f -> %.1f\n", ring(a), ring(img));
        printf("脸部中心   %.1f -> %.1f（必须逐位相等）\n", lumAt(a, W, cx, cy), lumAt(img, W, cx, cy));
    }
    return 0;
}
