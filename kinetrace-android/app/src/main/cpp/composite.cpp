#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <algorithm>
#include <android/bitmap.h>
#include <android/log.h>
#include <android/trace.h>
#include <array>
#include <cmath>
#include <jni.h>
#include <memory>
#include <string>

namespace {
// Positions, scene motion and mask coordinates use the tracker's top-left
// origin. Only the camera sampler and window cross the GL origin boundary.
constexpr char vertex[] = R"(
attribute vec2 position;
uniform vec4 crop;
uniform vec2 rotation, size;
uniform float flip;
varying vec2 point;
void main() {
    gl_Position = vec4(position.x,flip*position.y,0.,1.);
    vec2 d = position * vec2(.5,-.5) * crop.zw * size;
    point = crop.xy + mat2(rotation.x,rotation.y,-rotation.y,rotation.x)*d/size;
})";

constexpr char fragment[] = R"(
precision highp float;
uniform CAMERA video;
uniform sampler2D matte, layer;
uniform mat4 source;
uniform vec4 maskPose, ghost;
uniform vec2 size, velocity;
uniform int mode;
uniform float amount;
varying vec2 point;
vec3 rgb(vec2 p) {
    return texture2D(video,(source*vec4(p.x,1.-p.y,0.,1.)).xy).rgb;
}
vec2 inversePose(vec4 m) {
    vec2 delta = point*size - m.zw;
    return mat2(m.x,-m.y,m.y,m.x)*delta/(max(dot(m.xy,m.xy),1e-8)*size);
}
float inside(vec2 p) {
    return float(all(lessThanEqual(abs(p-.5),vec2(.5))));
}
void main() {
    if (mode == 0) { gl_FragColor=vec4(rgb(point),1.); return; }
    if (mode == 1) { gl_FragColor=vec4(vec3(texture2D(layer,point).r),1.); return; }
    if (mode == 9) { gl_FragColor=vec4(vec3(texture2D(matte,point).a*amount),1.); return; }
    vec2 uv=inversePose(maskPose);
    float a=texture2D(matte,uv).a*inside(uv);
    if (mode == 2) { gl_FragColor=vec4(vec3(a*amount),1.); return; }
    if (mode == 3) { gl_FragColor=vec4(rgb(point)*a,a); return; }
    if (mode == 4) {
        vec2 g=inversePose(ghost);
        gl_FragColor=texture2D(layer,g)*(amount*(1.-a)*inside(g)); return;
    }
    vec3 c=rgb(point);
    if (mode == 7 || mode == 8) {
        vec3 tint=mode==7 ? vec3(68.,245.,191.) : vec3(255.,206.,88.);
        gl_FragColor=vec4(mix(c,tint/255.,a),1.); return;
    }
    vec3 bg=vec3(dot(c,vec3(.213,.715,.072)));
    if (mode == 6) {
        bg=vec3(0.);
        for (int i=0;i<7;++i) bg+=rgb(point+velocity*(float(i)/6.-.5))/7.;
    }
    gl_FragColor=vec4(mix(c,bg,amount*(1.-a)),1.);
})";

GLuint compile(GLenum type, const char *src) {
  GLuint shader = glCreateShader(type);
  glShaderSource(shader, 1, &src, nullptr);
  glCompileShader(shader);
  GLint ok = 0;
  glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
  if (!ok) {
    char msg[512]{};
    glGetShaderInfoLog(shader, sizeof(msg), nullptr, msg);
    __android_log_print(ANDROID_LOG_ERROR, "KineTrace", "GL: %s", msg);
    glDeleteShader(shader);
    return 0;
  }
  return shader;
}

// Normal tracking has no crop or effects. All transforms are affine, so
// interpolate the two texture coordinates from the four corners.
constexpr char trackingVertex[] = R"(
attribute vec2 position;
uniform mat4 source;
uniform vec2 size;
uniform vec4 maskPose;
varying vec2 videoUV, maskUV;
void main() {
    gl_Position=vec4(position,0.,1.);
    vec2 uv=position*.5+.5;
    videoUV=(source*vec4(uv,0.,1.)).xy;
    vec2 delta=vec2(uv.x,1.-uv.y)*size-maskPose.zw;
    vec2 m=maskPose.xy;
    maskUV=mat2(m.x,-m.y,m.y,m.x)*delta/(max(dot(m,m),1e-8)*size);
})";
constexpr char trackingFragment[] = R"(
precision highp float;
uniform CAMERA video;
uniform sampler2D matte;
uniform lowp vec3 tint;
varying vec2 videoUV, maskUV;
void main() {
    lowp vec3 rgb=texture2D(video,videoUV).rgb;
    lowp float a=texture2D(matte,maskUV).a;
    if (any(greaterThan(abs(maskUV-.5),vec2(.5)))) a=0.;
    gl_FragColor=vec4(mix(rgb,tint,a),1.);
})";

