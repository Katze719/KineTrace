#include "image.hpp"
#include <array>
#include <cmath>
#include <cstring>
#include <memory>
#include <optional>
#if defined(__ARM_NEON) && !defined(KT_REFERENCE)
#include <arm_neon.h>
#endif

namespace {
using namespace kt;
struct Point {
  float x, y;
  Point operator+(Point b) const { return {x + b.x, y + b.y}; }
  Point operator-(Point b) const { return {x - b.x, y - b.y}; }
  Point operator*(float s) const { return {x * s, y * s}; }
  float squared() const { return x * x + y * y; }
};

// Similarities act in upright pixel coordinates, so angles do not depend
// on the stream aspect ratio. A followed by B is B.compose(A).
struct Motion {
  float a = 1, b = 0;
  Point offset{};
  Point linear(Point p) const { return {a * p.x - b * p.y, b * p.x + a * p.y}; }
  Point apply(Point p) const { return linear(p) + offset; }
  Motion compose(Motion m) const {
    return {a * m.a - b * m.b, b * m.a + a * m.b, apply(m.offset)};
  }
  Motion inverse() const {
    const float norm = a * a + b * b;
    Motion inv{a / norm, -b / norm};
    inv.offset = inv.linear(offset) * (-1);
    return inv;
  }
  float scale() const { return std::sqrt(a * a + b * b); }
};

// The enclosing rectangle of a thin object can double in area while it
// turns. Measure the foreground itself and retain its original orientation.
struct Footprint {
  Point origin, cell;
  std::array<uint8_t, 1024> cells{};
  std::array<Point, 64> ends{};
  int count = 0;
  float area = 0, spread = 0;
  std::optional<float> axis;

  Footprint() = default;
  Footprint(Point corner, Point extent, const uint8_t *grid)
      : origin(corner), cell(extent * (1.f / 32)) {
    std::copy_n(grid, 1024, cells.begin());
    Point sum{};
    float sq = 0, diff = 0, cross = 0;
    int n = 0;
    for (int y = 0; y < 32; y++) {
      int first = 32, last = -1;
      for (int x = 0; x < 32; x++)
        if (grid[y * 32 + x]) {
          first = std::min(first, x);
          last = x;
          Point p{x * cell.x, y * cell.y};
          sum = sum + p;
          sq += p.squared();
          diff += p.x * p.x - p.y * p.y;
          cross += 2 * p.x * p.y;
          n++;
        }
      if (last >= 0) {
        for (int x : {first, last})
          ends[count++] =
              origin + Point{(x + .5f) * cell.x, (y + .5f) * cell.y};
      }
    }
    if (n > 0) {
      area = n * cell.x * cell.y;
      diff -= (sum.x * sum.x - sum.y * sum.y) / n;
      cross -= 2 * sum.x * sum.y / n;
      // A nearly round silhouette has no dependable major axis.
      if (std::hypot(diff, cross) > .48f * (sq - sum.squared() / n))
        axis = .5f * std::atan2(cross, diff);
      // The trace of the covariance is invariant to in-plane rotation.
      spread = std::sqrt(std::max(0.f, sq / n - (sum * (1.f / n)).squared()));
    }
  }

  std::pair<Point, Point> bounds(Motion m) const {
    // Only the two extreme occupied cells per row can be extrema after
    // rotation.
    Point lo = m.apply(ends[0]), hi = lo;
    for (int i = 1; i < count; i++) {
      auto p = m.apply(ends[i]);
      lo = {std::min(lo.x, p.x), std::min(lo.y, p.y)};
      hi = {std::max(hi.x, p.x), std::max(hi.y, p.y)};
    }
    float a = std::abs(m.a), b = std::abs(m.b);
    return {(lo + hi) * .5f,
            hi - lo + Point{a * cell.x + b * cell.y, b * cell.x + a * cell.y}};
  }

