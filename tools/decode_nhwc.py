"""decode_nhwc.py <taef2_decoder.tflite> <out.png> <a.nhwc> [b.nhwc ...]  -- decode animit_cli latents ([36,24,32] NHWC fp32) into a contact sheet."""
import sys
import numpy as np
from PIL import Image
from ai_edge_litert.interpreter import Interpreter
dec = Interpreter(model_path=sys.argv[1]); dec.allocate_tensors()
i, o = dec.get_input_details()[0], dec.get_output_details()[0]
print("decoder in", i["shape"], "out", o["shape"])
ims = []
for p in sys.argv[3:]:
    lat = np.fromfile(p, np.float32).reshape(1, 36, 24, 32)
    dec.set_tensor(i["index"], lat); dec.invoke()
    ims.append(np.clip((dec.get_tensor(o["index"])[0] + 1) * 127.5, 0, 255).astype(np.uint8))
Image.fromarray(np.concatenate(ims, 1)).save(sys.argv[2]); print("wrote", sys.argv[2], len(ims))
