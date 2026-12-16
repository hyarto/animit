// dit_run: QNN HTP runner for the anime-vinca DiT context binary (aarch64 linux, QNN 2.53).
//   dit_run info   --ctx X.bin
//   dit_run exec   --ctx X.bin --in DIR --out DIR        raw fp32 inputs DIR/<tensor>.raw -> OUT/<tensor>.raw
//   dit_run bench  --ctx X.bin --in DIR --n 50           pure graphExecute timing
//   dit_run sample --ctx X.bin --steps 6 --noise f --global f --local f --out DIR [--dump] [--n 1]
// common: --lib libQnnHtp.so --sys libQnnSystem.so --perf burst|turbo|off --log error|warn|info|verbose
#include <dlfcn.h>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <algorithm>
#include <chrono>
#include <map>
#include <string>
#include <vector>
#include "QnnInterface.h"
#include "System/QnnSystemInterface.h"
#include "HTP/QnnHtpDevice.h"
#include "HTP/QnnHtpPerfInfrastructure.h"

using Clock = std::chrono::steady_clock;
static double msSince(Clock::time_point t) { return std::chrono::duration<double, std::milli>(Clock::now() - t).count(); }
#define DIE(...) do { fprintf(stderr, "[dit_run] FATAL: " __VA_ARGS__); fprintf(stderr, "\n"); exit(2); } while (0)
#define LOG(...) do { fprintf(stderr, "[dit_run] " __VA_ARGS__); fprintf(stderr, "\n"); fflush(stderr); } while (0)

static QNN_INTERFACE_VER_TYPE Q;
static QNN_SYSTEM_INTERFACE_VER_TYPE QS;
static Qnn_BackendHandle_t g_backend = nullptr;
static Qnn_DeviceHandle_t g_device = nullptr;
static Qnn_LogHandle_t g_log = nullptr;
static uint32_t g_powerId = 0;
static QnnHtpDevice_PerfInfrastructure_t g_perf{};
static bool g_havePerf = false;

static void qcheck(Qnn_ErrorHandle_t e, const char* what) { if (e != QNN_SUCCESS) DIE("%s failed: 0x%lx", what, (unsigned long)e); }

static void logCb(const char* fmt, QnnLog_Level_t lvl, uint64_t ts, va_list args) {
  (void)ts; static const char* n[] = {"?", "ERR", "WARN", "INFO", "VERB", "DBG"};
  fprintf(stderr, "[qnn:%s] ", n[lvl < 6 ? lvl : 0]); vfprintf(stderr, fmt, args); size_t l = strlen(fmt); if (!l || fmt[l - 1] != '\n') fprintf(stderr, "\n");
}

static void setPerf(const std::string& mode) {
  if (!g_havePerf || mode == "off") return;
  QnnHtpPerfInfrastructure_PowerConfig_t dcvs = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_INIT;
  dcvs.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_DCVS_V3;
  auto& d = dcvs.dcvsV3Config;
  d.contextId = g_powerId; d.setDcvsEnable = 1; d.dcvsEnable = 0;
  d.powerMode = QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_PERFORMANCE_MODE;
  d.setSleepLatency = 1; d.sleepLatency = 40; d.setSleepDisable = 1; d.sleepDisable = 1;
  d.setBusParams = 1; d.setCoreParams = 1;
  auto corner = (mode == "burst") ? DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER : DCVS_VOLTAGE_VCORNER_TURBO;
  d.busVoltageCornerMin = d.busVoltageCornerTarget = d.busVoltageCornerMax = corner;
  d.coreVoltageCornerMin = d.coreVoltageCornerTarget = d.coreVoltageCornerMax = corner;
  QnnHtpPerfInfrastructure_PowerConfig_t poll = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_INIT;
  poll.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_POLLING_TIME; poll.rpcPollingTimeConfig = 9999;
  QnnHtpPerfInfrastructure_PowerConfig_t lat = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_INIT;
  lat.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_CONTROL_LATENCY; lat.rpcControlLatencyConfig = 100;
  const QnnHtpPerfInfrastructure_PowerConfig_t* cfgs[] = {&dcvs, &poll, &lat, nullptr};
  auto e = g_perf.setPowerConfig(g_powerId, cfgs);
  LOG("perf mode '%s' -> 0x%lx", mode.c_str(), (unsigned long)e);
}

