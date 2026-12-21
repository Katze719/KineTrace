#pragma once
#include "image.hpp"
#include <cstddef>

namespace kt {
inline bool readable(KtView v, int bytes) {
  return v.data && v.width > 0 && v.height > 0 && v.pixel > 0 &&
         v.row > int64_t(v.width - 1) * v.pixel &&
         int64_t(v.height - 1) * v.row + int64_t(v.width - 1) * v.pixel < bytes;
}

// Y has already been reduced for tracking. U and V are the original
// YUV_420_888 planes, possibly interleaved or padded independently.
inline void rgba(KtView y, KtView u, KtView v, int rotation, uint8_t *dst) {
  const int w = y.width, h = y.height;
  const int shift = u.width == w ? 0 : 1;
  auto clamp = [](int c) { return uint8_t(std::clamp(c >> 8, 0, 255)); };
  for (int j = 0; j < h; j++) {
    for (int i = 0; i < w; i++) {
      int a = 298 * (at(y, i, j) - 16) + 128;
      int b = at(u, i >> shift, j >> shift) - 128;
      int c = at(v, i >> shift, j >> shift) - 128;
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
      auto p = dst + index * 4;
      p[0] = clamp(a + 409 * c);
      p[1] = clamp(a - 100 * b - 208 * c);
      p[2] = clamp(a + 516 * b);
      p[3] = 255;
    }
  }
}
} // namespace kt
