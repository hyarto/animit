// animit_core.cpp -- derived from tools/dit_run.cpp (QNN 2.53, HTP V75 context binary, fp16 inside / fp32 at the boundary).
#include "animit_core.h"

#include <dlfcn.h>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <chrono>
#include <memory>
#include <stdexcept>
#include <vector>

#include "QnnInterface.h"
#include "System/QnnSystemInterface.h"
#include "HTP/QnnHtpDevice.h"
#include "HTP/QnnHtpPerfInfrastructure.h"

#ifdef __ANDROID__
#include <android/log.h>
#define ALOG(...) __android_log_print(ANDROID_LOG_INFO, "animit", __VA_ARGS__)
#else
#define ALOG(...) do { fprintf(stderr, "[animit] "); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

namespace animit {
namespace {

using Clock = std::chrono::steady_clock;
double msSince(Clock::time_point t) { return std::chrono::duration<double, std::milli>(Clock::now() - t).count(); }

[[noreturn]] void fail(const char* fmt, ...) {
  char buf[512]; va_list a; va_start(a, fmt); vsnprintf(buf, sizeof buf, fmt, a); va_end(a);
  throw std::runtime_error(buf);
}

void logCb(const char* fmt, QnnLog_Level_t lvl, uint64_t, va_list args) {
  char buf[512]; vsnprintf(buf, sizeof buf, fmt, args); ALOG("[qnn:%d] %s", (int)lvl, buf);
}

// ---- tensors -------------------------------------------------------------------------------------------------------
uint32_t* tDims(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.dimensions : t.v1.dimensions; }
uint32_t tRank(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.rank : t.v1.rank; }
Qnn_DataType_t tType(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.dataType : t.v1.dataType; }
const char* tName(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.name : t.v1.name; }
void tSetBuf(Qnn_Tensor_t& t, void* p, uint32_t n) {
  if (t.version == QNN_TENSOR_VERSION_2) { t.v2.memType = QNN_TENSORMEMTYPE_RAW; t.v2.clientBuf.data = p; t.v2.clientBuf.dataSize = n; }
  else { t.v1.memType = QNN_TENSORMEMTYPE_RAW; t.v1.clientBuf.data = p; t.v1.clientBuf.dataSize = n; }
}
size_t elemSize(Qnn_DataType_t t) {
  switch (t) { case QNN_DATATYPE_FLOAT_32: return 4; case QNN_DATATYPE_FLOAT_16: return 2; default: fail("unsupported QNN datatype %d", (int)t); }
}

struct TensorIO {
  std::string name; Qnn_Tensor_t t{}; size_t n = 0; Qnn_DataType_t dt{}; std::vector<uint32_t> dims;
  std::vector<uint8_t> buf;     // device-side representation (fp32 or fp16)
  std::vector<float> host;      // fp32 view
  void init(Qnn_Tensor_t src) {
    t = src; name = tName(src); dt = tType(src); n = 1;
    for (uint32_t i = 0; i < tRank(src); i++) n *= tDims(src)[i];
    // deep-copy everything the tensor points to: the binary-info handle is freed after loading
    for (uint32_t i = 0; i < tRank(src); i++) dims.push_back(tDims(src)[i]);
    if (t.version == QNN_TENSOR_VERSION_2) { t.v2.name = name.c_str(); t.v2.dimensions = dims.data(); t.v2.isDynamicDimensions = nullptr; }
    else { t.v1.name = name.c_str(); t.v1.dimensions = dims.data(); }
    buf.assign(n * elemSize(dt), 0); host.assign(n, 0.f);
    tSetBuf(t, buf.data(), (uint32_t)buf.size());
  }
  void toDevice() {
    if (dt == QNN_DATATYPE_FLOAT_32) memcpy(buf.data(), host.data(), n * 4);
    else { auto* p = (_Float16*)buf.data(); for (size_t i = 0; i < n; i++) p[i] = (_Float16)host[i]; }
  }
  void fromDevice() {
    if (dt == QNN_DATATYPE_FLOAT_32) memcpy(host.data(), buf.data(), n * 4);
    else { auto* p = (_Float16*)buf.data(); for (size_t i = 0; i < n; i++) host[i] = (float)p[i]; }
  }
};

std::vector<float> readFloats(const std::string& path, size_t n) {
  FILE* f = fopen(path.c_str(), "rb"); if (!f) fail("cannot open %s", path.c_str());
  std::vector<float> v(n);
  size_t got = fread(v.data(), 4, n, f); fclose(f);
  if (got != n) fail("%s: expected %zu floats, got %zu", path.c_str(), n, got);
  return v;
}

// ---- conditioning (host fp32), identical to tools/dit_run.cpp ------------------------------------------------------
constexpr int CD = 640, TD = 256;
inline float siluf(float x) { return x / (1.0f + expf(-x)); }
void timeFeatures(float v, float* out) {
  const int half = TD / 2;
  for (int i = 0; i < half; i++) { float ang = (v * 1000.0f) * powf(10000.0f, -(float)i / (float)half); out[i] = cosf(ang); out[half + i] = sinf(ang); }
}
void linearF(const float* W, const float* b, const float* x, int in, int out, float* y) {
  for (int o = 0; o < out; o++) { const float* w = W + (size_t)o * in; float s = b ? b[o] : 0.f; for (int i = 0; i < in; i++) s += w[i] * x[i]; y[o] = s; }
}
void mlp2(const float* p, const float* feat, float* out) {
  std::vector<float> h(CD);
  const float* W0 = p; const float* b0 = W0 + (size_t)CD * TD; const float* W1 = b0 + CD; const float* b1 = W1 + (size_t)CD * CD;
  linearF(W0, b0, feat, TD, CD, h.data()); for (auto& v : h) v = siluf(v);
  linearF(W1, b1, h.data(), CD, CD, out);
}
// global projection does not depend on the step: computed once per image
void globalProj(const std::vector<float>& P, const float* gOne, int gd, float* g) {
  size_t mlp = (size_t)CD * TD + CD + (size_t)CD * CD + CD;
  linearF(P.data() + 2 * mlp, nullptr, gOne, gd, CD, g);
}
void computeCond(const std::vector<float>& P, float t, float dt, const float* g, float* cond) {
  std::vector<float> tf(TD), sf(TD), a(CD), b(CD);
  timeFeatures(t, tf.data()); timeFeatures(dt, sf.data());
  size_t mlp = (size_t)CD * TD + CD + (size_t)CD * CD + CD;
  mlp2(P.data(), tf.data(), a.data()); mlp2(P.data() + mlp, sf.data(), b.data());
  for (int i = 0; i < CD; i++) cond[i] = siluf(a[i] + b[i] + g[i]);
}

// ---- deterministic noise (splitmix64 + Box-Muller) -----------------------------------------------------------------
struct Rng {
  uint64_t s;
  uint64_t next() { uint64_t z = (s += 0x9E3779B97F4A7C15ull); z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ull; z = (z ^ (z >> 27)) * 0x94D049BB133111EBull; return z ^ (z >> 31); }
  double u01() { return ((next() >> 11) + 0.5) * (1.0 / 9007199254740992.0); }
  void normals(float* out, size_t n) {
    for (size_t i = 0; i < n; i += 2) {
      double r = sqrt(-2.0 * log(u01())), th = 6.283185307179586 * u01();
      out[i] = (float)(r * cos(th)); if (i + 1 < n) out[i + 1] = (float)(r * sin(th));
    }
  }
};

}  // namespace

// ---- engine --------------------------------------------------------------------------------------------------------
class Engine {
 public:
  QNN_INTERFACE_VER_TYPE Q{};
  QNN_SYSTEM_INTERFACE_VER_TYPE QS{};
  void *hb = nullptr, *hs = nullptr;
  Qnn_BackendHandle_t backend = nullptr; Qnn_DeviceHandle_t device = nullptr; Qnn_LogHandle_t log = nullptr;
  uint32_t powerId = 0; QnnHtpDevice_PerfInfrastructure_t perf{}; bool havePerf = false, perfOn = false;

