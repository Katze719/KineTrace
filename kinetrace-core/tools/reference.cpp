#include "image.hpp"
#include <cassert>
#include <chrono>
#include <fstream>
#include <iostream>
#include <string>

// Small raw-file adapter for comparison with the Python OpenCV wheel.
int main(int argc, char **argv) {
  if (argc != 4)
    return 2;
  std::string dir = argv[1];
  const int w = std::stoi(argv[2]), h = std::stoi(argv[3]);
  if (w < 2 || h < 2 || w > 4096 || h > 4096)
    return 2;
  std::vector<uint8_t> a(w * h * 3), b(w * h), out(w * h);
  auto load = [&](std::string name, auto &buf) {
    std::ifstream file(dir + "/" + name, std::ios::binary);
    return bool(file.read(reinterpret_cast<char *>(buf.data()), buf.size()));
  };
  if (!load("rgb", a) || !load("y", b))
    return 1;
  KtView rgb{a.data(), w, h, 3 * w, 3}, first{a.data(), w, h, w * 3, 3},
      second{b.data(), w, h, w, 1};
  auto bench = [&](std::string name, int count, auto op) {
    for (int i = 0; i < 5; i++)
      op();
    auto start = std::chrono::steady_clock::now();
    for (int i = 0; i < 20; i++)
      op();
    auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                  std::chrono::steady_clock::now() - start)
                  .count();
    std::cout << name << " " << ns / 20 << '\n';
    std::ofstream(dir + "/" + name, std::ios::binary)
        .write(reinterpret_cast<char *>(out.data()), count);
  };
  bench("gray", w * h, [&] { kt::gray(rgb, out.data()); });
  bench("gaussian", w * h, [&] { kt::gaussian(second, out.data()); });
  bench("sobel", w * h, [&] { kt::sobel(second, out.data()); });
  bench("mask", w * h, [&] { kt::threshold(second, out.data(), 175); });
  bench("diff", w * h, [&] { kt_difference(first, second, out.data(), 37); });
  bench("resize", w / 2 * (h / 2),
        [&] { kt::resize(second, out.data(), w / 2, h / 2); });
  kt::threshold(second, out.data(), 175);
  std::ofstream regions(dir + "/regions");
  for (auto r : kt::regions({out.data(), w, h, w, 1}))
    regions << r.x << " " << r.y << " " << r.w << " " << r.h << " " << r.area
            << "\n";
}
