package com.mehal.lookscamera;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorMatrix;

import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Android side of photo processing: Bitmap in, Bitmap out. The work itself is done by {@link Engine}. */
final class Processor {
    private Processor() {}

    /** The camera's own JPEG compression, for looks that imitate a cheap old camera. */
    private static final Engine.Jpeg JPEG = (px, w, h, q) -> {
        Bitmap b = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, q, bo);
        b.recycle();
        byte[] data = bo.toByteArray();
        Bitmap d = BitmapFactory.decodeByteArray(data, 0, data.length);
        int[] out = new int[w * h];
        d.getPixels(out, 0, w, 0, 0, w, h);
        d.recycle();
        return out;
    };

    static Engine.Img pixels(Bitmap in) {
        int w = in.getWidth(), h = in.getHeight();
        int[] px = new int[w * h];
        in.getPixels(px, 0, w, 0, 0, w, h);
        return new Engine.Img(px, w, h);
    }

    static Bitmap bitmap(Engine.Img img) {
        Bitmap b = Bitmap.createBitmap(img.w, img.h, Bitmap.Config.ARGB_8888);
        b.setPixels(img.px, 0, img.w, 0, 0, img.w, img.h);
        return b;
    }

    /** Full-quality processing of a captured photo. Returns a new mutable bitmap. */
    static Bitmap apply(Engine.Img in, Look look, boolean denoise) throws Exception {
        String date = new SimpleDateFormat("''yy MM dd", Locale.US).format(new Date());
        return bitmap(Engine.develop(in, look, denoise, JPEG, date));
    }

    static float[] toneCurve(Look look) {
        return Engine.toneCurve(look);
    }

    /** Colour-only approximation for the live viewfinder when the graphics-chip path isn't available. */
    static ColorMatrix previewMatrix(Look look) {
        ColorMatrix m = new ColorMatrix();
        ColorMatrix s = new ColorMatrix();
        s.setSaturation(look.mono ? 0 : Math.max(0, 1 + look.f(4) + 0.35f * look.f(5)));
        m.postConcat(s);
        if (look.mix != null && !look.mono) {
            float[] x = look.mix;
            m.postConcat(new ColorMatrix(new float[]{
                    x[0], x[1], x[2], 0, 0,
                    x[3], x[4], x[5], 0, 0,
                    x[6], x[7], x[8], 0, 0,
                    0, 0, 0, 1, 0}));
        }
        float e = (float) Math.pow(2, look.f(0)) * Engine.BRIGHT;
        float c = 1 + 0.5f * look.f(1);
        float off = 128 * (1 - c) + 255 * 0.10f * look.f(8);
        float wr = 1 + 0.10f * look.f(6), wb = 1 - 0.10f * look.f(6), tg = 1 - 0.08f * look.f(7);
        if (look.mono) { wr = wb = tg = 1; }
        m.postConcat(new ColorMatrix(new float[]{
                e * c * wr, 0, 0, 0, off + 255 * 2 * look.shadowTint[0],
                0, e * c * tg, 0, 0, off + 255 * 2 * look.shadowTint[1],
                0, 0, e * c * wb, 0, off + 255 * 2 * look.shadowTint[2],
                0, 0, 0, 1, 0}));
        return m;
    }
}