static uint32_t* tDims(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.dimensions : t.v1.dimensions; }
static uint32_t tRank(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.rank : t.v1.rank; }
static Qnn_DataType_t tType(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.dataType : t.v1.dataType; }
static const char* tName(Qnn_Tensor_t& t) { return t.version == QNN_TENSOR_VERSION_2 ? t.v2.name : t.v1.name; }
static void tSetBuf(Qnn_Tensor_t& t, void* p, uint32_t n) {
  if (t.version == QNN_TENSOR_VERSION_2) { t.v2.memType = QNN_TENSORMEMTYPE_RAW; t.v2.clientBuf.data = p; t.v2.clientBuf.dataSize = n; }
  else { t.v1.memType = QNN_TENSORMEMTYPE_RAW; t.v1.clientBuf.data = p; t.v1.clientBuf.dataSize = n; }
}
static size_t elemSize(Qnn_DataType_t t) {
  switch (t) { case QNN_DATATYPE_FLOAT_32: return 4; case QNN_DATATYPE_FLOAT_16: return 2; default: DIE("unsupported datatype %d", (int)t); }
  return 0;
}

struct TensorIO {
  std::string name; Qnn_Tensor_t t{}; std::vector<uint32_t> dims; size_t n = 0; Qnn_DataType_t dt;
  std::vector<uint8_t> buf;       // device-side representation (fp32 or fp16)
  std::vector<float> host;        // fp32 view for convenience
};
struct Model {
  std::vector<uint8_t> ctxBytes; Qnn_ContextHandle_t ctx = nullptr; Qnn_GraphHandle_t graph = nullptr;
  std::vector<TensorIO> in, out; Qnn_Tensor_t* ins = nullptr; Qnn_Tensor_t* outs = nullptr;
  std::string gname;
};

static void initTensor(TensorIO& io, Qnn_Tensor_t t) {
  io.t = t; io.name = tName(t); io.dt = tType(t); io.n = 1;
  for (uint32_t i = 0; i < tRank(t); i++) { io.dims.push_back(tDims(t)[i]); io.n *= tDims(t)[i]; }
  io.buf.assign(io.n * elemSize(io.dt), 0); io.host.assign(io.n, 0.f);
  tSetBuf(io.t, io.buf.data(), (uint32_t)io.buf.size());
}
static void toDevice(TensorIO& io) {
  if (io.dt == QNN_DATATYPE_FLOAT_32) memcpy(io.buf.data(), io.host.data(), io.n * 4);
  else { auto* p = (_Float16*)io.buf.data(); for (size_t i = 0; i < io.n; i++) p[i] = (_Float16)io.host[i]; }
}
static void fromDevice(TensorIO& io) {
  if (io.dt == QNN_DATATYPE_FLOAT_32) memcpy(io.host.data(), io.buf.data(), io.n * 4);
  else { auto* p = (_Float16*)io.buf.data(); for (size_t i = 0; i < io.n; i++) io.host[i] = (float)p[i]; }
}

