package com.mehal.lookscamera;

import android.graphics.Bitmap;
import android.graphics.ColorMatrix;
import android.hardware.camera2.params.TonemapCurve;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Applies a {@link Look} to a full photo, and gives a quick colour-only version for the live preview. */
final class Processor {
    private Processor() {}

    private static final int THREADS = Math.max(2, Runtime.getRuntime().availableProcessors());

    // Index of each slider in Look.v
    private static final int EXP = 0, CON = 1, HIL = 2, SHA = 3, SAT = 4, VIB = 5,
            WRM = 6, TNT = 7, FAD = 8, SHP = 9, GLW = 10, VIG = 11, GRN = 12;

    /** Full-quality processing of a captured photo. Returns a new bitmap. */
    static Bitmap apply(Bitmap in, Look look, boolean denoise) throws Exception {
        final int w = in.getWidth(), h = in.getHeight();
        final int[] src = new int[w * h];
        in.getPixels(src, 0, w, 0, 0, w, h);
        final int[] dst = new int[w * h];
        if (denoise) denoise(in, src, dst, w, h);

        final float[] tone = toneCurve(look);
        final float exp = (float) Math.pow(2, look.f(EXP));
        final float sat = 1 + look.f(SAT), vib = look.f(VIB);
        final float wr = 1 + 0.10f * look.f(WRM), wb = 1 - 0.10f * look.f(WRM), tg = 1 - 0.08f * look.f(TNT);
        final float fade = 0.10f * look.f(FAD);
        final float vig = 0.55f * look.f(VIG);
        final float grain = 0.06f * look.f(GRN);
        final boolean mono = look.mono;
        final float cx = w / 2f, cy = h / 2f, maxD = cx * cx + cy * cy;

        // Pass 1: light (tone curve), colour, vignette, grain.
        parallelRows(h, (y0, y1) -> {
            Random rnd = new Random(y0 * 7919L + 17);
            for (int y = y0; y < y1; y++) {
                float dy = (y - cy) * (y - cy);
                for (int x = 0, i = y * w; x < w; x++, i++) {
                    int c = src[i];
                    float r = ((c >> 16) & 255) / 255f * exp;
                    float g = ((c >> 8) & 255) / 255f * exp;
                    float b = (c & 255) / 255f * exp;

                    // Tone curve on brightness, keeping the colour's hue.
                    float l = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    float lc = Math.min(1f, Math.max(0f, l));
                    float nl = tone[(int) (lc * 1023)];
                    float k = l > 0.002f ? nl / l : 1f;
                    r *= k; g *= k; b *= k;
                    l = nl;

                    if (mono) {
                        r = g = b = l;
                    } else {
                        // Saturation, plus vibrance that favours dull colours.
                        float mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
                        float s = mx > 0 ? (mx - mn) / mx : 0;
                        float amt = sat * (1 + vib * 0.7f * (1 - s));
                        r = l + (r - l) * amt;
                        g = l + (g - l) * amt;
                        b = l + (b - l) * amt;
                        r *= wr; b *= wb; g *= tg;
                    }

                    if (fade != 0) {
                        r = fade + r * (1 - fade);
                        g = fade + g * (1 - fade);
                        b = fade + b * (1 - fade);
                    }
                    if (vig != 0) {
                        float d = ((x - cx) * (x - cx) + dy) / maxD;
                        float m = 1 - vig * d * d * 1.4f;
                        r *= m; g *= m; b *= m;
                    }
                    if (grain != 0) {
                        float n = (float) rnd.nextGaussian() * grain;
                        r += n; g += n; b += n;
                    }
                    dst[i] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
                }
            }
        });

        // Pass 2: soft glow. Bright areas bleed a little soft light around them (like a cinema lens).
        final float glow = 0.55f * look.f(GLW);
        if (glow > 0) {
            int sw = Math.max(1, w / 24), sh = Math.max(1, h / 24);
            Bitmap full = Bitmap.createBitmap(dst, w, h, Bitmap.Config.ARGB_8888);
            Bitmap small = Bitmap.createScaledBitmap(full, sw, sh, true);
            full.recycle();
            Bitmap tiny = Bitmap.createScaledBitmap(small, Math.max(1, sw / 2), Math.max(1, sh / 2), true);
            small = Bitmap.createScaledBitmap(tiny, sw, sh, true); // extra blur
            tiny.recycle();
            final int[] blur = new int[sw * sh];
            small.getPixels(blur, 0, sw, 0, 0, sw, sh);
            small.recycle();
            final int fsw = sw, fsh = sh;
            parallelRows(h, (y0, y1) -> {
                for (int y = y0; y < y1; y++) {
                    float fy = Math.min(fsh - 1f, Math.max(0f, (y + 0.5f) * fsh / h - 0.5f));
                    int ya = (int) fy, yb = Math.min(fsh - 1, ya + 1);
                    float ty = fy - ya;
                    for (int x = 0, i = y * w; x < w; x++, i++) {
                        float fx = Math.min(fsw - 1f, Math.max(0f, (x + 0.5f) * fsw / w - 0.5f));
                        int xa = (int) fx, xb = Math.min(fsw - 1, xa + 1);
                        float tx = fx - xa;
                        int p00 = blur[ya * fsw + xa], p01 = blur[ya * fsw + xb], p10 = blur[yb * fsw + xa], p11 = blur[yb * fsw + xb];
                        float br = lerp2(ch(p00, 16), ch(p01, 16), ch(p10, 16), ch(p11, 16), tx, ty);
                        float bg = lerp2(ch(p00, 8), ch(p01, 8), ch(p10, 8), ch(p11, 8), tx, ty);
                        float bb = lerp2(ch(p00, 0), ch(p01, 0), ch(p10, 0), ch(p11, 0), tx, ty);
                        // Only the bright parts glow.
                        float bl = 0.2126f * br + 0.7152f * bg + 0.0722f * bb;
                        float t = Math.min(1f, Math.max(0f, (bl - 0.45f) / 0.55f));
                        float wgt = glow * t * t * (3 - 2 * t);
                        int c = dst[i];
                        float r = ((c >> 16) & 255) / 255f, g = ((c >> 8) & 255) / 255f, b = (c & 255) / 255f;
                        r = 1 - (1 - r) * (1 - br * wgt); // screen blend: adds light, never darkens
                        g = 1 - (1 - g) * (1 - bg * wgt);
                        b = 1 - (1 - b) * (1 - bb * wgt);
                        dst[i] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
                    }
                }
            });
        }

        // Pass 3: sharpen (right of centre) or soften (left of centre) with a 3x3 blur, written into src.
        float shp = look.f(SHP);
        final float amount = shp > 0 ? 1.2f * shp : shp; // -1 = fully softened
        int[] out = dst;
        if (amount != 0) {
            parallelRows(h, (y0, y1) -> {
                for (int y = y0; y < y1; y++) {
                    int ra = Math.max(0, y - 1) * w, rm = y * w, rb = Math.min(h - 1, y + 1) * w;
                    for (int x = 0; x < w; x++) {
                        int xa = Math.max(0, x - 1), xb = Math.min(w - 1, x + 1);
                        int sr = 0, sg = 0, sb = 0, c;
                        c = dst[ra + xa]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = dst[ra + x];  sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = dst[ra + xb]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = dst[rm + xa]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = dst[rm + x];  sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = dst[rm + xb]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = dst[rb + xa]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = dst[rb + x];  sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = dst[rb + xb]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = dst[rm + x];
                        int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                        r = clamp255(r + amount * (r - sr / 9f));
                        g = clamp255(g + amount * (g - sg / 9f));
                        b = clamp255(b + amount * (b - sb / 9f));
                        src[rm + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                    }
                }
            });
            out = src;
        }
        Bitmap result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        result.setPixels(out, 0, w, 0, 0, w, h);
        return result;
    }

    /**
     * iPhone-style noise clean-up: colour speckles are removed strongly (colour comes from a smoothed copy),
     * and brightness grain is smoothed only where there are no edges, so detail stays.
     * Reads and writes {@code px}; {@code tmp} is scratch space of the same size.
     */
    private static void denoise(Bitmap in, int[] px, int[] tmp, int w, int h) throws Exception {
        // Smoothed colour, from a 1/4-size copy (blurred once more by going down and up again).
        int sw = Math.max(1, w / 4), sh = Math.max(1, h / 4);
        Bitmap a = Bitmap.createScaledBitmap(in, sw, sh, true);
        Bitmap b = Bitmap.createScaledBitmap(a, Math.max(1, sw / 2), Math.max(1, sh / 2), true);
        a.recycle();
        a = Bitmap.createScaledBitmap(b, sw, sh, true);
        b.recycle();
        final int[] small = new int[sw * sh];
        a.getPixels(small, 0, sw, 0, 0, sw, sh);
        a.recycle();

        // Edge-aware weights: neighbours that differ a lot in brightness (an edge) barely count.
        final float[] wt = new float[256];
        for (int d = 0; d < 256; d++) wt[d] = (float) Math.exp(-(d * d) / (2.0 * 9 * 9));

        final int fsw = sw, fsh = sh;
        System.arraycopy(px, 0, tmp, 0, px.length);
        parallelRows(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                float fy = Math.min(fsh - 1f, Math.max(0f, (y + 0.5f) * fsh / h - 0.5f));
                int ya = (int) fy, yb = Math.min(fsh - 1, ya + 1);
                float ty = fy - ya;
                for (int x = 0, i = y * w; x < w; x++, i++) {
                    int c = tmp[i];
                    int lc = luma(c);
                    // Brightness: 5x5 edge-aware average.
                    float sum = 0, ws = 0;
                    for (int dy = -2; dy <= 2; dy++) {
                        int yy = Math.min(h - 1, Math.max(0, y + dy)) * w;
                        for (int dx = -2; dx <= 2; dx++) {
                            int xx = Math.min(w - 1, Math.max(0, x + dx));
                            int l = luma(tmp[yy + xx]);
                            float k = wt[Math.abs(l - lc)];
                            sum += l * k;
                            ws += k;
                        }
                    }
                    float L = sum / ws;
                    // Colour: from the smoothed copy (bilinear).
                    float fx = Math.min(fsw - 1f, Math.max(0f, (x + 0.5f) * fsw / w - 0.5f));
                    int xa = (int) fx, xb = Math.min(fsw - 1, xa + 1);
                    float tx = fx - xa;
                    int p00 = small[ya * fsw + xa], p01 = small[ya * fsw + xb], p10 = small[yb * fsw + xa], p11 = small[yb * fsw + xb];
                    float sr = lerp2(ch(p00, 16), ch(p01, 16), ch(p10, 16), ch(p11, 16), tx, ty) * 255;
                    float sg = lerp2(ch(p00, 8), ch(p01, 8), ch(p10, 8), ch(p11, 8), tx, ty) * 255;
                    float sb = lerp2(ch(p00, 0), ch(p01, 0), ch(p10, 0), ch(p11, 0), tx, ty) * 255;
                    float sl = 0.299f * sr + 0.587f * sg + 0.114f * sb;
                    // Keep the pixel's own colour where it is strong and close to the smooth one (real detail),
                    // use the smooth colour otherwise (speckles).
                    float r = (c >> 16) & 255, g = (c >> 8) & 255, bl = c & 255;
                    float cr = r - lc, cg = g - lc, cb = bl - lc;
                    float qr = sr - sl, qg = sg - sl, qb = sb - sl;
                    float diff = Math.abs(cr - qr) + Math.abs(cg - qg) + Math.abs(cb - qb);
                    float keep = Math.max(0f, Math.min(1f, (diff - 60f) / 80f)); // big real colour edges survive
                    float mr = qr + (cr - qr) * keep, mg = qg + (cg - qg) * keep, mb = qb + (cb - qb) * keep;
                    px[i] = 0xFF000000 | (clamp255(L + mr) << 16) | (clamp255(L + mg) << 8) | clamp255(L + mb);
                }
            }
        });
    }

    private static int luma(int c) {
        return (299 * ((c >> 16) & 255) + 587 * ((c >> 8) & 255) + 114 * (c & 255)) / 1000;
    }

    /** Brightness curve: contrast S-curve, then shadow lift and a soft highlight roll-off. */
    static float[] toneCurve(Look look) {
        float con = look.f(CON), sha = look.f(SHA), hil = look.f(HIL);
        float[] t = new float[1024];
        for (int i = 0; i < 1024; i++) {
            float y = i / 1023f;
            float s = y * y * (3 - 2 * y);             // smoothstep S-curve
            y = y + con * (s - y);
            y = y + sha * 1.2f * y * (1 - y) * (1 - y); // most effect around dark mid-tones
            y = y + hil * 1.2f * y * y * (1 - y);       // most effect around bright mid-tones
            t[i] = Math.min(1f, Math.max(0f, y));
        }
        return t;
    }

    /**
     * The look as a camera tone curve, applied by the phone's image chip while recording video.
     * Input is linear sensor light, so the curve also does the normal sRGB brightness encoding.
     */
    static TonemapCurve videoCurve(Look look) {
        float[] t = toneCurve(look);
        float exp = (float) Math.pow(2, look.f(EXP));
        float fade = 0.10f * look.f(FAD);
        float wr = 1 + 0.10f * look.f(WRM), wb = 1 - 0.10f * look.f(WRM), tg = 1 - 0.08f * look.f(TNT);
        if (look.mono) { wr = wb = tg = 1; }
        int n = 64;
        float[] r = new float[2 * n], g = new float[2 * n], b = new float[2 * n];
        for (int i = 0; i < n; i++) {
            float u = i / (n - 1f);
            float x = u * u; // more points in the shadows
            r[2 * i] = g[2 * i] = b[2 * i] = x;
            r[2 * i + 1] = curvePoint(t, x * exp * wr, fade);
            g[2 * i + 1] = curvePoint(t, x * exp * tg, fade);
            b[2 * i + 1] = curvePoint(t, x * exp * wb, fade);
        }
        return new TonemapCurve(r, g, b);
    }

    private static float curvePoint(float[] t, float lin, float fade) {
        lin = Math.min(1f, Math.max(0f, lin));
        float enc = lin <= 0.0031308f ? 12.92f * lin : (float) (1.055 * Math.pow(lin, 1 / 2.4) - 0.055);
        float y = t[(int) (Math.min(1f, enc) * 1023)];
        return Math.min(1f, Math.max(0f, fade + y * (1 - fade)));
    }

    /** Colour-only approximation for the live viewfinder (glow, softness and shadows show in the photo). */
    static ColorMatrix previewMatrix(Look look) {
        ColorMatrix m = new ColorMatrix();
        ColorMatrix s = new ColorMatrix();
        s.setSaturation(look.mono ? 0 : Math.max(0, 1 + look.f(SAT) + 0.35f * look.f(VIB)));
        m.postConcat(s);

        float e = (float) Math.pow(2, look.f(EXP));
        float c = 1 + 0.5f * look.f(CON);
        float off = 128 * (1 - c) + 255 * 0.10f * look.f(FAD);
        float wr = 1 + 0.10f * look.f(WRM), wb = 1 - 0.10f * look.f(WRM), tg = 1 - 0.08f * look.f(TNT);
        if (look.mono) { wr = wb = tg = 1; }
        m.postConcat(new ColorMatrix(new float[]{
                e * c * wr, 0, 0, 0, off,
                0, e * c * tg, 0, 0, off,
                0, 0, e * c * wb, 0, off,
                0, 0, 0, 1, 0}));
        return m;
    }

    private static float ch(int c, int shift) {
        return ((c >> shift) & 255) / 255f;
    }

    private static float lerp2(float a, float b, float c, float d, float tx, float ty) {
        float top = a + (b - a) * tx, bot = c + (d - c) * tx;
        return top + (bot - top) * ty;
    }

    private interface Rows {
        void run(int y0, int y1);
    }

    private static void parallelRows(int h, Rows job) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            List<Future<?>> parts = new ArrayList<>();
            int step = (h + THREADS - 1) / THREADS;
            for (int y = 0; y < h; y += step) {
                final int a = y, b = Math.min(h, y + step);
                parts.add(pool.submit(() -> job.run(a, b)));
            }
            for (Future<?> f : parts) f.get();
        } finally {
            pool.shutdown();
        }
    }

    private static int clamp(float v) {
        return v <= 0 ? 0 : v >= 1 ? 255 : (int) (v * 255 + 0.5f);
    }

    private static int clamp255(float v) {
        return v <= 0 ? 0 : v >= 255 ? 255 : (int) (v + 0.5f);
    }
}
