#include "image.hpp"
#include <array>
#include <cassert>
#include <cmath>
#include <random>

int main() {
  std::mt19937 rng(31);
  for (int w : {1, 15, 16, 17, 33, 127})
    for (int p : {1, 2, 3}) {
      int stride = w * p + 7;
      std::vector<uint8_t> a(stride * 9), b(a), ref(w * 9), out(ref);
      for (auto &n : a)
        n = rng();
      for (auto &n : b)
        n = rng();
      KtView x{a.data(), w, 9, stride, p}, y{b.data(), w, 9, stride, p};
      kt::difference_scalar(x, y, ref.data(), 73);
      kt_difference(x, y, out.data(), 73);
      assert(ref == out);
      kt::resize(x, out.data(), w, 9);
      for (int i = 0; i < 9 * w; i++)
        assert(out[i] == a[stride * (i / w) + p * (i % w)]);
    }
  // Fast 2:1 and 3:2 paths must agree with the general bilinear path.
  for (int w : {3, 4, 33, 66, 128}) {
    int h = 18, stride = w + 11;
    std::vector<uint8_t> in(stride * h), spaced(2 * stride * h);
    for (int i = 0; i < stride * h; ++i)
      spaced[2 * i] = in[i] = rng();
    for (auto ratio : {2, 3}) {
      if (w % ratio != 0)
        continue;
      int ow = w / ratio * (ratio - 1), oh = h / ratio * (ratio - 1);
      std::vector<uint8_t> fast(ow * oh), slow(ow * oh);
      kt_resize({in.data(), w, h, stride, 1}, fast.data(), ow, oh);
      kt_resize({spaced.data(), w, h, stride * 2, 2}, slow.data(), ow, oh);
      assert(fast == slow);
    }
  }
  uint8_t rgb[] = {255, 0, 0, 0, 255, 0, 0, 0, 255}, out[9]{};
  kt::gray({rgb, 3, 1, 9, 3}, out);
  assert(out[0] == 77 && out[1] == 149 && out[2] == 29);
  uint8_t impulse[] = {0, 0, 0, 0, 255, 0, 0, 0, 0};
  KtView v{impulse, 3, 3, 3, 1};
  kt::gaussian(v, out);
  assert(out[4] == 64 && out[1] == 32 && out[0] == 16);
  kt::sobel(v, out);
  assert(out[4] == 0 && out[1] == 255);
  kt::threshold(v, out, 254);
  assert(out[4] == 255 && out[0] == 0);
  impulse[0] = 255;
  impulse[8] = 255;
  assert(kt::regions(v).size() == 3);
  impulse[1] = 255;
  auto r = kt::regions(v);
  assert(r.size() == 2 && r[0].area == 3 && r[0].w == 2 && r[0].h == 2);
}
