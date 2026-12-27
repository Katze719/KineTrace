#include "frame_signal.hpp"
#include "mask_refresh.hpp"
#include "yuv.hpp"
#include <android/log.h>
#include <android/native_window_jni.h>
#include <android/trace.h>
#include <array>
#include <camera/NdkCameraManager.h>
#include <cstdint>
#include <jni.h>
#include <media/NdkImageReader.h>
#include <memory>
#include <string>
#include <thread>
#include <vector>

extern "C" {
struct Live;
Live *live_new(uint32_t, uint32_t, uint32_t, uint32_t, int, bool);
void live_destroy(Live *);
void live_begin(Live *);
void live_end(Live *);
void live_clear_target(Live *);
bool live_refine(Live *, int64_t, uint64_t, const KtBox *, float,
                 const uint8_t *);
bool live_preview(Live *, bool, bool);
bool live_measurements(Live *, const char *);
void live_format(Live *, bool, uint32_t);
bool live_frame(Live *, const uint8_t *, size_t, size_t, size_t, int64_t,
                int64_t, const float *, int, float *, KtDebugFrame *);
bool live_save(Live *, const char *, int64_t, int64_t);
bool path_compute(const char *, uint32_t, uint32_t, const int64_t *, float *,
                  size_t, uint32_t);
}

namespace {
struct Text {
  JNIEnv *env;
  jstring val;
  const char *str;
  Text(JNIEnv *e, jstring s)
      : env(e), val(s), str(e->GetStringUTFChars(s, nullptr)) {}
  ~Text() { env->ReleaseStringUTFChars(val, str); }
};
void error(void *, ACameraDevice *, int status) {
  __android_log_print(ANDROID_LOG_ERROR, "KineTrace", "camera error %d",
                      status);
}
void disconnected(void *, ACameraDevice *) { error(nullptr, nullptr, -1); }
void state(void *, ACameraCaptureSession *) {}

struct Capture {
  FrameSignal signal;
  ACameraCaptureSession *session = nullptr;
  ACaptureRequest *request = nullptr;
  ACaptureSessionOutputContainer *container = nullptr;
  AImageReader *reader = nullptr;
  ANativeWindow *encoder = nullptr;
  std::vector<ACaptureSessionOutput *> outputs;
  std::vector<ACameraOutputTarget *> targets;
  ~Capture() {
    if (session) {
      ACameraCaptureSession_stopRepeating(session);
      ACameraCaptureSession_close(session);
    }
    if (request)
      ACaptureRequest_free(request);
    for (auto t : targets)
      ACameraOutputTarget_free(t);
    if (container)
      ACaptureSessionOutputContainer_free(container);
    for (auto o : outputs)
      ACaptureSessionOutput_free(o);
    if (reader)
      AImageReader_delete(reader);
    if (encoder)
      ANativeWindow_release(encoder);
  }
  bool repeat(int lower, int upper) {
    int32_t fps[] = {lower, upper};
    return ACaptureRequest_setEntry_i32(request,
                                        ACAMERA_CONTROL_AE_TARGET_FPS_RANGE, 2,
                                        fps) == ACAMERA_OK &&
           ACameraCaptureSession_setRepeatingRequest(
               session, nullptr, 1, &request, nullptr) == ACAMERA_OK;
  }
  bool attach(ANativeWindow *window) {
    ACaptureSessionOutput *out = nullptr;
    ACameraOutputTarget *target = nullptr;
    if (!window || ACaptureSessionOutput_create(window, &out) != ACAMERA_OK)
      return false;
    outputs.push_back(out);
    if (ACaptureSessionOutputContainer_add(container, out) != ACAMERA_OK ||
        ACameraOutputTarget_create(window, &target) != ACAMERA_OK)
      return false;
    targets.push_back(target);
    return ACaptureRequest_addTarget(request, target) == ACAMERA_OK;
  }
};

struct Engine {
  ACameraManager *manager = ACameraManager_create();
  ACameraDevice *device = nullptr;
  ANativeWindow *preview = nullptr;
  Live *live = nullptr;
  std::unique_ptr<Capture> capture;
  int width, height, minFps, maxFps, previewMin, previewMax, rotation;
  bool warm = false;
  bool trackingOnly = false;
  kt::MaskRefresh refresh;