  bool contains(int x, int y, Motion m) const {
    auto p = Point{float(x), float(y)} - m.offset;
    auto q =
        Motion{m.a, -m.b}.linear(p) * (1.f / (m.a * m.a + m.b * m.b)) - origin;
    if (q.x < 0 || q.y < 0 || q.x >= 32 * cell.x || q.y >= 32 * cell.y)
      return false;
    return cells[std::min(31, int(q.y / cell.y)) * 32 +
                 std::min(31, int(q.x / cell.x))] != 0;
  }
};

struct Hybrid {
  struct Entry {
    int64_t time = -1;
    Motion delta;
  };
  std::array<Entry, 48> history{};
  unsigned next = 0;
  int64_t accepted = -1;
  Motion pose;
  Point predicted{};
  Footprint mask;
  float referenceArea = 0, referenceSpread = 0;
  bool video = false;
  int64_t previousTime = -1;
  Motion background;
  float roll = 0;
  std::optional<float> initialAxis;
  void reset() {
    next = 0;
    roll = 0;
    initialAxis.reset();
    accepted = -1;
    pose = {};
    predicted = {};
  }
  void push(int64_t time, Motion change) {
    history[next++ % history.size()] = {time, change};
    pose = change.compose(pose);
    roll += std::atan2(change.b, change.a);
  }
  std::optional<Motion> since(int64_t time) const {
    if (!next || time < 0 || time <= accepted ||
        history[(next - 1) % history.size()].time - time > 800000)
      return {};
    Motion m;
    for (unsigned i = 0; i < std::min<size_t>(next, history.size()); ++i) {
      auto &e = history[(next - i - 1) % history.size()];
      if (e.time == time)
        return m;
      m = m.compose(e.delta);
    }
    return {};
  }
  KtView enhance(KtView v, uint8_t *filtered, KtDebugFrame *debug) {
    // Limit gain in shadows and average sensor noise before lifting contrast.
    int n = 0, sum = 0;
    for (int y = 0; y < v.height; y += 16)
      for (int x = 0; x < v.width; x += 16) {
        sum += at(v, x, y);
        n++;
      }
    if (sum >= n * 96)
      return v;
    int gain = std::min(512, 96 * 256 / std::max(1, sum / n));
    if (debug)
      debug->gain_q8 = gain;
    for (int y = 0; y < v.height; y++) {
      auto dst = filtered + y * v.width;
      auto noise = debug && debug->stage == KT_DENOISED
                       ? debug->luma + y * debug->stride
                       : nullptr;
      auto row = v.data + y * v.row;
      auto below = y + 1 < v.height ? row + v.row : row;
      auto filter = [&](int x, int i, int j) {
        int smoothed = (2 * row[i] + row[j] + below[i] + 2) >> 2;
        if (noise)
          noise[x] = smoothed;
        dst[x] = std::min(255, smoothed * gain >> 8);
      };
      // Separate the clamped last pixel so packed camera rows vectorize.
      const int last = v.width - 1;
      if (v.pixel == 1) {
        int x = 0;
#if defined(__ARM_NEON) && !defined(KT_REFERENCE)
        // The high half of a doubling multiply shifts by 15. Splitting
        // seven input bits between the operands gives the exact Q8 gain,
        // without overflowing a 16-bit intermediate on bright pixels.
        const auto factor = vdupq_n_s16(gain << 4);
        for (; x + 8 <= last; x += 8) {
          auto sums = vaddl_u8(vld1_u8(row + x + 1), vld1_u8(below + x));
          sums = vmlal_u8(sums, vld1_u8(row + x), vdup_n_u8(2));
          auto smooth = vrshrq_n_u16(sums, 2);
          if (noise)
            vst1_u8(noise + x, vmovn_u16(smooth));
          auto scaled = vqdmulhq_s16(
              vreinterpretq_s16_u16(vshlq_n_u16(smooth, 3)), factor);
          vst1_u8(dst + x, vqmovun_s16(scaled));
        }
#endif
        for (; x < last; ++x)
          filter(x, x, x + 1);
      } else {
        for (int x = 0; x < last; ++x)
          filter(x, x * v.pixel, (x + 1) * v.pixel);
      }
      filter(last, last * v.pixel, last * v.pixel);
    }
    return {filtered, v.width, v.height, v.width, 1};
  }
};

void copyLuma(KtView src, uint8_t *dst, int stride) {
  if (src.pixel == 1 && src.row == src.width && stride == src.width) {
    std::memcpy(dst, src.data, src.width * src.height);
    return;
  }
  for (int j = 0; j < src.height; ++j) {
    if (src.pixel == 1)
      std::memcpy(dst, src.data + j * src.row, src.width);
    else
      for (int i = 0; i < src.width; ++i)
        dst[i] = at(src, i, j);
    dst += stride;
  }
}

struct Pyramid {
  std::array<std::vector<uint8_t>, 3> data;
  std::array<KtView, 3> view;
  Pyramid(int w, int h) {
    for (int i = 0; i < 3; i++) {
      data[i].resize(w * h);
      view[i] = {data[i].data(), w, h, w, 1};
      w /= 2;
      h /= 2;
    }
  }
  void fill(KtView src) {
    if (src.data != data[0].data())
      copyLuma(src, data[0].data(), src.width);
    for (int l = 1; l < 3; l++) {
      auto prev = view[l - 1];
      auto dst = data[l].data();
      for (int y = 0; y < view[l].height; y++) {
        int x = 0;
#if defined(__ARM_NEON) && !defined(KT_REFERENCE)
        // Sum adjacent pairs in both rows and round once, exactly as below.
        for (; x + 8 <= view[l].width; x += 8) {
          const auto p = prev.data + 2 * y * prev.row + 2 * x;
          auto sums = vpaddlq_u8(vld1q_u8(p));
          sums = vpadalq_u8(sums, vld1q_u8(p + prev.row));
          vst1_u8(dst, vrshrn_n_u16(sums, 2));
          dst += 8;
        }
#endif
        for (; x < view[l].width; x++) {
          const auto p = prev.data + 2 * y * prev.row + 2 * x;
          *dst++ = (p[0] + p[1] + p[prev.row] + p[prev.row + 1] + 2) / 4;
        }
      }
    }
  }
};

float sample(KtView v, Point p) {
  int i = int(p.x), j = int(p.y);
  float u = p.x - i, t = p.y - j;
  auto s = v.data + j * v.row + i;
  auto r = s + v.row;
  return (s[0] * (1 - u) + s[1] * u) * (1 - t) +
         (r[0] * (1 - u) + r[1] * u) * t;
}

// Integer offsets leave the fractional part unchanged unless crossing a
// floating-point precision boundary. Call only for exact offsets.
template <int R> void samplePatch(KtView v, Point c, float *out) {
  int x = int(c.x), y = int(c.y);
  float u = c.x - x, t = c.y - y;
#if defined(__aarch64__) && !defined(KT_REFERENCE)
  // Reuse horizontal interpolation across adjacent patch rows. A 7x7
  // patch reads exactly eight bytes per row, including its right neighbor.
  static_assert(R == 3 || R == 4);
  auto horizontal = [&](const uint8_t *row) {
    auto pixels = vmovl_u8(vld1_u8(row));
    auto lo = vcvtq_f32_u32(vmovl_u16(vget_low_u16(pixels)));
    auto hi = vcvtq_f32_u32(vmovl_high_u16(pixels));
    auto next = vextq_f32(lo, hi, 1);
    auto tail = vextq_f32(hi, hi, 1);
    if constexpr (R == 4)
      tail = vsetq_lane_f32(row[8], tail, 3);
    return float32x4x2_t{{lo * (1 - u) + next * u, hi * (1 - u) + tail * u}};
  };
  auto row = v.data + (y - R) * v.row + x - R;
  auto top = horizontal(row);
  for (int j = 0; j < 2 * R + 1; j++) {
    auto below = horizontal(row + v.row);
    auto left = top.val[0] * (1 - t) + below.val[0] * t;
    auto right = top.val[1] * (1 - t) + below.val[1] * t;
    vst1q_f32(out, left);
    if constexpr (R == 3) {
      vst1q_f32(out + 3, vextq_f32(left, right, 3));
    } else {
      vst1q_f32(out + 4, right);
      auto r = row + v.row;
      out[8] = (row[8] * (1 - u) + row[9] * u) * (1 - t) +
               (r[8] * (1 - u) + r[9] * u) * t;
    }
    out += 2 * R + 1;
    row += v.row;
    top = below;
  }
#else
  for (int j = -R; j <= R; ++j) {
    auto s = v.data + (y + j) * v.row + x;
    auto r = s + v.row;
    for (int i = -R; i <= R; ++i)
      *out++ = (s[i] * (1 - u) + s[i + 1] * u) * (1 - t) +
               (r[i] * (1 - u) + r[i + 1] * u) * t;
  }
#endif
}
bool exactOffsets(Point c, float r) {
  return (c.x + r) - r == c.x && (c.y + r) - r == c.y;
}

bool inside(KtView v, Point p, int r) {
  return p.x >= r && p.y >= r && p.x < v.width - r - 1 &&
         p.y < v.height - r - 1;
}

// Inverse compositional translation, 7x7 patch. Gradients are fixed per level.
std::optional<Point> flow(const Pyramid &a, const Pyramid &b, Point p,
                          Point guess) {
  Point d = guess * 0.25f;
  for (int l = 2; l >= 0; l--) {
    auto v = a.view[l];
    Point c = p * (1.f / (1 << l));
    if (l < 2)
      d = d * 2;
    if (!inside(v, c, 4)) {
      if (l == 0)
        return {};
      continue;
    }
    float xx = 0, xy = 0, yy = 0;
    struct Pixel {
      Point offset;
      float value, gx, gy;
    };
    Pixel patch[49];
    auto prepare = [&]<bool reuse>() {
      float cached[81];
      if constexpr (reuse) {
        // The neighboring gradients share 81 interpolations instead of 245.
        samplePatch<4>(v, c, cached);
      }
      int n = 0;
      for (int j = -3; j <= 3; j++)
        for (int i = -3; i <= 3; i++) {
          Point o{float(i), float(j)};
          float x, y, intensity;
          if constexpr (reuse) {
            auto k = i + 4 + (j + 4) * 9;
            x = (cached[k + 1] - cached[k - 1]) * 0.5f;
            y = (cached[k + 9] - cached[k - 9]) * 0.5f;
            intensity = cached[k];
          } else {
            Point q = c + o;
            x = (sample(v, q + Point{1, 0}) - sample(v, q - Point{1, 0})) *
                0.5f;
            y = (sample(v, q + Point{0, 1}) - sample(v, q - Point{0, 1})) *
                0.5f;
            intensity = sample(v, q);
          }
          xx += x * x;
          xy += x * y;
          yy += y * y;
          patch[n++] = {o, intensity, x, y};
        }
    };
#ifndef KT_REFERENCE
    // Across a power of two an intermediate pixel offset can lose a bit.
    // Use the original order of operations there for identical LK updates.
    if (exactOffsets(c, 4.f))
      prepare.template operator()<true>();
    else
#endif
      prepare.template operator()<false>();
    float det = xx * yy - xy * xy;
    if (det < 1000) {
      if (l == 0)
        return {};
      continue;
    }
    for (int k = 0; k < 8; k++) {
      if (!inside(v, c + d, 3))
        return {};
      float rx = 0, ry = 0;
#ifndef KT_REFERENCE
      if (exactOffsets(c + d, 3.f)) {
        float values[49];
        samplePatch<3>(b.view[l], c + d, values);
        for (int i = 0; i < 49; ++i) {
          float error = patch[i].value - values[i];
          rx += patch[i].gx * error;
          ry += patch[i].gy * error;
        }
      } else
#endif
        for (auto &px : patch) {
          float error = px.value - sample(b.view[l], c + d + px.offset);
          rx += px.gx * error;
          ry += px.gy * error;
        }
      Point step{(yy * rx - xy * ry) / det, (xx * ry - xy * rx) / det};
      if (step.squared() > 25)
        return {};
      d = d + step;
      if (step.squared() < 0.0009f)
        break;
    }
  }
  return d;
}

// Constant velocity Kalman filter, covariance [[a,b],[b,c]], pixel units.
struct Axis {
  float p = 0, v = 0, a = 1, b = 0, c = 10000;
  void update(float z, float dt) {
    float t = dt * dt, q = 160000;
    float aa = a + 2 * dt * b + t * c + q * t * t / 4,
          bb = b + dt * c + q * t * dt / 2;
    float residual = z - p - dt * v, s = aa + 1;
    p += dt * v + aa / s * residual;
    v += bb / s * residual;
    a = aa / s;
    b = bb / s;
    c += q * t - bb * bb / s;
  }
};

constexpr int capacity = 32;
void observeFlow(KtDebugFrame *debug, Point p, Point d, KtView v) {
  if (!debug || debug->stage != KT_FLOW || debug->count >= capacity)
    return;
  auto line = debug->tracks + 4 * debug->count++;
  line[0] = p.x / v.width;
  line[1] = p.y / v.height;
  line[2] = (p.x + d.x) / v.width;
  line[3] = (p.y + d.y) / v.height;
}

struct Features {
  std::array<Point, capacity> points;
  int count = 0;
  void detect(KtView v, Point center, Point size, int limit,
              const Hybrid *hybrid = nullptr, int sampling = 2) {
    count = 0;
    const int stride =
        hybrid ? std::clamp(int(std::sqrt(size.x * size.y / 2400)), 2, 6)
               : sampling;
    // Best minimum-eigenvalue corner per cell gives spatial coverage.
    for (int cy = 0; cy < 4; cy++)
      for (int cx = 0; cx < 8; cx++) {
        if (limit < capacity && cx % 2)
          continue;
        Point best{};
        float score = sampling > 2 ? 320.f : 1800.f;
        int x0 = int(center.x + size.x * (cx / 8.f - .5f));
        int y0 = int(center.y + size.y * (cy / 4.f - .5f));
        for (int j = std::max(5, y0);
             j < std::min(v.height - 5, y0 + int(std::ceil(size.y / 4)));
             j += stride)
          for (int i = std::max(5, x0);
               i < std::min(v.width - 5, x0 + int(std::ceil(size.x / 8)));
               i += stride) {
            if (hybrid && hybrid->accepted >= 0 &&
                !hybrid->mask.contains(i, j, hybrid->pose))
              continue;
            // Nine 8-bit gradient products fit exactly in an int and a float.
            int xx = 0, xy = 0, yy = 0;
            for (int y = j - 1; y <= j + 1; y++)
              for (int x = i - 1; x <= i + 1; x++) {
                int u = at(v, x + 1, y) - at(v, x - 1, y),
                    w = at(v, x, y + 1) - at(v, x, y - 1);
                xx += u * u;
                xy += u * w;
                yy += w * w;
              }
            const float diff = xx - yy, cross = xy;
            float val = xx + yy - std::sqrt(diff * diff + 4 * cross * cross);
            if (val > score) {
              score = val;
              best = {float(i), float(j)};
            }
          }
        if (best.x == 0)
          continue;
        bool close = false;
        for (int i = 0; i < count; i++)
          if ((best - points[i]).squared() < 9)
            close = true;
        if (!close)
          points[count++] = best;
      }
  }
  std::optional<Point> displacement(const Pyramid &from, const Pyramid &to,
                                    Point guess, Motion *motion = nullptr,
                                    Point center = {},
                                    KtDebugFrame *debug = nullptr) {
    std::array<float, capacity> dx, dy;
    std::array<Point, capacity> src, disp;
    int n = 0;
    for (int i = 0; i < count; i++) {
      Point p = points[i];
      auto d = flow(from, to, p, guess);
      if (!d)
        continue;
      auto back = flow(to, from, p + *d, *d * (-1));
      if (!back || (*d + *back).squared() > 1.f)
        continue;
      observeFlow(debug, p, *d, from.view[0]);
      if (motion) {
        src[n] = p;
        disp[n] = *d;
      }
      dx[n] = d->x;
      dy[n++] = d->y;
    }
    if (n < 3)
      return {};
    auto median = [&](auto &v) {
      std::nth_element(v.begin(), v.begin() + n / 2, v.begin() + n);
      return v[n / 2];
    };
    Point shift{median(dx), median(dy)};
    if (!motion || n < 4)
      return shift;
    // Least squares on forward/backward inliers close to the median flow.
    Point p{}, d{};
    int inliers = 0;
    for (int i = 0; i < n; ++i) {
      if ((disp[i] - shift).squared() > 36)
        continue;
      p = p + src[i];
      d = d + disp[i];
      ++inliers;
    }
    if (inliers < 4)
      return shift;
    p = p * (1.f / inliers);
    d = d * (1.f / inliers);
    float norm = 0, dot = 0, cross = 0;
    for (int i = 0; i < n; ++i) {
      if ((disp[i] - shift).squared() > 36)
        continue;
      auto u = src[i] - p, v = disp[i] - d;
      norm += u.squared();
      dot += u.x * v.x + u.y * v.y;
      cross += u.x * v.y - u.y * v.x;
    }
    if (norm < 100)
      return shift;
    Motion fit{1 + dot / norm, cross / norm};
    if (fit.scale() < .88f || fit.scale() > 1.14f || std::abs(fit.b) > .16f)
      return shift;
    *motion = fit;
    return d + fit.linear(center - p) - (center - p);
  }
};

// Estimate background motion independently of the selected object. Use
// spatially distributed corners and a deterministic two-point consensus
// fit. A moving foreground patch must not drive the camera roll estimate.
std::optional<Motion> sceneMotion(const Pyramid &from, const Pyramid &to,
                                  Point object, Point size, int quality,
                                  const Motion *prediction = nullptr,
                                  KtDebugFrame *debug = nullptr) {
  auto v = from.view[0];
  Point center{v.width * .5f, v.height * .5f};
  Features grid;
  grid.detect(v, center, center * 2, quality >= 2 ? 16 : capacity, nullptr,
              std::max(5, v.width / 90));
  std::array<Point, capacity> src, dst;
  int n = 0;
  for (int i = 0; i < grid.count; i++) {
    auto p = grid.points[i];
    if (std::abs(p.x - object.x) < size.x * .56f &&
        std::abs(p.y - object.y) < size.y * .56f)
      continue;
    auto q = p - center;
    auto d = flow(from, to, p, prediction ? prediction->apply(q) - q : Point{});
    if (!d)
      continue;
    auto back = flow(to, from, p + *d, *d * (-1));
    if (!back || (*back + *d).squared() > 1.5f)
      continue;
    observeFlow(debug, p, *d, v);
    src[n] = p - center;
    dst[n] = src[n] + *d;
    n++;
  }
  if (n < 4)
    return {};
  const float separation = std::min(v.width, v.height) * .25f;
  Motion best;
  int support = 0;
  for (int i = 0; i < n; ++i)
    for (int j = 0; j < i; ++j) {
      auto p = src[i] - src[j], q = dst[i] - dst[j];
      float den = p.squared();
      if (den < separation * separation)
        continue;
      Motion m{(p.x * q.x + p.y * q.y) / den, (p.x * q.y - p.y * q.x) / den};
      if (prediction) {
        if (m.scale() < .45f || m.scale() > 2.2f ||
            std::hypot(m.a - prediction->a, m.b - prediction->b) > .15f)
          continue;
      } else if (m.a < .90f || m.a > 1.10f || std::abs(m.b) > .16f)
        continue;
      m.offset = dst[i] - m.linear(src[i]);
      int inliers = 0;
      for (int k = 0; k < n; k++)
        inliers += (m.apply(src[k]) - dst[k]).squared() < 3.f;
      if (inliers > support) {
        best = m;
        support = inliers;
      }
    }
  if (support < std::max(4, (n + 1) / 2))
    return {};
  Point a{}, b{};
  for (int i = 0; i < n; i++)
    if ((best.apply(src[i]) - dst[i]).squared() < 3.f) {
      a = a + src[i];
      b = b + dst[i];
    }
  a = a * (1.f / support);
  b = b * (1.f / support);
  float den = 0, dot = 0, cross = 0;
  for (int i = 0; i < n; i++)
    if ((best.apply(src[i]) - dst[i]).squared() < 3.f) {
      auto u = src[i] - a, r = dst[i] - b;
      den += u.squared();
      dot += u.x * r.x + u.y * r.y;
      cross += u.x * r.y - u.y * r.x;
    }
  if (den < separation * separation)
    return {};
  Motion result{dot / den, cross / den};
  result.offset = b - result.linear(a);
  return result;
}

// A sparse match to the original view removes accumulated flow drift.
// Only the in-memory luma pyramid survives between frames. Corrections
// are emitted as increments so saved tracks keep the same motion format.
struct StartFrame {
  Pyramid first;
  Motion pose;
  unsigned frames = 0;
  StartFrame(int w, int h) : first(w, h) {}
  Motion update(const Pyramid &current, Motion delta, int quality) {
    if (frames++ == 0) {
      first.fill(current.view[0]);
      return {};
    }
    Motion predicted = delta.compose(pose);
    if (predicted.scale() < .25f || predicted.scale() > 4.f ||
        predicted.offset.squared() >
            2.f * (first.view[0].width * first.view[0].width +
                   first.view[0].height * first.view[0].height)) {
      predicted = pose;
      delta = {};
    }
    if (frames % (4u << quality) == 0) {
      auto measured = sceneMotion(first, current, {}, {}, quality, &predicted);
      // Avoid snapping to a similar feature in a different part of the image.
      if (measured &&
          (measured->offset - predicted.offset).squared() < 16.f * 16.f) {
        predicted = *measured;
        delta = predicted.compose(pose.inverse());
      }
    }
    pose = predicted;
    return delta;
  }
};

// Fixed appearance anchor prevents gradual drift onto an occluder.
struct Anchor {
  static constexpr int side = 15;
  std::array<Point, side * side> offsets;
  std::array<int, side * side> values;
  float contrast, sumValues, sumSquares;
  void capture(KtView v, Point center, Point size) {
    float sum = 0, sq = 0;
    for (int i = 0; i < side * side; i++) {
      Point o{size.x * ((i % side + .5f) / side - .5f),
              size.y * ((i / side + .5f) / side - .5f)};
      offsets[i] = o;
      int value = edge(v, int(center.x + o.x), int(center.y + o.y));
      values[i] = value;
      sum += value;
      sq += value * value;
    }
    float n = side * side;
    sumValues = sum;
    sumSquares = sq;
    contrast = std::sqrt(std::max(0.f, sq / n - sum * sum / n / n));
  }
  // All coarse candidates at a given y share the same 15 source rows.
  using Rows = std::array<const uint8_t *, side>;
  Rows rows(KtView v, float y) const {
    Rows result;
    for (int j = 0; j < side; ++j) {
      auto r = std::clamp(int(y + offsets[j * side].y), 0, v.height - 1);
      result[j] = v.data + r * v.row;
    }
    return result;
  }

