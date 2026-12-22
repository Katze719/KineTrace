#include <algorithm>
#include <android/bitmap.h>
#include <cstdint>
#include <cstring>
#include <jni.h>

namespace {
struct AlphaBitmap {
  JNIEnv *env;
  jobject bitmap;
  AndroidBitmapInfo info{};
  void *pixels = nullptr;

  bool lock() {
    return AndroidBitmap_getInfo(env, bitmap, &info) ==
               ANDROID_BITMAP_RESULT_SUCCESS &&
           info.format == ANDROID_BITMAP_FORMAT_A_8 &&
           info.stride >= info.width &&
           AndroidBitmap_lockPixels(env, bitmap, &pixels) ==
               ANDROID_BITMAP_RESULT_SUCCESS;
  }
  ~AlphaBitmap() {
    if (pixels)
      AndroidBitmap_unlockPixels(env, bitmap);
  }
  uint8_t *row(int y) {
    return static_cast<uint8_t *>(pixels) + size_t(y) * info.stride;
  }
};
} // namespace

// Consume the SDK's packed RGBA mask synchronously. Only the two output
// bitmaps outlive this call, and the binary one is optional.
extern "C" JNIEXPORT jint JNICALL Java_dev_kinetrace_Native_renderMask(
    JNIEnv *env, jobject, jobject mask, jint offset, jobject overlay,
    jobject binary) {
  auto src = static_cast<const uint8_t *>(env->GetDirectBufferAddress(mask));
  AlphaBitmap alpha{env, overlay}, raw{env, binary};
  if (!src || offset < 0 || !alpha.lock())
    return 0;
  if (binary && (!raw.lock() || raw.info.width != alpha.info.width ||
                 raw.info.height != alpha.info.height))
    return 0;
  const int w = alpha.info.width, h = alpha.info.height;
  const auto available = env->GetDirectBufferCapacity(mask) - offset;
  if (w <= 0 || h <= 0 || int64_t(w) * h > available / 4)
    return 0;
  src += offset;
  std::memset(alpha.pixels, 0, size_t(alpha.info.stride) * h);
  int area = 0;
  for (int y = 0; y < h; ++y) {
    auto dst = alpha.row(y);
    auto bits = binary ? raw.row(y) : nullptr;
    auto row = src + size_t(y) * w * 4;
    for (int x = 0; x < w; ++x) {
      auto p = row + 4 * x;
      if (bits)
        bits[x] = *p >= 128 ? 255 : 0;
      if (*p < 128)
        continue;
      ++area;
      if (x && x + 1 < w && y && y + 1 < h && p[-4] >= 128 && p[4] >= 128 &&
          p[-4 * w] >= 128 && p[4 * w] >= 128) {
        dst[x] = std::max<uint8_t>(dst[x], 45);
        continue;
      }
      // Only boundary pixels contribute to the three-pixel glow.
      for (int j = std::max(0, y - 3); j <= std::min(h - 1, y + 3); ++j) {
        auto line = alpha.row(j);
        for (int k = std::max(0, x - 3); k <= std::min(w - 1, x + 3); ++k) {
          int d = (x - k) * (x - k) + (y - j) * (y - j);
          uint8_t glow = d <= 1 ? 255 : d <= 4 ? 145 : d <= 9 ? 74 : 0;
          line[k] = std::max(line[k], glow);
        }
      }
    }
  }
  return area;
}

// Keep only the four-connected MagicTouch component under the finger.
// The model overwrites scores on the next tap. Mark pixels on enqueue so
// the worker's reusable queue never needs more than one entry per pixel.
extern "C" JNIEXPORT jboolean JNICALL Java_dev_kinetrace_Native_seedMask(
    JNIEnv *env, jobject, jobject scores, jobject queue, jint side, jint x,
    jint y, jobject seed, jint w, jint h) {
  if (side <= 0 || side > 4096 || x < 0 || y < 0 || x >= side || y >= side ||
      w <= 0 || h <= 0 || w > 4096 || h > 4096 ||
      env->GetDirectBufferCapacity(scores) < side * side ||
      env->GetDirectBufferCapacity(queue) < side * side ||
      env->GetDirectBufferCapacity(seed) < 4 * w * h)
    return false;
  auto mask = static_cast<float *>(env->GetDirectBufferAddress(scores));
  auto pending = static_cast<int32_t *>(env->GetDirectBufferAddress(queue));
  auto dst = static_cast<uint8_t *>(env->GetDirectBufferAddress(seed));
  if (!mask || !pending || !dst)
    return false;
  int tail = 0;
  auto visit = [&](int i) {
    if (mask[i] >= .5f) {
      mask[i] = -1.f;
      pending[tail++] = i;
    }
  };
  visit(y * side + x);
  int left = x, top = y, right = x, bottom = y;
  for (int head = 0; head < tail; ++head) {
    int pos = pending[head];
    int i = pos % side, j = pos / side;
    left = std::min(left, i);
    top = std::min(top, j);
    right = std::max(right, i);
    bottom = std::max(bottom, j);
    if (i > 0)
      visit(pos - 1);
    if (i + 1 < side)
      visit(pos + 1);
    if (j > 0)
      visit(pos - side);
    if (j + 1 < side)
      visit(pos + side);
  }
  if (right - left < 5 || bottom - top < 5 ||
      (right - left) * (bottom - top) >= .91f * (side * side))
    return false;
  // EdgeTAM expects an opaque, full-resolution binary RGBA image.
  for (int j = 0; j < h; ++j) {
    auto row = mask + (2 * j + 1) * side / (2 * h) * side;
    for (int i = 0; i < w; ++i) {
      uint8_t value = row[(2 * i + 1) * side / (2 * w)] < 0 ? 255 : 0;
      dst[0] = dst[1] = dst[2] = value;
      dst[3] = 255;
      dst += 4;
    }
  }
  return true;
}
