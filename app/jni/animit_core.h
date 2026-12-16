// animit_core: QNN/HTP sampler for the anime-vinca Oleander DiT (cfg6 / cfg12), shared by the Android JNI lib and the
// aarch64-linux test CLI.  Pure C++17, no Android APIs.  Errors are returned as strings (empty string == success).
#pragma once
#include <cstdint>
#include <string>

namespace animit {

constexpr int kLatC = 32, kLatH = 36, kLatW = 24;           // NCHW latent [1,32,36,24]
constexpr int kLatN = kLatC * kLatH * kLatW;
constexpr int kImgH = 288, kImgW = 192;                      // decoded image (8x upsampling of the latent)
constexpr int kGlobalFields = 3, kGlobalPad = 145;           // global_onehot [3,145] -> 435
constexpr int kLocalFields = 15, kLocalPad = 85;             // local_onehot  [15,85]

struct Stats { double npuMs = 0, hostMs = 0, totalMs = 0; int steps = 0; };

class Engine;

// dlopen libQnnHtp.so / libQnnSystem.so from libDir, create backend + device, set ADSP_LIBRARY_PATH.
Engine* create(const std::string& libDir, std::string& err);
// load a context binary + host cond weights + vbias; steps = 6 (cfg6) or 12 (cfg12)
std::string load(Engine*, const std::string& ctx, const std::string& cond, const std::string& vbias, int steps);
// gids[3] / lids[15]: 1-based vocabulary ids, 0 = "not set".  out = NHWC latent [36,24,32] (TAEF2 decoder input)
std::string generate(Engine*, uint64_t seed, const int* gids, const int* lids, float* outNHWC, Stats* st);
// TAEF2 decoder as a second QNN graph (vae_v75.bin: lat[1,32,36,24] -> rgb[1,3,288,192]); decodeLast() decodes the latent of the
// last generate() call into packed ARGB (kImgH*kImgW ints), ms = NPU time.
std::string loadVae(Engine*, const std::string& ctx);
std::string decodeLast(Engine*, int* argb, double* ms);
void setPerf(Engine*, bool burst);
void destroy(Engine*);

}  // namespace animit
