// kf_sr_jni.cpp — Resident 3-stage Kandinsky-Flash Mini-SR QNN HTP v75 Android JNI engine
// Pipeline: PrunedFlux-Enc (FP16) -> 0.34B VTCM-GAN Student (W8A16) -> PyramidTAE-Dec (FP16)
// Keeps all 3 QNN graphs hot in HTP memory across queued images with zero reload overhead.

#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <sched.h>
#include <sys/resource.h>
#include <unistd.h>
#include <zlib.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "QnnInterface.h"
#include "System/QnnSystemInterface.h"
#include "HTP/QnnHtpDevice.h"
#include "HTP/QnnHtpPerfInfrastructure.h"

#define TAG "KfSrJni"
#define PTAG "KfSrProf"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGP(...) __android_log_print(ANDROID_LOG_INFO,  PTAG, __VA_ARGS__)

namespace {

using Clock = std::chrono::steady_clock;
static double msSince(Clock::time_point t) {
  return std::chrono::duration<double, std::milli>(Clock::now() - t).count();
}

static void qnnLogCb(const char*, QnnLog_Level_t, uint64_t, va_list) {}

// ---------------------------------------------------------------- FP16 helpers
static inline uint16_t f32_to_f16(float f) {
  uint32_t x; memcpy(&x, &f, 4);
  uint32_t sign = (x >> 16) & 0x8000u;
  int32_t exp = ((x >> 23) & 0xFF) - 127 + 15;
  uint32_t mant = x & 0x7FFFFFu;
  if (exp <= 0) {
    if (exp < -10) return (uint16_t)sign;
    mant = (mant | 0x800000u) >> (1 - exp);
    return (uint16_t)(sign | ((mant + 0x1000u) >> 13));
  } else if (exp >= 31) {
    return (uint16_t)(sign | 0x7BFFu);
  }
  return (uint16_t)(sign | (exp << 10) | ((mant + 0x1000u) >> 13));
}

static inline float f16_to_f32(uint16_t h) {
  uint32_t sign = ((uint32_t)h & 0x8000u) << 16;
  uint32_t exp = (h >> 10) & 0x1Fu;
  uint32_t mant = h & 0x3FFu;
  uint32_t f;
  if (exp == 0) {
    if (mant == 0) f = sign;
    else {
      exp = 127 - 14;
      while ((mant & 0x400u) == 0) { mant <<= 1; exp--; }
      mant &= 0x3FFu;
      f = sign | (exp << 23) | (mant << 13);
    }
  } else if (exp == 31) {
    f = sign | 0x7F800000u | (mant << 13);
  } else {
    f = sign | ((exp + 127 - 15) << 23) | (mant << 13);
  }
  float out; memcpy(&out, &f, 4); return out;
}

static uint32_t* tDims(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.dimensions : t.v1.dimensions; }
static uint32_t tRank(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.rank : t.v1.rank; }
static Qnn_DataType_t tType(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.dataType : t.v1.dataType; }
static Qnn_QuantizeParams_t tQ(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.quantizeParams : t.v1.quantizeParams; }
static void tSetBuf(Qnn_Tensor_t& t, void* p, uint32_t n) {
  if (t.version == QNN_TENSOR_VERSION_2) {
    t.v2.memType = QNN_TENSORMEMTYPE_RAW;
    t.v2.clientBuf.data = p;
    t.v2.clientBuf.dataSize = n;
  } else {
    t.v1.memType = QNN_TENSORMEMTYPE_RAW;
    t.v1.clientBuf.data = p;
    t.v1.clientBuf.dataSize = n;
  }
}

static size_t elemSize(Qnn_DataType_t dt) {
  switch (dt) {
    case QNN_DATATYPE_FLOAT_32: return 4;
    case QNN_DATATYPE_FLOAT_16:
    case QNN_DATATYPE_UFIXED_POINT_16:
    case QNN_DATATYPE_SFIXED_POINT_16: return 2;
    case QNN_DATATYPE_UFIXED_POINT_8:
    case QNN_DATATYPE_SFIXED_POINT_8: return 1;
    default: return 0;
  }
}

// ---------------------------------------------------------------- Resident QNN State
static std::mutex g_mu;
static void* g_hb = nullptr;
static void* g_hs = nullptr;
static QNN_INTERFACE_VER_TYPE Q{};
static QNN_SYSTEM_INTERFACE_VER_TYPE QS{};
static Qnn_LogHandle_t g_log = nullptr;
static Qnn_BackendHandle_t g_backend = nullptr;
static Qnn_DeviceHandle_t g_device = nullptr;
static QnnHtpDevice_PerfInfrastructure_t g_perf{};
static bool g_havePerf = false;
static bool g_perfOn = false;
static uint32_t g_powerId = 0;
static unsigned long g_lastPerfRc = 0xFFFFFFFFul;
static int g_profCornerMode = 1; // 0=normal(NOM), 1=turbo(TURBO), 2=burst(MAX) — managed by Java PowerProfile
static int g_profRpcPollUs = 0;  // 0=interrupt-driven (zero CPU spin, same NPU speed)
static std::atomic<bool> g_loaded{false};
static int g_tileW = 576;
static int g_tileH = 704;

struct StageGraph {
  std::string label;
  std::string graphName;
  Qnn_ContextHandle_t ctx = nullptr;
  Qnn_GraphHandle_t graph = nullptr;
  QnnSystemContext_Handle_t sysCtx = nullptr;
  Qnn_Tensor_t in{}, out{};
  size_t inElems = 0, outElems = 0;
  size_t inBytes = 0, outBytes = 0;
  void* inRaw = nullptr;
  void* outRaw = nullptr;

  void unload() {
    if (ctx && Q.contextFree) { Q.contextFree(ctx, nullptr); }
    ctx = nullptr;
    graph = nullptr;
    if (sysCtx && QS.systemContextFree) { QS.systemContextFree(sysCtx); }
    sysCtx = nullptr;
    if (inRaw) { free(inRaw); inRaw = nullptr; }
    if (outRaw) { free(outRaw); outRaw = nullptr; }
    inElems = outElems = inBytes = outBytes = 0;
  }

