#pragma once
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <media/NdkImageReader.h>
#include <mutex>

// A reader callback can still be queued as a session closes. It only touches
// the process-wide signal, never an Engine, Java object, or camera buffer.
// The reader remains the single bounded queue. Each consumer skips old images.
class FrameSignal {
  struct Notifications {
    std::mutex lock;
    std::condition_variable changed;
    uint64_t generation = 0;
  };
  static Notifications &notifications() {
    static Notifications state;
    return state;
  }
  static void available(void *, AImageReader *) {
    auto &s = notifications();
    {
      std::lock_guard guard(s.lock);
      s.generation++;
    }
    s.changed.notify_all();
  }
  uint64_t last = 0;

public:
  bool listen(AImageReader *reader) {
    auto &s = notifications();
    {
      std::lock_guard guard(s.lock);
      last = s.generation;
    }
    AImageReader_ImageListener listener{nullptr, available};
    return AImageReader_setImageListener(reader, &listener) == AMEDIA_OK;
  }
  void wait() {
    auto &s = notifications();
    std::unique_lock guard(s.lock);
    // Bound the delay of requests queued behind analysis on the same handler.
    s.changed.wait_for(guard, std::chrono::milliseconds(40),
                       [&] { return last != s.generation; });
    last = s.generation;
  }
};
