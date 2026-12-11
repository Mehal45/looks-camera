package com.mehal.lookscamera;

import android.content.SharedPreferences;

/**
 * A photo style: how a picture is processed after it is taken (the phone's own sharpening is switched off).
 * Values are sliders; 0 = no change. Sharpness below 0 softens.
 */
final class Look {
    static final String[] KEYS = {
            "exposure", "contrast", "highlights", "shadows", "saturation", "vibrance",
            "warmth", "tint", "fade", "sharpness", "glow", "vignette", "grain"};
    static final String[] LABELS = {
            "Brightness", "Contrast", "Highlights", "Shadows", "Saturation", "Vibrance",
            "Warmth", "Tint", "Faded blacks", "Sharpness (left = softer)", "Soft glow", "Vignette", "Grain"};
    static final int[] MIN = {-100, -100, -100, -100, -100, -100, -100, -100, 0, -100, 0, 0, 0};

    final String id;
    final String name;
    final String about;
    final int[] v = new int[KEYS.length];
    final boolean mono;
    /** Old digital camera: lower resolution and an orange date stamp on photos. */
    final boolean digicam;
    /** How strong the look is, 0-200 % (100 = as designed). */
    int strength = 100;

    private Look(String id, String name, String about, boolean mono, int... values) {
        this.id = id;
        this.name = name;
        this.about = about;
        this.mono = mono;
        this.digicam = id.equals("digicam");
        System.arraycopy(values, 0, v, 0, values.length);
    }

    Look copy() {
        Look l = new Look(id, name, about, mono);
        System.arraycopy(v, 0, l.v, 0, v.length);
        l.strength = strength;
        return l;
    }

    /** The look with its strength applied: what actually gets used on photos and video. */
    Look effective() {
        Look l = copy();
        for (int i = 0; i < v.length; i++) {
            l.v[i] = Math.max(MIN[i], Math.min(100, Math.round(v[i] * strength / 100f)));
        }
        l.strength = 100;
        return l;
    }

    // Presets: realistic colours; the "cinematic" part is soft lighting, highlight roll-off and a subtle glow.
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
            new Look("digicam", "Old Digicam", "Late-90s digital camera: harsh contrast, cool cast, crunchy detail, noise and a date stamp.", false,
                    4, 22, 10, -10, 12, 0, -6, -4, 0, 45, 0, 10, 25),
            new Look("film", "Film", "Gently faded, slightly warm, fine grain, soft highlights.", false,
                    -8, -8, -30, 8, -8, 0, 8, 0, 14, -15, 18, 15, 18),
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
        for (int i = 0; i < KEYS.length; i++) l.v[i] = p.getInt(id + "." + KEYS[i], l.v[i]);
        l.strength = p.getInt(id + ".strength", 100);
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
