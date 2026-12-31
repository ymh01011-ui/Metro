package code.name.monkey.retromusic.views

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.RenderNode
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Experimental Android 12 version of the lens: the page under the pill is drawn into a
 * [SurfaceTexture] and an OpenGL ES shader bends it, the same maths as the AGSL one.
 *
 * The picture reaches the screen a frame or two after the page did. [offset] is how far the
 * shader shifts it to make up for that while the page scrolls.
 */
@SuppressLint("ViewConstructor")
class GlassGlView(context: Context, private val onFailed: () -> Unit) :
    TextureView(context), TextureView.SurfaceTextureListener {

    /** Everything one output frame needs, in screen px unless said otherwise. */
    class Frame {
        var inputWidth = 1
        var inputHeight = 1
        var down = 1f
        var marginX = 0f
        var marginY = 0f
        var radius = 0f
        var band = 0f
        var shift = 0f
        var offset = 0f
        var film = 0

        fun copy(from: Frame) {
            inputWidth = from.inputWidth
            inputHeight = from.inputHeight
            down = from.down
            marginX = from.marginX
            marginY = from.marginY
            radius = from.radius
            band = from.band
            shift = from.shift
            offset = from.offset
            film = from.film
        }
    }

    private val thread = HandlerThread("metro-glass-gl").apply { start() }
    private val handler = Handler(thread.looper)

    // GL thread only
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texture = 0
    @Volatile
    private var input: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)
    private val frame = Frame()
    private var hasInput = false
    private var outputWidth = 1
    private var outputHeight = 1

    /** where the page is drawn to; null until OpenGL is up */
    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var released = false

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    val ready get() = surface != null

    /** Draws [node] (the already blurred page) as the next input. UI thread. */
    @RequiresApi(Build.VERSION_CODES.S)
    fun capture(node: RenderNode, next: Frame): Boolean {
        val target = surface ?: return false
        val buffer = input ?: return false
        return try {
            buffer.setDefaultBufferSize(next.inputWidth, next.inputHeight)
            // queued before the picture, so it is in place when the picture arrives
            val copy = Frame().also { it.copy(next) }
            handler.post { frame.copy(copy) }
            val canvas = target.lockHardwareCanvas()
            try {
                canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR)
                canvas.drawRenderNode(node)
            } finally {
                target.unlockCanvasAndPost(canvas)
            }
            true
        } catch (e: Exception) {
            fail(e)
            false
        }
    }

    /** Draws the last input again, shifted by [offset]. UI thread. */
    fun redraw(offset: Float) {
        handler.post {
            frame.offset = offset
            render()
        }
    }

    override fun onSurfaceTextureAvailable(output: SurfaceTexture, width: Int, height: Int) {
        handler.post {
            outputWidth = width
            outputHeight = height
            try {
                start(output)
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    override fun onSurfaceTextureSizeChanged(output: SurfaceTexture, width: Int, height: Int) {
        handler.post {
            outputWidth = width
            outputHeight = height
            render()
        }
    }

    override fun onSurfaceTextureDestroyed(output: SurfaceTexture): Boolean {
        surface = null
        handler.post {
            stop()
            output.release()
        }
        // after release() the thread is gone, so the view has to free it itself
        return released
    }

    override fun onSurfaceTextureUpdated(output: SurfaceTexture) = Unit

    fun release() {
        released = true
        surface = null
        handler.post {
            stop()
            thread.quitSafely()
        }
    }

    private fun fail(e: Exception) {
        Log.w("GlassGl", "OpenGL glass failed, going back to rings", e)
        surface = null
        post { if (!released) onFailed() }
    }

    private fun start(output: SurfaceTexture) {
        stop()
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val wanted = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        check(EGL14.eglChooseConfig(eglDisplay, wanted, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "eglChooseConfig"
        }
        eglContext = EGL14.eglCreateContext(
            eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, configs[0], output, intArrayOf(EGL14.EGL_NONE), 0
        )
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent" }

        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, VERTEX))
        GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { GLES20.glGetProgramInfoLog(program) }

        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        texture = names[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        for ((key, value) in listOf(
            GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE,
            GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE,
        )) GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, key, value)

        val buffer = SurfaceTexture(texture)
        buffer.setOnFrameAvailableListener({
            try {
                it.updateTexImage()
                it.getTransformMatrix(texMatrix)
                hasInput = true
                render()
            } catch (e: Exception) {
                fail(e)
            }
        }, handler)
        input = buffer
        hasInput = false
        if (!released) surface = Surface(buffer)
        post { (parent as? android.view.View)?.invalidate() }
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { GLES20.glGetShaderInfoLog(shader) }
        return shader
    }

    private fun render() {
        if (!hasInput || eglSurface == EGL14.EGL_NO_SURFACE) return
        GLES20.glViewport(0, 0, outputWidth, outputHeight)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)

        fun at(name: String) = GLES20.glGetUniformLocation(program, name)
        GLES20.glUniformMatrix4fv(at("matrix"), 1, false, texMatrix, 0)
        GLES20.glUniform2f(at("size"), outputWidth.toFloat(), outputHeight.toFloat())
        GLES20.glUniform2f(at("inputSize"), frame.inputWidth * frame.down, frame.inputHeight * frame.down)
        GLES20.glUniform2f(at("margin"), frame.marginX, frame.marginY + frame.offset)
        GLES20.glUniform1f(at("radius"), frame.radius)
        GLES20.glUniform1f(at("band"), frame.band.coerceAtLeast(1f))
        GLES20.glUniform1f(at("shift"), frame.shift)
        GLES20.glUniform4f(
            at("film"),
            (frame.film shr 16 and 0xff) / 255f,
            (frame.film shr 8 and 0xff) / 255f,
            (frame.film and 0xff) / 255f,
            (frame.film ushr 24) / 255f
        )

        val position = GLES20.glGetAttribLocation(program, "position")
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun stop() {
        surface?.release()
        surface = null
        input?.release()
        input = null
        hasInput = false
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
    }

    private companion object {
        val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply {
                put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
                position(0)
            }

        const val VERTEX = """
            attribute vec2 position;
            void main() { gl_Position = vec4(position, 0.0, 1.0); }
        """

        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES page;
            uniform mat4 matrix;
            uniform vec2 size;
            uniform vec2 inputSize;
            uniform vec2 margin;
            uniform float radius;
            uniform float band;
            uniform float shift;
            uniform vec4 film;

            vec4 read(vec2 p) {
                vec2 uv = (p + margin) / inputSize;
                return texture2D(page, (matrix * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy);
            }

            void main() {
                vec2 p = vec2(gl_FragCoord.x, size.y - gl_FragCoord.y);
                vec2 halfSize = size * 0.5;
                vec2 local = p - halfSize;
                vec2 q = abs(local) - halfSize + vec2(radius);
                vec2 corner = max(q, vec2(0.0));
                float inside = radius - length(corner) - min(max(q.x, q.y), 0.0);
                vec4 colour;
                if (inside >= band) {
                    colour = read(p);
                } else {
                    vec2 normal = q.x > 0.0 && q.y > 0.0 ? normalize(corner)
                        : (q.x > q.y ? vec2(1.0, 0.0) : vec2(0.0, 1.0));
                    vec2 direction = normalize(normal * sign(local) + normalize(local + 0.001));
                    float x = 1.0 - max(inside, 0.0) / band;
                    vec2 bend = -direction * (shift * (1.0 - sqrt(max(1.0 - x * x, 0.0))));
                    // the colours split a little towards the corners, as in the reference
                    vec2 split = bend * 0.18 * (local.x * local.y) / (halfSize.x * halfSize.y);
                    vec4 middle = read(p + bend);
                    colour = vec4(
                        read(p + bend + split).r, middle.g, read(p + bend - split).b, middle.a
                    );
                }
                gl_FragColor = vec4(mix(colour.rgb, film.rgb, film.a), 1.0);
            }
        """
    }
}
