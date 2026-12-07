// OptiCore 颗粒曲线台（开发机本地跑，不参与 APK 构建）
//
// 目的：把"降噪到底降了多少"变成一条可比较的数字，而不是凭肉眼。
// 做法：合成一块平坦中灰（带高斯颗粒，σ 随 ISO 线性增大），过整条管线，
// 量中心区域的 1px 拉普拉斯残差 RMS —— 这就是肉眼看到的"沙"。
//
// 编译：
//   g++ -O2 -std=c++17 -include algorithm -include array -I../app/src/main/cpp \
//       noise_curve.cpp ../app/src/main/cpp/oc_pipeline.cpp ../app/src/main/cpp/oc_dng.cpp \
//       -o noise_curve -lm -pthread
#include "oc_api.h"
#include "oc_common.h"
#include <cstdio>
#include <cmath>
#include <random>
#include <vector>
using namespace oc;

// σ_lin 按噪声模型反推：a = 1/(8000·100/ISO)，取 x = 0.18（中灰附近）的 σ
static float lin_sigma(float iso) {
    const float ne = 8000.f * 100.f / iso;
    const float a = 1.f / ne, b = (2.f / ne) * (2.f / ne);
    return std::sqrt(a * 0.18f + b);
}

// 彩色颗粒：只用 R−G 的一阶差分，亮度噪声不参与，量的是"花"而不是"脏"
static double chroma_grain(const std::vector<unsigned char> &v, int W, int H) {
    double m = 0, m2 = 0; int n = 0;
    for (int y = H / 4; y < 3 * H / 4; ++y)
        for (int x = W / 4; x < 3 * W / 4; ++x) {
            const size_t i = ((size_t) y * W + x) * 4;
            const double c = (double) v[i] - v[i + 1];
            const size_t a = ((size_t) y * W + x - 1) * 4, b = ((size_t) y * W + x + 1) * 4;
            const double nb = (((double) v[a] - v[a + 1]) + ((double) v[b] - v[b + 1])) / 2.0;
            const double lap = c - nb;
            m += lap; m2 += lap * lap; n++;
        }
    m /= n;
    return std::sqrt(m2 / n - m * m);
}

static double grain(const std::vector<unsigned char> &v, int W, int H) {
    double m = 0, m2 = 0; int n = 0;
    for (int y = H / 4; y < 3 * H / 4; ++y)
        for (int x = W / 4; x < 3 * W / 4; ++x) {
            const size_t i = ((size_t) y * W + x) * 4;
            const double c = 0.299 * v[i] + 0.587 * v[i + 1] + 0.114 * v[i + 2];
            const size_t a = ((size_t) y * W + x - 1) * 4, b = ((size_t) y * W + x + 1) * 4;
            const size_t u = ((size_t) (y - 1) * W + x) * 4, d = ((size_t) (y + 1) * W + x) * 4;
            const double nb = (0.299 * v[a] + 0.587 * v[a + 1] + 0.114 * v[a + 2]
                               + 0.299 * v[b] + 0.587 * v[b + 1] + 0.114 * v[b + 2]
                               + 0.299 * v[u] + 0.587 * v[u + 1] + 0.114 * v[u + 2]
                               + 0.299 * v[d] + 0.587 * v[d + 1] + 0.114 * v[d + 2]) / 4.0;
            const double lap = c - nb;
            m += lap; m2 += lap * lap; n++;
        }
    m /= n;
    return std::sqrt(m2 / n - m * m);
}

// 平坦灰 + 颗粒，返回成片
static std::vector<unsigned char> run_case(int W, int H, float iso, float denoise,
                                           float sharpen, float level, unsigned seed,
                                           double *out, double *outc) {
    std::mt19937 rng(seed);
    std::normal_distribution<float> g(0.f, 1.f);
    const float sig = lin_sigma(iso);
    std::vector<unsigned char> y((size_t) W * H);
    const int uw = (W + 1) / 2, uh = (H + 1) / 2;
    std::vector<unsigned char> uv((size_t) uw * uh * 2, 128);
    // 色噪按实测比例给：手机 RAW 的色噪在低码值处常是亮噪的两三倍，
    // 这里取 2.5 倍，量"花"的时候不能只给亮噪。
    for (size_t i = 0; i < (size_t) uw * uh; ++i) {
        const float n1 = sig * g(rng) * 2.4f * 2.5f;
        const float n2 = sig * g(rng) * 2.4f * 2.5f;
        uv[i] = (unsigned char) clampf(128.f + n1 * 255.f, 0.f, 255.f);
        uv[(size_t) uw * uh + i] = (unsigned char) clampf(128.f + n2 * 255.f, 0.f, 255.f);
    }
    for (int y0 = 0; y0 < H; ++y0)
        for (int x = 0; x < W; ++x) {
            float v = level + sig * g(rng) * 2.4f;   // 2.4：把线性 σ 折算到显示域观察
            y[(size_t) y0 * W + x] = (unsigned char) clampf(v * 255.f, 0.f, 255.f);
        }
    std::vector<unsigned char> img((size_t) W * H * 4);
    for (size_t i = 0; i < (size_t) W * H; ++i) {
        img[i * 4 + 0] = img[i * 4 + 1] = img[i * 4 + 2] = y[i];
        img[i * 4 + 3] = 255;
    }
    OcTail t{};
    t.gains[0] = t.gains[1] = t.gains[2] = 1.f;
    for (int i = 0; i < 9; ++i) t.ccm[i] = (i % 4 == 0) ? 1.f : 0.f;
    t.exposure = 1.f; t.temp = 0.f; t.tint = 0.f; t.shadow = 0.f; t.haze = 0.f;
    t.iso = iso; t.denoise = denoise; t.sharpen = sharpen;
    t.contrast = 0.02f; t.saturation = 1.04f;
    if (!process_yuv(y.data(), uv.data(), uv.data() + (size_t) uw * uh,
                W, H, W, uw, 1, img.data(), t, false)) puts("process_yuv failed");
    double sum = 0;
    for (int i = 0; i < W * H; ++i) sum += img[i * 4];
    *out = grain(img, W, H);
    *outc = chroma_grain(img, W, H);
    return img;
}

int main() {
    const int W = 1280, H = 960;
    printf("%-6s %9s %9s %6s %16s\n", "ISO", "颗粒RMS", "原始RMS", "降幅", "彩色颗粒 无/有降噪");
    for (float iso : {100.f, 200.f, 400.f, 800.f, 1600.f, 3200.f}) {
        double out = 0, outc = 0;
                double o0 = 0, c0 = 0;
        run_case(W, H, iso, 0.0f, 0.55f, 0.42f, 11, &o0, &c0);
        run_case(W, H, iso, 0.65f, 0.55f, 0.42f, 11, &out, &outc);

        // 同一颗随机种子重造输入，量"没进管线之前"的颗粒
        std::mt19937 rng(11);
        std::normal_distribution<float> g(0.f, 1.f);
        const float sig = lin_sigma(iso);
        std::vector<unsigned char> plain((size_t) W * H * 4);
        for (size_t i = 0; i < (size_t) W * H; ++i) {
            float v = 0.42f + sig * g(rng) * 2.4f;
            plain[i * 4] = plain[i * 4 + 1] = plain[i * 4 + 2] =
                    (unsigned char) clampf(v * 255.f, 0.f, 255.f);
            plain[i * 4 + 3] = 255;
        }
        const double in = grain(plain, W, H);
        printf("%-6.0f %10.2f %10.2f %7.0f%% %7.2f→%5.2f\n", iso, out, in, 100 * (1 - out / in), c0, outc);
    }
    return 0;
}
