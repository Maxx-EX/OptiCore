// OptiCore 光学核心 — OC-IO
// DNG 1.4 writer (TIFF/EP, little-endian). LinearRaw only: we never fabricate
// CFA data, per project rule "真实数据原则".
// Apache-2.0 / 无定工作室 Null Sector
#include "oc_common.h"

#include <cstdio>
#include <cstring>
#include <ctime>
#include <string>
#include <vector>
#include <algorithm>

namespace oc {

    namespace {

        constexpr uint16_t T_BYTE = 1, T_ASCII = 2, T_SHORT = 3, T_LONG = 4;
        constexpr uint16_t T_RATIONAL = 5, T_SRATIONAL = 10;

        struct Entry {
            uint16_t tag;
            uint16_t type;
            uint32_t count;
            std::vector<uint8_t> data;

            Entry(uint16_t t, uint16_t ty, uint32_t c) : tag(t), type(ty), count(c) {}
        };

        void put16(std::vector<uint8_t> &v, uint16_t x) {
            v.push_back((uint8_t) (x & 0xFF));
            v.push_back((uint8_t) (x >> 8));
        }

        void put32(std::vector<uint8_t> &v, uint32_t x) {
            v.push_back((uint8_t) (x & 0xFF));
            v.push_back((uint8_t) ((x >> 8) & 0xFF));
            v.push_back((uint8_t) ((x >> 16) & 0xFF));
            v.push_back((uint8_t) ((x >> 24) & 0xFF));
        }

        Entry e_short(uint16_t tag, std::initializer_list<uint16_t> vals) {
            Entry e(tag, T_SHORT, (uint32_t) vals.size());
            for (auto v : vals) put16(e.data, v);
            return e;
        }

        Entry e_long(uint16_t tag, uint32_t v) {
            Entry e(tag, T_LONG, 1);
            put32(e.data, v);
            return e;
        }

        Entry e_ascii(uint16_t tag, const std::string &s) {
            Entry e(tag, T_ASCII, (uint32_t) s.size() + 1);
            e.data.assign(s.begin(), s.end());
            e.data.push_back(0);
            return e;
        }

        Entry e_srational(uint16_t tag, const float *vals, int n) {
            Entry e(tag, T_SRATIONAL, (uint32_t) n);
            for (int i = 0; i < n; ++i) {
                int32_t num = (int32_t) lroundf(vals[i] * 1000000.f);
                put32(e.data, (uint32_t) num);
                put32(e.data, 1000000u);
            }
            return e;
        }

        // 写成 1/x 的形式：tag 值 = 1/d
        Entry e_rational_inv(uint16_t tag, const float *vals, int n) {
            Entry e(tag, T_RATIONAL, (uint32_t) n);
            for (int i = 0; i < n; ++i) {
                uint32_t d = (uint32_t) (vals[i] + 0.5f);
                if (d == 0) d = 1;
                put32(e.data, 1u);
                put32(e.data, d);
            }
            return e;
        }

        Entry e_rational(uint16_t tag, const float *vals, int n) {
            Entry e(tag, T_RATIONAL, (uint32_t) n);
            for (int i = 0; i < n; ++i) {
                uint32_t num = (uint32_t) lroundf(vals[i] * 1000000.f);
                put32(e.data, num);
                put32(e.data, 1000000u);
            }
            return e;
        }

        bool write_all(FILE *f, const void *p, size_t n) {
            return fwrite(p, 1, n, f) == n;
        }

    } // namespace

