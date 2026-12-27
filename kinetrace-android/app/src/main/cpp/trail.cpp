#include <algorithm>
#include <array>
#include <cmath>
#include <jni.h>

namespace {
// Same HSV ramp as the Canvas renderer. Store the two 24-bit colors once
// per point, leaving the age-dependent alpha to the three drawing passes.
int color(float hue, float sat) {
  auto channel = [&](float offset) {
    float k = hue + offset;
    if (k >= 6)
      k -= 6;
    return int(255 * (1 - sat * std::clamp(std::min(k - 1, 5 - k), 0.f, 1.f)) +
               .5f);
  };
  return channel(0) << 16 | channel(4) << 8 | channel(2);
}
} // namespace

// Camera pose (4 floats), then x, y, age in us, speed, width factor,
// saturated RGB, light RGB and opacity per sample. Ages up to two seconds
// are exact in float. The Java owner needs no native allocation or cleanup.
extern "C" JNIEXPORT jint JNICALL Java_dev_kinetrace_Native_trail(
    JNIEnv *env, jobject, jfloatArray samples, jint count, jfloatArray pose,
    jint elapsed, jint duration, jint w, jint h) {
  constexpr int stride = 8, capacity = 241;
  std::array<float, 4 + stride * capacity> data;
  if (count < 0 || count > capacity ||
      env->GetArrayLength(samples) < int(data.size()) ||
      env->GetArrayLength(pose) < 25 || duration <= 0 || w <= 0 || h <= 0)
    return 0;
  float p[25];
  env->GetFloatArrayRegion(pose, 0, 25, p);
  float *base = data.data() + 4;
  int kept = 0;
  if (count) {
    env->GetFloatArrayRegion(samples, 0, 4 + stride * count, data.data());
    float r = p[21] - data[2], scale = std::exp(p[22] - data[3]);
    float c = std::cos(r) * scale, s = std::sin(r) * scale;
    float tx = (p[19] - data[0]) * w + ((1 - c) * w + s * h) * .5f;
    float ty = (p[20] - data[1]) * h + ((1 - c) * h - s * w) * .5f;
    for (int i = count == capacity ? 1 : 0; i < count; i++) {
      const float *prev = base + i * stride;
      float age = prev[2] + elapsed;
      if (age > duration)
        continue;
      float *out = base + kept++ * stride;
      float x = prev[0], y = prev[1];
      out[0] = x * c - y * s + tx;
      out[1] = x * s + y * c + ty;
      out[2] = age;
      for (int j = 3; j <= 6; j++)
        out[j] = prev[j];
      out[7] = 1 - age / duration;
    }
  }
  std::copy_n(p + 19, 4, data.data());
  auto last = base + kept * stride;
  last[0] = (p[0] + p[2] * .5f) * w;
  last[1] = (p[1] + p[3] * .5f) * h;
  last[2] = 0;
  float dt = elapsed * 1e-6f;
  last[3] = 0;
  last[4] = 1;
  if (kept && dt > 0) {
    auto prev = last - stride;
    float dx = last[0] - prev[0], dy = last[1] - prev[1];
    last[3] = std::sqrt(dx * dx + dy * dy) / dt;
    if (kept > 1)
      last[4] += std::min(1.f, std::abs(last[3] - prev[3]) / (dt * w * 5));
  }
  float hue = (184 - 167 * std::min(last[3] / w, 1.f)) / 60;
  last[5] = color(hue, .93f);
  last[6] = color(hue, .22f);
  last[7] = 1;
  env->SetFloatArrayRegion(samples, 0, 4 + stride * (kept + 1), data.data());
  return kept + 1;
}
