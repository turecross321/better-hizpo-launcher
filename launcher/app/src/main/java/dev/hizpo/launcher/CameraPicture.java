package dev.hizpo.launcher;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Draws the camera's NV21 frames onto a surface. A frame that is not drawn leaves the one before on
 * screen. All calls from one thread.
 */
class CameraPicture {
    private static final String VERTEX = "attribute vec2 at; varying vec2 uv;"
            + "void main() { uv = vec2(at.x + 1.0, 1.0 - at.y) * 0.5; gl_Position = vec4(at, 0.0, 1.0); }";
    // Video range YUV; the chroma bytes come V first
    private static final String FRAGMENT = "precision mediump float; varying vec2 uv; uniform sampler2D luma, chroma;"
            + "void main() { float l = 1.164 * max(texture2D(luma, uv).r - 0.0627, 0.0);"
            + " vec2 c = texture2D(chroma, uv).ra - 0.502;"
            + " gl_FragColor = vec4(l + 1.596 * c.x, l - 0.813 * c.x - 0.391 * c.y, l + 2.018 * c.y, 1.0); }";

    private EGLDisplay display;
    private EGLContext context;
    private EGLConfig config;
    private EGLSurface surface;
    private final int[] textures = new int[3]; // luma, chroma, and one the camera is made to fill
    private final FloatBuffer corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private int width, height;
    // The frame is handed to GL from memory of our own: from a Java array it crashes this Android
    private ByteBuffer frame;

    void attach(Surface window) {
        if (context == null) setUp();
        detach();
        surface = EGL14.eglCreateWindowSurface(display, config, window, new int[]{EGL14.EGL_NONE}, 0);
        EGL14.eglMakeCurrent(display, surface, surface, context);
        if (textures[0] == 0) build();
    }

    void detach() {
        if (surface == null) return;
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, surface);
        surface = null;
    }

    boolean attached() {
        return surface != null;
    }

    int spareTexture() {
        return textures[2];
    }

    void draw(byte[] yuv, int w, int h) {
        if (surface == null) return;
        boolean resized = w != width || h != height;
        width = w;
        height = h;
        if (frame == null || frame.capacity() != yuv.length) frame = ByteBuffer.allocateDirect(yuv.length);
        frame.clear();
        frame.put(yuv);
        frame.position(0);
        upload(0, GLES20.GL_LUMINANCE, w, h, frame, resized);
        frame.position(w * h);
        upload(1, GLES20.GL_LUMINANCE_ALPHA, w / 2, h / 2, frame, resized);
        int[] size = new int[2];
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, size, 0);
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, size, 1);
        GLES20.glViewport(0, 0, size[0], size[1]);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        EGL14.eglSwapBuffers(display, surface);
    }

    void release() {
        if (context == null) return;
        detach();
        EGL14.eglDestroyContext(display, context);
        context = null;
    }

    private void upload(int unit, int format, int w, int h, ByteBuffer data, boolean resized) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[unit]);
        if (resized) GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, format, w, h, 0, format, GLES20.GL_UNSIGNED_BYTE, data);
        else GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w, h, format, GLES20.GL_UNSIGNED_BYTE, data);
    }

    private void setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        EGL14.eglInitialize(display, new int[2], 0, new int[2], 1);
        EGLConfig[] found = new EGLConfig[1];
        EGL14.eglChooseConfig(display, new int[]{EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE},
                0, found, 0, 1, new int[1], 0);
        config = found[0];
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
    }

    private void build() {
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
        GLES20.glLinkProgram(program);
        GLES20.glUseProgram(program);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "luma"), 0);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "chroma"), 1);
        corners.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        int at = GLES20.glGetAttribLocation(program, "at");
        GLES20.glEnableVertexAttribArray(at);
        GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, corners);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLES20.glGenTextures(3, textures, 0);
        for (int i = 0; i < 2; i++) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }
    }

    private static int shader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        return shader;
    }
}
