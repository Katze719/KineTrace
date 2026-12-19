#pragma once
#include "kinetrace.h"
#include <algorithm>
#include <vector>
namespace kt {
inline int at(KtView v, int x, int y) {
  return v.data[y * v.row + x * v.pixel];
}
inline int edge(KtView v, int x, int y) {
  return at(v, std::clamp(x, 0, v.width - 1), std::clamp(y, 0, v.height - 1));
}
// All outputs contiguous, row-major, non-aliasing. RGB input has pixel >= 3.
void gray(KtView rgb, uint8_t *out);
void resize(KtView src, uint8_t *out, int width, int height);
void gaussian(KtView src, uint8_t *out);
void sobel(KtView src, uint8_t *out);
void threshold(KtView src, uint8_t *out, int cutoff);
void difference_scalar(KtView a, KtView b, uint8_t *out, int cutoff);
struct Region {
  int x, y, w, h, area;
};
std::vector<Region> regions(KtView mask);
} // namespace kt