static void loadModel(Model& m, const std::string& path) {
  FILE* f = fopen(path.c_str(), "rb"); if (!f) DIE("open %s", path.c_str());
  fseek(f, 0, SEEK_END); long sz = ftell(f); fseek(f, 0, SEEK_SET);
  m.ctxBytes.resize(sz); if (fread(m.ctxBytes.data(), 1, sz, f) != (size_t)sz) DIE("read ctx"); fclose(f);
  QnnSystemContext_Handle_t sh = nullptr; qcheck(QS.systemContextCreate(&sh), "systemContextCreate");
  const QnnSystemContext_BinaryInfo_t* bi = nullptr; Qnn_ContextBinarySize_t bis = 0;
  qcheck(QS.systemContextGetBinaryInfo(sh, m.ctxBytes.data(), sz, &bi, &bis), "getBinaryInfo");
  uint32_t nin = 0, nout = 0; const char* gname = nullptr;
  auto pick = [&](auto& v) {
    auto& g = v.graphs[0];
    if (g.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_1) { gname = g.graphInfoV1.graphName; m.ins = g.graphInfoV1.graphInputs; nin = g.graphInfoV1.numGraphInputs; m.outs = g.graphInfoV1.graphOutputs; nout = g.graphInfoV1.numGraphOutputs; }
    else if (g.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2) { gname = g.graphInfoV2.graphName; m.ins = g.graphInfoV2.graphInputs; nin = g.graphInfoV2.numGraphInputs; m.outs = g.graphInfoV2.graphOutputs; nout = g.graphInfoV2.numGraphOutputs; }
    else { gname = g.graphInfoV3.graphName; m.ins = g.graphInfoV3.graphInputs; nin = g.graphInfoV3.numGraphInputs; m.outs = g.graphInfoV3.graphOutputs; nout = g.graphInfoV3.numGraphOutputs; }
  };
  if (bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_1) pick(bi->contextBinaryInfoV1);
  else if (bi->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2) pick(bi->contextBinaryInfoV2);
  else pick(bi->contextBinaryInfoV3);
  m.gname = gname;
  for (uint32_t i = 0; i < nin; i++) { m.in.emplace_back(); initTensor(m.in.back(), m.ins[i]); }
  for (uint32_t i = 0; i < nout; i++) { m.out.emplace_back(); initTensor(m.out.back(), m.outs[i]); }
  for (auto* v : {&m.in, &m.out}) for (auto& io : *v) {
    std::string d; for (auto x : io.dims) d += std::to_string(x) + ",";
    LOG("%s %-16s dtype=%d dims=[%s]", v == &m.in ? "IN " : "OUT", io.name.c_str(), (int)io.dt, d.c_str());
  }
  auto t0 = Clock::now();
  qcheck(Q.contextCreateFromBinary(g_backend, g_device, nullptr, m.ctxBytes.data(), sz, &m.ctx, nullptr), "contextCreateFromBinary");
  qcheck(Q.graphRetrieve(m.ctx, gname, &m.graph), "graphRetrieve");
  LOG("context %s loaded in %.0f ms (%.1f MiB)", gname, msSince(t0), sz / 1048576.0);
}

static double execOnce(Model& m) {
  std::vector<Qnn_Tensor_t> in, out;
  for (auto& io : m.in) { toDevice(io); in.push_back(io.t); }
  for (auto& io : m.out) out.push_back(io.t);
  auto t0 = Clock::now();
  Qnn_ErrorHandle_t e = Q.graphExecute(m.graph, in.data(), (uint32_t)in.size(), out.data(), (uint32_t)out.size(), nullptr, nullptr);
  double ms = msSince(t0);
  if (e != QNN_SUCCESS) DIE("graphExecute error 0x%lx (%ld)", (unsigned long)e, (long)e);
  for (auto& io : m.out) fromDevice(io);
  return ms;
}

static TensorIO& byName(std::vector<TensorIO>& v, const std::string& n) {
  for (auto& io : v) if (io.name == n) return io;
  DIE("no tensor named %s", n.c_str()); static TensorIO dummy; return dummy;
}
static void readRaw(const std::string& p, std::vector<float>& dst, size_t n) {
  FILE* f = fopen(p.c_str(), "rb"); if (!f) DIE("open %s", p.c_str());
  dst.resize(n); if (fread(dst.data(), 4, n, f) != n) DIE("short read %s", p.c_str()); fclose(f);
}
static void writeRaw(const std::string& p, const float* d, size_t n) {
  FILE* f = fopen(p.c_str(), "wb"); if (!f) DIE("create %s", p.c_str()); fwrite(d, 4, n, f); fclose(f);
}

