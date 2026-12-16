"""publish_qnn.py  (run on dev, in ~/qnnproject/work/animit)   needs env GH_TOKEN
Uploads the V75 QNN context binaries + host-side data + report + tools to the prerelease hyarto/Legit-DiT-LiteRT v0.1.0-pre
and adds models.anime-vinca.qnn to manifest.json (the old manifest is saved as manifest.json.bak-<ts> next to the script).
Only ADDS assets (and replaces manifest.json); existing tflite assets are never touched.
  python publish_qnn.py --dry   : build everything, print the list, upload nothing"""
import hashlib, json, os, subprocess, sys, time, urllib.request
from pathlib import Path

REPO, TAG = "hyarto/Legit-DiT-LiteRT", "v0.1.0-pre"
TOK = os.environ["GH_TOKEN"]
H = {"Authorization": f"Bearer {TOK}", "Accept": "application/vnd.github+json"}
root = Path(__file__).parent
DRY = "--dry" in sys.argv


def api(url, method="GET", data=None, headers=None, raw=False):
    req = urllib.request.Request(url, method=method, data=data, headers={**H, **(headers or {})})
    with urllib.request.urlopen(req, timeout=600) as r:
        b = r.read()
    return b if raw else (json.loads(b) if b else None)


rel = api(f"https://api.github.com/repos/{REPO}/releases/tags/{TAG}")
rid = rel["id"]
assets = {a["name"]: a for a in rel["assets"]}


def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for c in iter(lambda: f.read(1 << 22), b""):
            h.update(c)
    return h.hexdigest()


# ---- files to publish: (asset name, local path)
files = []
for cfg, steps in (("cfg6", 6), ("cfg12", 12)):
    base = f"legit-dit-anime-vinca-{cfg}"
    files += [(f"{base}.v75.ctx.bin", root / f"out/{cfg}/qnn/ctx/dit_hc_of_v75.bin"),
              (f"{base}.v75.cond.bin", root / f"out/{cfg}/cond.bin"),
              (f"{base}.v75.vbias.bin", root / f"out/{cfg}/vbias.bin")]
tool_list = ["export_onnx.py", "pipeline.sh", "compile.sh", "env.sh", "compare.py", "mkraw.py", "taps_cmp.py", "decode_taef2.py",
             "phone_sample.sh", "runner/dit_run.cpp", "runner/build.sh", "cfg/htp_v75.json", "cfg/ext_v75.json"]
subprocess.check_call(["tar", "czf", "qnn-v75-tools.tar.gz", *tool_list], cwd=root)
files.append(("qnn-v75-tools.tar.gz", root / "qnn-v75-tools.tar.gz"))
for n in ("cmp_cfg6.png", "cmp_cfg12.png"):
    files.append((f"qnn_preview_{n[4:]}", root / "out" / n))

# ---- report + manifest
rep_models = {}
for cfg, steps, med in (("cfg6", 6, 88.0), ("cfg12", 12, 180.3)):
    r = json.load(open(root / f"out/{cfg}/npu_vs_fp32.json"))
    rep_models[cfg] = dict(steps=steps, per_step_v_relL2=[round(s["v_relL2"], 5) for s in r["per_step"]], final_latent=r["final"],
                           npu_ms_per_step=14.6 if cfg == "cfg6" else 15.0, sample_ms_median_burst=med)
report = dict(
    soc="SD8 Gen3 (Hexagon V75, soc_id 57)", qairt="2.53.40.261203", precision="FP16 graph, FP32 graph IO",
    device_note="pineapple board, aarch64 glibc (android14 kernel)",
    perf={"cfg6_6step_ms_median": {"off": 103.4, "burst": 91.7, "turbo": 90.0, "burst_first_run": 88.0},
          "cfg12_12step_ms_median": {"burst": 180.3}},
    accuracy_vs_fp32_torch=rep_models,
    taef2_psnr_db_vs_fp32={"cfg6": 54.07, "cfg12": 53.45, "cfg6_without_fixes": 27.29},
    findings=["cond MLP (silu(time+step+global_proj)) must run on host in fp32: fp16 on NPU gave ~4% error that polluted every block",
              "QNN/HTP drops the bias of LayerNorm*w+b at output_norm: w folded into the output conv, conv0(bias map) shipped as vbias.bin and added on host"])
