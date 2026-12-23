#include "kinetrace.h"
#include "yuv.hpp"
#include <algorithm>
#include <array>
#include <cassert>
#include <cmath>

void planes() {
  std::array<uint8_t, 12> y{16, 82, 145, 235, 0, 0, 60, 90, 120, 180};
  std::array<uint8_t, 4> uv{128, 128, 90, 240};
  KtView luma{y.data(), 4, 2, 6, 1}, u{uv.data(), 2, 1, 4, 2},
      v{uv.data() + 1, 2, 1, 4, 2};
  assert(kt::readable(luma, 10) && !kt::readable(luma, 9));
  assert(kt::readable(v, 3) && !kt::readable(v, 2));
  std::array<uint8_t, 32> a, b;
  kt::rgba(luma, u, v, 0, a.data());
  assert(a[0] == 0 && a[3] == 255 && a[8] == 255 && a[9] < 130);
  for (int angle : {90, 180, 270}) {
    kt::rgba(luma, u, v, angle, b.data());
    for (int i = 0; i < 8; i++) {
      int j = angle == 180  ? 7 - i
              : angle == 90 ? 2 * (i % 4) + 1 - i / 4
                            : 2 * (3 - i % 4) + i / 4;
      for (int k = 0; k < 4; k++)
        assert(a[i * 4 + k] == b[j * 4 + k]);
    }
  }
}

void colorRows() {
  // Compare fast paths to the general (rotated) code with non-vector tails,
  // padded rows and both full-size and 4:2:0 chroma.
  constexpr int w = 70, h = 18;
  std::array<uint8_t, (w + 5) * h> y;
  std::array<uint8_t, (2 * w + 5) * h> u, v;
  for (size_t i = 0; i < y.size(); ++i)
    y[i] = uint8_t(i * 19);
  for (size_t i = 0; i < u.size(); ++i) {
    u[i] = uint8_t(i * 137);
    v[i] = uint8_t(i * 17);
  }
  std::array<uint8_t, w * h * 4> result, reverse;
  KtView luma{y.data(), w, h, w + 5, 1};
  for (int scale : {1, 2}) {
    for (int stride : {1, 2}) {
      KtView cb{u.data(), w / scale, h / scale, w / scale * stride + 3, stride};
      KtView cr{v.data(), w / scale, h / scale, w / scale * stride + 5, stride};
      kt::rgba(luma, cb, cr, 0, result.data());
      kt::rgba(luma, cb, cr, 180, reverse.data());
      for (int i = 0; i < w * h; ++i)
        for (int c = 0; c < 4; ++c)
          assert(result[4 * i + c] == reverse[4 * (w * h - 1 - i) + c]);
    }
  }
}

void debugPlanes() {
  // Exercise vectorized rows, their scalar tails and both clamped edges.
  constexpr int w = 67, h = 25;
  auto t = kt_create(w, h);
  kt_hybrid(t);
  std::array<uint8_t, (2 * w + 3) * h> input;
  std::array<uint8_t, (w + 4) * h> output;
  int64_t time = 0;
  for (int pixel : {1, 2}) {
    int row = w * pixel + (pixel == 1 ? 0 : 3);
    KtView v{input.data(), w, h, row, pixel};
    auto at = [&](int x, int y) -> uint8_t & {
      return input[y * row + x * pixel];
    };
    for (int light : {40, 75, 96}) {
      input.fill(255);
      for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
          at(x, y) = (x % 16 || y % 16) ? (x * 23 + y * 17) % 256 : light;
      const int gain = light == 96 ? 0 : std::min(512, 96 * 256 / light);
      for (auto stage : {KT_INPUT, KT_DENOISED, KT_ENHANCED}) {
        output.fill(255);
        KtDebugFrame debug{stage, output.data(), w + 4};
        auto r = kt_step_debug(t, v, ++time, nullptr, 0, &debug);
        assert(r.state == 0);
        if (stage != KT_INPUT)
          assert(debug.gain_q8 == gain);
        for (int y = 0; y < h; ++y) {
          for (int x = 0; x < w; ++x) {
            int value = at(x, y);
            if (gain && stage != KT_INPUT) {
              value = (2 * value + at(std::min(x + 1, w - 1), y) +
                       at(x, std::min(y + 1, h - 1)) + 2) /
                      4;
              if (stage == KT_ENHANCED)
                value = std::min(255, value * gain / 256);
            }
            assert(output[y * debug.stride + x] == value);
          }
          assert(output[y * debug.stride + w] == 255);
        }
      }
    }
  }
  kt_destroy(t);
}