// sinusoidal features, identical to legit_litert.ops.time_features (float32)
static void timeFeatures(float v, float* out, int dim = 256) {
  int half = dim / 2;
  for (int i = 0; i < half; i++) {
    float freq = powf(10000.0f, -(float)i / (float)half);
    float ang = (v * 1000.0f) * freq;
    out[i] = cosf(ang); out[half + i] = sinf(ang);
  }
}

// ---- host-side fp32 conditioning MLP (cond.bin layout = export_onnx.write_cond_bin):
//   time.0 W[640,256] b[640] | time.2 W[640,640] b | step.0 W[640,256] b | step.2 W[640,640] b | global_proj W[640,435] (no bias)
//   cond = silu(time(tf(t)) + step(tf(dt)) + global_proj(global_onehot.flatten()))
static const int CD = 640, TD = 256, GD = 435;
static inline float siluf(float x) { return x / (1.0f + expf(-x)); }
static void linearF(const float* W, const float* b, const float* x, int in, int out, float* y) {
  for (int o = 0; o < out; o++) { const float* w = W + (size_t)o * in; float s = b ? b[o] : 0.f; for (int i = 0; i < in; i++) s += w[i] * x[i]; y[o] = s; }
}
static void mlp2(const float* p, const float* feat, float* out /*CD*/) {   // p -> W0,b0,W1,b1
  std::vector<float> h(CD);
  const float* W0 = p; const float* b0 = W0 + (size_t)CD * TD; const float* W1 = b0 + CD; const float* b1 = W1 + (size_t)CD * CD;
  linearF(W0, b0, feat, TD, CD, h.data()); for (auto& v : h) v = siluf(v);
  linearF(W1, b1, h.data(), CD, CD, out);
}
static void computeCond(const std::vector<float>& P, float t, float dt, const float* gOne, float* cond) {
  std::vector<float> tf(TD), sf(TD), a(CD), b(CD), g(CD);
  timeFeatures(t, tf.data()); timeFeatures(dt, sf.data());
  const float* p = P.data(); size_t mlp = (size_t)CD * TD + CD + (size_t)CD * CD + CD;
  mlp2(p, tf.data(), a.data()); mlp2(p + mlp, sf.data(), b.data());
  linearF(p + 2 * mlp, nullptr, gOne, GD, CD, g.data());
  for (int i = 0; i < CD; i++) cond[i] = siluf(a[i] + b[i] + g[i]);
}

