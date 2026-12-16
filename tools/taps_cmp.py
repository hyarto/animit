import sys, json, numpy as np
from pathlib import Path
out = Path(sys.argv[1]); d = Path(sys.argv[2]); names = json.load(open(out/"taps.json"))
print(f"{'tap':10s} {'relL2':>10s} {'maxabs':>10s} {'ref_absmax':>10s} {'ref_std':>9s}")
for n in names:
    r = np.load(out/"ref"/f"tap_{n}.npy")
    p = d/f"{n}.raw"
    if not p.exists(): print(n, "missing"); continue
    a = np.fromfile(p, np.float32)
    if a.size != r.size: print(n, "size mismatch", a.size, r.size); continue
    a = a.reshape(r.shape)
    print(f"{n:10s} {np.linalg.norm(a-r)/np.linalg.norm(r):10.3e} {np.abs(a-r).max():10.3e} {np.abs(r).max():10.2f} {r.std():9.3f}")