void rotationAndScale() {
  constexpr int w = 240, h = 160;
  auto t = kt_create(w, h);
  kt_hybrid(t);
  std::array<uint8_t, w * h> gray, pixels;
  KtDebugFrame debug{KT_FLOW, pixels.data(), w};
  auto baseline = kt_create(w, h);
  kt_hybrid(baseline);
  KtView v{gray.data(), w, h, w, 1};
  KtBox box{.3f, .25f, .4f, .5f};
  for (int n = 0; n < 4; n++) {
    float angle = .012f * n, scale = 1 + .009f * n;
    for (int j = 0; j < h; ++j)
      for (int i = 0; i < w; ++i) {
        float a = i - 120, b = j - 80;
        float x = (a * std::cos(angle) + b * std::sin(angle)) / scale;
        float y = (b * std::cos(angle) - a * std::sin(angle)) / scale;
        gray[j * w + i] =
            uint8_t(124 + 52 * std::sin(x * .48f) + 48 * std::cos(y * .55f));
      }
    auto expected = kt_step(baseline, v, 1 + n * 33333, n ? nullptr : &box, 0);
    auto actual =
        kt_step_debug(t, v, 1 + n * 33333, n ? nullptr : &box, 0, &debug);
    assert(actual.state == 1 && actual.state == expected.state);
    assert(actual.box.x == expected.box.x && actual.box.y == expected.box.y);
    assert(debug.vx == expected.vx && debug.vy == expected.vy);
    assert(n == 0 ? debug.count == 0 : debug.count >= 3 && debug.count <= 32);
  }
  kt_destroy(baseline);
  std::array<uint8_t, 1024> region;
  region.fill(1);
  assert(kt_refine(t, 1, &box, .9f, region.data()));
  float pose[4];
  kt_pose(t, pose);
  assert(std::abs(pose[0] - 1.026f) < .015f);
  assert(std::abs(pose[1] - .037f) < .015f);
  kt_destroy(t);
}

void rejectPartialMask() {
  constexpr int w = 240, h = 160;
  auto t = kt_create(w, h);
  kt_hybrid(t);
  std::array<uint8_t, w * h> gray;
  for (int i = 0; i < w * h; i++)
    gray[i] = ((i % w / 9 + i / w / 8) % 2) * 120 + 30;
  KtView v{gray.data(), w, h, w, 1};
  KtBox object{.4f, .1f, .2f, .8f};
  KtBox label{.4f, .4f, .2f, .31f};
  std::array<uint8_t, 1024> region;
  region.fill(1);
  kt_step(t, v, 1, &object, 0);
  assert(kt_refine(t, 1, &object, .9f, region.data()));
  for (int i = 1; i <= 5; i++) {
    auto frame = kt_step(t, v, i * 33333, nullptr, 0);
    assert(frame.box.h > .60f);
    KtBox reduced{.4f, .1f, .2f, .8f - .085f * i};
    if (i < 3)
      assert(kt_refine(t, i * 33333, &reduced, .9f, region.data()));
    else
      assert(!kt_refine(t, i * 33333, &label, .99f, region.data()));
  }
  kt_step(t, v, 200000, nullptr, 0);
  KtBox rotated{.233333f, .35f, .533333f, .30f};
  assert(kt_refine(t, 200000, &rotated, .92f, region.data()));
  kt_step(t, v, 233333, &label, 0);
  assert(kt_refine(t, 233333, &label, .91f, region.data()));
  kt_destroy(t);
}

void confidenceRange() {
  constexpr int w = 120, h = 80;
  auto t = kt_create(w, h);
  kt_hybrid(t);
  std::array<uint8_t, w * h> pixels;
  KtView v{pixels.data(), w, h, w, 1};
  KtBox box{.2f, .25f, .3f, .5f};
  for (int i = 0; i < 2; i++) {
    for (int y = 0; y < h; y++)
      for (int x = 0; x < w; x++)
        pixels[y * w + x] = 130 + i * 6 + ((x / 6 + y / 6) % 2) * 17;
    auto r = kt_step(t, v, i * 33333, i == 0 ? &box : nullptr, 0);
    assert(r.state == 1 && r.confidence > .99f && r.confidence <= 1.f);
  }
  kt_destroy(t);
}

int main() {
  confidenceRange();
  colorRows();
  debugPlanes();
  rejectPartialMask();
  rotationAndScale();
  planes();
  constexpr int w = 240, h = 160;
  auto t = kt_create(w, h);
  kt_hybrid(t);
  std::array<uint8_t, w * h> gray;
  std::array<uint8_t, 1024> region;
  region.fill(1);
  KtView v{gray.data(), w, h, w, 1};
  KtBox box{.25f, .25f, .4f, .5f};
  float pose[4];
  auto correct = [&](int64_t time, float q = .9f) {
    return kt_refine(t, time, &box, q, region.data());
  };
  for (int i = 0; i < 9; i++) {
    gray.fill(18);
    for (int y = 40; y < 120; y++)
      for (int x = 60; x < 156; x++)
        gray[y * w + x + 2 * i] = 28 + i + ((x / 9 + y / 8) % 2) * 32;
    auto r = kt_step(t, v, 1000 + i * 33333, i == 0 ? &box : nullptr, 0);
    assert(r.state == 1);
    if (i == 4) {
      assert(!correct(999));
      assert(!correct(1000, .2f));
      assert(correct(1000));
      assert(!correct(1000));
    }
    if (i >= 4) {
      kt_pose(t, pose);
      assert(std::abs(pose[0] * 108 - pose[1] * 80 + pose[2] - 108 - 2 * i) <
             2);
    }
  }
  kt_step(t, v, 400000, &box, 0);
  assert(!correct(1000 + 8 * 33333));
  gray.fill(20);
  kt_step(t, v, 1400000, nullptr, 0);
  assert(!correct(400000));
  assert(correct(1400000));
  kt_clear_target(t);
  assert(!correct(1400000));
  kt_destroy(t);
}