  std::string load(const std::string& lbl, const std::string& path) {
    unload();
    label = lbl;
    FILE* f = fopen(path.c_str(), "rb");
    if (!f) return "cannot open " + path;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) { fclose(f); return "empty binary " + path; }

    std::vector<uint8_t> ctxBytes((size_t)sz);
    if (fread(ctxBytes.data(), 1, (size_t)sz, f) != (size_t)sz) {
      fclose(f);
      return "short read " + path;
    }
    fclose(f);

    QnnSystemContext_Handle_t sh = nullptr;
    if (QS.systemContextCreate(&sh) != QNN_SUCCESS) return lbl + ": systemContextCreate failed";
    const QnnSystemContext_BinaryInfo_t* bi = nullptr;
    Qnn_ContextBinarySize_t bis = 0;
    if (QS.systemContextGetBinaryInfo(sh, ctxBytes.data(), (uint64_t)sz, &bi, &bis) != QNN_SUCCESS || !bi) {
      QS.systemContextFree(sh);
      return lbl + ": getBinaryInfo failed";
    }

    const char* gname = nullptr;
    Qnn_Tensor_t* ins = nullptr;
    Qnn_Tensor_t* outs = nullptr;
    uint32_t nin = 0, nout = 0;
    auto pick = [&](auto& v) {
      auto& g = v.graphs[0];
      if (g.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_1) {
        gname = g.graphInfoV1.graphName; ins = g.graphInfoV1.graphInputs; nin = g.graphInfoV1.numGraphInputs;
        outs = g.graphInfoV1.graphOutputs; nout = g.graphInfoV1.numGraphOutputs;
      } else if (g.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2) {
        gname = g.graphInfoV2.graphName; ins = g.graphInfoV2.graphInputs; nin = g.graphInfoV2.numGraphInputs;
        outs = g.graphInfoV2.graphOutputs; nout = g.graphInfoV2.numGraphOutputs;
      } else {
        gname = g.graphInfoV3.graphName; ins = g.graphInfoV3.graphInputs; nin = g.graphInfoV3.numGraphInputs;
        outs = g.graphInfoV3.graphOutputs; nout = g.graphInfoV3.numGraphOutputs;
      }
    };
    if (bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_1) pick(bi->contextBinaryInfoV1);
    else if (bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2) pick(bi->contextBinaryInfoV2);
    else pick(bi->contextBinaryInfoV3);

    if (!gname || nin != 1 || nout != 1) {
      QS.systemContextFree(sh);
      return lbl + ": unexpected graph io count";
    }
    graphName = gname;
    in = ins[0];
    out = outs[0];
    size_t ieSz = elemSize(tType(in));
    size_t oeSz = elemSize(tType(out));
    if (ieSz == 0 || oeSz == 0) {
      QS.systemContextFree(sh);
      return lbl + ": unsupported QNN dtype";
    }
    inElems = 1; for (uint32_t i = 0; i < tRank(in); i++) inElems *= tDims(in)[i];
    outElems = 1; for (uint32_t i = 0; i < tRank(out); i++) outElems *= tDims(out)[i];
    inBytes = inElems * ieSz;
    outBytes = outElems * oeSz;

    Qnn_ErrorHandle_t e = Q.contextCreateFromBinary(g_backend, g_device, nullptr, ctxBytes.data(), (uint64_t)sz, &ctx, nullptr);
    if (e != QNN_SUCCESS) {
      QS.systemContextFree(sh);
      char buf[128]; snprintf(buf, sizeof buf, "%s: contextCreateFromBinary failed 0x%lx", lbl.c_str(), (unsigned long)e);
      return buf;
    }
    e = Q.graphRetrieve(ctx, gname, &graph);
    if (e != QNN_SUCCESS) {
      Q.contextFree(ctx, nullptr); ctx = nullptr;
      QS.systemContextFree(sh);
      return lbl + ": graphRetrieve failed";
    }
    sysCtx = sh;
    if (posix_memalign(&inRaw, 128, (inBytes + 127) & ~127ul) != 0 ||
        posix_memalign(&outRaw, 128, (outBytes + 127) & ~127ul) != 0) {
      unload();
      return lbl + ": aligned alloc failed";
    }
    LOGI("[%s] loaded graph=%s dims=[%u,%u,%u,%u]->[%u,%u,%u,%u] dt=0x%x->0x%x",
         lbl.c_str(), gname,
         tDims(in)[0], tDims(in)[1], tDims(in)[2], tDims(in)[3],
         tDims(out)[0], tDims(out)[1], tDims(out)[2], tDims(out)[3],
         (int)tType(in), (int)tType(out));
    return "";
  }

