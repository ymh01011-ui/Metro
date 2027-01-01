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
 * Android 12 version of the lens: the page under the pill is drawn into a
 * [SurfaceTexture] and an OpenGL ES shader bends it, the same maths as the AGSL one.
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
        var film = 0
        var density = 1f

        fun copy(from: Frame) {
            inputWidth = from.inputWidth
            inputHeight = from.inputHeight
            down = from.down
            marginX = from.marginX
            marginY = from.marginY
            radius = from.radius
            band = from.band
            shift = from.shift
            film = from.film
            density = from.density
        }
    }

    private val handler = sharedHandler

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
        return false
    }

    override fun onSurfaceTextureUpdated(output: SurfaceTexture) = Unit

    fun release() {
        released = true
        surface = null
        handler.post { stop() }
    }

    private fun fail(e: Exception) {
        Log.w("GlassGl", "OpenGL glass failed, going back to plain blur", e)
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
                // other glasses share this thread, so take the context back first
                if (it !== input || !current()) return@setOnFrameAvailableListener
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
        if (!hasInput || eglSurface == EGL14.EGL_NO_SURFACE || !current()) return
        GLES20.glViewport(0, 0, outputWidth, outputHeight)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)

        fun at(name: String) = GLES20.glGetUniformLocation(program, name)
        GLES20.glUniformMatrix4fv(at("matrix"), 1, false, texMatrix, 0)
        GLES20.glUniform2f(at("size"), outputWidth.toFloat(), outputHeight.toFloat())
        GLES20.glUniform2f(at("inputSize"), frame.inputWidth * frame.down, frame.inputHeight * frame.down)
        GLES20.glUniform2f(at("margin"), frame.marginX, frame.marginY)
        GLES20.glUniform1f(at("radius"), frame.radius)
        GLES20.glUniform1f(at("band"), frame.band.coerceAtLeast(1f))
        GLES20.glUniform1f(at("shift"), frame.shift)
        GLES20.glUniform1f(at("density"), frame.density)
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

    private fun current() = eglSurface != EGL14.EGL_NO_SURFACE &&
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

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
        val sharedHandler by lazy {
            Handler(HandlerThread("metro-glass-gl").apply { start() }.looper)
        }

        val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply {
                put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
                position(0)
            }

        const val VERTEX = """
            attribute vec2 position;
            void main() { gl_Position = vec4(position, 0.0, 1.0); }
        """

        // Refraction and the place of the highlights follow Liquid Glass Studio (MIT, Charles
        // Yin), the body of the edge follows Liquid-Glass-Android (MIT, pandadog).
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
            uniform float density;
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
                vec2 normal = (q.x > 0.0 && q.y > 0.0 ? normalize(corner)
                    : (q.x > q.y ? vec2(1.0, 0.0) : vec2(0.0, 1.0))) * sign(local + 0.001);
                float small = min(size.x, size.y);

                // Snell's law through a rounded edge, refraction index 1.4
                float thickness = max(min(band * 0.83, small * 0.45), 1.0);
                float x = clamp(1.0 - inside / thickness, 0.0, 1.0);
                float entry = asin(x * x);
                float bend = tan(entry - asin(sin(entry) / 1.4));
                vec2 offset = -normal * (bend * min(shift * 2.0, small * 0.75));
                vec3 colour = vec3(
                    read(p + offset * (1.0 - 0.12 * bend)).r,
                    read(p + offset).g,
                    read(p + offset * (1.0 + 0.12 * bend)).b
                );
                colour = mix(colour, film.rgb, film.a);

                // the light: strongest on the top edge, then the bottom one
                float d = max(inside, 0.0) / density;
                float lit = normal.y * normal.y * (normal.y < 0.0 ? 1.0 : 0.8);
                float shade = pow(clamp(1.0 - d / 14.0, 0.0, 1.0), 1.5);
                colour *= 1.0 - shade *
                    (0.10 + 0.16 * max(normal.y, 0.0) + 0.08 * abs(normal.x));
                float fresnel = pow(clamp(1.2 - d * 0.185, 0.0, 1.0), 5.0);
                colour = mix(colour, vec3(1.0), fresnel * (0.04 + 0.1 * lit));
                float hair = clamp(1.0 - abs(d - 1.0) / 1.6, 0.0, 1.0);
                float glow = clamp((d - 1.0) / 2.0, 0.0, 1.0) *
                    pow(clamp(1.0 - (d - 3.0) / 7.0, 0.0, 1.0), 1.5);
                colour += hair * (0.10 + 0.75 * lit) + glow * 0.16 * lit;
                colour *= 1.0 - (1.0 - smoothstep(0.4, 1.4, d)) * 0.45 * (1.0 - lit) * abs(normal.x);
                gl_FragColor = vec4(colour, 1.0);
            }
        """
    }
}
