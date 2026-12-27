#include "mask_refresh.hpp"
#include <cassert>
#include <vector>

int main() {
  constexpr int w = 320, h = 180, stride = 2 * w + 5;
  std::vector<uint8_t> pixels(stride * h, 80);
  KtView y{pixels.data(), w, h, stride, 2};
  float p[25] = {.25f, .25f, .5f, .5f};
  p[8] = p[9] = p[12] = 1;
  kt::MaskRefresh refresh;
  auto due = [&](int64_t time, bool reliable = true) {
    return refresh.needsImage(y, time, p, reliable);
  };
  assert(due(0));
  for (int i = 1; i < 10; i++) {
    std::fill(pixels.begin(), pixels.end(), 80 + i % 3);
    assert(!due(i * 30000));
  }
  assert(due(300000));
  assert(!due(333333));
  // Local occlusion without a moving bounding box.
  for (int j = 50; j < 90; j++)
    for (int i = 90; i < 120; i++)
      pixels[j * stride + 2 * i] = 255;
  assert(due(366666));
  assert(!due(399999));
  p[0] += .003f;
  assert(!due(433332));
  p[0] += .003f;
  assert(due(466665));
  p[23] = .05f;
  assert(due(499998));
  p[23] = 0;
  assert(due(533331));
  p[12] = 2;
  assert(due(566664));
  assert(due(599997, false));
  assert(due(633330));
  p[8] = 2;
  assert(due(666663));
  p[8] = 1;
  p[9] = .6f;
  assert(due(699996));
  p[9] = 1;
  p[0] = -.05f;
  p[1] = .9f;
  assert(due(733329));
  assert(!due(766662));
  assert(due(20));
}