GLuint linkProgram(const char *vsSource, const std::string &fsSource) {
  GLuint vs = compile(GL_VERTEX_SHADER, vsSource);
  GLuint fs = compile(GL_FRAGMENT_SHADER, fsSource.c_str());
  GLuint program = glCreateProgram();
  if (vs)
    glAttachShader(program, vs);
  if (fs)
    glAttachShader(program, fs);
  glDeleteShader(vs);
  glDeleteShader(fs);
  glBindAttribLocation(program, 0, "position");
  glLinkProgram(program);
  GLint ok = 0;
  glGetProgramiv(program, GL_LINK_STATUS, &ok);
  if (!ok) {
    glDeleteProgram(program);
    return 0;
  }
  return program;
}

struct Texture {
  GLuint id = 0;
  ~Texture() {
    if (id)
      glDeleteTextures(1, &id);
  }
  void bind(int unit, int w, int h, GLenum format, const void *data = nullptr) {
    glActiveTexture(GL_TEXTURE0 + unit);
    bool create = !id;
    if (create)
      glGenTextures(1, &id);
    glBindTexture(GL_TEXTURE_2D, id);
    if (create) {
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
      glTexImage2D(GL_TEXTURE_2D, 0, format, w, h, 0, format, GL_UNSIGNED_BYTE,
                   data);
    } else if (data)
      glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, format, GL_UNSIGNED_BYTE,
                      data);
  }
};
struct Echo {
  Texture texture;
  int64_t stamp = 0;
  float a = 1, b = 0, x = 0, y = 0;
  void move(float c, float s, float tx, float ty) {
    float px = x, pa = a;
    x = c * px - s * y + tx;
    y = s * px + c * y + ty;
    a = c * pa - s * b;
    b = s * pa + c * b;
  }
};