    bool write_dng(const char *path, const LinearImage &img) {
        if (!path || !img.data || img.width <= 0 || img.height <= 0) return false;

        const uint32_t w = (uint32_t) img.width;
        const uint32_t h = (uint32_t) img.height;
        const uint32_t pixelBytes = w * h * 3u * 2u;

        std::vector<Entry> ifd;

        ifd.push_back(e_long(254, 0));                       // NewSubfileType
        ifd.push_back(e_long(256, w));                       // ImageWidth
        ifd.push_back(e_long(257, h));                       // ImageLength
        ifd.push_back(e_short(258, {16, 16, 16}));           // BitsPerSample
        ifd.push_back(e_short(259, {1}));                    // Compression = none
        ifd.push_back(e_short(262, {34892}));                // LinearRaw
        ifd.push_back(e_long(273, 0));                       // StripOffsets (patched)
        ifd.push_back(e_short(277, {3}));                    // SamplesPerPixel
        ifd.push_back(e_long(278, h));                       // RowsPerStrip
        ifd.push_back(e_long(279, pixelBytes));              // StripByteCounts
        ifd.push_back(e_short(284, {1}));                    // PlanarConfiguration
        ifd.push_back(e_short(339, {1, 1, 1}));              // SampleFormat = uint

        ifd.push_back(e_ascii(271, "null-sect"));            // Make
        ifd.push_back(e_ascii(272, "OptiCore"));             // Model
        ifd.push_back(e_short(274, {(uint16_t) img.orientation})); // Orientation

        char dt[32];
        time_t now = time(nullptr);
        strftime(dt, sizeof(dt), "%Y:%m:%d %H:%M:%S", localtime(&now));
        ifd.push_back(e_ascii(306, dt));

        ifd.push_back(e_short(50706, {1, 4, 0, 0}));         // DNGVersion
        ifd.push_back(e_short(50707, {1, 1, 0, 0}));         // BackwardVersion
        // 机型写进 UniqueCameraModel：不同机器混在一个图库里时，读图软件才能分开做相机校准
        std::string ucm = "OptiCore 1.0 / Optical Core";
        if (!img.cameraModel.empty()) ucm += " (" + img.cameraModel + ")";
        ifd.push_back(e_ascii(50708, ucm.c_str()));

        // 曝光与 ISO 交给 DNG，第三方软件才能正确推算亮度与降噪强度
        if (img.exposureSec > 0.0) {
            float et[1];
            if (img.exposureSec >= 0.5) {
                et[0] = (float) img.exposureSec;
                ifd.push_back(e_rational(33434, et, 1));
            } else {
                // 短曝光写成 1/n 的形式，和相机厂商的习惯一致
                et[0] = 1.f / (float) img.exposureSec;
                ifd.push_back(e_rational_inv(33434, et, 1));
            }
        }
        if (img.iso > 0) ifd.push_back(e_short(34855, {(uint16_t) img.iso}));

        // ColorMatrix1: DNG stores XYZ->camera. Our CCM is camera->XYZ, so invert.
        const float *m = img.colorMatrix;
        float det = m[0] * (m[4] * m[8] - m[5] * m[7])
                    - m[1] * (m[3] * m[8] - m[5] * m[6])
                    + m[2] * (m[3] * m[7] - m[4] * m[6]);
        float inv[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
        if (fabsf(det) > 1e-8f) {
            float id = 1.f / det;
            inv[0] = (m[4] * m[8] - m[5] * m[7]) * id;
            inv[1] = (m[2] * m[7] - m[1] * m[8]) * id;
            inv[2] = (m[1] * m[5] - m[2] * m[4]) * id;
            inv[3] = (m[5] * m[6] - m[3] * m[8]) * id;
            inv[4] = (m[0] * m[8] - m[2] * m[6]) * id;
            inv[5] = (m[2] * m[3] - m[0] * m[5]) * id;
            inv[6] = (m[3] * m[7] - m[4] * m[6]) * id;
            inv[7] = (m[1] * m[6] - m[0] * m[7]) * id;
            inv[8] = (m[0] * m[4] - m[1] * m[3]) * id;
        }
        // 如果这份线性数据是从 YUV 重建出来的（不是真 CFA），它本身已经是
        // sRGB 显示域：这时候再塞相机矩阵，Lightroom 会把 sRGB 当"相机原生色"
        // 再转一次，出来的片子跟 JPEG 差一大截。这种情形声明 sRGB 原色、白平衡归一。
        if (img.fromYuv) {
            static const float kSrgbToXyz[9] = {
                0.4124564f, 0.3575761f, 0.1804375f,
                0.2126729f, 0.7151522f, 0.0721750f,
                0.0193339f, 0.1191920f, 0.9503041f
            };
            ifd.push_back(e_srational(50721, kSrgbToXyz, 9));    // ColorMatrix1
        } else {
            ifd.push_back(e_srational(50721, inv, 9));           // ColorMatrix1
        }
        ifd.push_back(e_short(50778, {21}));                 // CalibrationIlluminant1 = D65
        ifd.push_back(e_rational(50728, img.asShotNeutral, 3)); // AsShotNeutral
        ifd.push_back(e_short(50717, {(uint16_t) img.whiteLevel})); // WhiteLevel
        // NoiseProfile：给后期软件一个噪声先验（按 ISO 推），它才好判断该降多少
        {
            const float isoRef = img.iso > 1.f ? img.iso : 100.f;
            const float s = 0.0009f * std::sqrt(isoRef / 100.f);
            const float np[3] = {s, s, s};
            ifd.push_back(e_rational(51041, np, 3));             // NoiseProfile (S)
        }
        const float blacklvl[3] = {0.f, 0.f, 0.f};
        ifd.push_back(e_rational(50714, blacklvl, 3));       // BlackLevel
        ifd.push_back(e_short(50829, {0, 0, (uint16_t) w, (uint16_t) h})); // ActiveArea
        // DefaultCrop：让 DNG 打开后和 JPEG 同一个画幅。像素数据仍是整幅，
        // 只是告诉解码器"渲染这段窗口"，不额外拷一份 70 MB。
        const int cox = (img.cropW > 0) ? img.cropX : 0;
        const int coy = (img.cropW > 0) ? img.cropY : 0;
        const int cow = (img.cropW > 0) ? img.cropW : w;
        const int coh = (img.cropW > 0) ? img.cropH : h;
        ifd.push_back(e_short(50719, {(uint16_t) cox, (uint16_t) coy}));        // DefaultCropOrigin
        ifd.push_back(e_short(50720, {(uint16_t) cow, (uint16_t) coh}));        // DefaultCropSize

        std::sort(ifd.begin(), ifd.end(),
                  [](const Entry &a, const Entry &b) { return a.tag < b.tag; });

        uint32_t payloadOffset = 8 + pixelBytes;
        if (payloadOffset & 3) payloadOffset += 4 - (payloadOffset & 3);

        std::vector<uint32_t> offsets(ifd.size(), 0);
        uint32_t cursor = payloadOffset;
        for (size_t i = 0; i < ifd.size(); ++i) {
            if (ifd[i].data.size() > 4) {
                offsets[i] = cursor;
                cursor += (uint32_t) ifd[i].data.size();
                if (cursor & 1) cursor++;
            }
        }
        uint32_t ifdOffset = cursor;
        if (ifdOffset & 3) ifdOffset += 4 - (ifdOffset & 3);

        FILE *f = fopen(path, "wb");
        if (!f) return false;

        std::vector<uint8_t> hdr;
        hdr.push_back('I'); hdr.push_back('I');
        put16(hdr, 42);
        put32(hdr, ifdOffset);
        bool ok = write_all(f, hdr.data(), hdr.size());

        // pixel payload, 16-bit LE, row by row
        std::vector<uint8_t> row((size_t) w * 6);
        for (uint32_t y = 0; ok && y < h; ++y) {
            const uint16_t *src = img.data + (size_t) y * w * 3;
            for (uint32_t x = 0; x < w * 3; ++x) {
                row[x * 2] = (uint8_t) (src[x] & 0xFF);
                row[x * 2 + 1] = (uint8_t) (src[x] >> 8);
            }
            ok = write_all(f, row.data(), row.size());
        }
        // pad to payload offset
        long pos = ftell(f);
        while (ok && (uint32_t) pos < payloadOffset) {
            uint8_t z = 0;
            ok = write_all(f, &z, 1);
            pos++;
        }
        // out-of-line payloads
        for (size_t i = 0; i < ifd.size() && ok; ++i) {
            if (ifd[i].data.size() > 4) {
                ok = write_all(f, ifd[i].data.data(), ifd[i].data.size());
                if (ifd[i].data.size() & 1) { uint8_t z = 0; ok = ok && write_all(f, &z, 1); }
            }
        }
        pos = ftell(f);
        while (ok && (uint32_t) pos < ifdOffset) {
            uint8_t z = 0;
            ok = write_all(f, &z, 1);
            pos++;
        }

        // IFD
        std::vector<uint8_t> dir;
        put16(dir, (uint16_t) ifd.size());
        for (size_t i = 0; i < ifd.size(); ++i) {
            const Entry &e = ifd[i];
            put16(dir, e.tag);
            put16(dir, e.type);
            put32(dir, e.count);
            if (e.tag == 273) {
                put32(dir, 8); // StripOffsets -> pixel block right after header
            } else if (e.data.size() > 4) {
                put32(dir, offsets[i]);
            } else {
                uint8_t buf[4] = {0, 0, 0, 0};
                memcpy(buf, e.data.data(), e.data.size());
                dir.insert(dir.end(), buf, buf + 4);
            }
        }
        put32(dir, 0); // next IFD
        ok = ok && write_all(f, dir.data(), dir.size());

        fclose(f);
        return ok;
    }

} // namespace oc