  // model
  struct Model { std::vector<uint8_t> ctxBytes; Qnn_ContextHandle_t ctx = nullptr; Qnn_GraphHandle_t graph = nullptr; std::vector<TensorIO> in, out; };
  Model dit, vae, sr; bool vaeLoaded = false, srLoaded = false; std::vector<float> lastLat;   // lastLat = final DiT latent, NCHW
  TensorIO *X = nullptr, *COND = nullptr, *LOCAL = nullptr, *V = nullptr, *POSE = nullptr, *POSE_ON = nullptr;
  std::vector<float> condW, vbias; int steps = 6; bool loaded = false;
  Shape sh;

  void check(Qnn_ErrorHandle_t e, const char* what) { if (e != QNN_SUCCESS) fail("%s failed: 0x%lx", what, (unsigned long)e); }

  void init(const std::string& libDir) {
    std::string d = libDir;
    // the HTP stub finds libQnnHtpV75Skel.so through FastRPC -> ADSP_LIBRARY_PATH (must be set before the backend is created)
    std::string adsp = d + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp;/dsp";
    setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
    setenv("LD_LIBRARY_PATH", d.c_str(), 1);
    std::string pb = d + "/libQnnHtp.so", ps = d + "/libQnnSystem.so";
    hb = dlopen(pb.c_str(), RTLD_NOW | RTLD_LOCAL); if (!hb) fail("dlopen %s: %s", pb.c_str(), dlerror());
    hs = dlopen(ps.c_str(), RTLD_NOW | RTLD_LOCAL); if (!hs) fail("dlopen %s: %s", ps.c_str(), dlerror());
    auto gp = (Qnn_ErrorHandle_t(*)(const QnnInterface_t***, uint32_t*))dlsym(hb, "QnnInterface_getProviders");
    auto gps = (Qnn_ErrorHandle_t(*)(const QnnSystemInterface_t***, uint32_t*))dlsym(hs, "QnnSystemInterface_getProviders");
    if (!gp || !gps) fail("QNN getProviders symbols missing");
    const QnnInterface_t** prov = nullptr; uint32_t np = 0; check(gp(&prov, &np), "getProviders");
    bool ok = false;
    for (uint32_t i = 0; i < np; i++)
      if (prov[i]->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR && prov[i]->apiVersion.coreApiVersion.minor >= QNN_API_VERSION_MINOR) { Q = prov[i]->QNN_INTERFACE_VER_NAME; ok = true; break; }
    if (!ok) fail("no compatible QNN interface");
    const QnnSystemInterface_t** sp = nullptr; uint32_t nsp = 0; check(gps(&sp, &nsp), "sys getProviders");
    ok = false;
    for (uint32_t i = 0; i < nsp; i++) if (sp[i]->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR) { QS = sp[i]->QNN_SYSTEM_INTERFACE_VER_NAME; ok = true; break; }
    if (!ok) fail("no compatible QNN system interface");
    if (Q.logCreate) Q.logCreate(logCb, QNN_LOG_LEVEL_ERROR, &log);
    check(Q.backendCreate(log, nullptr, &backend), "backendCreate");
    check(Q.deviceCreate(log, nullptr, &device), "deviceCreate");
    if (Q.deviceGetInfrastructure) {
      QnnDevice_Infrastructure_t infra = nullptr;
      if (Q.deviceGetInfrastructure(&infra) == QNN_SUCCESS && infra) {
        auto* h = (QnnHtpDevice_Infrastructure_t*)infra;
        if (h->infraType == QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF) { perf = h->perfInfra; havePerf = perf.createPowerConfigId != nullptr; }
      }
    }
  }