  bool needsColor(KtView y, int64_t stamp, const float *pose, bool reuse) {
    // Borrow an upright view of Y. Negative strides avoid rotating a copy.
    if (rotation == 90 || rotation == 180) {
      y.data += (y.height - 1) * y.row;
      y.row = -y.row;
    }
    if (rotation == 270 || rotation == 180) {
      y.data += (y.width - 1) * y.pixel;
      y.pixel = -y.pixel;
    }
    if (rotation % 180) {
      std::swap(y.width, y.height);
      std::swap(y.row, y.pixel);
    }
    bool request =
        refresh.needsImage(y, stamp / 1000, pose, trackingOnly && reuse);
    if (!request)
      ATrace_setCounter("stable mask reused", stamp / 1000);
    return request;
  }
  std::vector<uint8_t> reduced;
  uint64_t id = 0;
  bool realtime = false;
  ~Engine() {
    capture.reset();
    if (device)
      ACameraDevice_close(device);
    if (manager)
      ACameraManager_delete(manager);
    if (preview)
      ANativeWindow_release(preview);
    live_destroy(live);
  }
  bool start(Capture &c) {
    // The encoder is configured for 30 fps. A faster repeating request
    // is only used without an encoder, and only while the device is cool.
    if (!c.encoder && !warm && previewMax > maxFps) {
      if (c.repeat(previewMin, previewMax))
        return true;
      previewMax = maxFps;
    }
    return c.repeat(minFps, maxFps);
  }
  bool configure(JNIEnv *env, jobject surface) {
    live_end(live);
    capture.reset();
    auto c = std::make_unique<Capture>();
    ANativeWindow *image = nullptr;
    if (AImageReader_new(width, height, AIMAGE_FORMAT_YUV_420_888, 3,
                         &c->reader) != AMEDIA_OK ||
        AImageReader_getWindow(c->reader, &image) != AMEDIA_OK ||
        !c->signal.listen(c->reader) ||
        ACaptureSessionOutputContainer_create(&c->container) != ACAMERA_OK ||
        ACameraDevice_createCaptureRequest(
            device, surface ? TEMPLATE_RECORD : TEMPLATE_PREVIEW,
            &c->request) != ACAMERA_OK ||
        !c->attach(preview) || !c->attach(image))
      return false;
    if (surface) {
      c->encoder = ANativeWindow_fromSurface(env, surface);
      if (!c->attach(c->encoder))
        return false;
    }
    uint8_t off = ACAMERA_CONTROL_VIDEO_STABILIZATION_MODE_OFF;
    ACaptureRequest_setEntry_u8(
        c->request, ACAMERA_CONTROL_VIDEO_STABILIZATION_MODE, 1, &off);
    ACameraCaptureSession_stateCallbacks callbacks{nullptr, state, state,
                                                   state};
    if (ACameraDevice_createCaptureSession(device, c->container, &callbacks,
                                           &c->session) != ACAMERA_OK ||
        !start(*c))
      return false;
    if (surface)
      live_begin(live);
    capture = std::move(c);
    return true;
  }
};
Engine *engine(jlong ptr) { return reinterpret_cast<Engine *>(ptr); }
} // namespace
#define KT_JNI extern "C" JNIEXPORT
KT_JNI jlong JNICALL Java_dev_kinetrace_Native_open(
    JNIEnv *env, jobject, jstring id, jobject surface, jint w, jint h, jint aw,
    jint ah, jint rotation, jboolean realtime, jint minFps, jint maxFps,
    jint previewMin, jint previewMax) {
  auto e = std::make_unique<Engine>();
  e->realtime = realtime;
  e->width = aw;
  e->height = ah;
  e->minFps = minFps;
  e->maxFps = maxFps;
  e->previewMin = previewMin;
  e->previewMax = previewMax;
  e->preview = ANativeWindow_fromSurface(env, surface);
  e->rotation = rotation;
  if (aw >= 960) {
    aw /= 2;
    ah /= 2;
    e->reduced.resize(aw * ah);
  }
  e->live = live_new(w, h, aw, ah, rotation, realtime);
  ACameraDevice_StateCallbacks callbacks{nullptr, disconnected, error};
  Text camera(env, id);
  if (!e->manager || !e->live || !e->preview ||
      ACameraManager_openCamera(e->manager, camera.str, &callbacks,
                                &e->device) != ACAMERA_OK ||
      !e->configure(env, nullptr))
    return 0;
  return reinterpret_cast<jlong>(e.release());
}
KT_JNI void JNICALL Java_dev_kinetrace_Native_clearTarget(JNIEnv *, jobject,
                                                          jlong ptr) {
  live_clear_target(engine(ptr)->live);
}
KT_JNI void JNICALL Java_dev_kinetrace_Native_close(JNIEnv *, jobject,
                                                    jlong ptr) {
  delete engine(ptr);
}
KT_JNI jboolean JNICALL Java_dev_kinetrace_Native_configure(JNIEnv *env,
                                                            jobject, jlong ptr,
                                                            jobject encoder) {
  return engine(ptr)->configure(env, encoder);
}
KT_JNI jboolean JNICALL Java_dev_kinetrace_Native_preview(JNIEnv *, jobject,
                                                          jlong ptr,
                                                          jboolean enabled,
                                                          jboolean benchmark) {
  auto &e = *engine(ptr);
  e.trackingOnly = enabled && !benchmark;
  e.refresh.reset();
  return live_preview(e.live, enabled, benchmark);
}
KT_JNI jboolean JNICALL Java_dev_kinetrace_Native_measurements(JNIEnv *env,
                                                               jobject,
                                                               jlong ptr,
                                                               jstring path) {
  Text name(env, path);
  return live_measurements(engine(ptr)->live, name.str);
}
KT_JNI void JNICALL Java_dev_kinetrace_Native_format(JNIEnv *, jobject,
                                                     jlong ptr, jboolean square,
                                                     jint options) {
  live_format(engine(ptr)->live, square, options);
}
KT_JNI void JNICALL Java_dev_kinetrace_Native_awaitImage(JNIEnv *, jobject,
                                                         jlong ptr) {
  auto &capture = engine(ptr)->capture;
  if (capture)
    capture->signal.wait();
  else
    std::this_thread::sleep_for(std::chrono::milliseconds(40));
}
KT_JNI jboolean JNICALL Java_dev_kinetrace_Native_refine(
    JNIEnv *env, jobject, jlong ptr, jlong stamp, jlong id, jfloatArray box,
    jfloat quality, jbyteArray region) {
  if (env->GetArrayLength(box) != 4 || env->GetArrayLength(region) != 1024)
    return false;
  float b[4];
  env->GetFloatArrayRegion(box, 0, 4, b);
  KtBox rect{b[0], b[1], b[2], b[3]};
  jbyte mask[1024];
  env->GetByteArrayRegion(region, 0, 1024, mask);
  return live_refine(engine(ptr)->live, stamp / 1000, id, &rect, quality,
                     reinterpret_cast<uint8_t *>(mask));
}

