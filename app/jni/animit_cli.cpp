// animit_cli: runs the exact same core as the Android app on the aarch64-linux 8Gen3 board (no Android needed).
//   animit_cli --lib-dir D --ctx C --cond C --vbias V --steps N --gids a,b,c --lids l0,..,l14 --seeds 1,2,3 --out PREFIX
// writes PREFIX<seed>.nhwc (float32 [36,24,32]); prints per-image timing.
#include <cstdio>
#include <unistd.h>
#include <cstdlib>
#include <cstring>
#include <sstream>
#include <vector>
#include <string>
#include "animit_core.h"

static std::vector<long long> csv(const std::string& s) {
  std::vector<long long> v; std::stringstream ss(s); std::string t; while (std::getline(ss, t, ',')) v.push_back(atoll(t.c_str())); return v;
}

int main(int argc, char** argv) {
  std::string lib, vae, ctx, cond, vbias, out = "out_", gids = "1,1,1", lids, seeds = "1"; int steps = 6;
  for (int i = 1; i + 1 < argc; i += 2) {
    std::string a = argv[i], v = argv[i + 1];
    if (a == "--lib-dir") lib = v; else if (a == "--ctx") ctx = v; else if (a == "--cond") cond = v; else if (a == "--vbias") vbias = v;
    else if (a == "--steps") steps = atoi(v.c_str()); else if (a == "--gids") gids = v; else if (a == "--lids") lids = v;
    else if (a == "--vae") vae = v; else if (a == "--seeds") seeds = v; else if (a == "--out") out = v; else { fprintf(stderr, "unknown arg %s\n", a.c_str()); return 1; }
  }
  std::string err; auto* e = animit::create(lib, err);
  if (!e) { fprintf(stderr, "create failed: %s\n", err.c_str()); return 2; }
  err = animit::load(e, ctx, cond, vbias, steps);
  if (!err.empty()) { fprintf(stderr, "load failed: %s\n", err.c_str()); return 3; }
  if (!vae.empty()) { err = animit::loadVae(e, vae); if (!err.empty()) { fprintf(stderr, "vae load failed: %s\n", err.c_str()); return 5; } }
  auto g = csv(gids), l = csv(lids.empty() ? "0,0,0,0,0,0,0,0,0,0,0,0,0,0,0" : lids);
  int gi[3] = {0, 0, 0}, li[15] = {0};
  for (size_t i = 0; i < g.size() && i < 3; i++) gi[i] = (int)g[i];
  for (size_t i = 0; i < l.size() && i < 15; i++) li[i] = (int)l[i];
  const auto& sh = animit::shape(e);
  std::vector<float> lat(sh.latN());
  for (long long s : csv(seeds)) {
    animit::Stats st; err = animit::generate(e, (uint64_t)s, gi, li, lat.data(), &st);
    if (!err.empty()) { fprintf(stderr, "generate failed: %s\n", err.c_str()); return 4; }
    std::string p = out + std::to_string(s) + ".nhwc"; FILE* f = fopen(p.c_str(), "wb"); fwrite(lat.data(), 4, lat.size(), f); fclose(f);
    if (!vae.empty()) {
      std::vector<int> px(sh.imgN()); double vms = 0; err = animit::decodeLast(e, px.data(), &vms);
      if (!err.empty()) { fprintf(stderr, "decode failed: %s\n", err.c_str()); return 6; }
      std::string pp = out + std::to_string(s) + ".argb"; FILE* ff = fopen(pp.c_str(), "wb"); fwrite(px.data(), 4, px.size(), ff); fclose(ff);
      printf("  vae npu %.2f ms -> %s\n", vms, pp.c_str());
    }
    printf("seed %lld: %d steps total %.1f ms (npu %.1f, host %.1f) -> %s\n", s, st.steps, st.totalMs, st.npuMs, st.hostMs, p.c_str());
  }
  animit::destroy(e);
  fflush(stdout); _exit(0);   // skip static destructors of the (old) QNN runtime
}