(root / "qnn_report_anime-vinca.json").write_text(json.dumps(report, indent=1))
files.append(("qnn_report_anime-vinca.json", root / "qnn_report_anime-vinca.json"))

man_old = api(f"https://api.github.com/repos/{REPO}/releases/assets/{assets['manifest.json']['id']}",
              headers={"Accept": "application/octet-stream"}, raw=True)
(root / f"manifest.json.bak-{int(time.time())}").write_bytes(man_old)
man = json.loads(man_old)
q = {"format": "legit-qnn-v1",
     "target": "Qualcomm Hexagon V75 (SD8 Gen3), QAIRT 2.53, HTP FP16 context binary (not portable to other SoC/SDK versions)",
     "models": {}}
q["graph"] = {"inputs": {"x": [1, 32, 36, 24], "cond": [1, 640], "local_onehot": [1, 15, 85]},
              "output": {"velocity": [1, 32, 36, 24]}, "dtype": "float32 at the boundary (fp16 inside)",
              "layout": "NCHW latent (transpose to/from the NHWC tflite latent)",
              "host": "cond=silu(time(tf(t))+step(tf(dt))+global_proj(global_onehot.flatten())) in fp32 from *.cond.bin "
                      "(layout: time.0 W,b | time.2 W,b | step.0 W,b | step.2 W,b | global_proj W); "
                      "velocity += vbias (fp32 [1,32,36,24]); x -= dt*velocity; schedule: shift 3, sched[i]=3u/(1+2u), u=1-i/steps; "
                      "time_feat = cos/sin(v*1000*10000^(-k/128))"}
for cfg, steps in (("cfg6", 6), ("cfg12", 12)):
    b = f"legit-dit-anime-vinca-{cfg}"
    q["models"][cfg] = {"steps": steps, "context": f"{b}.v75.ctx.bin", "cond": f"{b}.v75.cond.bin", "vbias": f"{b}.v75.vbias.bin",
                        "sha256": {n: sha(p) for n, p in files if n.startswith(b)},
                        "npu_ms_per_step": 14.6 if cfg == "cfg6" else 15.0,
                        "sample_ms_median_burst": 88.0 if cfg == "cfg6" else 180.3,
                        "final_latent_relL2_vs_fp32": round(rep_models[cfg]["final_latent"]["relL2"], 5)}
q["report"] = "qnn_report_anime-vinca.json"
q["tools"] = "qnn-v75-tools.tar.gz"
man["models"]["anime-vinca"]["qnn"] = q
(root / "manifest.new.json").write_text(json.dumps(man, indent=1))
files.append(("manifest.json", root / "manifest.new.json"))

for n, p in files:
    print(f"{n:55s} {p.stat().st_size / 1e6:8.1f} MB")
if DRY:
    sys.exit(0)

for n, p in files:
    if n in assets:
        print("delete old", n)
        api(f"https://api.github.com/repos/{REPO}/releases/assets/{assets[n]['id']}", method="DELETE")
    ct = "application/json" if n.endswith(".json") else "image/png" if n.endswith(".png") else "application/octet-stream"
    url = f"https://uploads.github.com/repos/{REPO}/releases/{rid}/assets?name={n}"
    t0 = time.time()
    subprocess.check_call(["curl", "-sS", "--fail", "-X", "POST", "-H", f"Authorization: Bearer {TOK}", "-H", f"Content-Type: {ct}",
                           "--data-binary", f"@{p}", "-o", "/dev/null", url])
    print(f"uploaded {n} in {time.time() - t0:.0f}s", flush=True)
print("PUBLISH_DONE")
