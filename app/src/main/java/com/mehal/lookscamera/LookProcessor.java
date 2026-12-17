package com.mehal.lookscamera;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.camera.core.CameraEffect;
import androidx.camera.core.SurfaceOutput;
import androidx.camera.core.SurfaceProcessor;
import androidx.camera.core.SurfaceRequest;
import androidx.core.util.Consumer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Runs every camera frame through the current {@link Look} on the GPU, for the viewfinder and for video.
 * Same steps as {@link Processor}: tone curve, colour, glow, softening, fade, vignette, grain.
 */
final class LookProcessor implements SurfaceProcessor, SurfaceTexture.OnFrameAvailableListener {

    /** Hooks the processor into CameraX for the given outputs (PREVIEW and/or VIDEO_CAPTURE). */
    static final class Effect extends CameraEffect {
        Effect(LookProcessor p, int targets, Consumer<Throwable> onError) {
            super(targets, p.executor, p, onError);
        }
    }

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private final HandlerThread thread = new HandlerThread("LookGL");
    private final Handler gl;
    final Executor executor;

    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLConfig cfg;
    private EGLSurface pbuf = EGL14.EGL_NO_SURFACE;
    private boolean ready, released;

    private int mainProg, downProg, curveTex;
    private FloatBuffer quad;

    private SurfaceTexture input;
    private int inputTex;
    private int inW = 1920, inH = 1080;

    private static final class Out {
        EGLSurface egl;
        int w, h, fbo, fboTex, fw, fh;
    }

    private final Map<SurfaceOutput, Out> outs = new HashMap<>();
    private final float[] stM = new float[16], m = new float[16];

    private volatile Look look;
    private volatile boolean denoise = true;
    private volatile boolean curveDirty = true;
    private long frames;

    LookProcessor() {
        thread.start();
        gl = new Handler(thread.getLooper());
        executor = gl::post;
        gl.post(() -> {
            try {
                initGl();
                ready = true;
            } catch (Throwable t) {
                ready = false;
            }
        });
    }

    boolean isReady() {
        return ready;
    }

    void setDenoise(boolean on) {
        denoise = on;
    }

    void setLook(Look l) {
        look = l.copy();
        curveDirty = true;
    }

    // ---------------- CameraX ----------------

    @Override
    public void onInputSurface(@NonNull SurfaceRequest request) {
        if (!ready || released) {
            request.willNotProvideSurface();
            return;
        }
        makeCurrent(pbuf);
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        int tex = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        SurfaceTexture st = new SurfaceTexture(tex);
        inW = request.getResolution().getWidth();
        inH = request.getResolution().getHeight();
        st.setDefaultBufferSize(inW, inH);
        Surface surface = new Surface(st);
        st.setOnFrameAvailableListener(this, gl);
        input = st;
        inputTex = tex;
        request.provideSurface(surface, executor, result -> {
            st.setOnFrameAvailableListener(null);
            st.release();
            surface.release();
            makeCurrent(pbuf);
            GLES20.glDeleteTextures(1, new int[]{tex}, 0);
            if (input == st) input = null;
        });
    }

    @Override
    public void onOutputSurface(@NonNull SurfaceOutput output) {
        if (!ready || released) {
            output.close();
            return;
        }
        Surface s = output.getSurface(executor, ev -> {
            Out o = outs.remove(output);
            if (o != null) destroyOut(o);
            output.close();
        });
        EGLSurface es = EGL14.eglCreateWindowSurface(dpy, cfg, s, new int[]{EGL14.EGL_NONE}, 0);
        if (es == null || es == EGL14.EGL_NO_SURFACE) {
            output.close();
            return;
        }
        Out o = new Out();
        o.egl = es;
        o.w = output.getSize().getWidth();
        o.h = output.getSize().getHeight();
        outs.put(output, o);
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        if (released || st != input) return;
        makeCurrent(pbuf);
        try {
            st.updateTexImage();
        } catch (Exception e) {
            return;
        }
        st.getTransformMatrix(stM);
        long ts = st.getTimestamp();
        Look l = look;
        if (l == null || outs.isEmpty()) return;
        if (curveDirty) uploadCurve(l);
        frames++;
        for (Map.Entry<SurfaceOutput, Out> e : outs.entrySet()) {
            try {
                draw(e.getKey(), e.getValue(), l, ts);
            } catch (Exception ignored) {
            }
        }
    }