static bool plane(AImage *image, int i, int w, int h, KtView &v) {
  int len;
  uint8_t *data;
  if (AImage_getPlaneData(image, i, &data, &len) != AMEDIA_OK ||
      AImage_getPlaneRowStride(image, i, &v.row) != AMEDIA_OK ||
      AImage_getPlanePixelStride(image, i, &v.pixel) != AMEDIA_OK)
    return false;
  v.data = data;
  v.width = w;
  v.height = h;
  return kt::readable(v, len);
}

KT_JNI jlong JNICALL Java_dev_kinetrace_Native_poll(
    JNIEnv *env, jobject, jlong ptr, jfloatArray tap, jint thermal,
    jfloatArray result, jobject rgba, jboolean reuse, jint stage, jobject luma,
    jint stride, jfloatArray stats) {
  auto &e = *engine(ptr);
  // Back off at MODERATE and wait for NONE before raising the rate again.
  if (e.previewMax > e.maxFps &&
      ((thermal >= 2 && !e.warm) || (!thermal && e.warm))) {
    e.warm = thermal >= 2;
    if (e.capture && !e.capture->encoder)
      e.start(*e.capture);
  }
  AImage *raw = nullptr;
  if (!e.capture ||
      AImageReader_acquireLatestImage(e.capture->reader, &raw) != AMEDIA_OK ||
      !raw)
    return 0;
  std::unique_ptr<AImage, decltype(&AImage_delete)> image(raw, AImage_delete);
  int64_t stamp;
  KtView y{};
  if (!plane(raw, 0, e.width, e.height, y) ||
      AImage_getTimestamp(raw, &stamp) != AMEDIA_OK)
    return 0;
  if (!e.reduced.empty()) {
    ATrace_beginSection("downsample Y");
    kt_resize(y, e.reduced.data(), e.width / 2, e.height / 2);
    ATrace_endSection();
    y = {e.reduced.data(), e.width / 2, e.height / 2, e.width / 2, 1};
  }
  float box[4], out[25]{};
  if (tap)
    env->GetFloatArrayRegion(tap, 0, 4, box);
  KtDebugFrame frame;
  KtDebugFrame *debug = nullptr;
  if (luma && stats && stage >= KT_INPUT && stage <= KT_FLOW) {
    const int w = e.rotation % 180 ? y.height : y.width;
    const int h = e.rotation % 180 ? y.width : y.height;
    if (stride >= w &&
        env->GetDirectBufferCapacity(luma) >= int64_t(stride) * h &&
        env->GetArrayLength(stats) >= 4 + int(std::size(frame.tracks))) {
      frame.stage = static_cast<KtDebugStage>(stage);
      frame.stride = stride;
      frame.luma = static_cast<uint8_t *>(env->GetDirectBufferAddress(luma));
      if (frame.luma)
        debug = &frame;
    }
  }
  timespec now{};
  clock_gettime(CLOCK_BOOTTIME, &now);
  int64_t age = e.realtime
                    ? (now.tv_sec * 1000000000LL + now.tv_nsec - stamp) / 1000
                    : -1;
  ATrace_setCounter("analysis frame", e.id++);
  ATrace_setCounter("sensor us", stamp / 1000);
  ATrace_beginSection("Y / tracking / crop");
  bool ok = live_frame(e.live, y.data,
                       (y.height - 1) * y.row + (y.width - 1) * y.pixel + 1,
                       y.row, y.pixel, stamp / 1000, age, tap ? box : nullptr,
                       thermal, out, debug);
  ATrace_endSection();
  if (!ok)
    return 0;
  // The current pose and luma decide whether the model needs this image.
  if (rgba && env->GetDirectBufferCapacity(rgba) >= y.width * y.height * 4 &&
      e.needsColor(y, stamp, out, reuse && !tap)) {
    KtView u{}, v{};
    auto dst = static_cast<uint8_t *>(env->GetDirectBufferAddress(rgba));
    if (dst && plane(raw, 1, e.width / 2, e.height / 2, u) &&
        plane(raw, 2, e.width / 2, e.height / 2, v)) {
      ATrace_beginSection("YUV to RGBA");
      kt::rgba(y, u, v, e.rotation, dst);
      ATrace_endSection();
      out[18] = 1;
    }
  }
  if (debug) {
    const float header[] = {frame.gain_q8 / 256.f,
                            frame.reused ? -1.f : float(frame.count), frame.vx,
                            frame.vy};
    env->SetFloatArrayRegion(stats, 0, 4, header);
    if (frame.count)
      env->SetFloatArrayRegion(stats, 4, 4 * frame.count, frame.tracks);
  }
  env->SetFloatArrayRegion(result, 0, std::size(out), out);
  return stamp;
}
KT_JNI jboolean JNICALL Java_dev_kinetrace_Native_save(JNIEnv *env, jobject,
                                                       jlong ptr, jstring path,
                                                       jlong origin,
                                                       jlong duration) {
  Text name(env, path);
  return live_save(engine(ptr)->live, name.str, origin, duration);
}
KT_JNI jboolean JNICALL Java_dev_kinetrace_Native_path(JNIEnv *env, jobject,
                                                       jstring path, jint w,
                                                       jint h, jlongArray times,
                                                       jfloatArray result,
                                                       jint options) {
  Text name(env, path);
  int n = env->GetArrayLength(times);
  if (n <= 0 || env->GetArrayLength(result) != 5 * n)
    return false;
  auto pts = env->GetLongArrayElements(times, nullptr);
  auto out = env->GetFloatArrayElements(result, nullptr);
  bool ok = path_compute(name.str, w, h, pts, out, n, options);
  env->ReleaseLongArrayElements(times, pts, JNI_ABORT);
  env->ReleaseFloatArrayElements(result, out, 0);
  return ok;
}

