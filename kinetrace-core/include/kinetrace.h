#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

// Strides in bytes. Memory is borrowed until the function returns.
typedef struct {
  const uint8_t *data;
  int width, height, row, pixel;
} KtView;
typedef struct {
  float x, y, w, h;
} KtBox;
typedef struct {
  KtBox box;
  float vx, vy, confidence;
  int state; // 0 idle, 1 tracked, 2 predicted, 3 lost, 4 needs selection
} KtResult;
typedef struct KtTracker KtTracker;
KtTracker *kt_create(int width, int height);
void kt_destroy(KtTracker *tracker);
void kt_clear_target(KtTracker *tracker);
// Optional bounded reuse for a quiet live preview. Disabled by default.
void kt_stationary_mode(KtTracker *tracker, int enabled);
int kt_reused(const KtTracker *tracker);
// Monotonic microseconds, upright normalized box. A null selection continues
// the track.
KtResult kt_step(KtTracker *tracker, KtView y, int64_t time_us,
                 const KtBox *selection, int quality);
void kt_resize(KtView src, uint8_t *out, int width, int height);
void kt_difference(KtView first, KtView second, uint8_t *out,
                   uint8_t threshold);
#ifdef __cplusplus
}
#endif