    void release() {
        gl.post(() -> {
            released = true;
            for (Map.Entry<SurfaceOutput, Out> e : outs.entrySet()) {
                destroyOut(e.getValue());
                e.getKey().close();
            }
            outs.clear();
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (pbuf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, pbuf);
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                EGL14.eglTerminate(dpy);
            }
            thread.quitSafely();
        });
    }

    // ---------------- drawing ----------------

    private void draw(SurfaceOutput so, Out o, Look l, long ts) {
        so.updateTransformMatrix(m, stM);
        makeCurrent(o.egl);

        float glow = 0.55f * l.f(10);
        float hal = l.halation;
        if (glow > 0 || hal > 0) {
            ensureFbo(o);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, o.fbo);
            GLES20.glViewport(0, 0, o.fw, o.fh);
            GLES20.glUseProgram(downProg);
            bindInput(downProg);
            GLES20.glUniformMatrix4fv(loc(downProg, "uTex"), 1, false, m, 0);
            GLES20.glUniform2f(loc(downProg, "uPx"), 1f / o.fw, 1f / o.fh);
            drawQuad(downProg);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }

        GLES20.glViewport(0, 0, o.w, o.h);
        int p = mainProg;
        GLES20.glUseProgram(p);
        bindInput(p);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, curveTex);
        GLES20.glUniform1i(loc(p, "sCurve"), 1);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, (glow > 0 || hal > 0) ? o.fboTex : curveTex);
        GLES20.glUniform1i(loc(p, "sSmall"), 2);

        GLES20.glUniformMatrix4fv(loc(p, "uTex"), 1, false, m, 0);
        // Softening/sharpening works on input pixels, so measure one input pixel in output space.
        GLES20.glUniform2f(loc(p, "uPx"), 1.5f / Math.max(1, o.w), 1.5f / Math.max(1, o.h));
        GLES20.glUniform2f(loc(p, "uSmallPx"), o.fw > 0 ? 1.5f / o.fw : 0, o.fh > 0 ? 1.5f / o.fh : 0);

        float wrm = l.f(6), tnt = l.f(7);
        boolean mono = l.mono;
        GLES20.glUniform1f(loc(p, "uExp"), (float) Math.pow(2, l.f(0)) * Engine.BRIGHT);
        GLES20.glUniform1f(loc(p, "uSat"), 1 + l.f(4));
        GLES20.glUniform1f(loc(p, "uVib"), l.f(5));
        GLES20.glUniform3f(loc(p, "uGain"), mono ? 1 : 1 + 0.10f * wrm, mono ? 1 : 1 - 0.08f * tnt, mono ? 1 : 1 - 0.10f * wrm);
        GLES20.glUniform1f(loc(p, "uFade"), 0.10f * l.f(8));
        float s = l.f(9);
        GLES20.glUniform1f(loc(p, "uSharp"), s > 0 ? 1.2f * s : s);
        GLES20.glUniform1f(loc(p, "uGlow"), glow);
        GLES20.glUniform1f(loc(p, "uVig"), 0.55f * l.f(11));
        GLES20.glUniform1f(loc(p, "uGrain"), 0.06f * l.f(12));
        GLES20.glUniform1f(loc(p, "uMono"), mono ? 1 : 0);
        GLES20.glUniform1f(loc(p, "uDenoise"), denoise ? 1 : 0);
        GLES20.glUniform1f(loc(p, "uTime"), (frames % 997) * 0.37f);
        float[] x = l.mix != null && !mono ? l.mix : new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        // GL wants column-major: pass the transpose of our row-major matrix.
        GLES20.glUniformMatrix3fv(loc(p, "uMix"), 1, false, new float[]{x[0], x[3], x[6], x[1], x[4], x[7], x[2], x[5], x[8]}, 0);
        GLES20.glUniform3f(loc(p, "uShT"), l.shadowTint[0] * 4, l.shadowTint[1] * 4, l.shadowTint[2] * 4);
        GLES20.glUniform3f(loc(p, "uHiT"), l.highTint[0] * 4, l.highTint[1] * 4, l.highTint[2] * 4);
        GLES20.glUniform1f(loc(p, "uClip"), l.clip > 0 ? 1f / (1f - l.clip) : 1f);
        GLES20.glUniform1f(loc(p, "uFlash"), l.flash);
        GLES20.glUniform1f(loc(p, "uHal"), hal);
        GLES20.glUniform1f(loc(p, "uChroma"), l.chroma);
        drawQuad(p);

        EGLExt.eglPresentationTimeANDROID(dpy, o.egl, ts);
        EGL14.eglSwapBuffers(dpy, o.egl);
    }

    private void bindInput(int prog) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTex);
        GLES20.glUniform1i(loc(prog, "sTex"), 0);
    }

    private void drawQuad(int prog) {
        int a = GLES20.glGetAttribLocation(prog, "aPos");
        GLES20.glEnableVertexAttribArray(a);
        quad.position(0);
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(a);
    }

    private void ensureFbo(Out o) {
        int fw = Math.max(8, o.w / 16), fh = Math.max(8, o.h / 16);
        if (o.fbo != 0 && o.fw == fw && o.fh == fh) return;
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        o.fboTex = t[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, o.fboTex);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, fw, fh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        texParams();
        GLES20.glGenFramebuffers(1, t, 0);
        o.fbo = t[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, o.fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, o.fboTex, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        o.fw = fw;
        o.fh = fh;
    }

    private void destroyOut(Out o) {
        makeCurrent(pbuf);
        if (o.fbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{o.fbo}, 0);
        if (o.fboTex != 0) GLES20.glDeleteTextures(1, new int[]{o.fboTex}, 0);
        if (o.egl != null) EGL14.eglDestroySurface(dpy, o.egl);
    }

    private void uploadCurve(Look l) {
        curveDirty = false;
        float[] t = Processor.toneCurve(l);
        ByteBuffer b = ByteBuffer.allocateDirect(t.length);
        for (float v : t) b.put((byte) Math.round(Math.min(1f, Math.max(0f, v)) * 255));
        b.position(0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, curveTex);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, t.length, 1, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, b);
    }

    // ---------------- setup ----------------

    private void initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw new RuntimeException("egl init");
        int[] attr = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE};
        EGLConfig[] cs = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(dpy, attr, 0, cs, 0, 1, n, 0) || n[0] == 0) throw new RuntimeException("egl config");
        cfg = cs[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        pbuf = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        makeCurrent(pbuf);

        mainProg = program(VERTEX, MAIN);
        downProg = program(VERTEX, DOWN);
        float[] v = {-1, -1, 1, -1, -1, 1, 1, 1};
        quad = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(v).position(0);

        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        curveTex = t[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, curveTex);
        texParams();
    }

    private static void texParams() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private void makeCurrent(EGLSurface s) {
        EGL14.eglMakeCurrent(dpy, s, s, ctx);
    }

    private final Map<String, Integer> locs = new HashMap<>();

    private int loc(int prog, String name) {
        String k = prog + name;
        Integer v = locs.get(k);
        if (v == null) {
            v = GLES20.glGetUniformLocation(prog, name);
            locs.put(k, v);
        }
        return v;
    }

    private static int program(String vs, String fs) {
        int v = shader(GLES20.GL_VERTEX_SHADER, vs), f = shader(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("link: " + GLES20.glGetProgramInfoLog(p));
        return p;
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private static final String VERTEX =
            "attribute vec2 aPos;\n" +
            "varying vec2 vPos;\n" +
            "void main() {\n" +
            "  vPos = aPos * 0.5 + 0.5;\n" +
            "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
            "}\n";

    /** Small blurred copy of the frame for the glow (9 samples per small pixel, so it doesn't flicker). */
    private static final String DOWN =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "uniform mat4 uTex;\n" +
            "uniform vec2 uPx;\n" +
            "varying vec2 vPos;\n" +
            "void main() {\n" +
            "  vec3 c = vec3(0.0);\n" +
            "  for (int i = -1; i <= 1; i++) for (int j = -1; j <= 1; j++) {\n" +
            "    vec2 p = vPos + vec2(float(i), float(j)) * uPx * 0.33;\n" +
            "    c += texture2D(sTex, (uTex * vec4(p, 0.0, 1.0)).xy).rgb;\n" +
            "  }\n" +
            "  gl_FragColor = vec4(c / 9.0, 1.0);\n" +
            "}\n";

    private static final String MAIN =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "uniform sampler2D sCurve;\n" +
            "uniform sampler2D sSmall;\n" +
            "uniform mat4 uTex;\n" +
            "uniform vec2 uPx, uSmallPx;\n" +
            "uniform vec3 uGain;\n" +
            "uniform float uExp, uSat, uVib, uFade, uSharp, uGlow, uVig, uGrain, uMono, uTime, uDenoise;\n" +
            "uniform mat3 uMix;\n" +
            "uniform vec3 uShT, uHiT;\n" +
            "uniform float uClip, uFlash, uHal, uChroma;\n" +
            "varying vec2 vPos;\n" +
            "const vec3 LUM = vec3(0.2126, 0.7152, 0.0722);\n" +
            "vec3 tap(vec2 p) { return texture2D(sTex, (uTex * vec4(p, 0.0, 1.0)).xy).rgb; }\n" +
            "vec3 grade(vec3 c, float gain) {\n" +
            "  c = max(c, 0.0) * uExp * gain;\n" +
            "  float l = dot(c, LUM);\n" +
            "  float nl = texture2D(sCurve, vec2(clamp(l, 0.0, 1.0) * (1023.0 / 1024.0) + 0.5 / 1024.0, 0.5)).r;\n" +
            "  c *= (l > 0.002) ? nl / l : 1.0;\n" +
            "  l = nl;\n" +
            "  c *= uClip; l *= uClip;\n" +
            "  if (uMono > 0.5) return vec3(l);\n" +
            "  float mx = max(c.r, max(c.g, c.b)), mn = min(c.r, min(c.g, c.b));\n" +
            "  float s = mx > 0.0 ? (mx - mn) / mx : 0.0;\n" +
            "  float amt = uSat * (1.0 + uVib * 0.7 * (1.0 - s));\n" +
            "  c = (uMix * (vec3(l) + (c - vec3(l)) * amt)) * uGain;\n" +
            "  float ll = clamp(l, 0.0, 1.0);\n" +
            "  return c + uShT * (1.0 - ll) * (1.0 - ll) + uHiT * ll * ll;\n" +
            "}\n" +
            "void main() {\n" +
            "  vec3 c = tap(vPos);\n" +
            "  if (uDenoise > 0.5) {\n" +
            "    vec2 a = uPx * 1.4, b2 = uPx * 3.5;\n" +
            "    vec3 n0 = tap(vPos + vec2(a.x, 0.0)), n1 = tap(vPos - vec2(a.x, 0.0));\n" +
            "    vec3 n2 = tap(vPos + vec2(0.0, a.y)), n3 = tap(vPos - vec2(0.0, a.y));\n" +
            "    float lc = dot(c, LUM);\n" +
            "    float d0 = (dot(n0, LUM) - lc) * 28.0, d1 = (dot(n1, LUM) - lc) * 28.0;\n" +
            "    float d2 = (dot(n2, LUM) - lc) * 28.0, d3 = (dot(n3, LUM) - lc) * 28.0;\n" +
            "    float w0 = exp(-d0 * d0), w1 = exp(-d1 * d1);\n" +
            "    float w2 = exp(-d2 * d2), w3 = exp(-d3 * d3);\n" +
            "    float L = (lc + dot(n0, LUM) * w0 + dot(n1, LUM) * w1 + dot(n2, LUM) * w2 + dot(n3, LUM) * w3) / (1.0 + w0 + w1 + w2 + w3);\n" +
            "    vec3 wide = (c + n0 + n1 + n2 + n3 + tap(vPos + vec2(b2.x, b2.y)) + tap(vPos - vec2(b2.x, b2.y))\n" +
            "               + tap(vPos + vec2(b2.x, -b2.y)) + tap(vPos - vec2(b2.x, -b2.y))) / 9.0;\n" +
            "    c = vec3(L) + (wide - vec3(dot(wide, LUM)));\n" +
            "  }\n" +
            "  if (uSharp != 0.0) {\n" +
            "    vec3 n = (tap(vPos + vec2(uPx.x, 0.0)) + tap(vPos - vec2(uPx.x, 0.0))\n" +
            "            + tap(vPos + vec2(0.0, uPx.y)) + tap(vPos - vec2(0.0, uPx.y))) * 0.25;\n" +
            "    c = c + uSharp * (c - n);\n" +
            "  }\n" +
            "  float fl = 1.0;\n" +
            "  if (uFlash > 0.0) { vec2 q = vPos - 0.5; fl = (1.0 + 0.12 * uFlash) * (1.0 - 0.85 * uFlash * sqrt(dot(q, q) * 2.0)); }\n" +
            "  c = clamp(grade(c, fl), 0.0, 1.0);\n" +
            "  if (uGlow > 0.0 || uHal > 0.0) {\n" +
            "    vec3 b = vec3(0.0);\n" +
            "    for (int i = -1; i <= 1; i++) for (int j = -1; j <= 1; j++)\n" +
            "      b += texture2D(sSmall, vPos + vec2(float(i), float(j)) * uSmallPx * 1.6).rgb;\n" +
            "    b = clamp(grade(b / 9.0, fl), 0.0, 1.0);\n" +
            "    if (uHal > 0.0) {\n" +
            "      float hv = min(1.0, clamp((dot(b, LUM) - 0.58) / 0.30, 0.0, 1.0) * uHal * 1.6);\n" +
            "      c = 1.0 - (1.0 - c) * (1.0 - hv * vec3(0.95, 0.28, 0.10));\n" +
            "    }\n" +
            "  }\n" +
            "  if (uGlow > 0.0) {\n" +
            "    vec3 b = vec3(0.0);\n" +
            "    for (int i = -1; i <= 1; i++) for (int j = -1; j <= 1; j++)\n" +
            "      b += texture2D(sSmall, vPos + vec2(float(i), float(j)) * uSmallPx).rgb;\n" +
            "    b = clamp(grade(b / 9.0, fl), 0.0, 1.0);\n" +
            "    float t = clamp((dot(b, LUM) - 0.45) / 0.55, 0.0, 1.0);\n" +
            "    float w = uGlow * t * t * (3.0 - 2.0 * t);\n" +
            "    c = 1.0 - (1.0 - c) * (1.0 - b * w);\n" +
            "  }\n" +
            "  if (uFade > 0.0) c = uFade + c * (1.0 - uFade);\n" +
            "  if (uVig > 0.0) {\n" +
            "    vec2 d = vPos - 0.5;\n" +
            "    float dd = dot(d, d) * 2.0;\n" +
            "    c *= 1.0 - uVig * dd * dd * 1.4;\n" +
            "  }\n" +
            "  if (uGrain > 0.0) {\n" +
            "    float r = fract(sin(dot(vPos * 1000.0 + uTime, vec2(12.9898, 78.233))) * 43758.5453);\n" +
            "    c += (r - 0.5) * uGrain * 2.5;\n" +
            "  }\n" +
            "  if (uChroma > 0.0) {\n" +
            "    vec2 cell = floor(gl_FragCoord.xy / 3.0) + uTime;\n" +
            "    float n1 = fract(sin(dot(cell, vec2(12.9898, 78.233))) * 43758.5453);\n" +
            "    float n2 = fract(sin(dot(cell, vec2(39.3468, 11.135))) * 24634.6345);\n" +
            "    float sh = 1.2 - min(1.0, dot(c, LUM));\n" +
            "    c += vec3(n1 - 0.5, (n1 + n2 - 1.0) * 0.25, n2 - 0.5) * uChroma * sh;\n" +
            "  }\n" +
            "  gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);\n" +
            "}\n";
}
