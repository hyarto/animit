package com.hyarto.animit;

import android.content.Context;
import android.graphics.Bitmap;

import org.tensorflow.lite.Interpreter;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** TAEF2 decoder (LiteRT / TFLite): latent NHWC [1,36,24,32] -> RGB NHWC [1,288,192,3] in ~[-1,1]. */
final class Decoder {
    private final Interpreter it;
    private final ByteBuffer in, out;
    final int h, w;

    Decoder(Context c) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(6 << 20);
        try (InputStream is = c.getAssets().open("taef2_decoder.tflite")) {
            byte[] b = new byte[1 << 16]; int n;
            while ((n = is.read(b)) > 0) bos.write(b, 0, n);
        }
        byte[] model = bos.toByteArray();
        ByteBuffer mb = ByteBuffer.allocateDirect(model.length).order(ByteOrder.nativeOrder());
        mb.put(model); mb.rewind();
        Interpreter.Options o = new Interpreter.Options();
        o.setNumThreads(4);
        it = new Interpreter(mb, o);
        int[] shape = it.getOutputTensor(0).shape();   // [1,H,W,3]
        h = shape[1]; w = shape[2];
        in = ByteBuffer.allocateDirect(Native_LAT * 4).order(ByteOrder.nativeOrder());
        out = ByteBuffer.allocateDirect(h * w * 3 * 4).order(ByteOrder.nativeOrder());
    }

    private static final int Native_LAT = 36 * 24 * 32;

    Bitmap decode(float[] latNhwc) {
        in.rewind(); in.asFloatBuffer().put(latNhwc);
        out.rewind();
        it.run(in, out);
        out.rewind();
        FloatBuffer fb = out.asFloatBuffer();
        int[] px = new int[h * w];
        for (int i = 0; i < px.length; i++) {
            int r = c(fb.get()), g = c(fb.get()), b = c(fb.get());
            px[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    private static int c(float v) { int x = (int) ((v + 1f) * 127.5f + 0.5f); return x < 0 ? 0 : Math.min(x, 255); }

    void close() { it.close(); }
}