  void perfBurst(bool on) {
    if (!havePerf) return;
    if (!on) {
      if (perfOn) { if (perf.destroyPowerConfigId) perf.destroyPowerConfigId(powerId); perfOn = false; }
      return;
    }
    if (perfOn) return;
    if (perf.createPowerConfigId(0, 0, &powerId) != QNN_SUCCESS) return;
    QnnHtpPerfInfrastructure_PowerConfig_t dcvs = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_INIT;
    dcvs.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_DCVS_V3;
    auto& d = dcvs.dcvsV3Config;
    d.contextId = powerId; d.setDcvsEnable = 1; d.dcvsEnable = 0;
    d.powerMode = QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_PERFORMANCE_MODE;
    d.setSleepLatency = 1; d.sleepLatency = 40; d.setSleepDisable = 1; d.sleepDisable = 1;
    d.setBusParams = 1; d.setCoreParams = 1;
    auto corner = DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER;
    d.busVoltageCornerMin = d.busVoltageCornerTarget = d.busVoltageCornerMax = corner;
    d.coreVoltageCornerMin = d.coreVoltageCornerTarget = d.coreVoltageCornerMax = corner;
    QnnHtpPerfInfrastructure_PowerConfig_t poll = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_INIT;
    poll.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_POLLING_TIME; poll.rpcPollingTimeConfig = 9999;
    QnnHtpPerfInfrastructure_PowerConfig_t lat = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_INIT;
    lat.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_CONTROL_LATENCY; lat.rpcControlLatencyConfig = 100;
    const QnnHtpPerfInfrastructure_PowerConfig_t* cfgs[] = {&dcvs, &poll, &lat, nullptr};
    perfOn = perf.setPowerConfig(powerId, cfgs) == QNN_SUCCESS;
  }

