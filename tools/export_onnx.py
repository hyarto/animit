"""ema.pt (anime vinca cfgN) -> GPU-friendly PyTorch -> ONNX for QNN (no pose branch, batch 1).

usage: python export_onnx.py cfg6 [--host-cond] [--taps] [--sq-scale 1.0] [--tag name]

Graph variants
  default      inputs  x[1,32,36,24] time_feat[1,256] step_feat[1,256] global_onehot[1,3,145] local_onehot[1,15,85]
  --host-cond  inputs  x[1,32,36,24] cond[1,640] local_onehot[1,15,85]      (the tiny conditioning MLP runs on the host in fp32:
               it sums large terms that cancel, fp16 on the NPU gave ~4 % error there that polluted every block)
writes   out/<name>/dit<tag>.onnx, ref/*.npy (fp32 reference trajectory), io.json, cond.bin (host-cond weights)
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

sys.path.insert(0, str(Path(__file__).parent / "litert"))
from legit_litert.anime import pt_to_safetensors  # noqa: E402
from legit_litert.dit import LegitDiTStep, read_checkpoint  # noqa: E402
from legit_litert.ops import flow_schedule, time_features  # noqa: E402


def make_cond(m: LegitDiTStep, time_feat, step_feat, global_onehot):
    """conditioning vector (host side, fp32): silu(time(t) + step(dt) + global_proj(onehot))"""
    return F.silu(m.time(time_feat) + m.step(step_feat) + m.global_proj(global_onehot.reshape(1, -1)))


def body(m: LegitDiTStep, x, cond, local_onehot, taps=None):
    """LegitDiTStep.forward without the (always inactive) pose pyramid, starting from the conditioning vector."""
    bs = 1
    tap = (lambda n, t: taps.append((n, t))) if taps is not None else (lambda n, t: None)
    lo = local_onehot.transpose(0, 1)
    attrs = torch.matmul(lo, m.attr_table).transpose(0, 1)
    mattrs = torch.matmul(lo, m.attr_table_mid).transpose(0, 1)
    tap("t_attrs", attrs)
    mrope = (m.mcos_q, m.msin_q, m.mcos_k, m.msin_k)
    high = m.input(x)
    tap("t_in", high)
    for i, blk in enumerate(m.enc_high):
        high = blk(high, cond)
        tap(f"t_eh{i}", high)
    middle = m.down_high(high)
    tap("t_dh", middle)
    _, c, h, w = middle.shape
    tok = torch.cat((mattrs, middle.reshape(bs, c, h * w).transpose(1, 2)), dim=1)
    for i, blk in enumerate(m.enc_middle):
        tok = blk(tok, cond, mrope)
        tap(f"t_em{i}", tok)
    middle = tok[:, mattrs.shape[1]:].transpose(1, 2).reshape(bs, c, h, w)
    low = m.down_middle(middle)
    tap("t_dm", low)
    _, c, h, w = low.shape
    tokens = torch.cat((attrs, low.reshape(bs, c, h * w).transpose(1, 2)), dim=1)
    rope = (m.cos_q, m.sin_q, m.cos_k, m.sin_k)
    for i, blk in enumerate(m.bottleneck):
        tokens = blk(tokens, cond, rope)
        tap(f"t_bn{i}", tokens)
    low = tokens[:, attrs.shape[1]:].transpose(1, 2).reshape(bs, c, h, w)
    y = m.up_middle(low, middle)
    tap("t_um", y)
    _, c, h, w = y.shape
    tok = torch.cat((mattrs, y.reshape(bs, c, h * w).transpose(1, 2)), dim=1)
    for i, blk in enumerate(m.dec_middle):
        tok = blk(tok, cond, mrope)
        tap(f"t_dm{i}", tok)
    y = tok[:, mattrs.shape[1]:].transpose(1, 2).reshape(bs, c, h, w)
    y = m.up_high(y, high)
    tap("t_uh", y)
    for i, blk in enumerate(m.dec_high):
        y = blk(y, cond)
        tap(f"t_dh{i}", y)
    normed = m.output_norm(y)
    tap("t_onorm", normed)
    return m.output(normed)


class NPUDiT(nn.Module):          # full interface (cond computed in-graph)
    def __init__(self, m, taps=False):
        super().__init__()
        self.m, self.want_taps, self.names = m, taps, []

    def forward(self, x, time_feat, step_feat, global_onehot, local_onehot):
        cond = make_cond(self.m, time_feat, step_feat, global_onehot)
        taps = [("t_cond", cond)] if self.want_taps else None
        v = body(self.m, x, cond, local_onehot, taps)
        if not self.want_taps:
            return v
        self.names = [n for n, _ in taps]
        return (v, *[t for _, t in taps])


class NPUDiTHostCond(NPUDiT):     # cond is an input
    def forward(self, x, cond, local_onehot):
        taps = [] if self.want_taps else None
        v = body(self.m, x, cond, local_onehot, taps)
        if not self.want_taps:
            return v
        self.names = [n for n, _ in taps]
        return (v, *[t for _, t in taps])


class PlainChannelNorm(nn.Module):
    """LayerNorm over channels without affine (the affine is folded into the next conv + host-side bias)."""

    def __init__(self, eps):
        super().__init__()
        self.eps = eps

    def forward(self, x):
        from legit_litert.ops import channel_norm
        return channel_norm(x, self.eps)


def write_cond_bin(m: LegitDiTStep, path: Path):
    """fp32 weights of the conditioning MLP for the host: order = time.0 (W[640,256], b), time.2 (W[640,640], b), step.0, step.2, global_proj W[640,435]"""
    parts = [m.time[0].weight, m.time[0].bias, m.time[2].weight, m.time[2].bias, m.step[0].weight, m.step[0].bias,
             m.step[2].weight, m.step[2].bias, m.global_proj.weight]
    arr = np.concatenate([p.detach().float().numpy().ravel() for p in parts]).astype(np.float32)
    arr.tofile(path)
    print("cond.bin", arr.size, "floats; global_proj", tuple(m.global_proj.weight.shape))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("name", choices=["cfg6", "cfg12"])
    ap.add_argument("--out", type=Path)
    ap.add_argument("--opset", type=int, default=17)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--taps", action="store_true", help="debug graph with intermediate outputs (+ fp32 reference taps)")
    ap.add_argument("--host-cond", action="store_true")
    ap.add_argument("--onorm-fold", action="store_true",
                    help="QNN/HTP drops the bias of output_norm (LN*w+b). Fold w into the output conv, remove b from the graph and "
                         "write conv0(b-map) as vbias.bin (fp32 [1,32,36,24]) that the host adds to the velocity")
    ap.add_argument("--sq-scale", type=float, default=None, help="override ops._SQ_SCALE of token_norm (1.0 = no prescale)")
    ap.add_argument("--tag", default="")
    a = ap.parse_args()
    if a.sq_scale is not None:
        import legit_litert.ops as _ops
        _ops._SQ_SCALE = a.sq_scale
    root = Path(__file__).parent
    out = a.out or root / "out" / a.name
    out.mkdir(parents=True, exist_ok=True)
    st = root / "src" / f"{a.name}.safetensors"
    if not st.exists():
        pt_to_safetensors(root / "src" / a.name / "ema.pt", st, source=a.name)
    sd, run, md = read_checkpoint(st)
    steps = {"cfg6": 6, "cfg12": 12}[a.name]
    model = LegitDiTStep.from_state(sd, run)
    sp = model.spec
    print("spec", sp.widths, sp.depths, sp.heads, sp.middle_heads, "global", sp.global_sizes, sp.global_pad,
          "local", sp.local_sizes, sp.local_pad, "latent", sp.latent_hw, "step", md.get("checkpoint_step"))
    h, w = sp.latent_hw
    g = torch.Generator().manual_seed(a.seed)
    write_cond_bin(model, out / "cond.bin")

    # ---- random valid condition + reference trajectory (fp32, torch CPU)
    gids = [int(torch.randint(1, s + 1, (1,), generator=g)) if s > 0 else 0 for s in sp.global_sizes]
    lids = [int(torch.randint(1, s + 1, (1,), generator=g)) if s > 0 else 0 for s in sp.local_sizes]
    gi, li = model.onehots(gids, lids)
    sched = flow_schedule(steps)
    x = torch.randn(1, sp.in_channels, h, w, generator=g)
    ref = out / "ref"
    ref.mkdir(exist_ok=True)
    np.save(ref / "global_onehot.npy", gi.numpy())
    np.save(ref / "local_onehot.npy", li.numpy())
    np.save(ref / "noise.npy", x.numpy())
    net = NPUDiT(model).eval()
    worst = 0.0
    with torch.no_grad():
        for i in range(steps):
            t, dt = float(sched[i]), float(sched[i] - sched[i + 1])
            tf = torch.from_numpy(time_features(t))
            sf = torch.from_numpy(time_features(dt))
            v = net(x, tf, sf, gi, li)
            v0 = model(x, tf, sf, gi, li, torch.zeros(1, 1, 4 * h, 4 * w), torch.zeros(1))
            worst = max(worst, float((v - v0).abs().max()))
            np.save(ref / f"x{i}.npy", x.numpy())
            np.save(ref / f"tf{i}.npy", tf.numpy())
            np.save(ref / f"sf{i}.npy", sf.numpy())
            np.save(ref / f"cond{i}.npy", make_cond(model, tf, sf, gi).numpy())
            np.save(ref / f"v{i}.npy", v.numpy())
            x = x - dt * v
    np.save(ref / "final.npy", x.numpy())
    print(f"no-pose wrapper vs original (pose inactive): max abs diff {worst:.3e}; final latent mean/std {x.mean():.4f}/{x.std():.4f}")

    # ---- ONNX
    vbias = None
    if a.onorm_fold:
        with torch.no_grad():
            on, conv = model.output_norm, model.output
            C = on.weight.numel()
            bmap = on.bias.view(1, C, 1, 1).expand(1, C, h, w).contiguous()
            vbias = F.conv2d(bmap, conv.weight, None, padding=conv.padding)          # contribution of the LN bias (incl. zero-pad borders)
            conv.weight.mul_(on.weight.view(1, C, 1, 1))                              # conv(n*w) == conv_{W*w}(n)
            model.output_norm = PlainChannelNorm(on.eps)
            vbias.numpy().astype(np.float32).tofile(out / "vbias.bin")
            np.save(ref / "vbias.npy", vbias.numpy())
            chk = 0.0
            for i in range(steps):
                tfi, sfi = torch.from_numpy(np.load(ref / f"tf{i}.npy")), torch.from_numpy(np.load(ref / f"sf{i}.npy"))
                vi = NPUDiTHostCond(model)(torch.from_numpy(np.load(ref / f"x{i}.npy")), torch.from_numpy(np.load(ref / f"cond{i}.npy")), li) + vbias
                chk = max(chk, float((vi - torch.from_numpy(np.load(ref / f"v{i}.npy"))).abs().max()))
            print(f"onorm-fold: max abs diff of folded graph + vbias vs original over {steps} steps: {chk:.3e}; vbias absmax {float(vbias.abs().max()):.3f}")
    net = (NPUDiTHostCond if a.host_cond else NPUDiT)(model, a.taps).eval()
    x0 = torch.from_numpy(np.load(ref / "x0.npy"))
    if a.host_cond:
        names = ["x", "cond", "local_onehot"]
        ex = (x0, torch.from_numpy(np.load(ref / "cond0.npy")), li)
    else:
        names = ["x", "time_feat", "step_feat", "global_onehot", "local_onehot"]
        ex = (x0, torch.from_numpy(np.load(ref / "tf0.npy")), torch.from_numpy(np.load(ref / "sf0.npy")), gi, li)
    stem = "dit" + ("_hc" if a.host_cond else "") + ("_of" if a.onorm_fold else "") + ("_taps" if a.taps else "") + a.tag
    onnx_path = out / f"{stem}.onnx"
    with torch.no_grad():
        outs = net(*ex)
        onames = ["velocity"]
        if a.taps:
            onames += net.names
            for n_, t_ in zip(onames, outs):
                np.save(ref / f"tap_{n_}.npy", t_.numpy())
            (out / "taps.json").write_text(json.dumps(onames))
        torch.onnx.export(net, ex, str(onnx_path), input_names=names, output_names=onames, opset_version=a.opset,
                          do_constant_folding=True, dynamo=False)
    print("wrote", onnx_path, f"{onnx_path.stat().st_size / 1e6:.1f} MB")
    io = dict(name=a.name, steps=steps, schedule=[float(s) for s in sched], inputs={n: list(t.shape) for n, t in zip(names, ex)},
              global_ids=gids, local_ids=lids, checkpoint_step=md.get("checkpoint_step"), source_sha256=md.get("source_sha256"),
              host_cond=a.host_cond)
    (out / "io.json").write_text(json.dumps(io, indent=1))
    if not a.taps:
        import onnxruntime as ort
        sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
        feed = {n: t.numpy() for n, t in zip(names, ex)}
        (vo,) = sess.run(None, feed)
        if vbias is not None:
            vo = vo + vbias.numpy()
        print(f"onnxruntime (+vbias) vs torch step0: max abs {np.abs(vo - np.load(ref / 'v0.npy')).max():.3e}")


if __name__ == "__main__":
    main()
