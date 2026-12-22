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
// Hybrid mode uses sensor timestamps to align asynchronous model results.
// The 32x32 foreground grid is relative to the normalized mask bounds.
void kt_hybrid(KtTracker *tracker);
int kt_refine(KtTracker *tracker, int64_t time_us, const KtBox *box,
              float quality, const uint8_t *foreground);
// Video only. Relative background shift (frame fractions), roll (radians),
// log scale and continuous subject orientation (radians).
// 0 disables estimation, 1 measures consecutive frames, 2 also registers
// against the next frame as a fixed reference until this is called again.
void kt_video_motion(KtTracker *tracker, int mode);
void kt_read_motion(const KtTracker *tracker, float *out);
void kt_pose(const KtTracker *tracker, float *similarity);
int kt_reused(const KtTracker *tracker);
// Monotonic microseconds, upright normalized box. A null selection continues
// the track.
KtResult kt_step(KtTracker *tracker, KtView y, int64_t time_us,
                 const KtBox *selection, int quality);
// Optional observation of a single step. All storage is caller-owned.
// The output plane is upright, one byte per pixel, with stride >= width.
typedef enum { KT_INPUT = 1, KT_DENOISED, KT_ENHANCED, KT_FLOW } KtDebugStage;
typedef struct {
  KtDebugStage stage;
  uint8_t *luma;
  int stride;
  int gain_q8;  // zero when low-light processing was bypassed
  int reused;   // no new flow measurement for a stationary frame
  float vx, vy; // filtered velocity in frame fractions per second
  int count;
  float tracks[32 * 4]; // normalized x0, y0, x1, y1 after round-trip checks
} KtDebugFrame;
KtResult kt_step_debug(KtTracker *tracker, KtView y, int64_t time_us,
                       const KtBox *selection, int quality,
                       KtDebugFrame *debug);
void kt_resize(KtView src, uint8_t *out, int width, int height);
void kt_difference(KtView first, KtView second, uint8_t *out,
                   uint8_t threshold);
#ifdef __cplusplus
}
#endif
