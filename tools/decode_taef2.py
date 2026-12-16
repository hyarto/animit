"""decode_taef2.py <taef2_decoder.tflite> <out.png> <label:latent.(npy|raw)> ...
Decode final latents ([1,32,36,24] NCHW fp32, .npy or .raw) with the ORIGINAL TAEF2 decoder (tflite, NHWC in -> RGB NHWC ~[-1,1] out)
and write them side by side in one PNG, plus the per-image PSNR vs the first one."""
import sys
import numpy as np
from PIL import Image, ImageDraw
from ai_edge_litert.interpreter import Interpreter

dec = Interpreter(model_path=sys.argv[1]); dec.allocate_tensors()
inp, outp = dec.get_input_details()[0], dec.get_output_details()[0]


def load(p):
    return np.load(p) if p.endswith(".npy") else np.fromfile(p, np.float32).reshape(1, 32, 36, 24)


def decode(lat):
    nhwc = np.ascontiguousarray(lat.transpose(0, 2, 3, 1)).astype(np.float32)
    dec.set_tensor(inp["index"], nhwc); dec.invoke()
    rgb = dec.get_tensor(outp["index"])[0]
    return np.clip((rgb + 1) * 127.5, 0, 255).astype(np.uint8)


imgs, labels = [], []
for a in sys.argv[3:]:
    lab, p = a.split(":", 1)
    imgs.append(decode(load(p))); labels.append(lab)
ref = imgs[0].astype(np.float32)
for lab, im in zip(labels, imgs):
    mse = float(((im.astype(np.float32) - ref) ** 2).mean())
    print(f"{lab}: {im.shape}  PSNR vs {labels[0]}: {'inf' if mse == 0 else '%.2f dB' % (10 * np.log10(255 ** 2 / mse))}")
H, W = imgs[0].shape[:2]
canvas = Image.new("RGB", (W * len(imgs), H + 14), (255, 255, 255))
d = ImageDraw.Draw(canvas)
for i, (lab, im) in enumerate(zip(labels, imgs)):
    canvas.paste(Image.fromarray(im), (i * W, 14)); d.text((i * W + 3, 1), lab, fill=(0, 0, 0))
canvas = canvas.resize((canvas.width * 3, canvas.height * 3), Image.NEAREST)
canvas.save(sys.argv[2]); print("wrote", sys.argv[2], canvas.size)