  void unloadModel(Model& m) {
    if (m.ctx) { Q.contextFree(m.ctx, nullptr); m.ctx = nullptr; m.graph = nullptr; }
    m.in.clear(); m.out.clear(); m.ctxBytes.clear(); m.ctxBytes.shrink_to_fit();
  }

  void loadModel(Model& m, const std::string& path) {
    unloadModel(m);
    auto& ctxBytes = m.ctxBytes; auto& in = m.in; auto& out = m.out; auto& ctx = m.ctx; auto& graph = m.graph;
    FILE* f = fopen(path.c_str(), "rb"); if (!f) fail("cannot open %s", path.c_str());
    fseek(f, 0, SEEK_END); long sz = ftell(f); fseek(f, 0, SEEK_SET);
    ctxBytes.resize(sz);
    if (fread(ctxBytes.data(), 1, sz, f) != (size_t)sz) { fclose(f); fail("short read of %s", path.c_str()); }
    fclose(f);
    QnnSystemContext_Handle_t sh = nullptr; check(QS.systemContextCreate(&sh), "systemContextCreate");
    const QnnSystemContext_BinaryInfo_t* bi = nullptr; Qnn_ContextBinarySize_t bis = 0;
    check(QS.systemContextGetBinaryInfo(sh, ctxBytes.data(), sz, &bi, &bis), "getBinaryInfo");
    uint32_t nin = 0, nout = 0; const char* gname = nullptr; Qnn_Tensor_t *ins = nullptr, *outs = nullptr;
    auto pick = [&](auto& v) {
      auto& g = v.graphs[0];
      if (g.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_1) { gname = g.graphInfoV1.graphName; ins = g.graphInfoV1.graphInputs; nin = g.graphInfoV1.numGraphInputs; outs = g.graphInfoV1.graphOutputs; nout = g.graphInfoV1.numGraphOutputs; }
      else if (g.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2) { gname = g.graphInfoV2.graphName; ins = g.graphInfoV2.graphInputs; nin = g.graphInfoV2.numGraphInputs; outs = g.graphInfoV2.graphOutputs; nout = g.graphInfoV2.numGraphOutputs; }
      else { gname = g.graphInfoV3.graphName; ins = g.graphInfoV3.graphInputs; nin = g.graphInfoV3.numGraphInputs; outs = g.graphInfoV3.graphOutputs; nout = g.graphInfoV3.numGraphOutputs; }
    };
    if (bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_1) pick(bi->contextBinaryInfoV1);
    else if (bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2) pick(bi->contextBinaryInfoV2);
    else pick(bi->contextBinaryInfoV3);
    std::string gn = gname;
    in.resize(nin); out.resize(nout);
    for (uint32_t i = 0; i < nin; i++) in[i].init(ins[i]);
    for (uint32_t i = 0; i < nout; i++) out[i].init(outs[i]);
    QS.systemContextFree(sh);
    check(Q.contextCreateFromBinary(backend, device, nullptr, ctxBytes.data(), sz, &ctx, nullptr), "contextCreateFromBinary");
    check(Q.graphRetrieve(ctx, gn.c_str(), &graph), "graphRetrieve");
    ctxBytes.clear(); ctxBytes.shrink_to_fit();   // the context owns its own copy now
  }

