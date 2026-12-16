// JNI glue for com.hyarto.animit.Native
#include <jni.h>
#include <string>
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

JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_load(JNIEnv* env, jclass, jlong h, jstring ctx, jstring cond, jstring vbias, jint steps) {
  return jstr(env, animit::load((animit::Engine*)h, str(env, ctx), str(env, cond), str(env, vbias), steps));
}

// out: float[36*24*32] NHWC; stats: double[3] = npuMs, hostMs, totalMs
JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_generate(JNIEnv* env, jclass, jlong h, jlong seed, jintArray gids, jintArray lids, jfloatArray out, jdoubleArray stats) {
  jint g[animit::kGlobalFields], l[animit::kLocalFields];
  env->GetIntArrayRegion(gids, 0, animit::kGlobalFields, g);
  env->GetIntArrayRegion(lids, 0, animit::kLocalFields, l);
  static thread_local float buf[animit::kLatN];
  animit::Stats st;
  std::string err = animit::generate((animit::Engine*)h, (uint64_t)seed, g, l, buf, &st);
  if (!err.empty()) return jstr(env, err);
  env->SetFloatArrayRegion(out, 0, animit::kLatN, buf);
  if (stats) { jdouble s[3] = {st.npuMs, st.hostMs, st.totalMs}; env->SetDoubleArrayRegion(stats, 0, 3, s); }
  return nullptr;
}

JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_loadVae(JNIEnv* env, jclass, jlong h, jstring ctx) {
  return jstr(env, animit::loadVae((animit::Engine*)h, str(env, ctx)));
}

// out: int[288*192] ARGB; ms: double[1] NPU ms
JNIEXPORT jstring JNICALL Java_com_hyarto_animit_Native_decodeLast(JNIEnv* env, jclass, jlong h, jintArray out, jdoubleArray ms) {
  static thread_local int buf[animit::kImgH * animit::kImgW]; double t = 0;
  std::string err = animit::decodeLast((animit::Engine*)h, buf, &t);
  if (!err.empty()) return jstr(env, err);
  env->SetIntArrayRegion(out, 0, animit::kImgH * animit::kImgW, buf);
  if (ms) env->SetDoubleArrayRegion(ms, 0, 1, &t);
  return nullptr;
}

JNIEXPORT void JNICALL Java_com_hyarto_animit_Native_setPerf(JNIEnv*, jclass, jlong h, jboolean on) { animit::setPerf((animit::Engine*)h, on); }
JNIEXPORT void JNICALL Java_com_hyarto_animit_Native_destroy(JNIEnv*, jclass, jlong h) { animit::destroy((animit::Engine*)h); }

}  // extern "C"
