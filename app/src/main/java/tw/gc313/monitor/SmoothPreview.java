package tw.gc313.monitor;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.TextureView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

// The preview is created in code with the negotiated capture size and listener.
@SuppressLint("ViewConstructor")
final class SmoothPreview extends TextureView implements TextureView.SurfaceTextureListener {
    interface Listener {
        void inputReady(SmoothPreview view, SurfaceTexture input);
        void inputDestroyed(SmoothPreview view);
        void frameDrawn(SmoothPreview view);
        void failed(SmoothPreview view);
    }

    private static final String VERTEX_SHADER = """
        attribute vec2 position;
        varying highp vec2 uv;
        void main() {
            gl_Position = vec4(position, 0.0, 1.0);
            uv = position * 0.5 + 0.5;
        }
        """;

    private static final String FRAGMENT_SHADER = """
        #extension GL_OES_EGL_image_external : require
        precision highp float;
        varying vec2 uv;
        uniform samplerExternalOES frame;
        uniform mat4 transform;
        uniform vec2 sourceSize;
        uniform bool upscale;

        vec4 sampleFrame(vec2 coord) {
            return texture2D(frame, (transform * vec4(coord, 0.0, 1.0)).xy);
        }

        vec4 texel(vec2 index) {
            return sampleFrame((clamp(index, vec2(0.0), sourceSize - 1.0) + 0.5) / sourceSize);
        }

        // Bound Catmull–Rom to the adjacent samples to avoid halos around text.
        vec4 cubic(vec4 a, vec4 b, vec4 c, vec4 d, float t) {
            vec4 first = 0.5 * (c - a);
            vec4 second = a - 2.5 * b + 2.0 * c - 0.5 * d;
            vec4 third = 0.5 * (d - a) + 1.5 * (b - c);
            return clamp(b + t * (first + t * (second + t * third)), min(b, c), max(b, c));
        }

        vec4 row(vec2 origin, float x) {
            return cubic(texel(origin - vec2(1.0, 0.0)), texel(origin),
                texel(origin + vec2(1.0, 0.0)), texel(origin + vec2(2.0, 0.0)), x);
        }

        void main() {
            if (!upscale) {
                gl_FragColor = vec4(sampleFrame(uv).rgb, 1.0);
                return;
            }
            vec2 pixel = uv * sourceSize - 0.5;
            vec2 origin = floor(pixel);
            vec2 t = pixel - origin;
            vec4 a = row(origin - vec2(0.0, 1.0), t.x);
            vec4 b = row(origin, t.x);
            vec4 c = row(origin + vec2(0.0, 1.0), t.x);
            vec4 d = row(origin + vec2(0.0, 2.0), t.x);
            gl_FragColor = vec4(cubic(a, b, c, d, t.y).rgb, 1.0);
        }
        """;

    private final Listener listener;
    private final int sourceWidth;
    private final int sourceHeight;
    private Renderer renderer;

    SmoothPreview(Context context, int width, int height, Listener listener) {
        super(context);
        sourceWidth = width;
        sourceHeight = height;
        this.listener = listener;
        setSurfaceTextureListener(this);
    }

    boolean matchesSource(int width, int height) {
        return sourceWidth == width && sourceHeight == height;
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture output, int width, int height) {
        renderer = new Renderer(output);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture output, int width, int height) {
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture output) {
        Renderer closing = renderer;
        renderer = null;
        listener.inputDestroyed(this);
        if (closing == null) return true;
        closing.close();
        return false; // EGL releases the window before releasing its SurfaceTexture.
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture output) {
        listener.frameDrawn(this);
    }

    private final class Renderer {
        private final SurfaceTexture output;
        private final HandlerThread thread = new HandlerThread("SmoothPreview");
        private final Handler gl;
        private final FloatBuffer quad = ByteBuffer.allocateDirect(8 * Float.BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1});
        private final float[] matrix = new float[16];
        private final int[] size = new int[2];

        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface window = EGL14.EGL_NO_SURFACE;
        private SurfaceTexture input;
        private int transform;
        private int upscale;
        private boolean failed;

