#include "oc_api.h"
#include <cstdio>
#include <cstring>
#include <vector>
#include <cmath>
using namespace oc;

int main(int argc, char** argv) {
    int w = 640, h = 480;
    std::vector<uint8_t> Y(w*h), U(w*h/4), V(w*h/4), rgba(w*h*4);
    // 合成一张"阴天厂区"：上部亮天空(200)、中部灰楼、下部暗地面，加一点细节
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            float v;
            if (y < h/4) v = 200 + 20*sinf(x*0.05f);
            else if (y < h*0.6f) v = 140 + 30*sinf((x+y)*0.08f);
            else v = 90 + 40*sinf(x*0.12f);
            Y[(size_t)y*w+x] = (uint8_t)(v>255?255:(v<16?16:v));
        }
    }
    for (int y = 0; y < h/2; ++y) for (int x = 0; x < w/2; ++x) {
        U[(size_t)y*(w/2)+x] = (uint8_t)(118 + 20*sinf(x*0.02f));
        V[(size_t)y*(w/2)+x] = (uint8_t)(140 + 20*cosf(y*0.02f));
    }
    OcTail tp;
    float g[3] = {1,1,1};
    memcpy(tp.gains, g, sizeof(g));
    float ccm[9] = {1,0,0, 0,1,0, 0,0,1};
    memcpy(tp.ccm, ccm, sizeof(ccm));
    tp.exposure = 1.f; tp.contrast = 0.f; tp.saturation = 1.f;
    tp.temp = 0.f; tp.tint = 0.f;
    tp.sharpen = argc > 2 ? atof(argv[2]) : 0.0f;
    tp.denoise = argc > 3 ? atof(argv[3]) : 0.0f;
    tp.iso = argc > 5 ? atof(argv[5]) : 400; tp.shadow = argc > 6 ? atof(argv[6]) : 0.f;
    tp.haze = argc > 1 ? atof(argv[1]) : 0.f;
    tp.lut = nullptr; tp.lutSize = 0;
    bool ok = process_yuv(Y.data(), U.data(), V.data(), w, h, w, w/2, 2, rgba.data(), tp, false);
    long sum = 0; int mn = 255, mx = 0; long dark = 0;
    for (size_t i = 0; i < rgba.size(); i += 4) {
        int l = (rgba[i]*3 + rgba[i+1]*6 + rgba[i+2]) / 10;
        sum += l; if (l < mn) mn = l; if (l > mx) mx = l; if (l < 8) dark++;
    }
    double n = (double)(w*h);
    printf("ok=%d mean=%.1f min=%d max=%d darkR=%.3f\n", ok, sum/n, mn, mx, dark/n);
    FILE* f = fopen(argv[4] ? argv[4] : "/tmp/octest/out.ppm", "wb");
    fprintf(f, "P6\n%d %d\n255\n", w, h);
    for (int i = 0; i < w*h; ++i) fwrite(&rgba[i*4], 1, 3, f);
    fclose(f);
    return 0;
}
