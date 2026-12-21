#include "kinetrace.h"
#include "yuv.hpp"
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

void rotationAndScale() {
  constexpr int w = 240, h = 160;
  auto t = kt_create(w, h);
  kt_hybrid(t);
  std::array<uint8_t, w * h> gray;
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
    assert(kt_step(t, v, 1 + n * 33333, n ? nullptr : &box, 0).state == 1);
  }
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

int main() {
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