  float correlation(KtView v, Point center, Motion rotation = {}) const {
    // Each sum is bounded by 225 * 255^2, so the integer accumulators
    // preserve every bit of the former single-precision sums.
    int sum = 0, squares = 0, products = 0;
    if (rotation.a == 1.f && rotation.b == 0.f) {
      auto source = rows(v, center.y);
      int columns[side];
      for (int i = 0; i < side; i++)
        columns[i] =
            std::clamp(int(center.x + offsets[i].x), 0, v.width - 1) * v.pixel;
      for (int j = 0; j < side; ++j)
        for (int i = 0; i < side; ++i) {
          int pixel = source[j][columns[i]];
          sum += pixel;
          squares += pixel * pixel;
          products += values[j * side + i] * pixel;
        }
    } else {
      for (int i = 0; i < side * side; i++) {
        auto p = center + rotation.linear(offsets[i]);
        int pixel = edge(v, int(p.x), int(p.y));
        sum += pixel;
        squares += pixel * pixel;
        products += values[i] * pixel;
      }
    }
    const float x = sumValues, xx = sumSquares, y = sum, yy = squares,
                xy = products;
    constexpr float n = side * side;
    float vx = xx - x * x / n, vy = yy - y * y / n;
    if (vx < n * 9 || vy < n * 9)
      return 0;
    return (xy - x * y / n) / std::sqrt(vx * vy);
  }
  float score(KtView v, Point center, const Rows *coarse = nullptr) const {
    const int step = coarse ? 4 : 1;
#ifdef KT_REFERENCE
    int error = 0, n = 0;
    for (int i = 0; i < side * side; i += step) {
      Point p = center + offsets[i];
      error += std::abs(edge(v, int(p.x), int(p.y)) - values[i]);
      n++;
    }
#else
    // Each column/row occurs fifteen times. Only sample positions vary
    // with the candidate. A stride of four advances one column per row.
    int column[side];
    for (int x = 0; x < side; x++)
      column[x] = std::clamp(int(center.x + offsets[x].x), 0, v.width - 1);
    int error = 0;
    if (coarse) {
      // side == 15, so the first selected column advances by one per row.
      for (int y = 0; y < side; ++y) {
        const auto row = (*coarse)[y];
        const int x = y % 4;
        const auto ref = values.data() + y * side + x;
        error += std::abs(int(row[column[x]]) - ref[0]);
        error += std::abs(int(row[column[x + 4]]) - ref[4]);
        error += std::abs(int(row[column[x + 8]]) - ref[8]);
        if (x != 3)
          error += std::abs(int(row[column[x + 12]]) - ref[12]);
      }
    } else {
      auto full = rows(v, center.y);
      for (int y = 0; y < side; y++)
        for (int x = 0; x < side; x++)
          error += std::abs(int(full[y][column[x]]) - values[y * side + x]);
    }
    int n = (side * side + step - 1) / step;
#endif
    return std::max(0.f, 1.f - error / (n * std::max(20.f, contrast * 1.35f)));
  }
};
} // namespace