int main(int argc, char** argv) {
  if (argc < 2) DIE("usage: dit_run info|exec|bench|sample --ctx X.bin ...");
  std::string mode = argv[1], lib = "libQnnHtp.so", sys = "libQnnSystem.so", ctx, inDir, outDir, perf = "burst", logLevel = "error";
  std::string noiseF, globalF, localF, condBinF, vbiasF; int n = 20, steps = 6; bool dump = false; float shift = 3.0f;
  for (int i = 2; i < argc; i++) {
    std::string a = argv[i]; auto nx = [&]() -> std::string { if (i + 1 >= argc) DIE("missing value for %s", a.c_str()); return argv[++i]; };
    if (a == "--ctx") ctx = nx(); else if (a == "--lib") lib = nx(); else if (a == "--sys") sys = nx(); else if (a == "--in") inDir = nx();
    else if (a == "--out") outDir = nx(); else if (a == "--perf") perf = nx(); else if (a == "--log") logLevel = nx(); else if (a == "--n") n = atoi(nx().c_str());
    else if (a == "--steps") steps = atoi(nx().c_str()); else if (a == "--noise") noiseF = nx(); else if (a == "--global") globalF = nx();
    else if (a == "--cond-bin") condBinF = nx(); else if (a == "--vbias") vbiasF = nx();
    else if (a == "--local") localF = nx(); else if (a == "--dump") dump = true; else if (a == "--shift") shift = (float)atof(nx().c_str());
    else DIE("unknown arg %s", a.c_str());
  }
  void* hb = dlopen(lib.c_str(), RTLD_NOW | RTLD_LOCAL); if (!hb) DIE("dlopen %s: %s", lib.c_str(), dlerror());
  void* hs = dlopen(sys.c_str(), RTLD_NOW | RTLD_LOCAL); if (!hs) DIE("dlopen %s: %s", sys.c_str(), dlerror());
  auto gp = (Qnn_ErrorHandle_t(*)(const QnnInterface_t***, uint32_t*))dlsym(hb, "QnnInterface_getProviders");
  auto gps = (Qnn_ErrorHandle_t(*)(const QnnSystemInterface_t***, uint32_t*))dlsym(hs, "QnnSystemInterface_getProviders");
  if (!gp || !gps) DIE("getProviders symbols");
  const QnnInterface_t** prov = nullptr; uint32_t np = 0; qcheck(gp(&prov, &np), "getProviders");
  bool ok = false; for (uint32_t i = 0; i < np; i++) if (prov[i]->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR && prov[i]->apiVersion.coreApiVersion.minor >= QNN_API_VERSION_MINOR) { Q = prov[i]->QNN_INTERFACE_VER_NAME; ok = true; break; }
  if (!ok) DIE("no compatible QNN interface");
  const QnnSystemInterface_t** sp = nullptr; uint32_t nsp = 0; qcheck(gps(&sp, &nsp), "sys getProviders");
  ok = false; for (uint32_t i = 0; i < nsp; i++) if (sp[i]->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR) { QS = sp[i]->QNN_SYSTEM_INTERFACE_VER_NAME; ok = true; break; }
  if (!ok) DIE("no compatible QNN system interface");
  QnnLog_Level_t lv = logLevel == "verbose" ? QNN_LOG_LEVEL_VERBOSE : logLevel == "info" ? QNN_LOG_LEVEL_INFO : logLevel == "warn" ? QNN_LOG_LEVEL_WARN : QNN_LOG_LEVEL_ERROR;
  if (Q.logCreate) Q.logCreate(logCb, lv, &g_log);
  qcheck(Q.backendCreate(g_log, nullptr, &g_backend), "backendCreate");
  qcheck(Q.deviceCreate(g_log, nullptr, &g_device), "deviceCreate");
  if (Q.deviceGetInfrastructure) {
    QnnDevice_Infrastructure_t infra = nullptr;
    if (Q.deviceGetInfrastructure(&infra) == QNN_SUCCESS && infra) {
      auto* h = (QnnHtpDevice_Infrastructure_t*)infra;
      if (h->infraType == QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF) { g_perf = h->perfInfra; if (g_perf.createPowerConfigId && g_perf.createPowerConfigId(0, 0, &g_powerId) == QNN_SUCCESS) g_havePerf = true; }
    }
  }
  LOG("backend ready, perf infra=%d", (int)g_havePerf);
  setPerf(perf);
  Model m; loadModel(m, ctx);
  if (mode == "info") return 0;

  if (mode == "exec" || mode == "bench") {
    for (auto& io : m.in) readRaw(inDir + "/" + io.name + ".raw", io.host, io.n);
    if (mode == "exec") {
      double ms = execOnce(m); LOG("exec ok %.2f ms", ms);
      for (auto& io : m.out) { writeRaw(outDir + "/" + io.name + ".raw", io.host.data(), io.n); double s = 0; for (float v : io.host) s += v; LOG("out %s mean %.6f", io.name.c_str(), s / io.n); }
      return 0;
    }
    execOnce(m); execOnce(m);   // warm
    std::vector<double> v; for (int i = 0; i < n; i++) v.push_back(execOnce(m));
    std::sort(v.begin(), v.end()); double s = 0; for (double x : v) s += x;
    LOG("BENCH n=%d mean=%.2f median=%.2f min=%.2f max=%.2f ms", n, s / n, v[n / 2], v[0], v[n - 1]);
    return 0;
  }

  if (mode == "sample") {
    bool hostCond = false; for (auto& io : m.in) if (io.name == "cond") hostCond = true;
    TensorIO &X = byName(m.in, "x"), &V = m.out[0];
    TensorIO* TFp = nullptr; TensorIO* SFp = nullptr; TensorIO* CONDp = nullptr;
    std::vector<float> condW, gOne, vbias;
    if (hostCond) {
      CONDp = &byName(m.in, "cond");
      if (condBinF.empty() || globalF.empty()) DIE("host-cond graph needs --cond-bin and --global");
      readRaw(condBinF, condW, (size_t)(2 * ((size_t)CD * TD + CD + (size_t)CD * CD + CD) + (size_t)CD * GD));
      readRaw(globalF, gOne, GD);
    } else {
      TFp = &byName(m.in, "time_feat"); SFp = &byName(m.in, "step_feat");
      readRaw(globalF, byName(m.in, "global_onehot").host, byName(m.in, "global_onehot").n);
    }
    if (!vbiasF.empty()) readRaw(vbiasF, vbias, V.n);
    readRaw(localF, byName(m.in, "local_onehot").host, byName(m.in, "local_onehot").n);
    std::vector<float> x0; readRaw(noiseF, x0, X.n);
    std::vector<float> sched(steps + 1);
    for (int i = 0; i <= steps; i++) { float u = 1.0f - (float)i / (float)steps; sched[i] = shift * u / (1.0f + (shift - 1.0f) * u); }
    execOnce(m);   // warm-up (first execute maps the weights)
    execOnce(m);
    std::vector<double> runMs;
    for (int rep = 0; rep < n; rep++) {
      X.host = x0; auto t0 = Clock::now(); std::vector<double> stepMs;
      for (int i = 0; i < steps; i++) {
        float t = sched[i], dt = sched[i] - sched[i + 1];
        auto th = Clock::now();
        if (hostCond) computeCond(condW, t, dt, gOne.data(), CONDp->host.data());
        else { timeFeatures(t, TFp->host.data()); timeFeatures(dt, SFp->host.data()); }
        double hostMs = msSince(th);
        if (dump && rep == 0) writeRaw(outDir + "/x" + std::to_string(i) + ".raw", X.host.data(), X.n);
        stepMs.push_back(execOnce(m) + hostMs);
        if (!vbias.empty()) for (size_t k = 0; k < V.n; k++) V.host[k] += vbias[k];
        if (dump && rep == 0) writeRaw(outDir + "/v" + std::to_string(i) + ".raw", V.host.data(), V.n);
        for (size_t k = 0; k < X.n; k++) X.host[k] -= dt * V.host[k];
      }
      double tot = msSince(t0); runMs.push_back(tot);
      std::string s; for (double x : stepMs) { char b[32]; snprintf(b, sizeof b, "%.1f ", x); s += b; }
      LOG("sample rep %d: %d steps total %.1f ms (npu per step: %s)", rep, steps, tot, s.c_str());
      if (rep == 0) writeRaw(outDir + "/final.raw", X.host.data(), X.n);
    }
    std::sort(runMs.begin(), runMs.end());
    LOG("SAMPLE steps=%d n=%d median=%.1f min=%.1f max=%.1f ms", steps, n, runMs[n / 2], runMs[0], runMs[n - 1]);
    return 0;
  }
  DIE("unknown mode %s", mode.c_str());
}
