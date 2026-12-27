#include "kinetrace.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <vector>

int main() {
  constexpr int w = 320, h = 180;
  auto t = kt_create(w, h);
  std::vector<uint8_t> data((w + 7) * h);
  KtView src{data.data(), w, h, w + 7, 1};
  KtBox box{.375f, .3f, .25f, .4f};
  auto paint = [&](int shift, int noise) {
    std::fill(data.begin(), data.end(), 0);
    for (int y = 54; y < 126; ++y)
      for (int x = 120; x < 200; ++x)
        data[y * (w + 7) + x + shift] =
            30 + ((x / 9 + y / 8) % 2) * 185 + noise;
  };
  paint(0, 0);
  for (int n = 0; n < 6; n++) {
    assert(kt_step(t, src, n * 33333, n ? nullptr : &box, 0).state == 1);
    assert(!kt_reused(t));
  }
  kt_stationary_mode(t, 1);
  for (int n = 6; n < 11; n++) {
    paint(0, n % 2);
    assert(kt_step(t, src, n * 33333, nullptr, 0).state == 1);
    assert(kt_reused(t) == (n != 9));
  }
  paint(3, 0);
  auto r = kt_step(t, src, 11 * 33333, nullptr, 0);
  assert(!kt_reused(t) && r.state == 1 && r.box.x * w > 121);
  for (int n = 12; n < 20; n++) {
    kt_step(t, src, n * 33333, n == 12 ? &box : nullptr, 0);
    if (n == 12)
      assert(!kt_reused(t));
  }
  std::fill(data.begin(), data.end(), 0);
  assert(kt_step(t, src, 20 * 33333, nullptr, 0).state == 2);
  assert(!kt_reused(t));
  assert(kt_step(t, src, 31 * 33333, nullptr, 0).state == 3);
  kt_clear_target(t);
  paint(0, 0);
  assert(kt_step(t, src, 32 * 33333, nullptr, 0).state == 0);
  assert(kt_step(t, src, 33 * 33333, &box, 0).state == 1);
  kt_destroy(t);
}