  bool run(const float* inF32, float* outF32, double& outExecMs, double& outIoMs, std::string& errOut) {
    auto tIo0 = Clock::now();
    auto idt = tType(in);
    if (idt == QNN_DATATYPE_FLOAT_32) {
      memcpy(inRaw, inF32, inElems * 4);
    } else if (idt == QNN_DATATYPE_FLOAT_16) {
      uint16_t* dst = (uint16_t*)inRaw;
      for (size_t i = 0; i < inElems; i++) dst[i] = f32_to_f16(inF32[i]);
    } else if (idt == QNN_DATATYPE_UFIXED_POINT_16) {
      auto q = tQ(in).scaleOffsetEncoding;
      float invS = 1.f / q.scale;
      float off = (float)(-q.offset);
      uint16_t* dst = (uint16_t*)inRaw;
      for (size_t i = 0; i < inElems; i++) {
        float v = inF32[i] * invS + off;
        dst[i] = (uint16_t)std::clamp(v + 0.5f, 0.f, 65535.f);
      }
    } else {
      errOut = label + ": unsupported input dtype";
      return false;
    }
    double ioInMs = msSince(tIo0);

    Qnn_Tensor_t ti = in, to = out;
    tSetBuf(ti, inRaw, (uint32_t)inBytes);
    tSetBuf(to, outRaw, (uint32_t)outBytes);
    auto t0 = Clock::now();
    Qnn_ErrorHandle_t e = Q.graphExecute(graph, &ti, 1, &to, 1, nullptr, nullptr);
    outExecMs = msSince(t0);
    if (e != QNN_SUCCESS) {
      char buf[128]; snprintf(buf, sizeof buf, "%s: graphExecute failed 0x%lx", label.c_str(), (unsigned long)e);
      errOut = buf;
      return false;
    }

    auto tIo1 = Clock::now();
    auto odt = tType(out);
    if (odt == QNN_DATATYPE_FLOAT_32) {
      memcpy(outF32, outRaw, outElems * 4);
    } else if (odt == QNN_DATATYPE_FLOAT_16) {
      const uint16_t* src = (const uint16_t*)outRaw;
      for (size_t i = 0; i < outElems; i++) outF32[i] = f16_to_f32(src[i]);
    } else if (odt == QNN_DATATYPE_UFIXED_POINT_16) {
      auto q = tQ(out).scaleOffsetEncoding;
      const uint16_t* src = (const uint16_t*)outRaw;
      for (size_t i = 0; i < outElems; i++) outF32[i] = ((float)((int)src[i] + q.offset)) * q.scale;
    } else {
      errOut = label + ": unsupported output dtype";
      return false;
    }
    outIoMs = ioInMs + msSince(tIo1);
    return true;
  }
};

static StageGraph g_enc, g_dit, g_dec;
static std::vector<float> g_tileIn, g_lat1, g_lat2, g_tileOut;

static void setPerfLocked(bool on) {
  if (!g_havePerf) {
    g_lastPerfRc = 0xDEAD0001ul;
    return;
  }
  if (!on) {
    if (g_perfOn) {
      if (g_perf.destroyPowerConfigId) g_perf.destroyPowerConfigId(g_powerId);
      g_perfOn = false;
    }
    return;
  }
  if (g_perfOn) return;
  Qnn_ErrorHandle_t cidErr = g_perf.createPowerConfigId(0, 0, &g_powerId);
  if (cidErr != QNN_SUCCESS) {
    g_lastPerfRc = (unsigned long)cidErr;
    LOGP("createPowerConfigId failed: 0x%lx", g_lastPerfRc);
    return;
  }
  QnnHtpPerfInfrastructure_PowerConfig_t dcvs = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_INIT;
  dcvs.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_DCVS_V3;
  auto& d = dcvs.dcvsV3Config;
  d.contextId = g_powerId;
  d.setDcvsEnable = 1;
  d.setSleepLatency = 1;
  d.setSleepDisable = 1;
  d.setBusParams = 1;
  d.setCoreParams = 1;
  if (g_profCornerMode == 0) {
    // Normal (balanced): NOM cap + SVS floor + hardware DCVS & DSP sleep enabled for low temp/battery
    d.dcvsEnable = 1;
    d.powerMode = QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_ADJUST_UP_DOWN;
    d.sleepLatency = 1000;
    d.sleepDisable = 0;
    d.busVoltageCornerMin = DCVS_VOLTAGE_VCORNER_SVS;
    d.busVoltageCornerTarget = DCVS_VOLTAGE_VCORNER_NOM;
    d.busVoltageCornerMax = DCVS_VOLTAGE_VCORNER_NOM;
    d.coreVoltageCornerMin = DCVS_VOLTAGE_VCORNER_SVS;
    d.coreVoltageCornerTarget = DCVS_VOLTAGE_VCORNER_NOM;
    d.coreVoltageCornerMax = DCVS_VOLTAGE_VCORNER_NOM;
  } else if (g_profCornerMode == 2) {
    // Burst (max): pinned MAX_VOLTAGE_CORNER for short-lived peak speed (~2.34s on 8 Gen 3)
    d.dcvsEnable = 0;
    d.powerMode = QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_PERFORMANCE_MODE;
    d.sleepLatency = 40;
    d.sleepDisable = 1;
    d.busVoltageCornerMin = d.busVoltageCornerTarget = d.busVoltageCornerMax = DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER;
    d.coreVoltageCornerMin = d.coreVoltageCornerTarget = d.coreVoltageCornerMax = DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER;
  } else {
    // Turbo (fast & steady): TURBO corner (~2.58s on 8 Gen 3), allows DSP sleep between gaps
    d.dcvsEnable = 0;
    d.powerMode = QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_PERFORMANCE_MODE;
    d.sleepLatency = 100;
    d.sleepDisable = 0;
    d.busVoltageCornerMin = d.busVoltageCornerTarget = d.busVoltageCornerMax = DCVS_VOLTAGE_VCORNER_TURBO;
    d.coreVoltageCornerMin = d.coreVoltageCornerTarget = d.coreVoltageCornerMax = DCVS_VOLTAGE_VCORNER_TURBO;
  }

  QnnHtpPerfInfrastructure_PowerConfig_t poll = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_INIT;
  poll.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_POLLING_TIME;
  poll.rpcPollingTimeConfig = (uint32_t)std::max(0, g_profRpcPollUs);

  QnnHtpPerfInfrastructure_PowerConfig_t lat = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_INIT;
  lat.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_CONTROL_LATENCY;
  lat.rpcControlLatencyConfig = 100;

  const QnnHtpPerfInfrastructure_PowerConfig_t* cfgs[] = {&dcvs, &poll, &lat, nullptr};
  Qnn_ErrorHandle_t pe = g_perf.setPowerConfig(g_powerId, cfgs);
  g_lastPerfRc = (unsigned long)pe;
  g_perfOn = (pe == QNN_SUCCESS);
  LOGP("setPowerConfig(cornerMode=%d, rpcPollUs=%d) -> rc=0x%lx perfOn=%d",
       g_profCornerMode, g_profRpcPollUs, g_lastPerfRc, g_perfOn ? 1 : 0);
}