  void bindDit() {
    auto find = [&](const char* n) -> TensorIO* { for (auto& t : dit.in) if (t.name == n) return &t; fail("graph has no input '%s'", n); };
    auto findOpt = [&](const char* n) -> TensorIO* { for (auto& t : dit.in) if (t.name == n) return &t; return nullptr; };
    X = find("x"); COND = find("cond"); LOCAL = find("local_onehot"); V = &dit.out[0];
    POSE = findOpt("pose_mask"); POSE_ON = findOpt("pose_present");
    if (X->n != (size_t)sh.latN() || COND->n != (size_t)CD || LOCAL->n != (size_t)sh.lDim() || V->n != (size_t)sh.latN())
      fail("unexpected graph I/O sizes (X=%zu, COND=%zu, LOCAL=%zu, V=%zu)", X->n, COND->n, LOCAL->n, V->n);
    loaded = true;
  }

  double execOnce() { return execOnce(dit); }
  double execOnce(Model& m) {
    auto& in = m.in; auto& out = m.out; auto& graph = m.graph;
    std::vector<Qnn_Tensor_t> ti, to;
    for (auto& io : in) { io.toDevice(); ti.push_back(io.t); }
    for (auto& io : out) to.push_back(io.t);
    auto t0 = Clock::now();
    Qnn_ErrorHandle_t e = Q.graphExecute(graph, ti.data(), (uint32_t)ti.size(), to.data(), (uint32_t)to.size(), nullptr, nullptr);
    double ms = msSince(t0);
    if (e != QNN_SUCCESS) fail("graphExecute error 0x%lx", (unsigned long)e);
    for (auto& io : out) io.fromDevice();
    return ms;
  }

