#include "image.hpp"
#include <cmath>
#include <cstring>
#ifdef __ARM_NEON
#include <arm_neon.h>
#endif

namespace kt {
template <typename F> void map(KtView v, uint8_t *out, F op) {
  for (int y = 0; y < v.height; y++)
    for (int x = 0; x < v.width; x++)
      *out++ = op(x, y);
}

void gray(KtView v, uint8_t *out) {
  map(v, out, [&](int x, int y) {
    auto p = v.data + y * v.row + x * v.pixel;
    return (77 * p[0] + 150 * p[1] + 29 * p[2] + 128) >> 8;
  });
}

void resize(KtView v, uint8_t *out, int w, int h) {
  if (v.width == w && v.height == h && v.pixel == 1) {
    for (int y = 0; y < h; y++)
      std::memcpy(out + y * w, v.data + y * v.row, w);
    return;
  }
  // At exact 2:1, pixel centers are halfway between four source samples.
  if (v.width == w * 2 && v.height == h * 2 && v.pixel == 1) {
    for (int y = 0; y < h; y++) {
      auto a = v.data + y * 2 * v.row;
      auto b = a + v.row;
      for (int x = 0; x < w; x++) {
        int i = x * 2;
        out[y * w + x] = (a[i] + a[i + 1] + b[i] + b[i + 1] + 2) >> 2;
      }
    }
    return;
  }
  // At 3:2 the weights repeat every two columns and rows.
  if (v.width * 2 == w * 3 && v.height * 2 == h * 3 && v.pixel == 1) {
    for (int y = 0; y < h; y++) {
      auto a = v.data + (y * 3 / 2) * v.row;
      auto b = a + v.row;
      int t = (y % 2) ? 3 : 1;
      for (int x = 0; x < w; x += 2) {
        int i = x * 3 / 2;
        int left = a[i] * (4 - t) + b[i] * t;
        int mid = a[i + 1] * (4 - t) + b[i + 1] * t;
        int right = a[i + 2] * (4 - t) + b[i + 2] * t;
        out[y * w + x] = (3 * left + mid + 8) >> 4;
        out[y * w + x + 1] = (3 * right + mid + 8) >> 4;
      }
    }
    return;
  }
  for (int j = 0; j < h; j++) {
    float y = (j + 0.5f) * v.height / h - 0.5f;
    int iy = std::floor(y);
    for (int i = 0; i < w; i++) {
      float x = (i + 0.5f) * v.width / w - 0.5f;
      int ix = std::floor(x);
      auto sample = [&](int row) {
        return std::lerp(float(edge(v, ix, row)), float(edge(v, ix + 1, row)),
                         x - ix);
      };
      *out++ = std::lround(std::lerp(sample(iy), sample(iy + 1), y - iy));
    }
  }
}

void gaussian(KtView v, uint8_t *out) {
  map(v, out, [&](int x, int y) {
    auto row = [&](int r) {
      return edge(v, x - 1, r) + 2 * edge(v, x, r) + edge(v, x + 1, r);
    };
    return (row(y - 1) + 2 * row(y) + row(y + 1) + 8) >> 4;
  });
}

void sobel(KtView v, uint8_t *out) {
  map(v, out, [&](int x, int y) {
    int dx = 0, dy = 0;
    for (int k = -1; k <= 1; k++) {
      dx += (k == 0 ? 2 : 1) * (edge(v, x + 1, y + k) - edge(v, x - 1, y + k));
      dy += (k == 0 ? 2 : 1) * (edge(v, x + k, y + 1) - edge(v, x + k, y - 1));
    }
    return std::min(255, std::abs(dx) + std::abs(dy));
  });
}
void threshold(KtView v, uint8_t *out, int t) {
  map(v, out, [&](int x, int y) { return at(v, x, y) > t ? 255 : 0; });
}
void difference_scalar(KtView a, KtView b, uint8_t *out, int t) {
  map(a, out, [&](int x, int y) {
    return std::abs(at(a, x, y) - at(b, x, y)) > t ? 255 : 0;
  });
}

std::vector<Region> regions(KtView v) {
  std::vector<uint8_t> seen(v.width * v.height);
  std::vector<int> stack;
  std::vector<Region> result;
  for (int y = 0; y < v.height; y++)
    for (int x = 0; x < v.width; x++) {
      auto push = [&](int i, int j) {
        if (i < 0 || j < 0 || i >= v.width || j >= v.height)
          return;
        int k = j * v.width + i;
        if (!seen[k] && at(v, i, j)) {
          seen[k] = 1;
          stack.push_back(k);
        }
      };
      push(x, y);
      if (stack.empty())
        continue;
      int left = x, right = x, bottom = y, area = 0;
      while (!stack.empty()) {
        int k = stack.back(), i = k % v.width, j = k / v.width;
        stack.pop_back();
        left = std::min(left, i);
        right = std::max(right, i);
        bottom = std::max(bottom, j);
        area++;
        push(i - 1, j);
        push(i + 1, j);
        push(i, j - 1);
        push(i, j + 1);
      }
      result.push_back({left, y, right - left + 1, bottom - y + 1, area});
    }
  return result;
}
} // namespace kt

void kt_difference(KtView a, KtView b, uint8_t *out, uint8_t t) {
  if (a.width != b.width || a.height != b.height)
    return;
  if (a.pixel != 1 || b.pixel != 1)
    return kt::difference_scalar(a, b, out, t);
  for (int y = 0; y < a.height; y++) {
    auto p = a.data + y * a.row, q = b.data + y * b.row;
    int x = 0;
#ifdef __ARM_NEON
    for (; x + 16 <= a.width; x += 16) {
      auto diff = vabdq_u8(vld1q_u8(p + x), vld1q_u8(q + x));
      vst1q_u8(out + x, vcgtq_u8(diff, vdupq_n_u8(t)));
    }
#endif
    for (; x < a.width; x++)
      out[x] = std::abs(int(p[x]) - q[x]) > t ? 255 : 0;
    out += a.width;
  }
}
extern "C" void kt_resize(KtView v, uint8_t *out, int w, int h) {
  kt::resize(v, out, w, h);
}