static void releaseAllLocked() {
  setPerfLocked(false);
  g_enc.unload();
  g_dit.unload();
  g_dec.unload();
  g_tileIn.clear(); g_tileIn.shrink_to_fit();
  g_lat1.clear(); g_lat1.shrink_to_fit();
  g_lat2.clear(); g_lat2.shrink_to_fit();
  g_tileOut.clear(); g_tileOut.shrink_to_fit();
  if (g_device && Q.deviceFree) { Q.deviceFree(g_device); g_device = nullptr; }
  if (g_backend && Q.backendFree) { Q.backendFree(g_backend); g_backend = nullptr; }
  if (g_log && Q.logFree) { Q.logFree(g_log); g_log = nullptr; }
  g_havePerf = false;
  g_loaded.store(false, std::memory_order_release);
  LOGI("QNN Mini-SR engine released");
}

// ---------------------------------------------------------------- Image ops
static inline float cubicWeight(float x) {
  x = fabsf(x);
  const float a = -0.5f;
  if (x <= 1.f) return (a + 2.f) * x * x * x - (a + 3.f) * x * x + 1.f;
  if (x < 2.f)  return a * x * x * x - 5.f * a * x * x + 8.f * a * x - 4.f * a;
  return 0.f;
}

static std::vector<float> bicubicResizeRGB(const uint8_t* src, int sw, int sh, int dw, int dh) {
  std::vector<float> tmp((size_t)sh * dw * 3);
  std::vector<float> dst((size_t)dh * dw * 3);
  float sx = (float)sw / dw, sy = (float)sh / dh;
  for (int y = 0; y < sh; y++) {
    const uint8_t* row = src + (size_t)y * sw * 3;
    float* out = tmp.data() + (size_t)y * dw * 3;
    for (int x = 0; x < dw; x++) {
      float fx = (x + 0.5f) * sx - 0.5f;
      int ix = (int)floorf(fx);
      float c0 = 0, c1 = 0, c2 = 0, ws = 0;
      for (int k = -1; k <= 2; k++) {
        int px = std::clamp(ix + k, 0, sw - 1);
        float w = cubicWeight(fx - (ix + k));
        c0 += row[px * 3 + 0] * w;
        c1 += row[px * 3 + 1] * w;
        c2 += row[px * 3 + 2] * w;
        ws += w;
      }
      float inv = 1.f / (ws * 255.f);
      out[x * 3 + 0] = std::clamp(c0 * inv, 0.f, 1.f);
      out[x * 3 + 1] = std::clamp(c1 * inv, 0.f, 1.f);
      out[x * 3 + 2] = std::clamp(c2 * inv, 0.f, 1.f);
    }
  }
  for (int y = 0; y < dh; y++) {
    float fy = (y + 0.5f) * sy - 0.5f;
    int iy = (int)floorf(fy);
    int py[4]; float wy[4]; float ws = 0;
    for (int k = 0; k < 4; k++) {
      py[k] = std::clamp(iy + k - 1, 0, sh - 1);
      wy[k] = cubicWeight(fy - (iy + k - 1));
      ws += wy[k];
    }
    float inv = 1.f / ws;
    for (int k = 0; k < 4; k++) wy[k] *= inv;
    float* out = dst.data() + (size_t)y * dw * 3;
    const float* r0 = tmp.data() + (size_t)py[0] * dw * 3;
    const float* r1 = tmp.data() + (size_t)py[1] * dw * 3;
    const float* r2 = tmp.data() + (size_t)py[2] * dw * 3;
    const float* r3 = tmp.data() + (size_t)py[3] * dw * 3;
    for (int i = 0; i < dw * 3; i++) {
      out[i] = std::clamp(r0[i]*wy[0] + r1[i]*wy[1] + r2[i]*wy[2] + r3[i]*wy[3], 0.f, 1.f);
    }
  }
  return dst;
}

static std::vector<int> tileCoords(int total, int tile, int minOverlap) {
  if (total <= tile) return {0};
  int strideMax = tile - minOverlap;
  int n = (int)ceilf((float)(total - tile) / strideMax) + 1;
  std::vector<int> pos(n);
  for (int i = 0; i < n; i++) {
    pos[i] = (n == 1) ? 0 : (int)roundf((float)i * (total - tile) / (n - 1));
  }
  return pos;
}

static std::vector<float> makeWeight1D(int len, bool isFirst, bool isLast, int ov) {
  std::vector<float> w(len, 1.f);
  if (ov <= 0) return w;
  for (int i = 0; i < len; i++) {
    float a = 1.f;
    if (!isFirst && i < ov) {
      float t = (i + 0.5f) / ov;
      a = std::min(a, 0.5f - 0.5f * cosf(3.14159265f * t));
    }
    if (!isLast && i >= len - ov) {
      float t = (len - 1 - i + 0.5f) / ov;
      a = std::min(a, 0.5f - 0.5f * cosf(3.14159265f * t));
    }
    w[i] = std::max(a, 1e-4f);
  }
  return w;
}