        Renderer(SurfaceTexture output) {
            this.output = output;
            thread.start();
            gl = new Handler(thread.getLooper());
            gl.post(this::initialize);
        }

        private void initialize() {
            try {
                display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
                requireEgl(EGL14.eglInitialize(display, null, 0, null, 0), "initialize");
                int[] attributes = {
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE
                };
                EGLConfig[] configs = new EGLConfig[1];
                requireEgl(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, size, 0)
                    && size[0] > 0, "choose config");
                context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
                requireEgl(context != EGL14.EGL_NO_CONTEXT, "create context");
                window = EGL14.eglCreateWindowSurface(display, configs[0], output,
                    new int[]{EGL14.EGL_NONE}, 0);
                requireEgl(window != EGL14.EGL_NO_SURFACE, "create window");
                requireEgl(EGL14.eglMakeCurrent(display, window, window, context), "make current");

                int program = GLES20.glCreateProgram();
                int vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
                int fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
                GLES20.glAttachShader(program, vertex);
                GLES20.glAttachShader(program, fragment);
                GLES20.glLinkProgram(program);
                GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, size, 0);
                if (size[0] == 0) throw new IllegalStateException(GLES20.glGetProgramInfoLog(program));
                GLES20.glDeleteShader(vertex);
                GLES20.glDeleteShader(fragment);
                GLES20.glUseProgram(program);
                int position = GLES20.glGetAttribLocation(program, "position");
                quad.rewind();
                GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, quad);
                GLES20.glEnableVertexAttribArray(position);
                transform = GLES20.glGetUniformLocation(program, "transform");
                upscale = GLES20.glGetUniformLocation(program, "upscale");
                GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "sourceSize"), sourceWidth, sourceHeight);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "frame"), 0);

                int target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
                GLES20.glGenTextures(1, size, 0);
                GLES20.glBindTexture(target, size[0]);
                GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                SurfaceTexture source = new SurfaceTexture(size[0]);
                input = source;
                source.setDefaultBufferSize(sourceWidth, sourceHeight);
                source.setOnFrameAvailableListener(this::draw, gl);
                post(() -> {
                    if (renderer == this) listener.inputReady(SmoothPreview.this, source);
                });
            } catch (RuntimeException error) {
                fail(error);
            }
        }

        private void draw(SurfaceTexture source) {
            if (failed || input != source) return;
            try {
                source.updateTexImage();
                source.getTransformMatrix(matrix);
                requireEgl(EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0)
                    && EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 1), "query window");
                int width = size[0];
                int height = size[1];
                if (width == 0 || height == 0) return;
                GLES20.glViewport(0, 0, width, height);
                GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0);
                boolean enlarge = width >= sourceWidth && height >= sourceHeight
                    && (width > sourceWidth || height > sourceHeight);
                GLES20.glUniform1i(upscale, enlarge ? 1 : 0);
                // A full-screen strip replaces every pixel of the window on each frame.
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                int glError = GLES20.glGetError();
                if (glError != GLES20.GL_NO_ERROR) {
                    throw new IllegalStateException("draw failed: 0x" + Integer.toHexString(glError));
                }
                requireEgl(EGL14.eglSwapBuffers(display, window), "present frame");
            } catch (RuntimeException error) {
                fail(error);
            }
        }

        private void fail(RuntimeException error) {
            failed = true;
            Log.w("SmoothPreview", "GPU preview failed", error);
            post(() -> {
                if (renderer == this) listener.failed(SmoothPreview.this);
            });
        }

        void close() {
            gl.post(() -> {
                if (input != null) {
                    input.setOnFrameAvailableListener(null);
                    input.release();
                    input = null;
                }
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
                    if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                    EGL14.eglTerminate(display);
                }
                output.release();
                thread.quitSafely();
            });
        }
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) throw new IllegalStateException(GLES20.glGetShaderInfoLog(shader));
        return shader;
    }

    private static void requireEgl(boolean success, String operation) {
        if (!success) {
            throw new IllegalStateException(operation + " failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
    }
}
