// Fixed-input benchmark. Reads the ten-second tests/fixture.py clip predecoded as gray8.
// The timed region excludes disk I/O, allocation and CSV output.
#include "kinetrace.h"
#include <algorithm>
#include <array>
#include <bit>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <sched.h>
#include <string_view>
#include <time.h>
#include <vector>
using Clock = std::chrono::steady_clock;
constexpr int w = 640, h = 360, frames = 300;

struct Row {
  long long ns, cpu;
  int core;
  KtResult result;
};
long long threadTime() {
  timespec spec{};
  clock_gettime(CLOCK_THREAD_CPUTIME_ID, &spec);
  return spec.tv_sec * 1000000000LL + spec.tv_nsec;
}
bool replay(FILE *file, int run) {
  std::rewind(file);
  std::unique_ptr<KtTracker, decltype(&kt_destroy)> tracker(kt_create(w, h),
                                                            kt_destroy);
  if (!tracker)
    return false;
  KtBox selection{15.f / 960, 286.f / 540, 90.f / 960, 60.f / 540};
  std::vector<uint8_t> pixels(w * h);
  std::array<Row, frames> rows{};
  for (int id = 0; id < frames; id++) {
    if (std::fread(pixels.data(), 1, pixels.size(), file) != pixels.size())
      return false;
    int64_t pts = (id * 1000000LL + 15) / 30;
    auto &row = rows[id];
    auto cpu = threadTime();
    auto start = Clock::now();
    row.result = kt_step(tracker.get(), {pixels.data(), w, h, w, 1}, pts,
                         id ? nullptr : &selection, 0);
    row.ns = std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() -
                                                                  start)
                 .count();
    row.cpu = threadTime() - cpu;
    row.core = sched_getcpu();
  }
  if (run > 0)
    for (int i = 0; i < frames; i++) {
      auto [ns, cpu, core, r] = rows[i];
      std::printf("%d,%d,%lld,%lld,%d,%d,%.9g,%.9g,%.9g,%.9g,%.9g\n", run, i,
                  ns, cpu, core, r.state, r.box.x, r.box.y, r.vx, r.vy,
                  r.confidence);
    }
  return true;
}
// Fixed textured input for ten separate trackers. Keep setup and validation
// outside the timed interval. The image is generated locally without a camera.
int workload() {
  std::vector<uint8_t> large(w * h * 4), small(w * h);
  for (unsigned i = 0; i < large.size(); i++)
    large[i] = std::rotr(i * 2654435761u, 13);
  std::puts("run,frame,resize_ns,ten_regions_ns");
  for (int n = 0; n < 3; n++) {
    std::array<KtTracker *, 10> trackers;
    for (auto &t : trackers)
      if (!(t = kt_create(w, h)))
        return 1;
    for (int id = 0; id < 110; id++) {
      auto start = Clock::now();
      kt_resize({large.data(), w * 2, h * 2, w * 2, 1}, small.data(), w, h);
      auto middle = Clock::now();
      std::array<KtResult, 10> results;
      for (int i = 0; i < 10; i++) {
        KtBox box{.05f + .08f * i, .4f, .1f, .15f};
        results[i] = kt_step(trackers[i], {small.data(), w, h, w, 1},
                             33333LL * id, id ? nullptr : &box, 0);
      }
      auto end = Clock::now();
      for (auto &r : results)
        if (r.state != 1 || r.confidence != 1)
          return 1;
      if (id >= 10)
        std::printf(
            "%d,%d,%lld,%lld\n", n, id,
            (long long)std::chrono::duration_cast<std::chrono::nanoseconds>(
                middle - start)
                .count(),
            (long long)std::chrono::duration_cast<std::chrono::nanoseconds>(
                end - middle)
                .count());
    }
    for (auto t : trackers)
      kt_destroy(t);
  }
  return 0;
}

// Measure the Android hybrid tracker without camera scheduling or model time.
// Include the debug copy when requested. Check the image outside the timer.
int pipeline() {
  std::puts("scene,stage,tracked,median_ns,p90_ns,checksum");
  for (bool dim : {false, true}) {
    std::array<std::vector<uint8_t>, 16> inputs;
    for (int i = 0; i < int(inputs.size()); ++i) {
      auto &src = inputs[i];
      src.resize(w * h);
      int left = 220 + 2 * std::min(i, 16 - i);
      for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
          int u = x - left;
          int pixel = 120 + (x * 3 + y * 7) % 31;
          if (u >= 0 && u < 160 && y >= 100 && y < 244)
            pixel = 32 + ((u / 13 + y / 11) % 2) * 144 + (u * 3 + y) % 48;
          src[y * w + x] = dim ? pixel / 2 : pixel;
        }
    }
    for (int stage : {0, 1, 2, 3, 4}) {
      std::unique_ptr<KtTracker, decltype(&kt_destroy)> t(kt_create(w, h),
                                                          kt_destroy);
      if (!t)
        return 1;
      kt_hybrid(t.get());
      KtBox selection{220.f / w, 100.f / h, 160.f / w, 144.f / h};
      std::vector<uint8_t> pixels(w * h);
      KtDebugFrame debug{};
      debug.stage = stage ? KtDebugStage(stage) : KT_INPUT;
      debug.luma = pixels.data();
      debug.stride = w;
      std::array<long long, frames> ns;
      uint32_t hash = 0;
      int hits = 0;
      for (int i = 0; i < frames + 32; ++i) {
        KtView src{inputs[i % inputs.size()].data(), w, h, w, 1};
        auto start = Clock::now();
        auto result =
            kt_step_debug(t.get(), src, 33333LL * i, i ? nullptr : &selection,
                          0, stage ? &debug : nullptr);
        auto elapsed = Clock::now() - start;
        if (i < 32)
          continue;
        ns[i - 32] =
            std::chrono::duration_cast<std::chrono::nanoseconds>(elapsed)
                .count();
        hits += result.state == 1;
        hash = hash * 31 + std::bit_cast<uint32_t>(result.box.x);
        if (stage && i % 17 == 0)
          for (auto v : pixels)
            hash = hash * 31 + v;
      }
      std::sort(ns.begin(), ns.end());
      std::printf("%s,%d,%d,%lld,%lld,%u\n", dim ? "dim" : "bright", stage,
                  hits, ns[frames / 2], ns[frames * 9 / 10], hash);
    }
  }
  return 0;
}

int main(int argc, char **argv) {
  if (argc == 2 && std::string_view(argv[1]) == "--pipeline")
    return pipeline();
  if (argc == 2 && std::string_view(argv[1]) == "--workload")
    return workload();
  if (argc != 3)
    return 2;
  auto input = std::fopen(argv[1], "rb");
  if (!input)
    return 1;
  int n = std::atoi(argv[2]);
  std::puts("run,frame,ns,cpu_ns,core,state,x,y,vx,vy,confidence");
  for (int i = 0; i <= n; i++)
    if (!replay(input, i))
      return 1;
  std::fclose(input);
}
