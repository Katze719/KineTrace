#pragma once
#include "image.hpp"
#include <cstddef>

namespace kt {
inline bool readable(KtView v, int bytes) {
  return v.data && v.width > 0 && v.height > 0 && v.pixel > 0 &&
         v.row > int64_t(v.width - 1) * v.pixel &&
         int64_t(v.height - 1) * v.row + int64_t(v.width - 1) * v.pixel < bytes;
}

inline void writeRgba(uint8_t *dst, int y, int u, int v) {
  auto clamp = [](int c) { return uint8_t(std::clamp(c >> 8, 0, 255)); };
  int a = 298 * (y - 16) + 128;
  int b = u - 128, c = v - 128;
  dst[0] = clamp(a + 409 * c);
  dst[1] = clamp(a - 100 * b - 208 * c);
  dst[2] = clamp(a + 516 * b);
  dst[3] = 255;
}

// With a landscape camera, sequential stores and fixed pixel strides let the
// compiler vectorize the conversion. Row padding can differ across planes.
template <int step, bool subsampled>
inline void rgbaRows(KtView y, KtView u, KtView v, uint8_t *__restrict dst) {
  for (int j = 0; j < y.height; ++j) {
    auto luma = y.data + j * y.row;
    auto cb = u.data + (j >> subsampled) * u.row;
    auto cr = v.data + (j >> subsampled) * v.row;
    for (int x = 0; x < (y.width >> subsampled); ++x) {
      int i = x << subsampled;
      int k = x * step;
      writeRgba(dst + 4 * i, luma[i], cb[k], cr[k]);
      if constexpr (subsampled)
        writeRgba(dst + 4 * i + 4, luma[i + 1], cb[k], cr[k]);
    }
    dst += 4 * y.width;
  }
}

// Y has already been reduced for tracking. U and V are the original
// YUV_420_888 planes, possibly interleaved or padded independently.
inline void rgba(KtView y, KtView u, KtView v, int rotation, uint8_t *dst) {
  const int w = y.width, h = y.height;
  const int shift = u.width == w ? 0 : 1;
  if ((!shift || w % 2 == 0) && !rotation && y.pixel == 1 &&
      u.pixel == v.pixel) {
    if (u.pixel == 1)
      return shift ? rgbaRows<1, true>(y, u, v, dst)
                   : rgbaRows<1, false>(y, u, v, dst);
    if (u.pixel == 2)
      return shift ? rgbaRows<2, true>(y, u, v, dst)
                   : rgbaRows<2, false>(y, u, v, dst);
  }
  for (int j = 0; j < h; j++) {
    for (int i = 0; i < w; i++) {
      int index = j * w + i;
      switch (rotation) {
      case 90:
        index = i * h + h - 1 - j;
        break;
      case 180:
        index = w * h - 1 - index;
        break;
      case 270:
        index = (w - 1 - i) * h + j;
        break;
      }
      writeRgba(dst + 4 * index, at(y, i, j), at(u, i >> shift, j >> shift),
                at(v, i >> shift, j >> shift));
    }
  }
}
} // namespace kt
