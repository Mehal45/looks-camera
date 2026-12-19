package com.mehal.lookscamera;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Develops a photo with a {@link Look}. Pure Java on ARGB int arrays (no Android classes), so exactly the same
 * code runs in the app and in the desktop test harness used to compare looks against real camera photos.
 */
final class Engine {
    private Engine() {}

    /** Every shot is made this much brighter (the earlier version came out dull). */
    static final float BRIGHT = 1.13f;

    private static final int THREADS = Math.max(2, Runtime.getRuntime().availableProcessors());
    private static final int EXP = 0, CON = 1, HIL = 2, SHA = 3, SAT = 4, VIB = 5,
            WRM = 6, TNT = 7, FAD = 8, SHP = 9, GLW = 10, VIG = 11, GRN = 12;

    static final class Img {
        int[] px;
        int w, h;
        Img(int[] px, int w, int h) { this.px = px; this.w = w; this.h = h; }
    }

    /** Re-saves pixels as a JPEG of the given quality and decodes them again (platform-specific). */
    interface Jpeg {
        int[] crush(int[] px, int w, int h, int quality) throws Exception;
    }

    /**
     * Full processing of a captured photo.
     * @param date text for the date stamp, e.g. "'26 12 17" (only used by looks with a stamp)
     */
    static Img develop(Img in, Look look, boolean denoise, Jpeg jpeg, String date) throws Exception {
        Img img = in;
        if (look.maxSide > 0 && Math.max(img.w, img.h) > look.maxSide) {
            float s = look.maxSide / (float) Math.max(img.w, img.h);
            img = resize(img, Math.max(1, Math.round(img.w * s)), Math.max(1, Math.round(img.h * s)));
        }
        if (look.frame == Look.FRAME_POLAROID) img = cropSquare(img);
        final int w = img.w, h = img.h;
        int[] src = img.px == in.px ? img.px.clone() : img.px;
        if (denoise) src = denoise(src, w, h);
        int[] dst = grade(src, w, h, look);
        dst = glowAndHalation(dst, w, h, look);
        dst = sharpenOrSoften(dst, w, h, look);
        dst = noise(dst, w, h, look); // after the lens blur: grain/sensor noise is never blurred by the lens
        if (look.jpeg > 0 && jpeg != null) dst = jpeg.crush(dst, w, h, look.jpeg);
        Img out = new Img(dst, w, h);
        if (look.stamp && date != null) stamp(out, date);
        if (look.frame == Look.FRAME_POLAROID) out = polaroidFrame(out);
        return out;
    }

    // ------------------------------------------------------------------ grading

    private static int[] grade(int[] src, int w, int h, Look look) throws Exception {
        final int[] dst = new int[w * h];
        final float[] tone = toneCurve(look);
        final float exp = (float) Math.pow(2, look.f(EXP)) * BRIGHT;
        final float sat = 1 + look.f(SAT), vib = look.f(VIB);
        final float wr = 1 + 0.10f * look.f(WRM), wb = 1 - 0.10f * look.f(WRM), tg = 1 - 0.08f * look.f(TNT);
        final float fade = 0.10f * look.f(FAD);
        final float vig = 0.55f * look.f(VIG);
        final float grain = 0.06f * look.f(GRN);
        final boolean mono = look.mono;
        final float[] mx = look.mix;
        final float[] st = look.shadowTint, ht = look.highTint;
        final boolean split = st[0] != 0 || st[1] != 0 || st[2] != 0 || ht[0] != 0 || ht[1] != 0 || ht[2] != 0;
        final float clipK = look.clip > 0 ? 1f / (1f - look.clip) : 1f;
        final float flash = look.flash;
        final float chroma = look.chroma;
        final float cx = w / 2f, cy = h / 2f, maxD = cx * cx + cy * cy;

        parallelRows(h, (y0, y1) -> {
            Random rnd = new Random(y0 * 7919L + 17);
            for (int y = y0; y < y1; y++) {
                float dy = (y - cy) * (y - cy);
                for (int x = 0, i = y * w; x < w; x++, i++) {
                    int c = src[i];
                    float d = ((x - cx) * (x - cx) + dy) / maxD; // 0 centre .. 1 corner (squared radius)
                    float gain = exp;
                    if (flash > 0) gain *= (1 + 0.12f * flash) * (1 - 0.85f * flash * (float) Math.sqrt(d));
                    float r = ((c >> 16) & 255) / 255f * gain;
                    float g = ((c >> 8) & 255) / 255f * gain;
                    float b = (c & 255) / 255f * gain;

                    // Tone curve on brightness, keeping the colour's hue.
                    float l = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    float nl = tone[(int) (Math.min(1f, Math.max(0f, l)) * 1023)];
                    if (l > 1f) nl += (l - 1f) * 0.5f; // keep some highlight detail above white
                    float k = l > 0.002f ? nl / l : 1f;
                    r *= k; g *= k; b *= k;
                    l = nl;
                    if (clipK != 1f) { r *= clipK; g *= clipK; b *= clipK; l *= clipK; }

                    if (mono) {
                        r = g = b = l;
                    } else {
                        float hi = Math.max(r, Math.max(g, b)), lo = Math.min(r, Math.min(g, b));
                        float s = hi > 0 ? (hi - lo) / hi : 0;
                        float amt = sat * (1 + vib * 0.7f * (1 - s));
                        r = l + (r - l) * amt;
                        g = l + (g - l) * amt;
                        b = l + (b - l) * amt;
                        if (mx != null) {
                            float nr = mx[0] * r + mx[1] * g + mx[2] * b;
                            float ng = mx[3] * r + mx[4] * g + mx[5] * b;
                            float nb = mx[6] * r + mx[7] * g + mx[8] * b;
                            r = nr; g = ng; b = nb;
                        }
                        r *= wr; b *= wb; g *= tg;
                    }
                    if (split) {
                        float ll = Math.min(1f, Math.max(0f, l));
                        float ws = (1 - ll) * (1 - ll), wh = ll * ll;
                        r += st[0] * ws * 4 + ht[0] * wh * 4;
                        g += st[1] * ws * 4 + ht[1] * wh * 4;
                        b += st[2] * ws * 4 + ht[2] * wh * 4;
                    }
                    if (fade != 0) {
                        r = fade + r * (1 - fade);
                        g = fade + g * (1 - fade);
                        b = fade + b * (1 - fade);
                    }
                    if (vig != 0) {
                        float m = 1 - vig * d * d * 1.4f;
                        r *= m; g *= m; b *= m;
                    }
                    dst[i] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
                }
            }
        });
        return dst;
    }