// Same 720p input and threshold on both paths. Warm caches before timing.
#include "image.hpp"
#include <chrono>
#include <random>
KT_JNI jlong JNICALL Java_dev_kinetrace_Native_differenceBench(
    JNIEnv *, jobject, jboolean optimized) {
  constexpr int w = 1280, h = 720;
  std::vector<uint8_t> a(w * h), b(w * h), ref(w * h), out(w * h);
  std::mt19937 rng(31);
  for (auto &n : a)
    n = rng();
  for (auto &n : b)
    n = rng();
  KtView x{a.data(), w, h, w, 1}, y{b.data(), w, h, w, 1};
  kt::difference_scalar(x, y, ref.data(), 73);
  auto run = [&] {
    if (optimized)
      kt_difference(x, y, out.data(), 73);
    else
      kt::difference_scalar(x, y, out.data(), 73);
  };
  for (int i = 0; i < 5; i++)
    run();
  if (ref != out)
    return -1;
  auto start = std::chrono::steady_clock::now();
  for (int i = 0; i < 50; i++)
    run();
  auto elapsed = std::chrono::steady_clock::now() - start;
  return std::chrono::duration_cast<std::chrono::nanoseconds>(elapsed).count() /
         50;
}

#ifndef NDEBUG
// Reproducible, camera-free instrumentation. Feed generated upright luma
// through the same Rust/C++ tracker and accept real asynchronous corrections.
KT_JNI jlong JNICALL Java_dev_kinetrace_TrackingReplay_create(JNIEnv *,
                                                              jobject) {
  auto e = std::make_unique<Engine>();
  e->rotation = 0;
  e->live = live_new(1920, 1080, 640, 360, 0, false);
  e->trackingOnly = true;
  if (!e->live || !live_preview(e->live, true, false))
    return 0;
  return reinterpret_cast<jlong>(e.release());
}
KT_JNI jboolean JNICALL Java_dev_kinetrace_TrackingReplay_step(
    JNIEnv *env, jobject, jlong ptr, jobject plane, jlong stamp,
    jfloatArray tap, jfloatArray pose, jboolean request, jboolean reuse) {
  auto &e = *engine(ptr);
  auto data = static_cast<uint8_t *>(env->GetDirectBufferAddress(plane));
  if (!data || env->GetDirectBufferCapacity(plane) < 640 * 360)
    return false;
  float out[25]{}, box[4];
  if (tap)
    env->GetFloatArrayRegion(tap, 0, 4, box);
  if (!live_frame(e.live, data, 640 * 360, 640, 1, stamp / 1000, 0,
                  tap ? box : nullptr, 0, out, nullptr))
    return false;
  if (request &&
      e.needsColor({data, 640, 360, 640, 1}, stamp, out, reuse && !tap))
    out[18] = 1;
  env->SetFloatArrayRegion(pose, 0, 25, out);
  return true;
}
#endif
