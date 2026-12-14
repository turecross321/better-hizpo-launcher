package dev.hizpo.launcher;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Zero-copy OpenGL ES 2.0 renderer for the rear-view camera.
 *
 * The camera writes directly into a hardware-backed {@link SurfaceTexture} bound to
 * {@code GL_TEXTURE_EXTERNAL_OES}, avoiding NV21 CPU copies and {@code glTexSubImage2D} uploads.
 * Each frame can be probed via a tiny 16x18 offscreen FBO (1 GPU tile) for signal-loss detection
 * before deciding whether to draw/swap onto the display surface or hold the previous good frame.
 *
 * The video is always rendered with exact {@code FIT_CENTER} aspect ratio (never stretched, never
 * cropped) centered over a clean matte background. All GL calls run on one dedicated thread.
 */
class CameraPicture {
    private static final String TAG = "206HomeCam";

    static final int PROBE_W = 16;
    static final int PROBE_H = 18;

    private static final String VERTEX =
            "attribute vec2 at;\n"
            + "uniform mat4 stMatrix;\n"
            + "varying vec2 uv;\n"
            + "void main() {\n"
            + "  vec2 raw = (at + 1.0) * 0.5;\n"
            + "  uv = (stMatrix * vec4(raw, 0.0, 1.0)).xy;\n"
            + "  gl_Position = vec4(at, 0.0, 1.0);\n"
            + "}\n";

    private static final String FRAGMENT =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\n"
            + "varying vec2 uv;\n"
            + "uniform samplerExternalOES camTex;\n"
            + "void main() {\n"
            + "  gl_FragColor = texture2D(camTex, uv);\n"
            + "}\n";

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;

    private int program;
    private int stMatrixLoc = -1;
    private int oesTexture;
    private int probeTexture;
    private int probeFbo;
    private boolean probeReady;

    private final FloatBuffer corners = ByteBuffer.allocateDirect(32)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final float[] stMatrix = new float[16];
    private final int[] eglSize = new int[2];
    private final int[] fitRect = new int[4];

    private int surfaceW, surfaceH;
    private int srcW, srcH;
    private float bgR = 13f / 255f, bgG = 15f / 255f, bgB = 18f / 255f;
    private boolean hasFrame;
    private boolean hasDrawnFrame;
    private boolean lastFrameValid;

    CameraPicture() {
        Matrix.setIdentityM(stMatrix, 0);
    }

    /**
     * Computes exact {@code FIT_CENTER} integer rectangle {@code [left, top, width, height]}
     * in top-left view coordinates. Never stretches and never crops.
     */
    static void computeFitRect(int srcW, int srcH, int dstW, int dstH, int[] out) {
        if (dstW <= 0 || dstH <= 0) {
            out[0] = 0;
            out[1] = 0;
            out[2] = 0;
            out[3] = 0;
            return;
        }
        if (srcW <= 0 || srcH <= 0) {
            out[0] = 0;
            out[1] = 0;
            out[2] = dstW;
            out[3] = dstH;
            return;
        }
        long lhs = (long) srcW * dstH;
        long rhs = (long) dstW * srcH;
        int fitW, fitH;
        if (lhs >= rhs) {
            fitW = dstW;
            fitH = Math.max(1, (int) Math.round((double) dstW * srcH / srcW));
            if (fitH > dstH) fitH = dstH;
        } else {
            fitH = dstH;
            fitW = Math.max(1, (int) Math.round((double) dstH * srcW / srcH));
            if (fitW > dstW) fitW = dstW;
        }
        out[0] = (dstW - fitW) / 2;
        out[1] = (dstH - fitH) / 2;
        out[2] = fitW;
        out[3] = fitH;
    }

    void attach(Surface window, int w, int h) {
        if (context == EGL14.EGL_NO_CONTEXT) setUp();
        if (context == EGL14.EGL_NO_CONTEXT || config == null) return;
        detach();
        surface = EGL14.eglCreateWindowSurface(display, config, window, new int[]{EGL14.EGL_NONE}, 0);
        if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
            surface = EGL14.EGL_NO_SURFACE;
            Log.w(TAG, "eglCreateWindowSurface failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            return;
        }
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            Log.w(TAG, "eglMakeCurrent failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            EGL14.eglDestroySurface(display, surface);
            surface = EGL14.EGL_NO_SURFACE;
            return;
        }
        // Let SurfaceFlinger pace presentation at 60 Hz VSync without blocking the camera thread.
        EGL14.eglSwapInterval(display, 0);
        surfaceW = w;
        surfaceH = h;
        if (program == 0) build();
        clearSurface();
    }

