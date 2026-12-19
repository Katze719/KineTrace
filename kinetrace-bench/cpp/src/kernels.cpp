#include "image.hpp"
#include <array>
#include <benchmark/benchmark.h>
#include <random>
namespace {
constexpr int w = 1280, h = 720;
struct Input {
  std::vector<uint8_t> a, b, ref;
  Input() : a(w * h), b(w * h), ref(w * h) {
    std::mt19937 rng(31);
    for (auto &n : a)
      n = rng();
    for (auto &n : b)
      n = rng();
    kt::difference_scalar({a.data(), w, h, w, 1}, {b.data(), w, h, w, 1},
                          ref.data(), 73);
  }
};
const Input input;
enum class Path { Scalar, Optimized, Unrolled, Tiled };
template <Path path> void run(benchmark::State &state) {
  int rows = h / state.threads(), offset = rows * w * state.thread_index();
  const auto *a = input.a.data() + offset;
  const auto *b = input.b.data() + offset;
  KtView x{a, w, rows, w, 1}, y{b, w, rows, w, 1};
  std::vector<uint8_t> out(rows * w);
  auto step = [&] {
    if constexpr (path == Path::Scalar)
      kt::difference_scalar(x, y, out.data(), 73);
    if constexpr (path == Path::Optimized)
      kt_difference(x, y, out.data(), 73);
    if constexpr (path == Path::Unrolled) {
      for (int i = 0; i < rows * w; i += 8)
        for (int j = 0; j < 8; j++)
          out[i + j] = std::abs(a[i + j] - b[i + j]) > 73 ? 255 : 0;
    }
    if constexpr (path == Path::Tiled) {
      for (int i = 0; i < rows; i += 16) {
        auto tile = [&](auto p) {
          return KtView{p + i * w, w, std::min(rows - i, 16), w, 1};
        };
        kt_difference(tile(a), tile(b), out.data() + i * w, 73);
      }
    }
    benchmark::ClobberMemory();
  };
  step();
  if (!std::equal(out.begin(), out.end(), input.ref.begin() + offset))
    state.SkipWithError("invalid diff");
  for (auto _ : state)
    step();
  state.SetBytesProcessed(state.iterations() * rows * w * 3);
}
BENCHMARK_TEMPLATE(run, Path::Scalar)->UseRealTime();
BENCHMARK_TEMPLATE(run, Path::Optimized)->Threads(1)->Threads(2)->UseRealTime();
BENCHMARK_TEMPLATE(run, Path::Unrolled)->UseRealTime();
BENCHMARK_TEMPLATE(run, Path::Tiled)->UseRealTime();
} // namespace
