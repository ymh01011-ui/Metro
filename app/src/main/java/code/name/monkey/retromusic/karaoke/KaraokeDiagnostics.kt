package code.name.monkey.retromusic.karaoke

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegateFactory
import org.tensorflow.lite.gpu.GpuDelegateFactory.Options.GpuBackend
import java.io.File
import java.util.Locale

/**
 * Tries the big karaoke model on the GPU in several set-ups and shows everything that happened in
 * a full screen window. The report is also written to a file as it grows, so a crash inside the
 * GPU driver still leaves it to be read the next time the window is opened.
 */
object KaraokeDiagnostics {

    private const val TAG = "KaraokeDiag"
    private const val END = "== finished =="

    @Volatile private var running = false
    private val report = StringBuilder()
    private var view: TextView? = null

    fun show(context: Context) {
        val app = context.applicationContext
        val file = File(app.filesDir, "karaoke-diag.txt")
        val text = TextView(context).apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextColor(-0x1)
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(24, 24, 24, 96)
        }
        val dialog = Dialog(context, android.R.style.Theme_Material_NoActionBar)
        fun button(label: String, action: () -> Unit) = Button(context).apply {
            this.text = label
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val buttons = LinearLayout(context).apply {
            addView(button("Copy") {
                val clipboard =
                    context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("karaoke", text.text))
                Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
            })
            addView(button("Run again") { start(app, file) })
            addView(button("Close") { dialog.dismiss() })
        }
        dialog.setContentView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(buttons, LinearLayout.LayoutParams(-1, -2))
            addView(ScrollView(context).apply { addView(text) }, LinearLayout.LayoutParams(-1, -1))
        })
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog.setOnDismissListener { view = null }
        dialog.show()
        view = text

        val saved = if (file.exists()) file.readText() else ""
        when {
            running -> text.text = synchronized(report) { report.toString() }
            // the last run never finished: the app died inside it, so show where
            saved.isNotEmpty() && !saved.contains(END) ->
                text.text = "The last test stopped the app. Its report:\n\n$saved"
            else -> start(app, file)
        }
    }

    private fun start(context: Context, file: File) {
        if (running) return
        running = true
        synchronized(report) { report.setLength(0) }
        file.delete()
        Thread({
            try {
                run(context, file)
            } catch (e: Throwable) {
                line(file, "Test failed:\n" + trace(e))
            } finally {
                line(file, END)
                running = false
            }
        }, "karaoke-diag").start()
    }

    private fun line(file: File, text: String) {
        val all = synchronized(report) { report.appendLine(text).toString() }
        runCatching { file.appendText(text + "\n") }
        view?.let { shown -> shown.post { shown.text = all } }
    }

    private fun trace(e: Throwable): String = generateSequence(e) { it.cause }.joinToString("\n") {
        "  ${it.javaClass.name}: ${it.message}\n" +
            it.stackTrace.take(4).joinToString("\n") { frame -> "    at $frame" }
    }

    private fun run(context: Context, file: File) {
        line(file, "== phone ==")
        line(file, "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        line(file, "board ${Build.BOARD}, hardware ${Build.HARDWARE}, abi ${Build.SUPPORTED_ABIS.joinToString()}")
        line(file, "TensorFlow Lite ${org.tensorflow.lite.TensorFlowLite.runtimeVersion()}")
        line(file, "\n== graphics ==")
        line(file, attempt { glInfo() })
        line(file, openClInfo())
        line(file, "GPU delegate listed as supported: " + attempt {
            CompatibilityList().use { it.isDelegateSupportedOnThisDevice.toString() }
        })

        line(file, "\n== model ==")
        line(file, "getting the big model (15 MB if not here yet)...")
        val files = KaraokeModel.QUALITY.fetch(context, {}) {}
        val probe = FloatArray(MdxModel.SIZE) { ((it * 7919) % 1000) / 500f - 1f }
        val expected = FloatArray(MdxModel.SIZE)
        line(file, "running it on the CPU to have the right answer (slow)...")
        var started = System.nanoTime()
        MdxModel.Engine(files, gpu = false).use { it.run(probe, expected) }
        line(file, "CPU: " + speed(started))

        val trials = listOf<Pair<String, () -> GpuDelegateFactory.Options?>>(
            "TensorFlow Lite's own default" to { null },
            "OpenCL, full precision" to { options(GpuBackend.OPENCL, false) },
            "OpenCL, half precision" to { options(GpuBackend.OPENCL, true) },
            "OpenGL, full precision" to { options(GpuBackend.OPENGL, false) },
            "OpenGL, half precision" to { options(GpuBackend.OPENGL, true) },
        )
        for ((index, trial) in trials.withIndex()) {
            val (name, make) = trial
            line(file, "\n== GPU ${index + 1}/${trials.size}: $name ==")
            // free the last trial's buffers before asking for new ones
            System.gc()
            val marker = "BEGIN trial $index ${System.nanoTime()}"
            Log.i(TAG, marker)
            var engine: MdxModel.Engine? = null
            try {
                line(file, "loading...")
                started = System.nanoTime()
                engine = MdxModel.Engine(files, gpu = true, gpuOptions = make())
                line(file, String.format(Locale.US, "loaded in %.1fs", seconds(started)))
                val got = FloatArray(MdxModel.SIZE)
                // the first run also builds the GPU's programs, so time the second
                engine.run(probe, got)
                started = System.nanoTime()
                engine.run(probe, got)
                line(file, "GPU: " + speed(started))
                val difference = difference(expected, got)
                line(file, String.format(Locale.US, "differs from the CPU by %.2f%%", difference * 100))
                line(file, if (difference <= 0.05) "RESULT: OK" else "RESULT: wrong answer")
            } catch (e: Throwable) {
                line(file, "RESULT: failed\n" + trace(e))
            } finally {
                runCatching { engine?.close() }
            }
            line(file, "-- system log --\n" + logSince(marker))
        }
    }

    private fun options(backend: GpuBackend, halfPrecision: Boolean) =
        GpuDelegateFactory.Options().apply {
            setForceBackend(backend)
            setPrecisionLossAllowed(halfPrecision)
        }

    private fun seconds(since: Long) = (System.nanoTime() - since) / 1e9

    /** how long one block took against how much music it covers */
    private fun speed(since: Long): String {
        val taken = seconds(since)
        val music = 88 * VocalRemover.HOP / 44_100.0
        return String.format(Locale.US, "%.1fs for %.1fs of music (%.2fx)", taken, music, music / taken)
    }

    private fun difference(expected: FloatArray, got: FloatArray): Double {
        var error = 0.0
        var energy = 0.0
        for (i in expected.indices) {
            val d = (expected[i] - got[i]).toDouble()
            error += d * d
            energy += expected[i].toDouble() * expected[i]
        }
        return Math.sqrt(error / energy)
    }

    private fun attempt(work: () -> String): String =
        try {
            work()
        } catch (e: Throwable) {
            "could not tell: $e"
        }

    private fun glInfo(): String {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(
            display,
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE
            ),
            0, configs, 0, 1, count, 0
        )
        val eglContext = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        val surface = EGL14.eglCreatePbufferSurface(
            display, configs[0],
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        try {
            check(EGL14.eglMakeCurrent(display, surface, surface, eglContext)) { "eglMakeCurrent" }
            return "GPU: ${GLES20.glGetString(GLES20.GL_VENDOR)} ${GLES20.glGetString(GLES20.GL_RENDERER)}\n" +
                "OpenGL: ${GLES20.glGetString(GLES20.GL_VERSION)}"
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, eglContext)
        }
    }

    private fun openClInfo(): String {
        val places = listOf(
            "/vendor/lib64/libOpenCL.so", "/system/vendor/lib64/libOpenCL.so",
            "/system/lib64/libOpenCL.so", "/vendor/lib64/libOpenCL-pixel.so",
            "/vendor/lib/libOpenCL.so", "/vendor/lib64/egl/libGLES_mali.so",
        ).filter { File(it).exists() }
        val loads = attempt {
            System.loadLibrary("OpenCL")
            "yes"
        }
        return "OpenCL files: ${places.ifEmpty { listOf("none seen") }.joinToString()}\nOpenCL loads: $loads"
    }

    /** this app's own lines about the GPU since [marker] was logged */
    private fun logSince(marker: String): String = attempt {
        val about = Regex("tflite|delegate|opencl|opengl|\\bcl_|adreno|mali|gpu", RegexOption.IGNORE_CASE)
        val process = ProcessBuilder("logcat", "-d", "-v", "brief", "-t", "1500")
            .redirectErrorStream(true).start()
        val lines = process.inputStream.bufferedReader().use { it.readLines() }
        val from = lines.indexOfLast { marker in it }
        lines.drop(from + 1)
            .filter { about.containsMatchIn(it) && "OpenGLRenderer" !in it }.takeLast(40)
            .joinToString("\n").ifEmpty { "(nothing)" }
    }
}
