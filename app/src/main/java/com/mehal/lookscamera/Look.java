package com.mehal.lookscamera;

import android.content.SharedPreferences;

/**
 * A photo style: how a picture is processed after it is taken (the phone's own sharpening is switched off).
 * The 13 values are the user's sliders (0 = no change; sharpness below 0 softens). On top of those, camera looks
 * (Leica, Polaroid, ...) have a fixed "character" — colour mixing, split toning, halation, flash fall-off, a frame —
 * that makes them look like that camera. The strength slider scales both.
 */
final class Look {
    static final String[] KEYS = {
            "exposure", "contrast", "highlights", "shadows", "saturation", "vibrance",
            "warmth", "tint", "fade", "sharpness", "glow", "vignette", "grain"};
    static final String[] LABELS = {
            "Brightness", "Contrast", "Highlights", "Shadows", "Saturation", "Vibrance",
            "Warmth", "Tint", "Faded blacks", "Sharpness (left = softer)", "Soft glow", "Vignette", "Grain"};
    static final int[] MIN = {-100, -100, -100, -100, -100, -100, -100, -100, 0, -100, 0, 0, 0};

    static final int FRAME_NONE = 0, FRAME_POLAROID = 1;

    final String id;
    final String name;
    final String about;
    final int[] v = new int[KEYS.length];
    final boolean mono;
    /** How strong the look is, 0-200 % (100 = as designed). */
    int strength = 100;

    // ---- camera character (fixed per look; scaled by strength) ----
    /** 3x3 colour mix, row-major (out.r = m0*r + m1*g + m2*b ...). Null = none. */
    float[] mix;
    /** Colour added to the shadows and to the highlights (split toning), in 0..1 units. */
    float[] shadowTint = {0, 0, 0}, highTint = {0, 0, 0};
    /** Highlight clipping like a small old sensor: 0 = none, 0.2 = everything above ~80 % goes to white. */
    float clip;
    /** Red-orange glow around bright lights (CineStill film has no anti-halation layer). */
    float halation;
    /** On-camera flash: bright centre, falling off to the edges. */
    float flash;
    /** Coloured blotchy noise of a small CCD sensor. */
    float chroma;
    /** Extra lens softness (cheap plastic lens), 0..1. */
    float soften;
    /** Re-save as a low-quality JPEG (0 = off), like the camera's own compression. */
    int jpeg;
    /** Longest side in pixels (0 = full resolution). */
    int maxSide;
    /** Orange date printed in the corner. */
    boolean stamp;
    int frame = FRAME_NONE;

    private Look(String id, String name, String about, boolean mono, int... values) {
        this.id = id;
        this.name = name;
        this.about = about;
        this.mono = mono;
        System.arraycopy(values, 0, v, 0, values.length);
    }

    Look copy() {
        Look l = new Look(id, name, about, mono);
        System.arraycopy(v, 0, l.v, 0, v.length);
        l.strength = strength;
        l.mix = mix == null ? null : mix.clone();
        l.shadowTint = shadowTint.clone();
        l.highTint = highTint.clone();
        l.clip = clip; l.halation = halation; l.flash = flash; l.chroma = chroma; l.soften = soften;
        l.jpeg = jpeg; l.maxSide = maxSide; l.stamp = stamp; l.frame = frame;
        return l;
    }

    /** The look with its strength applied: what actually gets used on photos and video. */
    Look effective() {
        Look l = copy();
        float k = strength / 100f;
        for (int i = 0; i < v.length; i++) {
            l.v[i] = Math.max(MIN[i], Math.min(100, Math.round(v[i] * k)));
        }
        if (mix != null) {
            for (int i = 0; i < 9; i++) {
                float id = (i % 4 == 0) ? 1 : 0;
                l.mix[i] = id + (mix[i] - id) * k;
            }
        }
        for (int i = 0; i < 3; i++) { l.shadowTint[i] = shadowTint[i] * k; l.highTint[i] = highTint[i] * k; }
        l.clip = Math.min(0.6f, clip * k);
        l.halation = halation * k;
        l.flash = Math.min(1f, flash * k);
        l.chroma = chroma * k;
        l.soften = Math.min(1f, soften * k);
        // Resolution, JPEG, date and frame are part of the camera: on whenever the look is on at all.
        if (k <= 0.01f) { l.jpeg = 0; l.maxSide = 0; l.stamp = false; l.frame = FRAME_NONE; }
        l.strength = 100;
        return l;
    }

    // ---- small builders for the presets ----
    private Look mix(float... m) { mix = m; return this; }
    private Look split(float sr, float sg, float sb, float hr, float hg, float hb) {
        shadowTint = new float[]{sr, sg, sb};
        highTint = new float[]{hr, hg, hb};
        return this;
    }
    private Look clip(float c) { clip = c; return this; }
    private Look halation(float h) { halation = h; return this; }
    private Look flash(float f) { flash = f; return this; }
    private Look chroma(float c) { chroma = c; return this; }
    private Look soften(float s) { soften = s; return this; }
    private Look jpeg(int q) { jpeg = q; return this; }
    private Look maxSide(int px) { maxSide = px; return this; }
    private Look stamp() { stamp = true; return this; }
    private Look frame(int f) { frame = f; return this; }

