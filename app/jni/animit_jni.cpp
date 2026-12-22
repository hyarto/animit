// JNI glue for com.hyarto.animit.Native
#include <jni.h>
#include <string>
#include <vector>
#include "animit_core.h"

static std::string str(JNIEnv* env, jstring s) {
  const char* c = env->GetStringUTFChars(s, nullptr); std::string r = c; env->ReleaseStringUTFChars(s, c); return r;
}
static jstring jstr(JNIEnv* env, const std::string& s) { return s.empty() ? nullptr : env->NewStringUTF(s.c_str()); }

extern "C" {

// returns handle (>0) or 0; error text through errOut[0]
JNIEXPORT jlong JNICALL Java_com_hyarto_animit_Native_create(JNIEnv* env, jclass, jstring libDir, jobjectArray errOut) {
  std::string err; auto* e = animit::create(str(env, libDir), err);
  if (!e) env->SetObjectArrayElement(errOut, 0, env->NewStringUTF(err.c_str()));
  return (jlong)e;
}

JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_load(JNIEnv* env, jclass, jlong h, jstring ctx, jstring cond, jstring vbias,
    jint steps, jint latH, jint latW, jint imgH, jint imgW, jint gFields, jint gPad, jint lFields, jint lPad) {
  animit::Shape sh{latH, latW, imgH, imgW, gFields, gPad, lFields, lPad};
  return jstr(env, animit::load((animit::Engine*)h, str(env, ctx), str(env, cond), str(env, vbias), steps, sh));
}

// out: float[latH*latW*32] NHWC; stats: double[3] = npuMs, hostMs, totalMs
JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_generate(JNIEnv* env, jclass, jlong h, jlong seed, jintArray gids, jintArray lids,
    jfloatArray poseMask, jboolean posePresent, jfloatArray out, jdoubleArray stats) {
  auto* e = (animit::Engine*)h;
  const auto& sh = animit::shape(e);
  std::vector<jint> g(sh.gFields, 0), l(sh.lFields, 0);
  jsize gn = env->GetArrayLength(gids), ln = env->GetArrayLength(lids);
  env->GetIntArrayRegion(gids, 0, gn < sh.gFields ? gn : sh.gFields, g.data());
  env->GetIntArrayRegion(lids, 0, ln < sh.lFields ? ln : sh.lFields, l.data());
  std::vector<float> pm;
  if (posePresent && poseMask != nullptr) {
    jsize pn = env->GetArrayLength(poseMask);
    pm.resize(pn);
    env->GetFloatArrayRegion(poseMask, 0, pn, pm.data());
  }
  static thread_local std::vector<float> buf;
  buf.resize(sh.latN());
  animit::Stats st;
  std::string err = animit::generate(e, (uint64_t)seed, g.data(), l.data(), buf.data(), &st,
                                     pm.empty() ? nullptr : pm.data(), (int)pm.size(), posePresent && !pm.empty());
  if (!err.empty()) return jstr(env, err);
  env->SetFloatArrayRegion(out, 0, sh.latN(), buf.data());
  if (stats) { jdouble s[3] = {st.npuMs, st.hostMs, st.totalMs}; env->SetDoubleArrayRegion(stats, 0, 3, s); }
  return nullptr;
}

JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_loadVae(JNIEnv* env, jclass, jlong h, jstring ctx) {
  return jstr(env, animit::loadVae((animit::Engine*)h, str(env, ctx)));
}

// out: int[imgH*imgW] ARGB; ms: double[1] NPU ms
JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_decodeLast(JNIEnv* env, jclass, jlong h, jintArray out, jdoubleArray ms) {
  auto* e = (animit::Engine*)h;
  const auto& sh = animit::shape(e);
  static thread_local std::vector<int> buf;
  buf.resize(sh.imgN());
  double t = 0;
  std::string err = animit::decodeLast(e, buf.data(), &t);
  if (!err.empty()) return jstr(env, err);
  env->SetIntArrayRegion(out, 0, sh.imgN(), buf.data());
  if (ms) env->SetDoubleArrayRegion(ms, 0, 1, &t);
  return nullptr;
}

JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_loadSr(JNIEnv* env, jclass, jlong h, jstring ctx) {
  return jstr(env, animit::loadSr((animit::Engine*)h, str(env, ctx)));
}

JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_runSr(JNIEnv* env, jclass, jlong h, jintArray inPx, jfloatArray latNHWC, jintArray outPx, jdoubleArray ms) {
  auto* e = (animit::Engine*)h;
  const auto& sh = animit::shape(e);
  static thread_local std::vector<int> inBuf, outBuf;
  static thread_local std::vector<float> latBuf;
  inBuf.resize(sh.imgN()); outBuf.resize(sh.imgN() * 4);
  env->GetIntArrayRegion(inPx, 0, sh.imgN(), inBuf.data());
  const float* latPtr = nullptr;
  if (latNHWC != nullptr && env->GetArrayLength(latNHWC) == sh.latN()) {
    latBuf.resize(sh.latN());
    env->GetFloatArrayRegion(latNHWC, 0, sh.latN(), latBuf.data());
    latPtr = latBuf.data();
  }
  double t = 0;
  std::string err = animit::runSr(e, inBuf.data(), latPtr, outBuf.data(), &t);
  if (!err.empty()) return jstr(env, err);
  env->SetIntArrayRegion(outPx, 0, sh.imgN() * 4, outBuf.data());
  if (ms) env->SetDoubleArrayRegion(ms, 0, 1, &t);
  return nullptr;
}

JNIEXPORT void JNICALL Java_com_hyarto_animit_Native_setPerf(JNIEnv*, jclass, jlong h, jboolean on) { animit::setPerf((animit::Engine*)h, on); }
JNIEXPORT void JNICALL Java_com_hyarto_animit_Native_destroy(JNIEnv*, jclass, jlong h) { animit::destroy((animit::Engine*)h); }

}  // extern "C"