    private static int hash(int v) {
        v ^= v >>> 16; v *= 0x7feb352d; v ^= v >>> 15; v *= 0x846ca68b; v ^= v >>> 16;
        return v;
    }

    /** Brightness curve: contrast S-curve, then shadow lift and a soft highlight roll-off. */
    static float[] toneCurve(Look look) {
        float con = look.f(CON), sha = look.f(SHA), hil = look.f(HIL);
        float[] t = new float[1024];
        for (int i = 0; i < 1024; i++) {
            float y = i / 1023f;
            float s = y * y * (3 - 2 * y);
            y = y + con * (s - y);
            y = y + sha * 1.2f * y * (1 - y) * (1 - y);
            y = y + hil * 1.2f * y * y * (1 - y);
            t[i] = Math.min(1f, Math.max(0f, y));
        }
        return t;
    }

    // ------------------------------------------------------------------ glow and halation

    private static int[] glowAndHalation(int[] px, int w, int h, Look look) throws Exception {
        final float glow = 0.55f * look.f(GLW);
        final float hal = look.halation;
        if (glow <= 0 && hal <= 0) return px;
        final int f = Math.max(1, Math.min(w, h) / 90); // ~90 small pixels across the short side
        final int sw = Math.max(1, w / f), sh = Math.max(1, h / f);
        int[] small = downsample(px, w, h, f, sw, sh);
        final int[] blur = glow > 0 ? boxBlur(boxBlur(small.clone(), sw, sh, 2), sw, sh, 2) : null;
        int[] halSrc = null;
        if (hal > 0) {
            // Only the brightest lights halate: keep what is above ~70 % brightness.
            halSrc = new int[small.length];
            for (int i = 0; i < small.length; i++) {
                int c = small[i];
                float l = (0.2126f * ((c >> 16) & 255) + 0.7152f * ((c >> 8) & 255) + 0.0722f * (c & 255)) / 255f;
                int v = Math.round(Math.min(1f, Math.max(0f, (l - 0.58f) / 0.30f)) * 255);
                halSrc[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
            halSrc = boxBlur(boxBlur(boxBlur(halSrc, sw, sh, 1), sw, sh, 2), sw, sh, 2);
        }
        final int[] halo = halSrc;
        final int[] out = new int[px.length];
        parallelRows(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                float fy = Math.min(sh - 1f, Math.max(0f, (y + 0.5f) / f - 0.5f));
                int ya = (int) fy, yb = Math.min(sh - 1, ya + 1);
                float ty = fy - ya;
                for (int x = 0, i = y * w; x < w; x++, i++) {
                    float fx = Math.min(sw - 1f, Math.max(0f, (x + 0.5f) / f - 0.5f));
                    int xa = (int) fx, xb = Math.min(sw - 1, xa + 1);
                    float tx = fx - xa;
                    int c = px[i];
                    float r = ((c >> 16) & 255) / 255f, g = ((c >> 8) & 255) / 255f, b = (c & 255) / 255f;
                    if (blur != null) {
                        float br = bil(blur, sw, xa, xb, ya, yb, tx, ty, 16);
                        float bg = bil(blur, sw, xa, xb, ya, yb, tx, ty, 8);
                        float bb = bil(blur, sw, xa, xb, ya, yb, tx, ty, 0);
                        float bl = 0.2126f * br + 0.7152f * bg + 0.0722f * bb;
                        float t = Math.min(1f, Math.max(0f, (bl - 0.45f) / 0.55f));
                        float wgt = glow * t * t * (3 - 2 * t);
                        r = 1 - (1 - r) * (1 - br * wgt);
                        g = 1 - (1 - g) * (1 - bg * wgt);
                        b = 1 - (1 - b) * (1 - bb * wgt);
                    }
                    if (halo != null) {
                        float hv = Math.min(1f, bil(halo, sw, xa, xb, ya, yb, tx, ty, 0) * hal * 2.2f);
                        // Red-orange halo, like light bouncing back through CineStill's red layer.
                        r = 1 - (1 - r) * (1 - hv * 0.95f);
                        g = 1 - (1 - g) * (1 - hv * 0.28f);
                        b = 1 - (1 - b) * (1 - hv * 0.10f);
                    }
                    out[i] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
                }
            }
        });
        return out;
    }

    private static float bil(int[] a, int sw, int xa, int xb, int ya, int yb, float tx, float ty, int shift) {
        float p00 = (a[ya * sw + xa] >> shift) & 255, p01 = (a[ya * sw + xb] >> shift) & 255;
        float p10 = (a[yb * sw + xa] >> shift) & 255, p11 = (a[yb * sw + xb] >> shift) & 255;
        float top = p00 + (p01 - p00) * tx, bot = p10 + (p11 - p10) * tx;
        return (top + (bot - top) * ty) / 255f;
    }

    // ------------------------------------------------------------------ sharpen / soften