static std::string jstr(JNIEnv* env, jstring s) {
  if (!s) return "";
  const char* p = env->GetStringUTFChars(s, nullptr);
  std::string out = p ? p : "";
  if (p) env->ReleaseStringUTFChars(s, p);
  return out;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_hyarto_animit_sr_LocalSrNative_nativeIsLoaded(JNIEnv*, jclass) {
  // Lock-free atomic read: NEVER block UI thread while nativeInit/nativeUpscaleRgb holds g_mu!
  return g_loaded.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_hyarto_animit_sr_LocalSrNative_nativeProbeDevice(JNIEnv* env, jclass, jstring jLibDir) {
  std::lock_guard<std::mutex> lk(g_mu);
  std::string libDir = jstr(env, jLibDir);
  std::string adsp = libDir + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp;/dsp";
  setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
  setenv("LD_LIBRARY_PATH", libDir.c_str(), 1);

  if (!g_hb) {
    std::string pb = libDir + "/libQnnHtp.so";
    g_hb = dlopen(pb.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!g_hb) return env->NewStringUTF("err:dlopen_htp");
  }
  auto gp = (Qnn_ErrorHandle_t(*)(const QnnInterface_t***, uint32_t*))dlsym(g_hb, "QnnInterface_getProviders");
  if (!gp) return env->NewStringUTF("err:no_providers");
  const QnnInterface_t** prov = nullptr; uint32_t np = 0;
  if (gp(&prov, &np) != QNN_SUCCESS) return env->NewStringUTF("err:providers_failed");

  QNN_INTERFACE_VER_TYPE q{};
  bool ok = false;
  for (uint32_t i = 0; i < np; i++) {
    if (prov[i]->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR &&
        prov[i]->apiVersion.coreApiVersion.minor >= QNN_API_VERSION_MINOR) {
      q = prov[i]->QNN_INTERFACE_VER_NAME;
      ok = true;
      break;
    }
  }
  if (!ok || !q.deviceGetPlatformInfo) return env->NewStringUTF("err:no_platform_info");

  const QnnDevice_PlatformInfo_t* pi = nullptr;
  if (q.deviceGetPlatformInfo(nullptr, &pi) != QNN_SUCCESS || !pi) {
    return env->NewStringUTF("err:not_htp_device");
  }

  int archNum = 0;
  int vtcmMb = 0;
  uint32_t socModel = 0;
  if (pi->version == QNN_DEVICE_PLATFORM_INFO_VERSION_1 && pi->v1.numHwDevices > 0 && pi->v1.hwDevices) {
    for (uint32_t i = 0; i < pi->v1.numHwDevices; i++) {
      const auto& hw = pi->v1.hwDevices[i];
      if (hw.version == QNN_DEVICE_HARDWARE_DEVICE_INFO_VERSION_1 && hw.v1.deviceInfoExtension) {
        const auto* ext = hw.v1.deviceInfoExtension;
        if (ext->devType == QNN_HTP_DEVICE_TYPE_ON_CHIP) {
          archNum = (int)ext->onChipDevice.arch;
          vtcmMb = (int)ext->onChipDevice.vtcmSize;
          socModel = ext->onChipDevice.socModel;
          break;
        }
      }
    }
  }
  if (q.deviceFreePlatformInfo) q.deviceFreePlatformInfo(nullptr, pi);
  if (archNum <= 0) return env->NewStringUTF("err:unknown_arch");

  char buf[96];
  snprintf(buf, sizeof(buf), "v%d|%d|%u", archNum, vtcmMb, socModel);
  LOGP("PROBE device=%s", buf);
  return env->NewStringUTF(buf);
}

JNIEXPORT jstring JNICALL
Java_com_hyarto_animit_sr_LocalSrNative_nativeInit(
    JNIEnv* env, jclass, jstring jLibDir, jstring jEnc, jstring jDit, jstring jDec) {
  std::lock_guard<std::mutex> lk(g_mu);
  if (g_loaded.load(std::memory_order_acquire)) return nullptr;

  std::string libDir = jstr(env, jLibDir);
  std::string encPath = jstr(env, jEnc);
  std::string ditPath = jstr(env, jDit);
  std::string decPath = jstr(env, jDec);

  auto t0 = Clock::now();
  std::string adsp = libDir + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp;/dsp";
  setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
  setenv("LD_LIBRARY_PATH", libDir.c_str(), 1);

  if (!g_hb) {
    std::string pb = libDir + "/libQnnHtp.so";
    g_hb = dlopen(pb.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!g_hb) {
      std::string msg = std::string("dlopen libQnnHtp.so: ") + (dlerror() ? dlerror() : "unknown");
      LOGE("%s", msg.c_str());
      return env->NewStringUTF(msg.c_str());
    }
  }
  if (!g_hs) {
    std::string ps = libDir + "/libQnnSystem.so";
    g_hs = dlopen(ps.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!g_hs) {
      std::string msg = std::string("dlopen libQnnSystem.so: ") + (dlerror() ? dlerror() : "unknown");
      LOGE("%s", msg.c_str());
      return env->NewStringUTF(msg.c_str());
    }
  }

  auto gp = (Qnn_ErrorHandle_t(*)(const QnnInterface_t***, uint32_t*))dlsym(g_hb, "QnnInterface_getProviders");
  auto gps = (Qnn_ErrorHandle_t(*)(const QnnSystemInterface_t***, uint32_t*))dlsym(g_hs, "QnnSystemInterface_getProviders");
  if (!gp || !gps) return env->NewStringUTF("QNN getProviders symbols missing");

  const QnnInterface_t** prov = nullptr; uint32_t np = 0;
  if (gp(&prov, &np) != QNN_SUCCESS) return env->NewStringUTF("QNN getProviders failed");
  bool ok = false;
  for (uint32_t i = 0; i < np; i++) {
    if (prov[i]->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR &&
        prov[i]->apiVersion.coreApiVersion.minor >= QNN_API_VERSION_MINOR) {
      Q = prov[i]->QNN_INTERFACE_VER_NAME;
      ok = true;
      break;
    }
  }
  if (!ok) return env->NewStringUTF("no compatible QNN core interface");

  const QnnSystemInterface_t** sp = nullptr; uint32_t nsp = 0;
  if (gps(&sp, &nsp) != QNN_SUCCESS) return env->NewStringUTF("QNN sys getProviders failed");
  ok = false;
  for (uint32_t i = 0; i < nsp; i++) {
    if (sp[i]->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR) {
      QS = sp[i]->QNN_SYSTEM_INTERFACE_VER_NAME;
      ok = true;
      break;
    }
  }
  if (!ok) return env->NewStringUTF("no compatible QNN system interface");

  if (Q.logCreate) Q.logCreate(qnnLogCb, QNN_LOG_LEVEL_ERROR, &g_log);
  if (Q.backendCreate(g_log, nullptr, &g_backend) != QNN_SUCCESS) {
    releaseAllLocked();
    return env->NewStringUTF("QNN backendCreate failed (HTP unsupported?)");
  }
  if (Q.deviceCreate(g_log, nullptr, &g_device) != QNN_SUCCESS) {
    releaseAllLocked();
    return env->NewStringUTF("QNN deviceCreate failed (unsupported Hexagon HTP?)");
  }
  if (Q.deviceGetInfrastructure) {
    QnnDevice_Infrastructure_t infra = nullptr;
    if (Q.deviceGetInfrastructure(&infra) == QNN_SUCCESS && infra) {
      auto* h = (QnnHtpDevice_Infrastructure_t*)infra;
      if (h->infraType == QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF) {
        g_perf = h->perfInfra;
        g_havePerf = (g_perf.createPowerConfigId != nullptr);
      }
    }
  }

  std::string err;
  if (!(err = g_enc.load("enc", encPath)).empty() ||
      !(err = g_dit.load("dit", ditPath)).empty() ||
      !(err = g_dec.load("dec", decPath)).empty()) {
    LOGE("load error: %s", err.c_str());
    releaseAllLocked();
    return env->NewStringUTF(err.c_str());
  }

  g_tileH = (int)tDims(g_enc.in)[1];
  g_tileW = (int)tDims(g_enc.in)[2];
  g_tileIn.resize((size_t)g_tileW * g_tileH * 3);
  g_lat1.resize(g_enc.outElems);
  g_lat2.resize(g_dit.outElems);
  g_tileOut.resize((size_t)g_tileW * g_tileH * 3);
  g_loaded.store(true, std::memory_order_release);
  LOGP("INIT done in %.0f ms (tile=%dx%d havePerf=%d cpu=%d nice=%d)",
       msSince(t0), g_tileW, g_tileH, g_havePerf ? 1 : 0, sched_getcpu(), getpriority(PRIO_PROCESS, 0));
  return nullptr;
}

JNIEXPORT void JNICALL
Java_com_hyarto_animit_sr_LocalSrNative_nativeSetProfConfig(JNIEnv*, jclass, jint cornerMode, jint rpcPollUs) {
  std::lock_guard<std::mutex> lk(g_mu);
  if (g_profCornerMode == cornerMode && g_profRpcPollUs == rpcPollUs) return;
  g_profCornerMode = cornerMode;
  g_profRpcPollUs = rpcPollUs;
  if (g_perfOn) {
    setPerfLocked(false);
    setPerfLocked(true);
  }
}

JNIEXPORT void JNICALL
Java_com_hyarto_animit_sr_LocalSrNative_nativeSetPerf(JNIEnv*, jclass, jboolean burst) {
  std::lock_guard<std::mutex> lk(g_mu);
  if (g_loaded.load(std::memory_order_acquire)) setPerfLocked(burst == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_hyarto_animit_sr_LocalSrNative_nativeRelease(JNIEnv*, jclass) {
  std::lock_guard<std::mutex> lk(g_mu);
  releaseAllLocked();
}

JNIEXPORT jstring JNICALL
Java_com_hyarto_animit_sr_LocalSrNative_nativeUpscaleRgb(
    JNIEnv* env, jclass, jbyteArray jSrcRgb, jint sw, jint sh, jfloat scale,
    jboolean doColorFix, jbyteArray jOutRgb, jintArray jStats, jobject jProgCb) {
  std::lock_guard<std::mutex> lk(g_mu);
  if (!g_loaded.load(std::memory_order_acquire)) return env->NewStringUTF("QNN engine not initialized");

  int dw = std::max(64, (int)roundf((float)sw * scale));
  int dh = std::max(64, (int)roundf((float)sh * scale));
  jsize expectedIn = (jsize)((size_t)sw * sh * 3);
  jsize expectedOut = (jsize)((size_t)dw * dh * 3);
  if (env->GetArrayLength(jSrcRgb) < expectedIn || env->GetArrayLength(jOutRgb) < expectedOut) {
    return env->NewStringUTF("RGB buffer size mismatch");
  }

  auto tAll = Clock::now();
  int startCpu = sched_getcpu();
  int curNice = getpriority(PRIO_PROCESS, 0);

  auto tBic0 = Clock::now();
  jbyte* srcPtr = env->GetByteArrayElements(jSrcRgb, nullptr);
  if (!srcPtr) return env->NewStringUTF("GetByteArrayElements(src) failed");
  auto bic = bicubicResizeRGB(reinterpret_cast<const uint8_t*>(srcPtr), sw, sh, dw, dh);
  env->ReleaseByteArrayElements(jSrcRgb, srcPtr, JNI_ABORT);
  double bicubicMs = msSince(tBic0);

  const int tw = g_tileW, th = g_tileH;
  auto xs = tileCoords(dw, tw, 64);
  auto ys = tileCoords(dh, th, 64);
  int totalTiles = (int)(xs.size() * ys.size());

  jmethodID onTileMid = nullptr;
  if (jProgCb) {
    jclass cbCls = env->GetObjectClass(jProgCb);
    if (cbCls) onTileMid = env->GetMethodID(cbCls, "onTile", "(II)V");
  }

  std::vector<float> acc((size_t)dw * dh * 3, 0.f);
  std::vector<float> wacc((size_t)dw * dh, 0.f);
  double encMs = 0, ditMs = 0, decMs = 0, qnnIoMs = 0, packMs = 0, blendMs = 0;
  int doneTiles = 0;

  setPerfLocked(true);
  for (size_t yi = 0; yi < ys.size(); yi++) {
    for (size_t xi = 0; xi < xs.size(); xi++) {
      auto tPack0 = Clock::now();
      int ox = xs[xi], oy = ys[yi];
      for (int y = 0; y < th; y++) {
        int sy = std::min(oy + y, dh - 1);
        const float* srow = bic.data() + ((size_t)sy * dw) * 3;
        float* drow = g_tileIn.data() + ((size_t)y * tw) * 3;
        for (int x = 0; x < tw; x++) {
          int sx = std::min(ox + x, dw - 1);
          drow[x * 3 + 0] = srow[sx * 3 + 0] * 2.f - 1.f;
          drow[x * 3 + 1] = srow[sx * 3 + 1] * 2.f - 1.f;
          drow[x * 3 + 2] = srow[sx * 3 + 2] * 2.f - 1.f;
        }
      }
      double pMs = msSince(tPack0);
      packMs += pMs;

      double m1 = 0, m2 = 0, m3 = 0, io1 = 0, io2 = 0, io3 = 0;
      std::string err;
      if (!g_enc.run(g_tileIn.data(), g_lat1.data(), m1, io1, err) ||
          !g_dit.run(g_lat1.data(), g_lat2.data(), m2, io2, err) ||
          !g_dec.run(g_lat2.data(), g_tileOut.data(), m3, io3, err)) {
        LOGE("tile exec failed: %s", err.c_str());
        return env->NewStringUTF(err.c_str());
      }
      encMs += m1; ditMs += m2; decMs += m3;
      qnnIoMs += (io1 + io2 + io3);
      doneTiles++;

      auto tBld0 = Clock::now();
      int ovX = (xs.size() > 1) ? std::max(32, tw - (xs[1] - xs[0])) : 0;
      int ovY = (ys.size() > 1) ? std::max(32, th - (ys[1] - ys[0])) : 0;
      auto wx = makeWeight1D(tw, xi == 0, xi + 1 == xs.size(), ovX);
      auto wy = makeWeight1D(th, yi == 0, yi + 1 == ys.size(), ovY);

      for (int y = 0; y < th; y++) {
        int dy = oy + y; if (dy >= dh) continue;
        float wyv = wy[y];
        const float* srow = g_tileOut.data() + ((size_t)y * tw) * 3;
        float* arow = acc.data() + ((size_t)dy * dw) * 3;
        float* wrow = wacc.data() + ((size_t)dy * dw);
        for (int x = 0; x < tw; x++) {
          int dx = ox + x; if (dx >= dw) continue;
          float w = wyv * wx[x];
          arow[dx * 3 + 0] += std::clamp((srow[x * 3 + 0] + 1.f) * 0.5f, 0.f, 1.f) * w;
          arow[dx * 3 + 1] += std::clamp((srow[x * 3 + 1] + 1.f) * 0.5f, 0.f, 1.f) * w;
          arow[dx * 3 + 2] += std::clamp((srow[x * 3 + 2] + 1.f) * 0.5f, 0.f, 1.f) * w;
          wrow[dx] += w;
        }
      }
      double bMs = msSince(tBld0);
      blendMs += bMs;

      LOGP("tile %d/%d cpu=%d pack=%.1f enc=%.1f(io=%.1f) dit=%.1f(io=%.1f) dec=%.1f(io=%.1f) blend=%.1f",
           doneTiles, totalTiles, sched_getcpu(), pMs, m1, io1, m2, io2, m3, io3, bMs);

      if (jProgCb && onTileMid) {
        env->CallVoidMethod(jProgCb, onTileMid, doneTiles, totalTiles);
        if (env->ExceptionCheck()) env->ExceptionClear();
      }
    }
  }

  auto tNorm0 = Clock::now();
  size_t npix = (size_t)dw * dh;
  for (size_t i = 0; i < npix; i++) {
    float inv = 1.f / std::max(wacc[i], 1e-6f);
    acc[i * 3 + 0] = std::clamp(acc[i * 3 + 0] * inv, 0.f, 1.f);
    acc[i * 3 + 1] = std::clamp(acc[i * 3 + 1] * inv, 0.f, 1.f);
    acc[i * 3 + 2] = std::clamp(acc[i * 3 + 2] * inv, 0.f, 1.f);
  }
  double normMs = msSince(tNorm0);

  auto tCf0 = Clock::now();
  if (doColorFix == JNI_TRUE) {
    // Kandinsky 5-level undecimated binomial wavelet low-pass color alignment
    std::vector<float> delta(npix * 3), tmp(npix * 3);
    for (size_t i = 0; i < npix * 3; i++) delta[i] = bic[i] - acc[i];
    const int radii[5] = {1, 2, 4, 8, 16};
    for (int ri = 0; ri < 5; ri++) {
      int r = radii[ri];
      for (int y = 0; y < dh; y++) {
        const float* srow = delta.data() + (size_t)y * dw * 3;
        float* drow = tmp.data() + (size_t)y * dw * 3;
        for (int x = 0; x < dw; x++) {
          int xl = std::max(0, x - r), xr = std::min(dw - 1, x + r);
          for (int c = 0; c < 3; c++) {
            drow[x * 3 + c] = 0.25f * srow[xl * 3 + c] + 0.50f * srow[x * 3 + c] + 0.25f * srow[xr * 3 + c];
          }
        }
      }
      for (int y = 0; y < dh; y++) {
        int yt = std::max(0, y - r), yb = std::min(dh - 1, y + r);
        const float* rt = tmp.data() + (size_t)yt * dw * 3;
        const float* rc = tmp.data() + (size_t)y * dw * 3;
        const float* rb = tmp.data() + (size_t)yb * dw * 3;
        float* drow = delta.data() + (size_t)y * dw * 3;
        for (int i = 0; i < dw * 3; i++) {
          drow[i] = 0.25f * rt[i] + 0.50f * rc[i] + 0.25f * rb[i];
        }
      }
    }
    for (size_t i = 0; i < npix * 3; i++) {
      acc[i] = std::clamp(acc[i] + delta[i], 0.f, 1.f);
    }
  }
  double colorFixMs = msSince(tCf0);

  auto tU8 = Clock::now();
  jbyte* outPtr = env->GetByteArrayElements(jOutRgb, nullptr);
  if (!outPtr) return env->NewStringUTF("GetByteArrayElements(out) failed");
  uint8_t* dstU8 = reinterpret_cast<uint8_t*>(outPtr);
  for (size_t i = 0; i < npix * 3; i++) {
    dstU8[i] = (uint8_t)std::clamp(acc[i] * 255.f + 0.5f, 0.f, 255.f);
  }
  env->ReleaseByteArrayElements(jOutRgb, outPtr, 0);
  double u8Ms = msSince(tU8);

  double totalMs = msSince(tAll);
  if (jStats && env->GetArrayLength(jStats) >= 12) {
    jint st[12] = {
        dw, dh, totalTiles,
        (jint)round(encMs), (jint)round(ditMs), (jint)round(decMs), (jint)round(totalMs),
        (jint)round(bicubicMs), (jint)round(qnnIoMs), (jint)round(packMs + blendMs + normMs + u8Ms),
        (jint)round(colorFixMs), (jint)(g_lastPerfRc & 0x7FFFFFFFul)
    };
    env->SetIntArrayRegion(jStats, 0, 12, st);
  }
  LOGP("SUMMARY %dx%d->%dx%d (%d tiles) cpu=%d->%d nice=%d perfOn=%d perfRc=0x%lx | "
       "NPU=%.0f (enc=%.0f dit=%.0f dec=%.0f) | CPU: bic=%.0f pack=%.0f qnnIo=%.0f blend=%.0f norm=%.0f colorFix=%.0f u8=%.0f | totalJni=%.0f ms",
       sw, sh, dw, dh, totalTiles, startCpu, sched_getcpu(), curNice, g_perfOn ? 1 : 0, g_lastPerfRc,
       encMs + ditMs + decMs, encMs, ditMs, decMs,
       bicubicMs, packMs, qnnIoMs, blendMs, normMs, colorFixMs, u8Ms, totalMs);
  return nullptr;
}

// Lock-free native RGB24 PNG encoder using NDK libz (Sub filter + Z_BEST_SPEED).
// ~10-15x faster than Android Skia Bitmap.compress(PNG) (~100ms vs 1,488ms) and 100% lossless RFC 2083 PNG!
static void appendBE32(std::vector<uint8_t>& out, uint32_t v) {
  out.push_back((uint8_t)((v >> 24) & 0xFF));
  out.push_back((uint8_t)((v >> 16) & 0xFF));
  out.push_back((uint8_t)((v >> 8) & 0xFF));
  out.push_back((uint8_t)(v & 0xFF));
}

static void appendChunk(std::vector<uint8_t>& out, const char type[4], const uint8_t* data, size_t len) {
  appendBE32(out, (uint32_t)len);
  size_t typePos = out.size();
  out.insert(out.end(), type, type + 4);
  if (len > 0 && data) out.insert(out.end(), data, data + len);
  uLong crc = crc32(0L, Z_NULL, 0);
  crc = crc32(crc, out.data() + typePos, (uInt)(4 + len));
  appendBE32(out, (uint32_t)crc);
}

JNIEXPORT jbyteArray JNICALL
Java_com_hyarto_animit_sr_LocalSrNative_nativeEncodeRgbToPng(
    JNIEnv* env, jclass, jbyteArray jRgb, jint w, jint h) {
  if (!jRgb || w <= 0 || h <= 0) return nullptr;
  size_t stride = (size_t)w * 3;
  size_t expected = stride * (size_t)h;
  if ((size_t)env->GetArrayLength(jRgb) < expected) return nullptr;

  auto t0 = Clock::now();
  jbyte* rgbPtr = env->GetByteArrayElements(jRgb, nullptr);
  if (!rgbPtr) return nullptr;
  const uint8_t* rgb = reinterpret_cast<const uint8_t*>(rgbPtr);

  // Build filtered scanlines using PNG Sub filter (type=1): fast and cuts deflate output nearly in half
  size_t rawRowStride = 1 + stride;
  std::vector<uint8_t> raw(rawRowStride * (size_t)h);
  for (int y = 0; y < h; y++) {
    const uint8_t* s = rgb + (size_t)y * stride;
    uint8_t* d = raw.data() + (size_t)y * rawRowStride;
    d[0] = 1; // Sub filter
    if (stride >= 3) {
      d[1] = s[0];
      d[2] = s[1];
      d[3] = s[2];
      for (size_t i = 3; i < stride; i++) {
        d[1 + i] = (uint8_t)(s[i] - s[i - 3]);
      }
    }
  }
  env->ReleaseByteArrayElements(jRgb, rgbPtr, JNI_ABORT);

  uLongf zLen = compressBound((uLong)raw.size());
  std::vector<uint8_t> zBuf(zLen);
  if (compress2(zBuf.data(), &zLen, raw.data(), (uLong)raw.size(), Z_BEST_SPEED) != Z_OK) {
    return nullptr;
  }

  std::vector<uint8_t> png;
  png.reserve(zLen + 128);
  static const uint8_t sig[8] = {137, 80, 78, 71, 13, 10, 26, 10};
  png.insert(png.end(), sig, sig + 8);

  uint8_t ihdr[13];
  ihdr[0] = (uint8_t)((w >> 24) & 0xFF); ihdr[1] = (uint8_t)((w >> 16) & 0xFF);
  ihdr[2] = (uint8_t)((w >> 8) & 0xFF);  ihdr[3] = (uint8_t)(w & 0xFF);
  ihdr[4] = (uint8_t)((h >> 24) & 0xFF); ihdr[5] = (uint8_t)((h >> 16) & 0xFF);
  ihdr[6] = (uint8_t)((h >> 8) & 0xFF);  ihdr[7] = (uint8_t)(h & 0xFF);
  ihdr[8] = 8; // 8-bit
  ihdr[9] = 2; // RGB24 truecolor
  ihdr[10] = 0; ihdr[11] = 0; ihdr[12] = 0;
  appendChunk(png, "IHDR", ihdr, 13);
  appendChunk(png, "IDAT", zBuf.data(), (size_t)zLen);
  appendChunk(png, "IEND", nullptr, 0);

  LOGP("FAST_PNG %dx%d -> %zu KB in %.1f ms", w, h, png.size() / 1024, msSince(t0));

  jbyteArray outArr = env->NewByteArray((jsize)png.size());
  if (!outArr) return nullptr;
  env->SetByteArrayRegion(outArr, 0, (jsize)png.size(), reinterpret_cast<const jbyte*>(png.data()));
  return outArr;
}

} // extern "C"