struct KtTracker {
  int w, h;
  Pyramid previous, current;
  Axis x, y;
  Point center{}, size{};
  Features features;
  Anchor anchor, recent;
  Motion recentMotion;
  std::unique_ptr<Hybrid> hybrid;
  std::unique_ptr<StartFrame> start;
  float matchAt(KtView src, Point p, Motion change = {}) const {
    if (!hybrid)
      return anchor.score(src, p);
    return std::max(anchor.correlation(src, p),
                    recent.correlation(src, p, change.compose(recentMotion)) *
                        .98f);
  }
  Point background(Point guess) {
    Features grid;
    for (int j = 1; j <= 3; j++)
      for (int i = 1; i <= 5; i++) {
        Point p{w * i / 6.f, h * j / 4.f};
        if (std::abs(p.x - center.x) > size.x * .6f ||
            std::abs(p.y - center.y) > size.y * .6f)
          grid.points[grid.count++] = p;
      }
    return grid.displacement(previous, current, {}).value_or(guess);
  }
  bool refine(int64_t time, KtBox b, float quality, const uint8_t *region) {
    if (!hybrid || !state || !region || !(quality >= .45f && quality <= 1) ||
        !(b.x >= 0 && b.y >= 0 && b.w * w >= 5 && b.h * h >= 5 &&
          b.x + b.w <= 1.001f && b.y + b.h <= 1.001f && b.w * b.h < .93f))
      return false;
    auto transform = hybrid->since(time);
    if (!transform)
      return false;
    Footprint candidate({b.x * w, b.y * h}, {b.w * w, b.h * h}, region);
    if (candidate.count == 0 || candidate.area < 12 || candidate.spread < 1)
      return false;
    auto [p, extent] = candidate.bounds(*transform);
    if (!(p.x >= 0 && p.y >= 0 && p.x < w && p.y < h && extent.x <= w * 1.25f &&
          extent.y <= h * 1.25f))
      return false;
    const bool first = hybrid->accepted < 0;
    const bool recovering = state != 1;
    float area = candidate.area, spread = candidate.spread;
    if (!first) {
      // Compare both masks at the same sensor time. Reject an isolated
      // detail even when the network is confident about that detail.
      const float scale = transform->scale() / hybrid->pose.scale();
      const float ratio = area * scale * scale / hybrid->mask.area;
      const float expectedArea = hybrid->referenceArea / (scale * scale);
      const float expectedSpread = hybrid->referenceSpread / scale;
      // Preserve a slowly decaying reference across a succession of
      // smaller results. A real zoom changes the flow scale as well.
      if (area < expectedArea * .56f && spread < expectedSpread * .74f)
        return false;
      area = std::max(area, expectedArea * .96f);
      spread = std::max(spread, expectedSpread * .98f);
      float limit = std::max(w * (recovering ? .32f : .10f),
                             std::sqrt(size.squared()) * .65f);
      if (ratio < .30f || ratio > 3.5f ||
          (p - center).squared() > limit * limit ||
          (recovering && quality < .62f))
        return false;
    }
    // A mask refresh resets its local transform. Keep the unwrapped
    // orientation across refreshes and correct sparse-flow drift modulo pi.
    if (candidate.axis) {
      auto angle = *candidate.axis + std::atan2(transform->b, transform->a);
      if (!hybrid->initialAxis)
        hybrid->initialAxis = angle - hybrid->roll;
      else {
        const float error = std::remainder(
            angle - *hybrid->initialAxis - hybrid->roll, 3.14159265f);
        if (std::abs(error) < .85f)
          hybrid->roll += error * .65f;
      }
    }
    hybrid->pose = *transform;
    hybrid->predicted = {};
    hybrid->accepted = time;
    hybrid->mask = candidate;
    hybrid->referenceArea = area;
    hybrid->referenceSpread = spread;
    size = {std::min(extent.x, float(w)), std::min(extent.y, float(h))};
    center = bound(p);
    if (first || recovering) {
      x = {center.x};
      y = {center.y};
    }
    auto src = previous.view[0];
    // Include a narrow rim so a low-texture object still has trackable edges.
    recent.capture(src, center, size + Point{6, 6});
    recentMotion = {};
    if (first)
      anchor = recent;
    features.detect(src, center, size, capacity, hybrid.get());
    confidence = quality;
    last = hybrid->history[(hybrid->next - 1) % hybrid->history.size()].time;
    state = 1;
    reused = 0;
    return true;
  }
  int64_t last = 0;
  int state = 0, frames = 0;
  float confidence = 0;
  bool stationary = false;
  int reused = 0;
  KtTracker(int width, int height)
      : w(width), h(height), previous(w, h), current(w, h) {}
  Point bound(Point p) const {
    return {std::clamp(p.x, size.x / 2, w - size.x / 2),
            std::clamp(p.y, size.y / 2, h - size.y / 2)};
  }
  void select(KtView src, KtBox box, int64_t time) {
    size = {std::clamp(box.w * w, 8.f, float(w)),
            std::clamp(box.h * h, 8.f, float(h))};
    center = bound({(box.x + box.w / 2) * w, (box.y + box.h / 2) * h});
    x = {center.x};
    y = {center.y};
    last = time;
    anchor.capture(src, center, size);
    if (hybrid) {
      recent = anchor;
      recentMotion = {};
    }
    features.detect(src, center, size, capacity);
    state = features.count >= 3 && anchor.contrast >= 8 ? 1 : 4;
    confidence = state == 1 ? 1 : 0;
    frames = 0;
  }
  std::optional<Point> search(KtView src, Point expected, float dt,
                              int quality, float &score) {
    int radius = int(std::min(w * .25f, 8 + w * .35f * dt));
    if (hybrid)
      radius = std::min(radius, 64);
    if (quality >= 2)
      radius = std::min(radius, 36);
    int stride = std::clamp(int(std::min(size.x, size.y) / 10), 2, 5);
    float best = 0;
    Point candidate = expected;
    for (int j = -radius; j <= radius; j += stride) {
      const auto rows = (hybrid ? recent : anchor)
                            .rows(src, bound(expected + Point{0, float(j)}).y);
      for (int i = -radius; i <= radius; i += stride) {
        Point q = bound(expected + Point{float(i), float(j)});
        float value = (hybrid ? recent.score(src, q, &rows)
                              : anchor.score(src, q, &rows)) -
                      .08f * (i * i + j * j) / (radius * radius);
        if (value > best) {
          best = value;
          candidate = q;
        }
      }
    }
    if (best < .38f)
      return {};
    Point refined = candidate;
    best = .66f;
    for (int j = -stride; j <= stride; j++)
      for (int i = -stride; i <= stride; i++) {
        Point q = bound(candidate + Point{float(i), float(j)});
        float value = matchAt(src, q);
        if (value > best) {
          best = value;
          refined = q;
        }
      }
    if (best <= .66f)
      return {};
    score = best;
    return refined;
  }
  // Compare to the last full update, not the last preview. This bounds
  // cumulative subpixel drift even when motion starts very slowly.
  bool quiet(KtView src, int64_t time) const {
    if (state != 1 || frames < 2 || reused >= 3 || confidence < .75f ||
        time <= last || time - last > 105000 || src.pixel != 1 ||
        x.v * x.v + y.v * y.v > 16.f)
      return false;
    const auto base = previous.view[0];
    int total = 0, changed = 0;
    for (auto offset : anchor.offsets) {
      auto p = center + offset;
      int diff = std::abs(edge(src, int(p.x), int(p.y)) -
                          edge(base, int(p.x), int(p.y)));
      total += diff;
      changed += diff > 16;
      if (changed > 5 || total > 4 * Anchor::side * Anchor::side)
        return false;
    }
    return true;
  }
  KtResult step(KtView src, int64_t time, const KtBox *tap, int quality,
                KtDebugFrame *debug) {
    const bool video = hybrid && hybrid->video;
    const bool idle = !tap && !state && !video;
    if (idle && (!debug || debug->stage == KT_INPUT)) {
      if (debug)
        copyLuma(src, debug->luma, debug->stride);
      return {};
    }
    const auto input = src;
    if (hybrid) {
      if (tap)
        hybrid->reset();
      // The previous pyramid is still needed for flow, but this frame's
      // base level is free to receive the filtered pixels directly.
      src = hybrid->enhance(src, current.data[0].data(), debug);
    }
    // Denoising and gain share a loop. The intermediate bytes were captured
    // there only when requested. A bypass carries the input through unchanged.
    if (debug && !(debug->stage == KT_DENOISED && debug->gain_q8)) {
      copyLuma(debug->stage == KT_INPUT ? input : src, debug->luma, debug->stride);
    }
    if (idle)
      return {};
    Motion change;
    Point old = center;
    if (stationary && !video && !tap && quiet(src, time)) {
      float match = matchAt(src, center);
      if (match >= .75f) {
        ++reused;
        if (debug)
          debug->reused = 1;
        if (hybrid)
          hybrid->push(time, {});
        Point p = bound({x.p, y.p});
        return {{(p.x - size.x / 2) / w, (p.y - size.y / 2) / h, size.x / w,
                 size.y / h},
                0,
                0,
                match,
                1};
      }
    }
    reused = 0;
    current.fill(src);
    src = current.view[0];
    if (video) {
      auto elapsed = time - hybrid->previousTime;
      hybrid->background =
          hybrid->previousTime >= 0 && elapsed > 0 && elapsed < 250000
              ? sceneMotion(previous, current, center,
                            state == 1 ? size : Point{}, quality, nullptr,
                            state || tap ? nullptr : debug)
                    .value_or(Motion{})
              : Motion{};
      if (start)
        hybrid->background =
            start->update(current, hybrid->background, quality);
      hybrid->previousTime = time;
      if (!tap && !state) {
        std::swap(previous, current);
        return {};
      }
    }
    float dt = std::max(0.f, float(time - last) / 1e6f);
    Point velocity{x.v, y.v};
    if (tap)
      select(src, *tap, time);
    else if (state != 4) {
      frames++;
      std::optional<Point> measured;
      float score = 0;
      if (state == 1 && dt <= .25f) {
        auto d =
            features.displacement(previous, current, velocity * dt,
                                  hybrid ? &change : nullptr, center, debug);
        if (d &&
            (*d - velocity * dt).squared() < std::pow(4 + dt * w * .9f, 2)) {
          auto q = bound(center + *d);
          score = matchAt(src, q, change);
          if (score > .56f)
            measured = q;
        }
      }
      if (!measured && (state == 1 || frames % (1 + quality) == 0)) {
        change = {};
        auto guess = velocity * std::min(dt, .55f);
        if (hybrid && state == 1 && quality < 2)
          guess = video ? hybrid->background.offset : background(guess);
        measured = search(src, bound(center + guess), dt, quality, score);
      }
      if (measured) {
        Point delta = *measured - center;
        center = *measured;
        confidence = score;
        if (hybrid) {
          change.offset = center - change.linear(old + hybrid->predicted);
          if (hybrid->accepted >= 0) {
            auto [position, extent] =
                hybrid->mask.bounds(change.compose(hybrid->pose));
            size = extent;
            center = position;
          } else
            size = size * change.scale();
          size = {std::clamp(size.x, 8.f, float(w)),
                  std::clamp(size.y, 8.f, float(h))};
          center = bound(center);
          // Compare features in the orientation at the last reliable update.
          recentMotion = change.compose(recentMotion);
          recentMotion.offset = {};
          if ((frames % 5 == 0 && anchor.correlation(src, center) > .8f) ||
              recentMotion.scale() > 2 || recentMotion.scale() < .5f) {
            recent.capture(src, center, size + Point{6, 6});
            recentMotion = {};
          }
        }
        if (dt > .25f) {
          x = {center.x};
          y = {center.y};
        } else {
          x.update(center.x, dt);
          y.update(center.y, dt);
        }
        if (hybrid) {
          hybrid->predicted = {};
          hybrid->push(time, change);
        }
        if (state != 1 || frames % (4 << quality) == 0)
          features.detect(src, center, size, quality == 2 ? 16 : capacity,
                          hybrid.get());
        else
          for (int i = 0; i < features.count; i++)
            features.points[i] = hybrid ? change.apply(features.points[i])
                                        : features.points[i] + delta;
        state = 1;
        last = time;
      } else {
        state = dt <= .25f ? 2 : 3;
        confidence = 0;
      }
    }
    float t = state == 2 || state == 3 ? std::min(dt, .25f) : 0;
    if (hybrid && (tap || state != 1)) {
      // Predicted frames share the camera filter's decaying velocity.
      // Account for their displacement exactly once on reacquisition.
      auto predicted = velocity * (t * (1 - 2 * t));
      change = {};
      if (!tap)
        change.offset =
            center + predicted - change.linear(old + hybrid->predicted);
      hybrid->predicted = predicted;
      hybrid->push(time, change);
    }
    std::swap(previous, current);
    Point p = bound(Point{x.p, y.p} + Point{x.v, y.v} * (t * (1 - 2 * t)));
    float decay = 1 - 4 * t;
    return {{(p.x - size.x / 2) / w, (p.y - size.y / 2) / h, size.x / w,
             size.y / h},
            x.v * decay / w,
            y.v * decay / h,
            confidence,
            state};
  }
};

