#ifndef OPTICORE_DNG_H
#define OPTICORE_DNG_H

namespace oc {
struct LinearImage;
bool write_dng(const char *path, const LinearImage &img);
}
#endif