  ~Engine() {
    unloadModel(dit); unloadModel(sr); unloadModel(vae); perfBurst(false);
    if (device && Q.deviceFree) Q.deviceFree(device);
    if (backend && Q.backendFree) Q.backendFree(backend);
    if (log && Q.logFree) Q.logFree(log);
    // libraries are intentionally kept loaded (HTP runtime does not like being dlclose'd)
  }
};

Engine* create(const std::string& libDir, std::string& err) {
  std::unique_ptr<Engine> e(new Engine());
  try { e->init(libDir); } catch (const std::exception& ex) { err = ex.what(); return nullptr; }
  err.clear(); return e.release();
}

std::string load(Engine* e, const std::string& ctx, const std::string& cond, const std::string& vbias, int steps, const Shape& sh) {
  try {
    e->sh = sh;
    e->loaded = false;
    size_t mlp = (size_t)CD * TD + CD + (size_t)CD * CD + CD;
    e->condW = readFloats(cond, 2 * mlp + (size_t)CD * sh.gDim());
    e->vbias = readFloats(vbias, sh.latN());
    e->steps = steps;
    e->loadModel(e->dit, ctx); e->bindDit();
    // warm-up (the first execute maps the weights)
    std::fill(e->X->host.begin(), e->X->host.end(), 0.f); std::fill(e->COND->host.begin(), e->COND->host.end(), 0.f);
    std::fill(e->LOCAL->host.begin(), e->LOCAL->host.end(), 0.f);
    if (e->POSE) std::fill(e->POSE->host.begin(), e->POSE->host.end(), 0.f);
    if (e->POSE_ON) std::fill(e->POSE_ON->host.begin(), e->POSE_ON->host.end(), 0.f);
    e->perfBurst(true); e->execOnce(); e->execOnce();
    return "";
  } catch (const std::exception& ex) { return ex.what(); }
}

std::string generate(Engine* e, uint64_t seed, const int* gids, const int* lids, float* outNHWC, Stats* st,
                     const float* poseMask, int poseMaskN, bool posePresent) {
  try {
    if (!e->loaded) fail("model not loaded");
    const Shape& sh = e->sh;
    const int latN = sh.latN();
    auto t0 = Clock::now(); double npu = 0, host = 0;
    e->perfBurst(true);
    std::vector<float> gOne(sh.gDim(), 0.f), g(CD);
    for (int i = 0; i < sh.gFields; i++) { int id = gids[i]; if (id < 0 || id >= sh.gPad) id = 0; gOne[i * sh.gPad + id] = 1.f; }
    std::fill(e->LOCAL->host.begin(), e->LOCAL->host.end(), 0.f);
    for (int i = 0; i < sh.lFields; i++) { int id = lids[i]; if (id < 0 || id >= sh.lPad) id = 0; e->LOCAL->host[i * sh.lPad + id] = 1.f; }
    if (e->POSE && e->POSE_ON) {
      if (posePresent && poseMask && (size_t)poseMaskN == e->POSE->n) {
        memcpy(e->POSE->host.data(), poseMask, e->POSE->n * sizeof(float));
        e->POSE_ON->host[0] = 1.f;
      } else {
        std::fill(e->POSE->host.begin(), e->POSE->host.end(), 0.f);
        e->POSE_ON->host[0] = 0.f;
      }
    }
    globalProj(e->condW, gOne.data(), sh.gDim(), g.data());
    Rng rng{seed * 0x2545F4914F6CDD1Dull + 12345};
    rng.normals(e->X->host.data(), e->X->n);
    const int S = e->steps; const float shift = 3.0f;
    auto sched = [&](int i) { float u = 1.0f - (float)i / (float)S; return shift * u / (1.0f + (shift - 1.0f) * u); };
    for (int i = 0; i < S; i++) {
      float t = sched(i), dt = t - sched(i + 1);
      auto th = Clock::now(); computeCond(e->condW, t, dt, g.data(), e->COND->host.data()); host += msSince(th);
      npu += e->execOnce();
      const float* v = e->V->host.data(); const float* vb = e->vbias.data(); float* x = e->X->host.data();
      for (size_t k = 0; k < e->X->n; k++) x[k] -= dt * (v[k] + vb[k]);
    }
    const float* x = e->X->host.data();     // NCHW -> NHWC
    e->lastLat.assign(x, x + latN);
    for (int c = 0; c < kLatC; c++) for (int h = 0; h < sh.latH; h++) for (int w = 0; w < sh.latW; w++)
      outNHWC[(h * sh.latW + w) * kLatC + c] = x[(c * sh.latH + h) * sh.latW + w];
    if (st) { st->npuMs = npu; st->hostMs = host; st->totalMs = msSince(t0); st->steps = S; }
    return "";
  } catch (const std::exception& ex) { return ex.what(); }
}

std::string loadVae(Engine* e, const std::string& ctx) {
  try {
    e->vaeLoaded = false;
    e->loadModel(e->vae, ctx);
    auto find = [&](const char* n) -> TensorIO* { for (auto& t : e->vae.in) if (t.name == n) return &t; fail("vae graph has no input '%s'", n); };
    TensorIO* lat = find("lat");
    if (lat->n != (size_t)e->sh.latN() || e->vae.out.size() != 1 || e->vae.out[0].n != (size_t)(3 * e->sh.imgN()))
      fail("unexpected VAE graph I/O sizes (lat=%zu, out=%zu)", lat->n, e->vae.out.empty() ? 0 : e->vae.out[0].n);
    std::fill(lat->host.begin(), lat->host.end(), 0.f);
    e->perfBurst(true); e->execOnce(e->vae); e->execOnce(e->vae);
    e->vaeLoaded = true;
    return "";
  } catch (const std::exception& ex) { return ex.what(); }
}

std::string decodeLast(Engine* e, int* argb, double* ms) {
  try {
    const Shape& sh = e->sh;
    if (!e->vaeLoaded || e->lastLat.size() != (size_t)sh.latN()) fail("VAE not loaded / no latent");
    TensorIO* lat = nullptr; for (auto& t : e->vae.in) if (t.name == "lat") lat = &t;
    memcpy(lat->host.data(), e->lastLat.data(), sh.latN() * sizeof(float));
    double t = e->execOnce(e->vae);
    const float* o = e->vae.out[0].host.data(); const size_t pl = (size_t)sh.imgN();   // planar RGB -> packed ARGB
    auto q = [](float v) { int x = (int)((v + 1.f) * 127.5f + 0.5f); return x < 0 ? 0 : (x > 255 ? 255 : x); };
    for (size_t i = 0; i < pl; i++) argb[i] = (int)(0xFF000000u | (q(o[i]) << 16) | (q(o[pl + i]) << 8) | q(o[2 * pl + i]));
    if (ms) *ms = t;
    return "";
  } catch (const std::exception& ex) { return ex.what(); }
}

std::string loadSr(Engine* e, const std::string& ctx) {
  try {
    e->srLoaded = false;
    e->loadModel(e->sr, ctx);
    size_t inN = (size_t)(3 * e->sh.imgN()), outN = (size_t)(3 * 4 * e->sh.imgN());
    TensorIO* rgbIn = nullptr; TensorIO* latIn = nullptr;
    for (auto& t : e->sr.in) {
      if (t.name == "rgb") rgbIn = &t;
      else if (t.name == "lat") latIn = &t;
    }
    if (!rgbIn && !e->sr.in.empty()) rgbIn = &e->sr.in[0];
    if (!rgbIn || rgbIn->n != inN || e->sr.out.size() != 1 || e->sr.out[0].n != outN)
      fail("unexpected SR graph I/O sizes (in=%zu/%zu, out=%zu/%zu)",
           rgbIn ? rgbIn->n : 0, inN, e->sr.out.empty() ? 0 : e->sr.out[0].n, outN);
    if (latIn && latIn->n != (size_t)e->sh.latN())
      fail("unexpected SR lat input size (%zu/%d)", latIn->n, e->sh.latN());
    for (auto& t : e->sr.in) std::fill(t.host.begin(), t.host.end(), 0.f);
    e->perfBurst(true); e->execOnce(e->sr);
    e->srLoaded = true;
    return "";
  } catch (const std::exception& ex) { return ex.what(); }
}

std::string runSr(Engine* e, const int* inArgb, const float* latNHWC, int* outArgb, double* ms) {
  try {
    if (!e->srLoaded) fail("SR not loaded");
    const Shape& sh = e->sh;
    const size_t pl = (size_t)sh.imgN();
    const size_t pl2 = pl * 4;
    TensorIO* rgbIn = nullptr; TensorIO* latIn = nullptr;
    for (auto& t : e->sr.in) {
      if (t.name == "rgb") rgbIn = &t;
      else if (t.name == "lat") latIn = &t;
    }
    if (!rgbIn) rgbIn = &e->sr.in[0];
    float* inp = rgbIn->host.data();
    constexpr float kInv = 1.f / 127.5f;
    for (size_t i = 0; i < pl; i++) {
      uint32_t p = (uint32_t)inArgb[i];
      inp[i] = ((p >> 16) & 0xFF) * kInv - 1.f;
      inp[pl + i] = ((p >> 8) & 0xFF) * kInv - 1.f;
      inp[2 * pl + i] = (p & 0xFF) * kInv - 1.f;
    }
    if (latIn) {
      float* lp = latIn->host.data();
      if (latNHWC) {
        // Transpose NHWC [latH, latW, 32] -> NCHW [32, latH, latW]
        for (int c = 0; c < kLatC; c++)
          for (int h = 0; h < sh.latH; h++)
            for (int w = 0; w < sh.latW; w++)
              lp[(c * sh.latH + h) * sh.latW + w] = latNHWC[(h * sh.latW + w) * kLatC + c];
      } else {
        std::fill(latIn->host.begin(), latIn->host.end(), 0.f);
      }
    }
    e->perfBurst(true);
    double t = e->execOnce(e->sr);
    const float* o = e->sr.out[0].host.data();
    // Surgical 3x3 Firefly (Max-2) Despeckle: removes isolated 1px GAN sparkle dots in dark hair
    // without touching continuous 1px hair strands, eyelashes, skin pores, or iris catchlights.
    const int H2 = sh.imgH * 2, W2 = sh.imgW * 2;
    static thread_local std::vector<float> yBuf;
    yBuf.resize(pl2);
    for (size_t i = 0; i < pl2; i++) {
      float r = std::max(0.f, std::min(1.f, (o[i] + 1.f) * 0.5f));
      float g = std::max(0.f, std::min(1.f, (o[pl2 + i] + 1.f) * 0.5f));
      float b = std::max(0.f, std::min(1.f, (o[2 * pl2 + i] + 1.f) * 0.5f));
      yBuf[i] = 0.299f * r + 0.587f * g + 0.114f * b;
    }
    auto q01 = [](float v) { int x = (int)(v * 255.f + 0.5f); return x < 0 ? 0 : (x > 255 ? 255 : x); };
    for (int y = 0; y < H2; y++) {
      int ym = y > 0 ? y - 1 : 0, yp = y + 1 < H2 ? y + 1 : H2 - 1;
      for (int x = 0; x < W2; x++) {
        int xm = x > 0 ? x - 1 : 0, xp = x + 1 < W2 ? x + 1 : W2 - 1;
        size_t i = (size_t)y * W2 + x;
        float yc = yBuf[i];
        float nb[8] = {
          yBuf[(size_t)ym * W2 + xm], yBuf[(size_t)ym * W2 + x], yBuf[(size_t)ym * W2 + xp],
          yBuf[(size_t)y  * W2 + xm],                            yBuf[(size_t)y  * W2 + xp],
          yBuf[(size_t)yp * W2 + xm], yBuf[(size_t)yp * W2 + x], yBuf[(size_t)yp * W2 + xp]
        };
        // Find top-2 brightest neighbors (m1 >= m2) and approximate median via mean of remaining
        float m1 = -1.f, m2 = -1.f, sum = 0.f;
        for (int k = 0; k < 8; k++) {
          float v = nb[k]; sum += v;
          if (v > m1) { m2 = m1; m1 = v; }
          else if (v > m2) { m2 = v; }
        }
        float avg = sum * 0.125f;
        float thresh = avg < 0.45f ? 0.025f : 0.080f;
        float scale = 1.f;
        if (yc > m2 + thresh && yc > 1e-4f) scale = (m2 + thresh * 0.25f) / yc;
        float r = std::max(0.f, std::min(1.f, (o[i] + 1.f) * 0.5f)) * scale;
        float g = std::max(0.f, std::min(1.f, (o[pl2 + i] + 1.f) * 0.5f)) * scale;
        float b = std::max(0.f, std::min(1.f, (o[2 * pl2 + i] + 1.f) * 0.5f)) * scale;
        outArgb[i] = (int)(0xFF000000u | (q01(r) << 16) | (q01(g) << 8) | q01(b));
      }
    }
    if (ms) *ms = t;
    return "";
  } catch (const std::exception& ex) { return ex.what(); }
}

const Shape& shape(const Engine* e) { return e->sh; }
void setPerf(Engine* e, bool burst) { if (e) e->perfBurst(burst); }
void destroy(Engine* e) { delete e; }

}  // namespace animit
