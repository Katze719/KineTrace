#include "image.hpp"
#include <array>
#include <cmath>
#include <cstring>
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
    for (int j = 0; j < src.height; j++) {
      auto dst = data[0].data() + j * src.width;
      if (src.pixel == 1)
        std::memcpy(dst, src.data + j * src.row, src.width);
      else
        for (int i = 0; i < src.width; i++)
          dst[i] = at(src, i, j);
    }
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
  for (int j = -R; j <= R; ++j) {
    auto s = v.data + (y + j) * v.row + x;
    auto r = s + v.row;
    for (int i = -R; i <= R; ++i)
      *out++ = (s[i] * (1 - u) + s[i + 1] * u) * (1 - t) +
               (r[i] * (1 - u) + r[i + 1] * u) * t;
  }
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
struct Features {
  std::array<Point, capacity> points;
  int count = 0;
  void detect(KtView v, Point center, Point size, int limit) {
    count = 0;
    // Best minimum-eigenvalue corner per cell gives spatial coverage.
    for (int cy = 0; cy < 4; cy++)
      for (int cx = 0; cx < 8; cx++) {
        if (limit < capacity && cx % 2)
          continue;
        Point best{};
        float score = 1800;
        int x0 = int(center.x + size.x * (cx / 8.f - .5f));
        int y0 = int(center.y + size.y * (cy / 4.f - .5f));
        for (int j = std::max(5, y0);
             j < std::min(v.height - 5, y0 + int(std::ceil(size.y / 4)));
             j += 2)
          for (int i = std::max(5, x0);
               i < std::min(v.width - 5, x0 + int(std::ceil(size.x / 8)));
               i += 2) {
            float xx = 0, xy = 0, yy = 0;
            for (int y = j - 1; y <= j + 1; y++)
              for (int x = i - 1; x <= i + 1; x++) {
                int u = at(v, x + 1, y) - at(v, x - 1, y),
                    w = at(v, x, y + 1) - at(v, x, y - 1);
                xx += u * u;
                xy += u * w;
                yy += w * w;
              }
            float val =
                xx + yy - std::sqrt((xx - yy) * (xx - yy) + 4 * xy * xy);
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
                                    Point guess) {
    std::array<float, capacity> dx, dy;
    int n = 0;
    for (int i = 0; i < count; i++) {
      Point p = points[i];
      auto d = flow(from, to, p, guess);
      if (!d)
        continue;
      auto back = flow(to, from, p + *d, *d * (-1));
      if (!back || (*d + *back).squared() > 1.f)
        continue;
      dx[n] = d->x;
      dy[n++] = d->y;
    }
    if (n < 3)
      return {};
    auto median = [&](auto &v) {
      std::nth_element(v.begin(), v.begin() + n / 2, v.begin() + n);
      return v[n / 2];
    };
    return Point{median(dx), median(dy)};
  }
};

// Fixed appearance anchor prevents gradual drift onto an occluder.
struct Anchor {
  static constexpr int side = 15;
  std::array<Point, side * side> offsets;
  std::array<int, side * side> values;
  float contrast;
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
  Anchor anchor;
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
    features.detect(src, center, size, capacity);
    state = features.count >= 3 && anchor.contrast >= 8 ? 1 : 4;
    confidence = state == 1 ? 1 : 0;
    frames = 0;
  }
  std::optional<Point> search(KtView src, Point expected, float dt,
                              int quality) {
    int radius = int(std::min(w * .25f, 8 + w * .35f * dt));
    if (quality >= 2)
      radius = std::min(radius, 36);
    int stride = std::clamp(int(std::min(size.x, size.y) / 10), 2, 5);
    float best = 0;
    Point candidate = expected;
    for (int j = -radius; j <= radius; j += stride) {
      const auto rows =
          anchor.rows(src, bound(expected + Point{0, float(j)}).y);
      for (int i = -radius; i <= radius; i += stride) {
        Point q = bound(expected + Point{float(i), float(j)});
        float value = anchor.score(src, q, &rows) -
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
        float value = anchor.score(src, q);
        if (value > best) {
          best = value;
          refined = q;
        }
      }
    if (best <= .66f)
      return {};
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
  KtResult step(KtView src, int64_t time, const KtBox *tap, int quality) {
    if (!tap && !state)
      return {};
    if (stationary && !tap && quiet(src, time)) {
      float match = anchor.score(src, center);
      if (match >= .75f) {
        ++reused;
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
    float dt = std::max(0.f, float(time - last) / 1e6f);
    Point velocity{x.v, y.v};
    if (tap)
      select(src, *tap, time);
    else if (state != 4) {
      frames++;
      std::optional<Point> measured;
      if (state == 1 && dt <= .25f) {
        auto d = features.displacement(previous, current, velocity * dt);
        if (d &&
            (*d - velocity * dt).squared() < std::pow(4 + dt * w * .9f, 2)) {
          auto q = bound(center + *d);
          if (anchor.score(src, q) > .56f)
            measured = q;
        }
      }
      if (!measured && (state == 1 || frames % (1 + quality) == 0))
        measured = search(src, bound(center + velocity * std::min(dt, .55f)),
                          dt, quality);
      if (measured) {
        Point delta = *measured - center;
        center = *measured;
        confidence = anchor.score(src, center);
        if (dt > .25f) {
          x = {center.x};
          y = {center.y};
        } else {
          x.update(center.x, dt);
          y.update(center.y, dt);
        }
        if (state != 1 || frames % (4 << quality) == 0)
          features.detect(src, center, size, quality == 2 ? 16 : capacity);
        else
          for (int i = 0; i < features.count; i++)
            features.points[i] = features.points[i] + delta;
        state = 1;
        last = time;
      } else {
        state = dt <= .25f ? 2 : 3;
        confidence = 0;
      }
    }
    std::swap(previous, current);
    float t = state == 2 || state == 3 ? std::min(dt, .25f) : 0;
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
void kt_destroy(KtTracker *t) { delete t; }
void kt_clear_target(KtTracker *t) {
  if (t) {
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
  if (!t || !v.data || v.width != t->w || v.height != t->h || v.pixel < 1 ||
      v.row < (int64_t(v.width) - 1) * v.pixel + 1 || pts < 0)
    return {};
  if (tap && (!std::isfinite(tap->x) || !std::isfinite(tap->y) ||
              !std::isfinite(tap->w) || !std::isfinite(tap->h)))
    return {};
  return t->step(v, pts, tap, std::clamp(quality, 0, 2));
}
