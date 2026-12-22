// animit_core: QNN/HTP sampler for Oleander DiT students (anime / portrait / future feeds), shared by the Android JNI
// lib and the aarch64-linux test CLI.  Pure C++17, no Android APIs.  Errors are returned as strings (empty == success).
#pragma once
#include <cstdint>
#include <string>

namespace animit {

constexpr int kLatC = 32;

struct Shape {
  int latH = 36, latW = 24;        // NCHW latent [1, 32, latH, latW]
  int imgH = 288, imgW = 192;      // decoded image (8x upsampling of the latent)
  int gFields = 3, gPad = 145;     // global_onehot [gFields, gPad]
  int lFields = 15, lPad = 85;     // local_onehot  [lFields, lPad]
  int latN() const { return kLatC * latH * latW; }
  int gDim() const { return gFields * gPad; }
  int lDim() const { return lFields * lPad; }
  int imgN() const { return imgH * imgW; }
};

struct Stats { double npuMs = 0, hostMs = 0, totalMs = 0; int steps = 0; };

class Engine;

// dlopen libQnnHtp.so / libQnnSystem.so from libDir, create backend + device, set ADSP_LIBRARY_PATH.
Engine* create(const std::string& libDir, std::string& err);
// load a context binary + host cond weights + vbias; steps = 6 (cfg6) or 12 (cfg12)
std::string load(Engine*, const std::string& ctx, const std::string& cond, const std::string& vbias, int steps,
                 const Shape& shape = Shape{});
// gids[gFields] / lids[lFields]: 1-based vocabulary ids, 0 = "not set".  out = NHWC latent [latH, latW, 32]
std::string generate(Engine*, uint64_t seed, const int* gids, const int* lids, float* outNHWC, Stats* st,
                     const float* poseMask = nullptr, int poseMaskN = 0, bool posePresent = false);
// TAEF2 decoder as a second QNN graph (lat[1,32,latH,latW] -> rgb[1,3,imgH,imgW]); decodeLast() decodes the latent of
// the last generate() call into packed ARGB (imgH*imgW ints), ms = NPU time.
std::string loadVae(Engine*, const std::string& ctx);
std::string decodeLast(Engine*, int* argb, double* ms);
// 2x Super-Resolution graph (rgb[1,3,imgH,imgW] -> hr[1,3,2*imgH,2*imgW]); ARGB in/out, ms = NPU time.
std::string loadSr(Engine*, const std::string& ctx);
std::string runSr(Engine*, const int* inArgb, const float* latNHWC, int* outArgb, double* ms);
const Shape& shape(const Engine*);
void setPerf(Engine*, bool burst);
void destroy(Engine*);

}  // namespace animit
