#include "kinetrace.h"
#include <array>
#include <cassert>
#include <cmath>

int main() {
  constexpr int w = 480, h = 270;
  std::array<uint8_t, w * h> gray;
  KtView view{gray.data(), w, h, w, 1};
  auto tracker = kt_create(w, h);
  kt_hybrid(tracker);
  kt_video_motion(tracker, 1);
  // Upright image rotates clockwise around the center while translating
  // and zooming in. No target is required to estimate camera shake.
  float motion[5];
  auto draw = [&](int n) {
    float angle = n * .018f;
    float scale = 1 + n * .008f;
    for (int y = 0; y < h; y++)
      for (int x = 0; x < w; x++) {
        float u = x - w / 2 - 3 * n, v = y - h / 2 + 2 * n;
        float i = (u * std::cos(angle) + v * std::sin(angle)) / scale;
        float j = (v * std::cos(angle) - u * std::sin(angle)) / scale;
        gray[y * w + x] =
            uint8_t(124 + 36 * std::sin(i * .28f) + 46 * std::cos(j * .34f) +
                    30 * std::sin((i - j) * .16f));
      }
  };
  for (int n = 0; n < 3; ++n) {
    draw(n);
    assert(kt_step(tracker, view, n * 33333, nullptr, 0).state == 0);
    kt_read_motion(tracker, motion);
    if (n == 0) {
      for (float f : motion)
        assert(f == 0);
      continue;
    }
    assert(std::abs(motion[0] * w - 3) < .4f);
    assert(std::abs(motion[1] * h + 2) < .4f);
    assert(std::abs(motion[2] - .018f) < .003f);
    assert(std::abs(motion[3] - .008f) < .003f);
  }
  kt_step(tracker, view, 800000, nullptr, 0);
  kt_read_motion(tracker, motion);
  for (float f : motion)
    assert(f == 0);
  // A gap disables consecutive flow. Matching the starting view on the
  // fourth frame must recover the missing movement without a selection.
  kt_video_motion(tracker, 2);
  for (int n = 0; n < 4; ++n) {
    draw(n == 3 ? 1 : 0);
    kt_step(tracker, view, 850000 + n * 33333 + (n == 3 ? 300000 : 0), nullptr,
            0);
  }
  kt_read_motion(tracker, motion);
  assert(std::abs(motion[0] * w - 3) < .4f);
  assert(std::abs(motion[1] * h + 2) < .4f);
  assert(std::abs(motion[2] - .018f) < .003f);
  assert(std::abs(motion[3] - .008f) < .003f);
  kt_video_motion(tracker, 2);
  draw(2);
  kt_step(tracker, view, 1300000, nullptr, 0);
  kt_read_motion(tracker, motion);
  for (float f : motion)
    assert(f == 0);
  kt_video_motion(tracker, 1);
  // Model refreshes change the local mask transform. The subject roll
  // must still cross the 90 degree axis ambiguity without a half turn.
  KtBox box{.3f, .14f, .4f, .72f};
  std::array<uint8_t, 1024> mask;
  gray.fill(110);
  for (int n = 0; n <= 12; n++) {
    float angle = n * .16f;
    for (int y = 0; y < 32; y++)
      for (int x = 0; x < 32; x++) {
        float a = x - 15.5f, b = y - 15.5f;
        mask[y * 32 + x] =
            std::abs(a * std::sin(angle) - b * std::cos(angle)) < 4.f;
      }
    int64_t time = 1400000 + n * 33333;
    kt_step(tracker, view, time, n ? nullptr : &box, 0);
    assert(kt_refine(tracker, time, &box, .9f, mask.data()));
    kt_read_motion(tracker, motion);
    assert(std::abs(motion[4] - angle) < .18f);
  }
  kt_video_motion(tracker, 0);
  kt_read_motion(tracker, motion);
  for (float f : motion)
    assert(f == 0);
  kt_destroy(tracker);
}