KtTracker *kt_create(int w, int h) {
  if (w < 16 || h < 16 || w > 4096 || h > 4096)
    return nullptr;
  try {
    return new KtTracker(w, h);
  } catch (...) {
    return nullptr;
  }
}
void kt_hybrid(KtTracker *t) {
  if (t) {
    try {
      t->hybrid = std::make_unique<Hybrid>();
    } catch (const std::bad_alloc &) {
      // Retain the original tracker if hybrid initialization fails.
    }
  }
}
int kt_refine(KtTracker *t, int64_t time, const KtBox *box, float quality,
              const uint8_t *region) {
  return t && box && t->refine(time, *box, quality, region);
}
void kt_video_motion(KtTracker *t, int mode) {
  if (!t || !t->hybrid)
    return;
  auto &h = *t->hybrid;
  h.video = mode != 0;
  if (mode == 2) {
    if (t->start) {
      t->start->frames = 0;
      t->start->pose = {};
    } else {
      try {
        t->start = std::make_unique<StartFrame>(t->w, t->h);
      } catch (const std::bad_alloc &) { /* Use consecutive flow only. */
      }
    }
  } else
    t->start.reset();
  h.previousTime = -1;
  h.background = {};
}
void kt_read_motion(const KtTracker *t, float *out) {
  std::fill_n(out, 5, 0.f);
  if (!t || !t->hybrid || !t->hybrid->video)
    return;
  auto m = t->hybrid->background;
  out[0] = m.offset.x / t->w;
  out[1] = m.offset.y / t->h;
  out[2] = std::atan2(m.b, m.a);
  out[3] = std::log(m.scale());
  out[4] = t->hybrid->roll;
}
void kt_pose(const KtTracker *t, float *out) {
  auto m = t && t->hybrid ? t->hybrid->pose : Motion{};
  out[0] = m.a;
  out[1] = m.b;
  out[2] = m.offset.x;
  out[3] = m.offset.y;
}
void kt_destroy(KtTracker *t) { delete t; }
void kt_clear_target(KtTracker *t) {
  if (t) {
    if (t->hybrid)
      t->hybrid->reset();
    t->state = 0;
    t->reused = 0;
  }
}
void kt_stationary_mode(KtTracker *t, int enabled) {
  if (t)
    t->stationary = enabled != 0;
}
int kt_reused(const KtTracker *t) { return t && t->reused > 0; }
KtResult kt_step(KtTracker *t, KtView v, int64_t pts, const KtBox *tap,
                 int quality) {
  return kt_step_debug(t, v, pts, tap, quality, nullptr);
}
KtResult kt_step_debug(KtTracker *t, KtView v, int64_t pts, const KtBox *tap,
                       int quality, KtDebugFrame *debug) {
  if (debug) {
    debug->gain_q8 = debug->count = debug->reused = 0;
    debug->vx = debug->vy = 0;
    if (!debug->luma || debug->stride < v.width)
      debug = nullptr;
  }
  if (!t || !v.data || v.width != t->w || v.height != t->h || v.pixel < 1 ||
      v.row < (int64_t(v.width) - 1) * v.pixel + 1 || pts < 0)
    return {};
  if (tap && (!std::isfinite(tap->x) || !std::isfinite(tap->y) ||
              !std::isfinite(tap->w) || !std::isfinite(tap->h)))
    return {};
  auto result = t->step(v, pts, tap, std::clamp(quality, 0, 2), debug);
  // Normalized correlation can round above one for almost identical
  // patches. Keep the public confidence within the track format's range.
  result.confidence = std::clamp(result.confidence, 0.f, 1.f);
  if (debug) {
    debug->vx = result.vx;
    debug->vy = result.vy;
  }
  return result;
}
