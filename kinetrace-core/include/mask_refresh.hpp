#pragma once
#include "kinetrace.h"
#include <algorithm>
#include <array>
#include <cmath>

namespace kt {
// Gate only the optional segmentation pass. Optical flow has already run
// for the current image. Check changes against the last model input, not
// against the preceding sensor frame, to catch slow cumulative motion.
class MaskRefresh {
  static constexpr int side = 32;
  std::array<uint8_t, side * side> reference{};
  int64_t stamp = -1;
  float cx = 0, cy = 0, width = 0, height = 0, id = 0;

  static int sample(KtView luma, int x, int row) {
    auto p = luma.data + (row * luma.row + x * luma.pixel);
    return (p[0] + p[luma.pixel] + p[luma.row] + p[luma.row + luma.pixel] + 2) /
           4;
  }

public:
  void reset() { stamp = -1; }

  // Bounds and velocity are normalized. The grid extends just beyond the
  // subject to detect silhouette changes even when its centre stays still.
  bool needsImage(KtView luma, int64_t now, const float *pose, bool reliable) {
    if (!reliable || !std::isfinite(pose[0]) || !std::isfinite(pose[1]) ||
        pose[8] != 1 || !(pose[9] >= .78f) || luma.width < 2 ||
        luma.height < 2 ||
        !(pose[2] > 0 && pose[3] > 0 && pose[2] <= 1 && pose[3] <= 1) ||
        std::abs(pose[23]) * luma.width > 5 ||
        std::abs(pose[24]) * luma.height > 5) {
      reset();
      return true;
    }
    const float w = pose[2] * luma.width, h = pose[3] * luma.height;
    const float x = pose[0] * luma.width + w / 2,
                y = pose[1] * luma.height + h / 2;
    const bool compare = stamp >= 0 && id == pose[12] && now > stamp &&
                         now - stamp < 300000 && std::abs(x - cx) < 1.5f &&
                         std::abs(y - cy) < 1.5f && std::abs(w - width) < 2 &&
                         std::abs(h - height) < 2;
    if (!compare) {
      cx = x;
      cy = y;
      width = w;
      height = h;
    }
    std::array<uint8_t, side * side> current;
    int total = 0, changed = 0;
    for (int j = 0; j < side; ++j) {
      int row = std::clamp(int(cy + ((j + .5f) / side - .5f) * height * 1.1f),
                           0, luma.height - 2);
      for (int i = 0; i < side; ++i) {
        int col = std::clamp(int(cx + ((i + .5f) / side - .5f) * width * 1.1f),
                             0, luma.width - 2);
        int k = j * side + i;
        current[k] = sample(luma, col, row);
        int diff = std::abs(int(current[k]) - reference[k]);
        total += diff;
        changed += diff > 16;
      }
    }
    if (compare && total <= 4 * side * side && changed <= side * side / 50)
      return false;
    reference = current;
    stamp = now;
    id = pose[12];
    return true;
  }
};
} // namespace kt