    private static int[] sharpenOrSoften(int[] px, int w, int h, Look look) throws Exception {
        float shp = look.f(SHP);
        final float amount = shp > 0 ? 1.2f * shp : shp;
        int[] cur = px;
        if (amount != 0) {
            final int[] in = cur;
            final int[] out = new int[in.length];
            parallelRows(h, (y0, y1) -> {
                for (int y = y0; y < y1; y++) {
                    int ra = Math.max(0, y - 1) * w, rm = y * w, rb = Math.min(h - 1, y + 1) * w;
                    for (int x = 0; x < w; x++) {
                        int xa = Math.max(0, x - 1), xb = Math.min(w - 1, x + 1);
                        int sr = 0, sg = 0, sb = 0, c;
                        c = in[ra + xa]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = in[ra + x];  sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = in[ra + xb]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = in[rm + xa]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = in[rm + x];  sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = in[rm + xb]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = in[rb + xa]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = in[rb + x];  sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = in[rb + xb]; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
                        c = in[rm + x];
                        int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                        r = clamp255(r + amount * (r - sr / 9f));
                        g = clamp255(g + amount * (g - sg / 9f));
                        b = clamp255(b + amount * (b - sb / 9f));
                        out[rm + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                    }
                }
            });
            cur = out;
        }
        if (look.soften > 0) {
            // Cheap plastic lens: blend in a wider blur, more towards the edges of the frame.
            int rad = Math.max(1, Math.round(Math.min(w, h) / 700f * (1 + 3 * look.soften)));
            final int[] blur = boxBlur(boxBlur(cur.clone(), w, h, rad), w, h, rad);
            final int[] base = cur;
            final int[] out = new int[base.length];
            final float s = look.soften;
            final float cx = w / 2f, cy = h / 2f, maxD = cx * cx + cy * cy;
            parallelRows(h, (y0, y1) -> {
                for (int y = y0; y < y1; y++) {
                    float dy = (y - cy) * (y - cy);
                    for (int x = 0, i = y * w; x < w; x++, i++) {
                        float d = ((x - cx) * (x - cx) + dy) / maxD;
                        float t = Math.min(1f, s * (0.45f + 0.9f * d));
                        out[i] = lerpPx(base[i], blur[i], t);
                    }
                }
            });
            cur = out;
        }
        return cur;
    }

    // ------------------------------------------------------------------ grain and sensor noise

    private static int[] noise(int[] px, int w, int h, Look look) throws Exception {
        final float grain = 0.06f * look.f(GRN);
        final float chroma = look.chroma;
        if (grain == 0 && chroma == 0) return px;
        final int[] out = new int[px.length];
        parallelRows(h, (y0, y1) -> {
            Random rnd = new Random(y0 * 7919L + 17);
            for (int y = y0; y < y1; y++) {
                for (int x = 0, i = y * w; x < w; x++, i++) {
                    int c = px[i];
                    float r = ((c >> 16) & 255) / 255f, g = ((c >> 8) & 255) / 255f, b = (c & 255) / 255f;
                    float l = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    if (grain != 0) {
                        // Strongest in the mid-tones and shadows, fading in bright highlights.
                        float n = (float) rnd.nextGaussian() * grain * (1.15f - 0.6f * l);
                        r += n; g += n; b += n;
                    }
                    if (chroma != 0) {
                        // Blotchy colour noise in 3x3 blocks, strongest in the shadows (small CCD sensor).
                        int hb = hash((x / 3) * 73856093 ^ (y / 3) * 19349663);
                        float sh = 1.2f - Math.min(1f, l);
                        r += (((hb & 255) / 255f) - 0.5f) * chroma * sh;
                        b += ((((hb >> 8) & 255) / 255f) - 0.5f) * chroma * sh;
                        g += ((((hb >> 16) & 255) / 255f) - 0.5f) * chroma * 0.5f * sh;
                    }
                    out[i] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
                }
            }
        });
        return out;
    }

    // ------------------------------------------------------------------ noise clean-up

    /**
     * iPhone-style noise clean-up: colour speckles are removed strongly (colour comes from a smoothed copy),
     * and brightness grain is smoothed only where there are no edges, so detail stays.
     */
    static int[] denoise(int[] px, int w, int h) throws Exception {
        final int f = 4, sw = Math.max(1, w / f), sh = Math.max(1, h / f);
        final int[] small = boxBlur(downsample(px, w, h, f, sw, sh), sw, sh, 1);
        final float[] wt = new float[256];
        for (int d = 0; d < 256; d++) wt[d] = (float) Math.exp(-(d * d) / (2.0 * 9 * 9));
        final int[] out = new int[px.length];
        parallelRows(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                float fy = Math.min(sh - 1f, Math.max(0f, (y + 0.5f) / f - 0.5f));
                int ya = (int) fy, yb = Math.min(sh - 1, ya + 1);
                float ty = fy - ya;
                for (int x = 0, i = y * w; x < w; x++, i++) {
                    int c = px[i];
                    int lc = luma(c);
                    float sum = 0, ws = 0;
                    for (int dy = -2; dy <= 2; dy++) {
                        int yy = Math.min(h - 1, Math.max(0, y + dy)) * w;
                        for (int dx = -2; dx <= 2; dx++) {
                            int xx = Math.min(w - 1, Math.max(0, x + dx));
                            int l = luma(px[yy + xx]);
                            float k = wt[Math.abs(l - lc)];
                            sum += l * k;
                            ws += k;
                        }
                    }
                    float L = sum / ws;
                    float fx = Math.min(sw - 1f, Math.max(0f, (x + 0.5f) / f - 0.5f));
                    int xa = (int) fx, xb = Math.min(sw - 1, xa + 1);
                    float tx = fx - xa;
                    float sr = bil(small, sw, xa, xb, ya, yb, tx, ty, 16) * 255;
                    float sg = bil(small, sw, xa, xb, ya, yb, tx, ty, 8) * 255;
                    float sb = bil(small, sw, xa, xb, ya, yb, tx, ty, 0) * 255;
                    float sl = 0.299f * sr + 0.587f * sg + 0.114f * sb;
                    float r = (c >> 16) & 255, g = (c >> 8) & 255, bl = c & 255;
                    float cr = r - lc, cg = g - lc, cb = bl - lc;
                    float qr = sr - sl, qg = sg - sl, qb = sb - sl;
                    float diff = Math.abs(cr - qr) + Math.abs(cg - qg) + Math.abs(cb - qb);
                    float keep = Math.max(0f, Math.min(1f, (diff - 60f) / 80f));
                    float mr = qr + (cr - qr) * keep, mg = qg + (cg - qg) * keep, mb = qb + (cb - qb) * keep;
                    out[i] = 0xFF000000 | (clamp255(L + mr) << 16) | (clamp255(L + mg) << 8) | clamp255(L + mb);
                }
            }
        });
        return out;
    }

    // ------------------------------------------------------------------ portrait background blur

    /**
     * Blurs the background behind a person like a real big-aperture lens. {@code mask} is the person's
     * confidence (0..1) at mw x mh.
     * <ul>
     * <li>Blur grows with estimated depth: just behind the person it is light, far away it is stronger, and the
     * ground near their feet stays close to sharp (same distance from the camera as they are).</li>
     * <li>The person's colours are left out of the background blur, so there is no glow/halo around them.</li>
     * <li>Bright spots spread into soft discs (bokeh), as they do through a lens.</li>
     * </ul>
     */
    static void portrait(Img img, float[] mask, int mw, int mh, float amount) throws Exception {
        final int w = img.w, h = img.h;
        // Work at ~1300 px: detailed enough that the blur never looks blocky, fast enough for a phone.
        final int f = Math.max(1, Math.round(Math.max(w, h) / 1300f));
        final int sw = Math.max(1, w / f), sh = Math.max(1, h / f);
        final int n = sw * sh;
        int[] small = downsample(img.px, w, h, f, sw, sh);

        // Person mask at working size.
        final float[] m = new float[n];
        for (int y = 0; y < sh; y++) {
            float my = Math.min(mh - 1f, Math.max(0f, (y + 0.5f) * mh / sh - 0.5f));
            for (int x = 0; x < sw; x++) {
                float mx = Math.min(mw - 1f, Math.max(0f, (x + 0.5f) * mw / sw - 0.5f));
                m[y * sw + x] = bilF(mask, mw, mh, mx, my);
            }
        }
        int person = 0, bottom = -1;
        for (int y = 0; y < sh; y++) {
            int cnt = 0;
            for (int x = 0; x < sw; x++) if (m[y * sw + x] > 0.5f) cnt++;
            person += cnt;
            if (cnt > sw / 100) bottom = y;
        }
        if (person < n * 0.01f) return; // nobody found: leave the photo sharp

        // --- Depth guess: distance from the person, sky/far rows more, floor near the feet less.
        float[] dist = distanceFrom(m, sw, sh);
        final float diag = (float) Math.sqrt(sw * (double) sw + sh * (double) sh);
        final float[] depth = new float[n];
        final boolean feetVisible = bottom >= 0 && bottom < sh - sh / 20;
        for (int y = 0; y < sh; y++) {
            float up = 1f - y / (float) sh; // higher in the frame is usually further away
            for (int x = 0; x < sw; x++) {
                int i = y * sw + x;
                float d = Math.min(1f, dist[i] / (diag * 0.30f));
                float v = 0.38f + 0.47f * (float) Math.sqrt(d) + 0.15f * up;
                if (feetVisible && y > bottom - sh / 30) {
                    // Floor at the person's feet is in the focus plane; it gets nearer (blurrier) towards the camera.
                    float t = (y - (bottom - sh / 30f)) / Math.max(1f, sh - (bottom - sh / 30f));
                    float floor = 0.10f + 0.55f * t + 0.35f * d;
                    v = Math.min(v, floor);
                }
                depth[i] = Math.min(1f, Math.max(0f, v));
            }
        }
        float[] depthSmooth = boxBlurF1(boxBlurF1(depth, sw, sh, Math.max(2, sw / 60)), sw, sh, Math.max(2, sw / 60));

        // --- Three blur strengths of the background only (person weighted out), in a highlight-boosted space.
        float[] lin = new float[n * 4];
        for (int i = 0; i < n; i++) {
            int c = small[i];
            float wgt = 1f - Math.min(1f, Math.max(0f, (m[i] - 0.2f) / 0.5f));
            for (int k = 0; k < 3; k++) {
                float v = ((c >> (16 - 8 * k)) & 255) / 255f;
                lin[i * 4 + k] = v * v * v * wgt;
            }
            lin[i * 4 + 3] = wgt;
        }
        final float rMax = Math.max(sw, sh) / 140f * amount; // ~10 px at 1300 wide: soft but believable
        final int[][] levels = new int[3][];
        final float[] radii = {rMax * 0.30f, rMax * 0.62f, rMax};
        for (int L = 0; L < 3; L++) {
            // Three box passes give a smooth, round-looking blur.
            int r = Math.max(1, Math.round(radii[L] / 1.5f));
            float[] cur = lin;
            for (int p = 0; p < 3; p++) cur = boxBlurF(cur, sw, sh, r, 4);
            int[] out = new int[n];
            for (int i = 0; i < n; i++) {
                float wt = cur[i * 4 + 3];
                int c;
                if (wt < 0.02f) {
                    c = small[i]; // fully surrounded by the person: nothing behind to show
                } else {
                    int r8 = clamp((float) Math.cbrt(cur[i * 4] / wt));
                    int g8 = clamp((float) Math.cbrt(cur[i * 4 + 1] / wt));
                    int b8 = clamp((float) Math.cbrt(cur[i * 4 + 2] / wt));
                    c = 0xFF000000 | (r8 << 16) | (g8 << 8) | b8;
                }
                out[i] = c;
            }
            levels[L] = out;
        }

        // --- Put it together at full resolution.
        final int[] px = img.px;
        final float[] dS = depthSmooth;
        parallelRows(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                float fy = Math.min(sh - 1f, Math.max(0f, (y + 0.5f) / f - 0.5f));
                int ya = (int) fy, yb = Math.min(sh - 1, ya + 1);
                float ty = fy - ya;
                float my = Math.min(mh - 1f, Math.max(0f, (y + 0.5f) * mh / h - 0.5f));
                for (int x = 0, i = y * w; x < w; x++, i++) {
                    float mx = Math.min(mw - 1f, Math.max(0f, (x + 0.5f) * mw / w - 0.5f));
                    float conf = bilF(mask, mw, mh, mx, my);
                    float keep = Math.min(1f, Math.max(0f, (conf - 0.35f) / 0.30f));
                    keep = keep * keep * (3 - 2 * keep);
                    if (keep >= 0.999f) continue;
                    float fx = Math.min(sw - 1f, Math.max(0f, (x + 0.5f) / f - 0.5f));
                    int xa = (int) fx, xb = Math.min(sw - 1, xa + 1);
                    float tx = fx - xa;
                    float d = bilF(dS, sw, sh, fx, fy) * 3f; // 0 = sharp .. 3 = strongest blur
                    int bg;
                    if (d <= 1f) {
                        bg = lerpPx(px[i], bilPx(levels[0], sw, xa, xb, ya, yb, tx, ty), d);
                    } else if (d <= 2f) {
                        bg = lerpPx(bilPx(levels[0], sw, xa, xb, ya, yb, tx, ty), bilPx(levels[1], sw, xa, xb, ya, yb, tx, ty), d - 1f);
                    } else {
                        bg = lerpPx(bilPx(levels[1], sw, xa, xb, ya, yb, tx, ty), bilPx(levels[2], sw, xa, xb, ya, yb, tx, ty), d - 2f);
                    }
                    px[i] = lerpPx(bg, px[i], keep);
                }
            }
        });
    }

    private static float bilF(float[] a, int w, int h, float x, float y) {
        int xa = (int) x, ya = (int) y, xb = Math.min(w - 1, xa + 1), yb = Math.min(h - 1, ya + 1);
        float tx = x - xa, ty = y - ya;
        float top = a[ya * w + xa] + (a[ya * w + xb] - a[ya * w + xa]) * tx;
        float bot = a[yb * w + xa] + (a[yb * w + xb] - a[yb * w + xa]) * tx;
        return top + (bot - top) * ty;
    }

    private static int bilPx(int[] a, int sw, int xa, int xb, int ya, int yb, float tx, float ty) {
        int r = clamp(bil(a, sw, xa, xb, ya, yb, tx, ty, 16));
        int g = clamp(bil(a, sw, xa, xb, ya, yb, tx, ty, 8));
        int b = clamp(bil(a, sw, xa, xb, ya, yb, tx, ty, 0));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /** Approximate distance (in pixels) from each pixel to the nearest person pixel (two-pass chamfer). */
    private static float[] distanceFrom(float[] m, int w, int h) {
        final float INF = 1e9f, D1 = 1f, D2 = 1.4142f;
        float[] d = new float[w * h];
        for (int i = 0; i < d.length; i++) d[i] = m[i] > 0.5f ? 0 : INF;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int i = y * w + x;
            float v = d[i];
            if (x > 0) v = Math.min(v, d[i - 1] + D1);
            if (y > 0) {
                v = Math.min(v, d[i - w] + D1);
                if (x > 0) v = Math.min(v, d[i - w - 1] + D2);
                if (x < w - 1) v = Math.min(v, d[i - w + 1] + D2);
            }
            d[i] = v;
        }
        for (int y = h - 1; y >= 0; y--) for (int x = w - 1; x >= 0; x--) {
            int i = y * w + x;
            float v = d[i];
            if (x < w - 1) v = Math.min(v, d[i + 1] + D1);
            if (y < h - 1) {
                v = Math.min(v, d[i + w] + D1);
                if (x < w - 1) v = Math.min(v, d[i + w + 1] + D2);
                if (x > 0) v = Math.min(v, d[i + w - 1] + D2);
            }
            d[i] = v;
        }
        return d;
    }

    // ------------------------------------------------------------------ colours of one shot onto another

    /**
     * Gives {@code img} (the phone's own portrait shot) the tones and colours of {@code ref} (the same scene shot
     * the way this app normally does). Only overall colour is taken, so small hand movement between the shots is
     * fine. Returns false and changes nothing when the two pictures don't show the same scene.
     */
    static boolean matchColours(Img img, Img ref) throws Exception {
        final int tw = 96, th = Math.max(8, Math.round(96f * img.h / img.w));
        int[] a = boxBlur(resize(img, tw, th).px, tw, th, 1);
        int[] b = boxBlur(resize(ref, tw, th).px, tw, th, 1);

        // Line the two up (a few small pixels of hand movement) and check that it is the same scene.
        int bx = 0, by = 0;
        float bestC = -1;
        for (int dy = -6; dy <= 6; dy++) for (int dx = -6; dx <= 6; dx++) {
            float c = correlation(a, b, tw, th, dx, dy);
            if (c > bestC) { bestC = c; bx = dx; by = dy; }
        }
        if (bestC < 0.75f) return false;

        // The area both pictures share.
        int x0 = Math.max(0, -bx), x1 = Math.min(tw, tw - bx), y0 = Math.max(0, -by), y1 = Math.min(th, th - by);
        int n = (x1 - x0) * (y1 - y0);
        int[] pa = new int[n], pb = new int[n];
        for (int y = y0, i = 0; y < y1; y++) for (int x = x0; x < x1; x++, i++) {
            pa[i] = a[y * tw + x];
            pb[i] = b[(y + by) * tw + x + bx];
        }

        // One smooth curve per channel: exposure, contrast and white balance.
        final float[][] curve = new float[3][];
        for (int k = 0; k < 3; k++) curve[k] = matchCurve(pa, pb, 16 - 8 * k);

        // Then how colourful it is.
        double sa = 0, sb = 0;
        for (int i = 0; i < n; i++) {
            float r = curve[0][(pa[i] >> 16) & 255], g = curve[1][(pa[i] >> 8) & 255], bl = curve[2][pa[i] & 255];
            sa += Math.max(r, Math.max(g, bl)) - Math.min(r, Math.min(g, bl));
            int r2 = (pb[i] >> 16) & 255, g2 = (pb[i] >> 8) & 255, b2 = pb[i] & 255;
            sb += Math.max(r2, Math.max(g2, b2)) - Math.min(r2, Math.min(g2, b2));
        }
        final float sat = sa < n * 2.0 ? 1f : (float) Math.min(1.35, Math.max(0.7, sb / sa));

        final int[] px = img.px;
        final int w = img.w;
        parallelRows(img.h, (ya, yb) -> {
            for (int i = ya * w; i < yb * w; i++) {
                int c = px[i];
                float r = curve[0][(c >> 16) & 255], g = curve[1][(c >> 8) & 255], bl = curve[2][c & 255];
                float l = 0.2126f * r + 0.7152f * g + 0.0722f * bl;
                px[i] = 0xFF000000 | (clamp255(l + (r - l) * sat) << 16) | (clamp255(l + (g - l) * sat) << 8)
                        | clamp255(l + (bl - l) * sat);
            }
        });
        return true;
    }

    private static float correlation(int[] a, int[] b, int w, int h, int dx, int dy) {
        double sa = 0, sb = 0, aa = 0, bb = 0, ab = 0;
        int n = 0;
        for (int y = Math.max(0, -dy); y < Math.min(h, h - dy); y++) {
            for (int x = Math.max(0, -dx); x < Math.min(w, w - dx); x++) {
                double p = luma(a[y * w + x]), q = luma(b[(y + dy) * w + x + dx]);
                sa += p; sb += q; aa += p * p; bb += q * q; ab += p * q; n++;
            }
        }
        double va = aa - sa * sa / n, vb = bb - sb * sb / n;
        return va < 1 || vb < 1 ? 0 : (float) ((ab - sa * sb / n) / Math.sqrt(va * vb));
    }

    /** Smooth rising curve (0..255) that turns one channel's brightness distribution into the other's. */
    private static float[] matchCurve(int[] a, int[] b, int shift) {
        int n = a.length;
        int[] va = new int[n], vb = new int[n];
        for (int i = 0; i < n; i++) { va[i] = (a[i] >> shift) & 255; vb[i] = (b[i] >> shift) & 255; }
        java.util.Arrays.sort(va);
        java.util.Arrays.sort(vb);
        // Average change at each brightness level that occurs in the picture.
        float[] d = new float[256], wt = new float[256];
        for (int i = 0; i < n; i++) { d[va[i]] += vb[i] - va[i]; wt[va[i]]++; }
        wt[0] += n * 0.002f;       // black stays near black
        wt[255] += n * 0.002f;                // white stays near white
        float[] out = new float[256];
        for (int v = 0; v < 256; v++) {
            float s = 0, ws = 0;
            for (int u = 0; u < 256; u++) {
                float k = wt[u] == 0 ? 0 : (float) Math.exp(-(u - v) * (u - v) / (2f * 12 * 12)) + 1e-6f;
                s += d[u] * k;
                ws += wt[u] * k;
            }
            out[v] = v + s / ws;
        }
        // Keep it rising and gentle, so it can't cause banding.
        for (int v = 1; v < 256; v++) out[v] = Math.min(out[v - 1] + 2.5f, Math.max(out[v - 1] + 0.15f, out[v]));
        return out;
    }

    // ------------------------------------------------------------------ date stamp and frame

    // 7-segment digits: bits a,b,c,d,e,f,g
    private static final int[] SEG = {0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F};

    /** Orange 7-segment LCD date in the bottom-right corner, like 2000s point-and-shoots printed. */
    static void stamp(Img img, String text) {
        final int w = img.w, h = img.h;
        int H = Math.max(12, Math.round(Math.min(w, h) * 0.05f)); // digit height
        int W = Math.round(H * 0.56f), t = Math.max(2, Math.round(H * 0.17f)), gap = Math.round(H * 0.22f);
        int total = 0;
        for (char ch : text.toCharArray()) total += ch == ' ' ? gap * 2 : ch == '\'' ? t * 2 + gap : W + gap;
        int x0 = w - total - Math.round(H * 0.9f), y0 = h - H - Math.round(H * 0.8f);
        int pad = H;
        int bw = total + pad * 2, bh = H + pad * 2;
        float[] mask = new float[bw * bh];
        int cx = pad;
        for (char ch : text.toCharArray()) {
            if (ch == ' ') { cx += gap * 2; continue; }
            if (ch == '\'') { fillSlant(mask, bw, cx, pad, t, Math.round(H * 0.3f), H); cx += t * 2 + gap; continue; }
            if (ch < '0' || ch > '9') { cx += W + gap; continue; }
            int s = SEG[ch - '0'];
            int mid = pad + H / 2 - t / 2;
            if ((s & 1) != 0) fillSlant(mask, bw, cx + t, pad, W - 2 * t, t, H);                   // a
            if ((s & 2) != 0) fillSlant(mask, bw, cx + W - t, pad + t / 2, t, H / 2 - t / 2, H);   // b
            if ((s & 4) != 0) fillSlant(mask, bw, cx + W - t, mid + t, t, H / 2 - t, H);           // c
            if ((s & 8) != 0) fillSlant(mask, bw, cx + t, pad + H - t, W - 2 * t, t, H);           // d
            if ((s & 16) != 0) fillSlant(mask, bw, cx, mid + t, t, H / 2 - t, H);                  // e
            if ((s & 32) != 0) fillSlant(mask, bw, cx, pad + t / 2, t, H / 2 - t / 2, H);          // f
            if ((s & 64) != 0) fillSlant(mask, bw, cx + t, mid, W - 2 * t, t, H);                  // g
            cx += W + gap;
        }
        float[] glow = boxBlurF1(boxBlurF1(mask, bw, bh, Math.max(1, t)), bw, bh, Math.max(1, t));
        float[] core = boxBlurF1(mask, bw, bh, 1);
        for (int y = 0; y < bh; y++) {
            int iy = y0 - pad + y;
            if (iy < 0 || iy >= h) continue;
            for (int x = 0; x < bw; x++) {
                int ix = x0 - pad + x;
                if (ix < 0 || ix >= w) continue;
                float g = Math.min(1f, glow[y * bw + x] * 1.4f), c = core[y * bw + x];
                if (g <= 0.002f && c <= 0.002f) continue;
                int p = img.px[iy * w + ix];
                float r = ((p >> 16) & 255) / 255f, gg = ((p >> 8) & 255) / 255f, b = (p & 255) / 255f;
                // Glow: screen in a deep orange. Core: bright orange-yellow LED.
                r = 1 - (1 - r) * (1 - 1.00f * g * 0.85f);
                gg = 1 - (1 - gg) * (1 - 0.38f * g * 0.85f);
                b = 1 - (1 - b) * (1 - 0.08f * g * 0.85f);
                r = r + (1.00f - r) * c;
                gg = gg + (0.62f - gg) * c;
                b = b + (0.18f - b) * c;
                img.px[iy * w + ix] = 0xFF000000 | (clamp(r) << 16) | (clamp(gg) << 8) | clamp(b);
            }
        }
    }

    /** Filled rectangle leaning right like LCD digits. */
    private static void fillSlant(float[] m, int bw, int x, int y, int rw, int rh, int H) {
        int bh = m.length / bw;
        for (int yy = y; yy < y + rh; yy++) {
            if (yy < 0 || yy >= bh) continue;
            int off = Math.round((bh - yy) * 0.10f) - Math.round(bh * 0.05f);
            for (int xx = x; xx < x + rw; xx++) {
                int px = xx + off;
                if (px >= 0 && px < bw) m[yy * bw + px] = 1f;
            }
        }
    }

    private static Img cropSquare(Img img) {
        int s = Math.min(img.w, img.h);
        int ox = (img.w - s) / 2, oy = (img.h - s) / 2;
        int[] out = new int[s * s];
        for (int y = 0; y < s; y++) System.arraycopy(img.px, (y + oy) * img.w + ox, out, y * s, s);
        return new Img(out, s, s);
    }

    /** Polaroid 600 proportions: thin borders on three sides, a deep bottom border, cream-white paper. */
    private static Img polaroidFrame(Img img) {
        int s = img.w; // square image
        int side = Math.round(s * 0.060f), top = Math.round(s * 0.072f), bottom = Math.round(s * 0.300f);
        int W = s + side * 2, H = s + top + bottom;
        int[] out = new int[W * H];
        Random rnd = new Random(7);
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                // Paper: warm white with a faint texture and slightly darker towards the edges.
                float ex = Math.min(x, W - 1 - x) / (float) W, ey = Math.min(y, H - 1 - y) / (float) H;
                float edge = Math.min(1f, Math.min(ex, ey) * 30f);
                float n = (float) rnd.nextGaussian() * 0.006f;
                float r = 0.945f + n - (1 - edge) * 0.03f, g = 0.937f + n - (1 - edge) * 0.03f, b = 0.905f + n - (1 - edge) * 0.035f;
                out[y * W + x] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
            }
        }
        // The picture, with a slight shadow where it meets the paper.
        int sh = Math.max(1, s / 250);
        for (int y = 0; y < s; y++) {
            for (int x = 0; x < s; x++) {
                int p = img.px[y * s + x];
                int dEdge = Math.min(Math.min(x, s - 1 - x), Math.min(y, s - 1 - y));
                if (dEdge < sh * 3) {
                    float k = 0.82f + 0.18f * dEdge / (sh * 3f);
                    int r = Math.round(((p >> 16) & 255) * k), g = Math.round(((p >> 8) & 255) * k), b = Math.round((p & 255) * k);
                    p = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
                out[(y + top) * W + x + side] = p;
            }
        }
        return new Img(out, W, H);
    }

    // ------------------------------------------------------------------ helpers

    static Img resize(Img img, int nw, int nh) {
        int[] out = new int[nw * nh];
        float sx = img.w / (float) nw, sy = img.h / (float) nh;
        for (int y = 0; y < nh; y++) {
            int ya = (int) (y * sy), yb = Math.max(ya + 1, Math.min(img.h, (int) ((y + 1) * sy)));
            for (int x = 0; x < nw; x++) {
                int xa = (int) (x * sx), xb = Math.max(xa + 1, Math.min(img.w, (int) ((x + 1) * sx)));
                long r = 0, g = 0, b = 0;
                int n = 0;
                for (int yy = ya; yy < yb; yy++) for (int xx = xa; xx < xb; xx++) {
                    int c = img.px[yy * img.w + xx];
                    r += (c >> 16) & 255; g += (c >> 8) & 255; b += c & 255; n++;
                }
                out[y * nw + x] = 0xFF000000 | ((int) (r / n) << 16) | ((int) (g / n) << 8) | (int) (b / n);
            }
        }
        return new Img(out, nw, nh);
    }

    private static int[] downsample(int[] px, int w, int h, int f, int sw, int sh) {
        int[] out = new int[sw * sh];
        for (int y = 0; y < sh; y++) {
            for (int x = 0; x < sw; x++) {
                int r = 0, g = 0, b = 0, n = 0;
                for (int yy = y * f; yy < Math.min(h, y * f + f); yy++) {
                    for (int xx = x * f; xx < Math.min(w, x * f + f); xx++) {
                        int c = px[yy * w + xx];
                        r += (c >> 16) & 255; g += (c >> 8) & 255; b += c & 255; n++;
                    }
                }
                if (n == 0) n = 1;
                out[y * sw + x] = 0xFF000000 | ((r / n) << 16) | ((g / n) << 8) | (b / n);
            }
        }
        return out;
    }

    /** Separable box blur on ARGB pixels (in place on a copy; returns the result). */
    static int[] boxBlur(int[] px, int w, int h, int r) {
        if (r <= 0) return px;
        int[] tmp = new int[px.length];
        int div = 2 * r + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w, sr = 0, sg = 0, sb = 0;
            for (int i = -r; i <= r; i++) {
                int c = px[row + Math.min(w - 1, Math.max(0, i))];
                sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
            }
            for (int x = 0; x < w; x++) {
                tmp[row + x] = 0xFF000000 | ((sr / div) << 16) | ((sg / div) << 8) | (sb / div);
                int a = px[row + Math.max(0, x - r)], b = px[row + Math.min(w - 1, x + r + 1)];
                sr += ((b >> 16) & 255) - ((a >> 16) & 255);
                sg += ((b >> 8) & 255) - ((a >> 8) & 255);
                sb += (b & 255) - (a & 255);
            }
        }
        for (int x = 0; x < w; x++) {
            int sr = 0, sg = 0, sb = 0;
            for (int i = -r; i <= r; i++) {
                int c = tmp[Math.min(h - 1, Math.max(0, i)) * w + x];
                sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
            }
            for (int y = 0; y < h; y++) {
                px[y * w + x] = 0xFF000000 | ((sr / div) << 16) | ((sg / div) << 8) | (sb / div);
                int a = tmp[Math.max(0, y - r) * w + x], b = tmp[Math.min(h - 1, y + r + 1) * w + x];
                sr += ((b >> 16) & 255) - ((a >> 16) & 255);
                sg += ((b >> 8) & 255) - ((a >> 8) & 255);
                sb += (b & 255) - (a & 255);
            }
        }
        return px;
    }

    /** Box blur on interleaved float channels (nc per pixel). */
    private static float[] boxBlurF(float[] a, int w, int h, int r, int nc) {
        float[] tmp = new float[a.length], out = new float[a.length];
        float div = 2 * r + 1;
        for (int y = 0; y < h; y++) for (int k = 0; k < nc; k++) {
            float s = 0;
            for (int i = -r; i <= r; i++) s += a[(y * w + Math.min(w - 1, Math.max(0, i))) * nc + k];
            for (int x = 0; x < w; x++) {
                tmp[(y * w + x) * nc + k] = s / div;
                s += a[(y * w + Math.min(w - 1, x + r + 1)) * nc + k] - a[(y * w + Math.max(0, x - r)) * nc + k];
            }
        }
        for (int x = 0; x < w; x++) for (int k = 0; k < nc; k++) {
            float s = 0;
            for (int i = -r; i <= r; i++) s += tmp[(Math.min(h - 1, Math.max(0, i)) * w + x) * nc + k];
            for (int y = 0; y < h; y++) {
                out[(y * w + x) * nc + k] = s / div;
                s += tmp[(Math.min(h - 1, y + r + 1) * w + x) * nc + k] - tmp[(Math.max(0, y - r) * w + x) * nc + k];
            }
        }
        return out;
    }

    /** Box blur on a single float channel. */
    private static float[] boxBlurF1(float[] a, int w, int h, int r) {
        float[] tmp = new float[a.length], out = new float[a.length];
        float div = 2 * r + 1;
        for (int y = 0; y < h; y++) {
            float s = 0;
            for (int i = -r; i <= r; i++) s += a[y * w + Math.min(w - 1, Math.max(0, i))];
            for (int x = 0; x < w; x++) {
                tmp[y * w + x] = s / div;
                s += a[y * w + Math.min(w - 1, x + r + 1)] - a[y * w + Math.max(0, x - r)];
            }
        }
        for (int x = 0; x < w; x++) {
            float s = 0;
            for (int i = -r; i <= r; i++) s += tmp[Math.min(h - 1, Math.max(0, i)) * w + x];
            for (int y = 0; y < h; y++) {
                out[y * w + x] = s / div;
                s += tmp[Math.min(h - 1, y + r + 1) * w + x] - tmp[Math.max(0, y - r) * w + x];
            }
        }
        return out;
    }

    private static int lerpPx(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 255) + ((((b >> 16) & 255) - ((a >> 16) & 255)) * t));
        int g = Math.round(((a >> 8) & 255) + ((((b >> 8) & 255) - ((a >> 8) & 255)) * t));
        int bl = Math.round((a & 255) + (((b & 255) - (a & 255)) * t));
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private static int luma(int c) {
        return (299 * ((c >> 16) & 255) + 587 * ((c >> 8) & 255) + 114 * (c & 255)) / 1000;
    }

    interface Rows {
        void run(int y0, int y1);
    }

    static void parallelRows(int h, Rows job) throws Exception {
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

    static int clamp(float v) {
        return v <= 0 ? 0 : v >= 1 ? 255 : (int) (v * 255 + 0.5f);
    }

    private static int clamp255(float v) {
        return v <= 0 ? 0 : v >= 255 ? 255 : (int) (v + 0.5f);
    }
}
