#include "frame_signal.hpp"
#include <android/native_window.h>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <ctime>
#include <thread>

using namespace std::chrono_literals;
using Clock = std::chrono::steady_clock;
int64_t now() {
  return std::chrono::duration_cast<std::chrono::nanoseconds>(
             Clock::now().time_since_epoch())
      .count();
}
int64_t cpu() {
  timespec spec{};
  clock_gettime(CLOCK_THREAD_CPUTIME_ID, &spec);
  return spec.tv_sec * 1000000000LL + spec.tv_nsec;
}
void check(bool success) {
  if (!success) {
    std::fputs("AImageReader test failed\n", stderr);
    std::exit(1);
  }
}

void trial(int run, bool event) {
  constexpr int frames = 70;
  FrameSignal signal;
  AImageReader *reader = nullptr;
  ANativeWindow *window = nullptr;
  check(AImageReader_new(640, 360, AIMAGE_FORMAT_RGBA_8888, 3, &reader) ==
        AMEDIA_OK);
  check(AImageReader_getWindow(reader, &window) == AMEDIA_OK);
  if (event)
    check(signal.listen(reader));
  std::atomic<int64_t> posted[frames]{};
  auto start = Clock::now();
  std::thread producer([&] {
    for (int i = 0; i < frames; i++) {
      std::this_thread::sleep_until(start + i * 33333us);
      ANativeWindow_Buffer buf{};
      check(ANativeWindow_lock(window, &buf, nullptr) == 0);
      *static_cast<uint8_t *>(buf.bits) = i;
      posted[i] = now();
      check(ANativeWindow_unlockAndPost(window) == 0);
    }
  });
  int tries = 0, last = -1;
  auto cost = cpu();
  while (last != frames - 1) {
    check(Clock::now() - start < 5s);
    if (event)
      signal.wait();
    AImage *image = nullptr;
    tries++;
    if (AImageReader_acquireLatestImage(reader, &image) == AMEDIA_OK) {
      uint8_t *data = nullptr;
      int len;
      check(AImage_getPlaneData(image, 0, &data, &len) == AMEDIA_OK && len > 0);
      int i = *data;
      check(i > last && i < frames);
      int64_t delay = now() - posted[i];
      AImage_delete(image);
      if (i >= 10)
        std::printf("%d,%s,%d,%lld,%d,%lld\n", run, event ? "event" : "poll", i,
                    (long long)delay, tries, (long long)(cpu() - cost));
      last = i;
      tries = 0;
      cost = cpu();
      if (!event)
        std::this_thread::sleep_for(10ms);
    } else if (!event)
      std::this_thread::sleep_for(6ms);
  }
  producer.join();
  AImageReader_delete(reader);
}
int main() {
  std::puts("run,mode,frame,ns,attempts,cpu_ns");
  for (int i = 0; i < 3; i++) {
    trial(i, i % 2);
    trial(i, !(i % 2));
  }
}