struct Renderer {
  GLuint program = 0, fbo = 0, tracking = 0;
  GLint tint, trackingSource, trackingPose;
  GLint mode, amount, flip, rotation, crop, ghost, source, maskPose, velocity;
  Texture matte, luma;
  std::array<Echo, 8> ring;
  int first = 0, count = 0, capacity = 1;
  int64_t time = -1;
  float last[4]{}, id = -1;
  int w, h;
  GLenum target;
  ~Renderer() {
    if (tracking)
      glDeleteProgram(tracking);
    if (program)
      glDeleteProgram(program);
    if (fbo)
      glDeleteFramebuffers(1, &fbo);
  }
  GLint uniform(const char *name) {
    return glGetUniformLocation(program, name);
  }
  bool init(bool camera, int width, int height) {
    w = width;
    h = height;
    target = camera ? GL_TEXTURE_EXTERNAL_OES : GL_TEXTURE_2D;
    std::string prefix = camera ? "#extension GL_OES_EGL_image_external : "
                                  "require\n#define CAMERA samplerExternalOES\n"
                                : "#define CAMERA sampler2D\n";
    if (camera) {
      tracking = linkProgram(trackingVertex, prefix + trackingFragment);
      if (tracking) {
        glUseProgram(tracking);
        glUniform1i(glGetUniformLocation(tracking, "video"), 0);
        glUniform1i(glGetUniformLocation(tracking, "matte"), 1);
        glUniform2f(glGetUniformLocation(tracking, "size"), w, h);
        tint = glGetUniformLocation(tracking, "tint");
        trackingSource = glGetUniformLocation(tracking, "source");
        trackingPose = glGetUniformLocation(tracking, "maskPose");
      }
    }
    program = linkProgram(vertex, prefix + fragment);
    if (!program)
      return false;
    glUseProgram(program);
    glUniform1i(uniform("video"), 0);
    glUniform1i(uniform("matte"), 1);
    glUniform1i(uniform("layer"), 2);
    source = uniform("source");
    maskPose = uniform("maskPose");
    velocity = uniform("velocity");
    mode = uniform("mode");
    amount = uniform("amount");
    crop = uniform("crop");
    flip = uniform("flip");
    rotation = uniform("rotation");
    ghost = uniform("ghost");
    glUniform2f(uniform("size"), w, h);
    glGenFramebuffers(1, &fbo);
    return glGetError() == GL_NO_ERROR;
  }
  Echo &at(int i) { return ring[(first + i) % capacity]; }
  void pass(int kind, float strength = 1) {
    glUniform1i(mode, kind);
    glUniform1f(amount, strength);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
  }
  void full() {
    glUniform4f(crop, .5f, .5f, 1, 1);
    glUniform2f(rotation, 1, 0);
  }
  void echo(int64_t now, const float *p, int copies, int duration, bool freeze,
            bool active, GLint output) {
    if (now <= time || now - time > 250000 || p[12] != id ||
        (p[8] != 1 && p[8] != 2))
      count = 0;
    time = now;
    id = p[12];
    float r = p[21] - last[2], scale = std::exp(p[22] - last[3]);
    float c = std::cos(r) * scale, s = std::sin(r) * scale;
    float tx = (p[19] - last[0]) * w + ((1 - c) * w + s * h) * .5f;
    float ty = (p[20] - last[1]) * h + ((1 - c) * h - s * w) * .5f;
    std::copy_n(p + 19, 4, last);
    for (int i = 0; i < count; i++)
      at(i).move(c, s, tx, ty);
    if (!active || (freeze && count >= copies) ||
        (count && now - at(count - 1).stamp < duration / copies))
      return;
    ATrace_beginSection("GL echo capture");
    if (count >= copies) {
      first = (first + 1) % capacity;
      --count;
    }
    auto &e = at(count++);
    e.stamp = now;
    e.a = 1;
    e.b = e.x = e.y = 0;
    e.texture.bind(2, w, h, GL_RGBA);
    glBindTexture(GL_TEXTURE_2D, 0); // never sample the attached texture
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                           e.texture.id, 0);
    glViewport(0, 0, w, h);
    glUniform1f(flip, -1);
    pass(3);
    glBindFramebuffer(GL_FRAMEBUFFER, output);
    ATrace_endSection();
  }
  // flags and parameters are populated by Composite.kt. The output is
  // either a window, Media3's framebuffer, or a one-shot action photo.
  bool draw(JNIEnv *env, int texture, const float *matrix, const float *p,
            int64_t now, const float *params, jobject mask, jobject debug,
            jobject photo) {
    static const GLfloat corners[] = {-1, -1, 1, -1, -1, 1, 1, 1};
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(target, texture);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    if (mask) {
      AndroidBitmapInfo info{};
      void *data;
      if (AndroidBitmap_getInfo(env, mask, &info) ||
          info.format != ANDROID_BITMAP_FORMAT_A_8 ||
          info.width != unsigned(w) || info.height != unsigned(h) ||
          info.stride != unsigned((w + 3) & ~3) ||
          AndroidBitmap_lockPixels(env, mask, &data))
        return false;
      ATrace_beginSection("GL mask upload");
      matte.bind(1, w, h, GL_ALPHA, data);
      ATrace_endSection();
      AndroidBitmap_unlockPixels(env, mask);
    } else {
      glActiveTexture(GL_TEXTURE1);
      glBindTexture(GL_TEXTURE_2D, matte.id);
    }
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, corners);
    glDisable(GL_BLEND);
    int cue = params[12];
    if (tracking && !params[0] && (cue == 7 || cue == 8) && !params[6] &&
        !params[7] && !photo) {
      glUseProgram(tracking);
      glUniformMatrix4fv(trackingSource, 1, GL_FALSE, matrix);
      glUniform4fv(trackingPose, 1, p + 13);
      if (cue == 7)
        glUniform3f(tint, 68.f / 255, 245.f / 255, 191.f / 255);
      else
        glUniform3f(tint, 1.f, 206.f / 255, 88.f / 255);
      glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
      glActiveTexture(GL_TEXTURE0);
      glDisableVertexAttribArray(0);
      return glGetError() == GL_NO_ERROR;
    }
    GLint view[4], output;
    glGetIntegerv(GL_VIEWPORT, view);
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &output);
    glUseProgram(program);
    glUniformMatrix4fv(source, 1, GL_FALSE, matrix);
    glUniform4fv(maskPose, 1, p + 13);
    auto blur = [](float v) {
      return std::max(-.06f, std::min(.06f, v * .035f));
    };
    glUniform2f(velocity, blur(p[23]), blur(p[24]));
    full();
    int effect = params[0], copies = std::max(1, std::min(8, int(params[2])));
    float strength = params[1], duration = params[3], pane = params[6];
    bool freeze = params[4],
         active = params[5] && p[8] == 1 && matte.id && !params[12];
    if (params[10] || capacity != copies) {
      count = first = 0;
      capacity = copies;
    }
    if (effect == 4 && params[11])
      echo(now, p, copies, duration, freeze, active, output);
    int x = view[0], y = view[1], width = view[2], height = view[3];
    Texture still;
    if (photo) {
      still.bind(2, w, h, GL_RGBA);
      glBindTexture(GL_TEXTURE_2D, 0);
      glBindFramebuffer(GL_FRAMEBUFFER, fbo);
      glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                             GL_TEXTURE_2D, still.id, 0);
      width = w;
      height = h;
    }
    glUniform1f(flip, photo ? -1 : 1);
    bool stabilized = params[7] && p[6] > 0 && p[7] > 0 && !photo;
    bool square = stabilized && params[8];
    if ((pane > 0 || square) && !photo) {
      glClearColor(0, 0, 0, 1);
      glClear(GL_COLOR_BUFFER_BIT);
    }
    if (pane > 0 && !photo) {
      width = std::lround(view[2] * pane);
      height = std::lround(view[3] * pane);
      x = view[2] / 2;
      y = view[3] - 2 * height;
      glViewport(x - width, y + height, width, height);
      pass(0);
      glViewport(x, y + height, width, height);
      void *pixels = debug ? env->GetDirectBufferAddress(debug) : nullptr;
      if (pixels &&
          env->GetDirectBufferCapacity(debug) >= int64_t((w + 3) & ~3) * h)
        luma.bind(2, w, h, GL_LUMINANCE, pixels);
      if (luma.id) {
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_2D, luma.id);
        pass(1);
      }
      glViewport(x - width, y, width, height);
      if (active)
        pass(2);
    }
    if (square) {
      int side = std::min(width, height);
      x += (width - side) / 2;
      y += (height - side) / 2;
      width = height = side;
    }
    glViewport(x, y, width, height);
    bool compare = stabilized && pane == 0 && params[9] > 0;
    if (compare) {
      pass(0);
      int left = std::lround(width * params[9]);
      glEnable(GL_SCISSOR_TEST);
      glScissor(x + left, y, width - left, height);
    }
    if (stabilized) {
      glUniform4f(crop, p[4] + p[6] * .5f, p[5] + p[7] * .5f, p[6], p[7]);
      glUniform2f(rotation, std::cos(p[17]), std::sin(p[17]));
    }

    if (cue)
      pass(cue, params[5]);
    else
      pass(active && (effect == 5 || effect == 6) ? effect : 0, strength);
    if (active && effect == 4) {
      glEnable(GL_BLEND);
      glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
      glActiveTexture(GL_TEXTURE2);
      for (int i = 0; i < count; i++) {
        auto &e = at(i);
        float fade = freeze ? .85f : 1 - (time - e.stamp) / duration;
        if (fade <= 0)
          continue;
        glBindTexture(GL_TEXTURE_2D, e.texture.id);
        glUniform4f(ghost, e.a, e.b, e.x, e.y);
        pass(4, fade * strength * (220.f / 255.f));
      }
      glDisable(GL_BLEND);
    }
    if (compare)
      glDisable(GL_SCISSOR_TEST);
    bool ok = true;
    if (photo) {
      AndroidBitmapInfo info{};
      void *pixels;
      ok = !AndroidBitmap_getInfo(env, photo, &info) &&
           info.width == unsigned(w) && info.height == unsigned(h) &&
           info.stride == unsigned(w * 4) &&
           info.format == ANDROID_BITMAP_FORMAT_RGBA_8888 &&
           !AndroidBitmap_lockPixels(env, photo, &pixels);
      if (ok) {
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        AndroidBitmap_unlockPixels(env, photo);
      }
      glBindFramebuffer(GL_FRAMEBUFFER, output);
    }
    glViewport(view[0], view[1], view[2], view[3]);
    glActiveTexture(GL_TEXTURE0);
    glDisableVertexAttribArray(0);
    return ok && glGetError() == GL_NO_ERROR;
  }
};
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_dev_kinetrace_Native_createComposite(
    JNIEnv *, jobject, jboolean camera, jint w, jint h) {
  std::unique_ptr<Renderer> renderer(new Renderer);
  if (!renderer->init(camera, w, h))
    return 0;
  return reinterpret_cast<jlong>(renderer.release());
}
extern "C" JNIEXPORT void JNICALL
Java_dev_kinetrace_Native_releaseComposite(JNIEnv *, jobject, jlong handle) {
  delete reinterpret_cast<Renderer *>(handle);
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_kinetrace_Native_composite(
    JNIEnv *env, jobject, jlong handle, jint texture, jfloatArray matrix,
    jfloatArray pose, jlong time, jfloatArray params, jobject mask,
    jobject debug, jobject photo) {
  float m[16], p[25], config[13];
  env->GetFloatArrayRegion(matrix, 0, 16, m);
  env->GetFloatArrayRegion(pose, 0, 25, p);
  env->GetFloatArrayRegion(params, 0, 13, config);
  if (env->ExceptionCheck() || !handle)
    return false;
  return reinterpret_cast<Renderer *>(handle)->draw(env, texture, m, p, time,
                                                    config, mask, debug, photo);
}