    //                      exp  con  hil  sha  sat  vib  wrm  tnt  fad  shp  glw  vig  grn
    static final Look[] PRESETS = {
            new Look("cinematic", "Cinematic", "True colours, a little darker, soft highlights with a subtle glow.", false,
                    -12, -4, -40, 6, -4, 0, 2, 0, 6, -15, 25, 15, 0),
            new Look("soft", "Soft", "Natural colours with soft, even light. Never harsh or over-sharp.", false,
                    -5, -12, -35, 12, 0, 0, 3, 0, 4, -25, 15, 5, 0),
            new Look("moody", "Moody", "Darker and quieter, deep but soft shadows, true colours.", false,
                    -24, 6, -45, -4, -12, 0, 0, 0, 8, -15, 20, 25, 0),
            new Look("natural", "Natural", "What the sensor saw: no sharpening, no adjustments.", false,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            new Look("dreamy", "Dreamy", "Soft and hazy with a gentle bloom around the light, airy shadows.", false,
                    -6, -18, -35, 14, -10, 6, 6, 3, 14, -45, 70, 12, 0),

            // ---- camera looks, matched against real photos from each camera ----
            new Look("leica", "Leica", "Leica M: deep rich blacks, dense colours, strong micro-contrast and a dark vignette.", false,
                    -6, 30, -20, -18, 4, 0, 4, 0, 0, 25, 0, 45, 4)
                    .mix(1.06f, -0.04f, -0.02f, -0.02f, 1.03f, -0.01f, -0.01f, -0.05f, 1.06f)
                    .split(0.00f, 0.00f, 0.010f, 0.012f, 0.006f, -0.006f),
            new Look("polaroid", "Polaroid", "Instant film: milky faded blacks, teal shadows, creamy yellow highlights, soft focus, white frame.", false,
                    6, -30, -30, 18, -20, 0, 6, 0, 40, -40, 30, 48, 6)
                    .mix(0.92f, 0.10f, -0.02f, 0.02f, 0.95f, 0.03f, -0.02f, 0.12f, 0.90f)
                    .split(-0.035f, 0.020f, 0.040f, 0.040f, 0.022f, -0.040f)
                    .clip(0.08f).soften(0.25f).frame(FRAME_POLAROID),
            new Look("portra", "Portra 400", "Kodak Portra 400 film: warm golden skin, soft low contrast, pastel colours, fine grain.", false,
                    6, -16, -40, 16, -10, 6, 10, 2, 14, -20, 12, 10, 14)
                    .mix(1.03f, 0.02f, -0.05f, 0.01f, 0.97f, 0.02f, -0.03f, 0.06f, 0.97f)
                    .split(0.012f, 0.006f, -0.006f, 0.020f, 0.010f, -0.016f),
            new Look("chrome", "Classic Chrome", "Fujifilm Classic Chrome: muted colours, hard shadows, cool teal-grey skies, brick-toned reds.", false,
                    -4, 18, -25, -14, -32, 0, -2, 0, 4, 5, 0, 12, 0)
                    .mix(0.96f, 0.06f, -0.02f, 0.00f, 0.98f, 0.02f, 0.00f, 0.10f, 0.90f)
                    .split(0.000f, 0.010f, 0.016f, 0.012f, 0.008f, -0.004f),
            new Look("cinestill", "CineStill 800T", "Night film: cool teal tones, warm lamps and a red glow (halation) around every bright light.", false,
                    2, 10, -30, 6, 4, 0, -14, -4, 8, -10, 0, 18, 18)
                    .mix(1.02f, -0.06f, 0.04f, -0.04f, 1.02f, 0.02f, -0.02f, 0.06f, 0.96f)
                    .split(-0.040f, 0.012f, 0.045f, 0.040f, 0.012f, -0.030f)
                    .halation(1.0f),
            new Look("disposable", "Disposable", "Throwaway film camera: on-camera flash, muddy cool shadows, heavy grain, soft plastic lens.", false,
                    10, 12, 0, 10, -16, 0, -10, -6, 22, -35, 0, 55, 34)
                    .mix(0.94f, 0.04f, 0.02f, 0.02f, 0.98f, 0.00f, 0.02f, 0.06f, 0.92f)
                    .split(-0.020f, 0.012f, 0.040f, 0.020f, 0.010f, -0.010f)
                    .flash(0.55f).soften(0.45f).clip(0.10f),
            new Look("digicam", "Old Digicam", "2000s CCD point-and-shoot: blown-out flash look, punchy reds, cool cast, crunchy JPEG, orange date.", false,
                    -4, 30, 0, -22, 30, 0, -12, 4, 0, 30, 0, 0, 30)
                    .mix(1.12f, -0.08f, -0.04f, -0.03f, 1.05f, -0.02f, 0.00f, -0.02f, 1.02f)
                    .split(0.000f, 0.000f, 0.030f, 0.000f, 0.005f, 0.020f)
                    .flash(0.55f).clip(0.12f).chroma(0.16f).soften(0.55f).jpeg(34).maxSide(1800).stamp(),
            new Look("mono", "Mono", "Soft black and white with gentle contrast.", true,
                    -8, 12, -30, 6, 0, 0, 0, 0, 8, -10, 20, 15, 10),
    };

    static Look preset(String id) {
        for (Look l : PRESETS) if (l.id.equals(id)) return l;
        return PRESETS[0];
    }

    /** The preset with the user's saved tweaks on top. */
    static Look load(SharedPreferences p, String id) {
        Look l = preset(id).copy();
        for (int i = 0; i < KEYS.length; i++) l.v[i] = p.getInt(l.id + "." + KEYS[i], l.v[i]);
        l.strength = p.getInt(l.id + ".strength", 100);
        return l;
    }

    void save(SharedPreferences p) {
        SharedPreferences.Editor e = p.edit();
        for (int i = 0; i < KEYS.length; i++) e.putInt(id + "." + KEYS[i], v[i]);
        e.putInt(id + ".strength", strength);
        e.apply();
    }

    static void reset(SharedPreferences p, String id) {
        SharedPreferences.Editor e = p.edit();
        for (String k : KEYS) e.remove(id + "." + k);
        e.remove(id + ".strength");
        e.apply();
    }

    float f(int i) {
        return v[i] / 100f;
    }
}