    void detach() {
        hasFrame = false;
        hasDrawnFrame = false;
        lastFrameValid = false;
        surfaceW = 0;
        surfaceH = 0;
        if (surface == EGL14.EGL_NO_SURFACE) return;
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, surface);
        surface = EGL14.EGL_NO_SURFACE;
    }

    boolean attached() {
        return surface != EGL14.EGL_NO_SURFACE && program != 0;
    }

    int oesTexture() {
        return oesTexture;
    }

    void setSourceSize(int w, int h) {
        srcW = w;
        srcH = h;
    }

    void setBackground(int argb) {
        bgR = ((argb >> 16) & 0xff) / 255f;
        bgG = ((argb >> 8) & 0xff) / 255f;
        bgB = (argb & 0xff) / 255f;
    }

    void resetFrameState() {
        hasFrame = false;
        hasDrawnFrame = false;
        lastFrameValid = false;
    }

    void resize(int w, int h) {
        surfaceW = w;
        surfaceH = h;
        if (!attached()) return;
        if (hasFrame && lastFrameValid) {
            drawCurrentFrame(true);
        } else if (!hasDrawnFrame) {
            clearSurface();
        }
    }

    /** Pulls the latest hardware buffer into the OES texture (zero copy) and updates its transform. */
    boolean latchFrame(SurfaceTexture st) {
        if (!attached() || st == null) return false;
        try {
            st.updateTexImage();
            st.getTransformMatrix(stMatrix);
            hasFrame = true;
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "updateTexImage failed", e);
            return false;
        }
    }

    /**
     * Renders the latched OES frame into the tiny 16x18 FBO (1 PowerVR tile) and reads back
     * 288 RGBA pixels into {@code rgbaOut} (capacity >= 16*18*4). Zero allocations.
     */
    boolean probe(ByteBuffer rgbaOut) {
        if (!attached() || !probeReady || !hasFrame) return false;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, probeFbo);
        GLES20.glViewport(0, 0, PROBE_W, PROBE_H);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glUniformMatrix4fv(stMatrixLoc, 1, false, stMatrix, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        rgbaOut.clear();
        GLES20.glReadPixels(0, 0, PROBE_W, PROBE_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgbaOut);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        return true;
    }

    /** Draws the latched OES frame onto the display surface with exact FIT_CENTER framing. */
    void drawCurrentFrame(boolean validSignal) {
        if (!attached() || !hasFrame) return;
        ensureSurfaceSize();
        if (surfaceW <= 0 || surfaceH <= 0) return;

        computeFitRect(srcW, srcH, surfaceW, surfaceH, fitRect);
        int glY = surfaceH - fitRect[1] - fitRect[3];

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        // Full-surface clear fills letterbox/pillarbox bars AND lets TBDR skip tile load from RAM.
        GLES20.glClearColor(bgR, bgG, bgB, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glViewport(fitRect[0], glY, fitRect[2], fitRect[3]);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glUniformMatrix4fv(stMatrixLoc, 1, false, stMatrix, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        EGL14.eglSwapBuffers(display, surface);
        hasDrawnFrame = true;
        lastFrameValid = validSignal;
    }

    void markLastFrameInvalid() {
        lastFrameValid = false;
    }

    void clearSurface() {
        if (surface == EGL14.EGL_NO_SURFACE) return;
        ensureSurfaceSize();
        if (surfaceW <= 0 || surfaceH <= 0) return;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, surfaceW, surfaceH);
        GLES20.glClearColor(bgR, bgG, bgB, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        EGL14.eglSwapBuffers(display, surface);
    }

    void release() {
        if (context == EGL14.EGL_NO_CONTEXT) return;
        if (surface != EGL14.EGL_NO_SURFACE) {
            if (probeFbo != 0) {
                GLES20.glDeleteFramebuffers(1, new int[]{probeFbo}, 0);
                probeFbo = 0;
            }
            if (probeTexture != 0) {
                GLES20.glDeleteTextures(1, new int[]{probeTexture}, 0);
                probeTexture = 0;
            }
            if (oesTexture != 0) {
                GLES20.glDeleteTextures(1, new int[]{oesTexture}, 0);
                oesTexture = 0;
            }
            if (program != 0) {
                GLES20.glDeleteProgram(program);
                program = 0;
            }
        }
        probeReady = false;
        detach();
        EGL14.eglDestroyContext(display, context);
        context = EGL14.EGL_NO_CONTEXT;
        // Do not call eglTerminate on EGL_DEFAULT_DISPLAY: shared with Filament and HWUI.
    }

    private void ensureSurfaceSize() {
        if (surfaceW > 0 && surfaceH > 0) return;
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, eglSize, 0);
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, eglSize, 1);
        surfaceW = eglSize[0];
        surfaceH = eglSize[1];
    }

    private void setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) return;
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return;
        EGLConfig[] found = new EGLConfig[1];
        int[] num = new int[1];
        EGL14.eglChooseConfig(display, new int[]{
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
        }, 0, found, 0, 1, num, 0);
        if (num[0] <= 0 || found[0] == null) return;
        config = found[0];
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
    }

    private void build() {
        int vs = shader(GLES20.GL_VERTEX_SHADER, VERTEX);
        int fs = shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT);
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            Log.w(TAG, "Camera shader link failed: " + GLES20.glGetProgramInfoLog(prog));
            GLES20.glDeleteProgram(prog);
            return;
        }
        program = prog;
        GLES20.glUseProgram(program);
        stMatrixLoc = GLES20.glGetUniformLocation(program, "stMatrix");
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "camTex"), 0);

        corners.clear();
        corners.put(new float[]{-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f}).position(0);
        int at = GLES20.glGetAttribLocation(program, "at");
        GLES20.glEnableVertexAttribArray(at);
        GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, corners);

        int[] tex = new int[2];
        GLES20.glGenTextures(2, tex, 0);
        oesTexture = tex[0];
        probeTexture = tex[1];

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, probeTexture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, PROBE_W, PROBE_H, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);

        int[] fbo = new int[1];
        GLES20.glGenFramebuffers(1, fbo, 0);
        probeFbo = fbo[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, probeFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, probeTexture, 0);
        probeReady = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    private static int shader(int type, String source) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, source);
        GLES20.glCompileShader(s);
        return s;
    }
}
