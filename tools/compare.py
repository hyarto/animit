"""compare.py <out/cfgN> <npu dir> : per-step velocity error (teacher forced: NPU saw the NPU-trajectory x_i, so also check vs ref x_i) + final latent"""
import sys, json, numpy as np
from pathlib import Path
out = Path(sys.argv[1]); npu = Path(sys.argv[2]); ref = out/"ref"
io = json.load(open(out/"io.json")); steps = io["steps"]; shape = (1, 32, 36, 24)
def rl2(a, b): return float(np.linalg.norm(a-b)/np.linalg.norm(b))
res = {"steps": steps, "per_step": []}
for i in range(steps):
    v = np.fromfile(npu/f"v{i}.raw", np.float32).reshape(shape); vr = np.load(ref/f"v{i}.npy")
    x = np.fromfile(npu/f"x{i}.raw", np.float32).reshape(shape); xr = np.load(ref/f"x{i}.npy")
    res["per_step"].append(dict(step=i, v_relL2=rl2(v, vr), v_maxabs=float(np.abs(v-vr).max()), x_relL2=rl2(x, xr), v_corr=float(np.corrcoef(v.ravel(), vr.ravel())[0,1])))
f = np.fromfile(npu/"final.raw", np.float32).reshape(shape); fr = np.load(ref/"final.npy")
res["final"] = dict(relL2=rl2(f, fr), maxabs=float(np.abs(f-fr).max()), mse=float(((f-fr)**2).mean()), corr=float(np.corrcoef(f.ravel(), fr.ravel())[0,1]), nan=bool(np.isnan(f).any()), std=float(f.std()), ref_std=float(fr.std()))
for r in res["per_step"]: print("step %(step)d  v relL2 %(v_relL2).4e  maxabs %(v_maxabs).3e  corr %(v_corr).6f  x(traj) relL2 %(x_relL2).3e" % r)
print("final latent:", res["final"])
json.dump(res, open(out/"npu_vs_fp32.json", "w"), indent=1)
