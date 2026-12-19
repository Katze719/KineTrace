#include "kinetrace.h"
#include <array>
#include <cassert>
#include <cmath>
int main() {
  auto t = kt_create(120, 80);
  std::array<uint8_t, 80 * 245> plane{};
  KtView v{plane.data(), 120, 80, 245, 2};
  KtBox box{.2f, .25f, .3f, .5f};
  assert(kt_step(t, v, 0, nullptr, 0).state == 0);
  assert(kt_step(t, v, 1, &box, 0).state == 4);
  for (int n = 0; n < 40; n++) {
    plane.fill(0);
    if (n < 15 || n >= 25)
      for (int y = 20; y < 60; y++)
        for (int x = 24; x < 60; x++)
          plane[y * 245 + (x + n) * 2] = ((x / 6 + y / 6) % 2) * 200 + 40;
    auto r = kt_step(t, v, 2 + n * 33333, n == 0 ? &box : nullptr, 0);
    if (n < 15 || n >= 25) {
      assert(r.state == 1);
      assert(std::abs(r.box.x * 120 - 24 - n) < 2);
    } else
      assert(r.state == (n <= 21 ? 2 : 3));
  }
  kt_destroy(t);
}
