"""TAEF2 decoder -> ONNX for QNN (HTP V75).

usage: python export_vae.py <taef2.safetensors> <out_dir> [--variant base]

graph   lat[1,32,36,24] (NCHW, the DiT's final latent, no transpose needed)  ->  rgb[1,3,288,192]  (~[-1,1], NCHW)
writes  <out_dir>/vae.onnx  and  <out_dir>/vae_ref.npz (lat + fp32 torch reference output for the comparison step)
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np
import torch
from torch import nn

sys.path.insert(0, str(Path(__file__).parent / "litert"))
from legit_litert.taef2 import load_taef2  # noqa: E402


class VaeNCHW(nn.Module):
    def __init__(self, taef2):
        super().__init__()
        self.decoder = taef2.decoder

    def forward(self, lat):
        return self.decoder(lat)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("weights"); ap.add_argument("out")
    ap.add_argument("--latent", help="optional raw fp32 [1,32,36,24] latent to use as reference input")
    ap.add_argument("--h", type=int, default=36); ap.add_argument("--w", type=int, default=24)
    a = ap.parse_args()
    out = Path(a.out); out.mkdir(parents=True, exist_ok=True)
    m = VaeNCHW(load_taef2(a.weights, fold=True)).eval()
    lat = (np.fromfile(a.latent, np.float32).reshape(1, 32, a.h, a.w) if a.latent
           else np.random.default_rng(0).standard_normal((1, 32, a.h, a.w)).astype(np.float32))
    x = torch.from_numpy(lat)
    with torch.no_grad():
        ref = m(x).numpy()
    torch.onnx.export(m, (x,), str(out / "vae.onnx"), input_names=["lat"], output_names=["rgb"], opset_version=17, dynamo=False)
    np.savez(out / "vae_ref.npz", lat=lat, rgb=ref)
    print("ok", ref.shape, float(ref.min()), float(ref.max()))


if __name__ == "__main__":
    main()
