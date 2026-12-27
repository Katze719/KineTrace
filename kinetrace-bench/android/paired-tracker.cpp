#include "kinetrace.h"
#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>
struct BaseTracker;
extern "C" BaseTracker *base_kt_create(int, int);
extern "C" void base_kt_hybrid(BaseTracker *);
extern "C" void base_kt_destroy(BaseTracker *);
extern "C" KtResult base_kt_step(BaseTracker *, KtView, int64_t, const KtBox *,
                                 int);
int main() {
  const int w = 640, h = 360;
  for (bool dim : {false, true}) {
    std::vector<std::vector<uint8_t>> inputs(16, std::vector<uint8_t>(w * h));
    for (int i = 0; i < 16; ++i) {
      int left = 220 + 2 * std::min(i, 16 - i);
      for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
          int u = x - left;
          int pixel = 120 + (x * 3 + y * 7) % 31;
          if (u >= 0 && u < 160 && y >= 100 && y < 244)
            pixel = 32 + ((u / 13 + y / 11) % 2) * 144 + (u * 3 + y) % 48;
          inputs[i][y * w + x] = dim ? pixel / 2 : pixel;
        }
    }
    KtBox box{220.f / w, 100.f / h, 160.f / w, 144.f / h};
    BaseTracker *a = base_kt_create(w, h);
    KtTracker *b = kt_create(w, h);
    if (!a || !b)
      return 2;
    base_kt_hybrid(a);
    kt_hybrid(b);
    using C = std::chrono::steady_clock;
    std::vector<int> times[2];
    int mismatch = 0, hits = 0;
    for (int i = 0; i < 1296; i++) {
      KtResult results[2];
      KtView src{inputs[i % 16].data(), w, h, w, 1};
      // Balance first position for every frame in the 16-image period.
      for (int j = 0; j < 2; j++) {
        int k = ((i + i / 16) + j) % 2;
        auto start = C::now();
        results[k] =
            k ? kt_step(b, src, 33333LL * i, i ? nullptr : &box, 0)
              : base_kt_step(a, src, 33333LL * i, i ? nullptr : &box, 0);
        auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                      C::now() - start)
                      .count();
        if (i >= 96)
          times[k].push_back(ns);
      }
      mismatch += std::memcmp(&results[0], &results[1], sizeof(KtResult)) != 0;
      hits += results[1].state == 1;
    }
    printf("dim=%d hits=%d diff=%d ", int(dim), hits, mismatch);
    printf("before/after (ns) ");
    for (auto &t : times) {
      std::sort(t.begin(), t.end());
      printf("median=%d p95=%d ", t[600], t[1140]);
    }
    puts("");
    base_kt_destroy(a);
    kt_destroy(b);
    if (mismatch || hits != 1296)
      return 1;
  }
}
