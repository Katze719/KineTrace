#include "kinetrace.h"
#include <algorithm>
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <new>
#include <vector>

static size_t allocations = 0, bytes = 0;
void *operator new(size_t n) {
  ++allocations;
  bytes += n;
  if (auto p = std::malloc(n))
    return p;
  throw std::bad_alloc();
}
void operator delete(void *p) noexcept { std::free(p); }
void operator delete(void *p, size_t) noexcept { std::free(p); }
int main() {
  constexpr int w = 640, h = 360;
  std::vector<uint8_t> v(w * h);
  for (int y = 0; y < h; y++)
    for (int x = 0; x < w; x++)
      v[y * w + x] = ((x / 6 + y / 6) % 2) * 255;
  bytes = 0;
  auto t = kt_create(w, h);
  assert(t);
  kt_hybrid(t);
  auto buffer = bytes;
  KtBox box{.4f, .4f, .2f, .2f};
  KtView src{v.data(), w, h, w, 1};
  assert(kt_step(t, src, 0, &box, 0).state == 1);
  allocations = 0;
  for (int i = 1; i <= 100; i++) {
    if (i == 81)
      std::fill(v.begin(), v.end(), 0);
    auto r = kt_step(t, src, i * 33333, nullptr, 0);
    if (i <= 80)
      assert(r.state == 1);
    if (i == 100)
      assert(r.state == 3);
  }
  assert(allocations == 0);
  assert(buffer < 1024 * 1024);
  std::printf("tracker heap bytes=%zu frame allocations=%zu\n", buffer,
              allocations);
  kt_destroy(t);
}
