"""mkraw.py <out/cfgN> : write raw fp32 inputs + input list for every reference step -> <out>/raw/{step}/*.raw, <out>/raw/list_all.txt"""
import sys, numpy as np
from pathlib import Path
out = Path(sys.argv[1]); ref = out/"ref"; raw = out/"raw"; raw.mkdir(exist_ok=True)
import json; steps = json.load(open(out/"io.json"))["steps"]
lines = []
for i in range(steps):
    d = raw/f"s{i}"; d.mkdir(exist_ok=True)
    for n, src in (("x", f"x{i}"), ("time_feat", f"tf{i}"), ("step_feat", f"sf{i}"), ("global_onehot", "global_onehot"), ("local_onehot", "local_onehot"), ("cond", f"cond{i}")):
        np.load(ref/f"{src}.npy").astype(np.float32).tofile(d/f"{n}.raw")
    lines.append(" ".join(f"{n}:=s{i}/{n}.raw" for n in ("x", "time_feat", "step_feat", "global_onehot", "local_onehot")))
(raw/"list_all.txt").write_text("\n".join(lines) + "\n")
(raw/"list_s0.txt").write_text(lines[0] + "\n")
print("raw written", steps, "steps")
