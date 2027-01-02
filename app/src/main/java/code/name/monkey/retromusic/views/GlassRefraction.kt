package code.name.monkey.retromusic.views

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.util.LruCache
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The "solid piece of glass" look of a pill: near the rim the glass bends what is under it, and
 * an edge lit from the top left gives it body.
 *
 * The bend follows the lens of Kyant0/backdrop (Apache 2.0, https://github.com/Kyant0/backdrop):
 * a quarter circle profile that reads from further inside the pill, leaning towards its centre.
 * Android 13+ runs it as an AGSL shader after the blur. Android 12 has no AGSL and runs the same
 * maths in OpenGL ES, see [GlassGlView].
 */
object GlassRefraction {

    /** how far inwards from the rim the bending reaches */
    const val BAND_DP = 24f

    /** how far further inside the rim reads at strength 100 (50, the default, gives 24dp) */
    const val MAX_SHIFT_DP = 48f

    /** how much the bend leans towards the centre of the pill */
    private const val DEPTH = 1f

    private const val AGSL = """
        uniform shader content;
        uniform float2 center;
        uniform float2 halfSize;
        uniform float radius;
        uniform float band;
        uniform float shift;
        uniform float depth;

        half4 main(float2 p) {
            float2 local = p - center;
            float2 q = abs(local) - halfSize + float2(radius);
            float2 corner = max(q, float2(0.0));
            float inside = radius - length(corner) - min(max(q.x, q.y), 0.0);
            if (inside >= band) return content.eval(p);
            inside = max(inside, 0.0);
            float2 normal = q.x > 0.0 && q.y > 0.0 ? normalize(corner)
                : (q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
            float2 direction = normalize(normal * sign(local) + depth * normalize(local));
            float x = 1.0 - inside / band;
            return content.eval(p - direction * (shift * (1.0 - sqrt(1.0 - x * x))));
        }
    """

    /** Android 13+: holds the compiled shader of one layer. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    class Lens {
        private val shader = RuntimeShader(AGSL)

        fun effect(
            blurred: RenderEffect,
            margin: Int,
            width: Float,
            height: Float,
            radius: Float,
            band: Float,
            shift: Float,
        ): RenderEffect {
            shader.setFloatUniform("center", margin + width / 2f, margin + height / 2f)
            shader.setFloatUniform("halfSize", width / 2f, height / 2f)
            shader.setFloatUniform("radius", radius)
            shader.setFloatUniform("band", band)
            shader.setFloatUniform("shift", shift)
            shader.setFloatUniform("depth", DEPTH)
            return RenderEffect.createChainEffect(
                RenderEffect.createRuntimeShaderEffect(shader, "content"), blurred
            )
        }
    }

    /**
     * The 3D edge for glass that [GlassGlView] is not drawing: the same lighting as its shader,
     * computed once into a small square and stretched over the glass like a nine-patch. Keep the
     * two in step.
     */
    class Edges {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val from = Rect()
        private val to = Rect()

        fun draw(canvas: Canvas, width: Int, height: Int, radius: Float, density: Float) {
            if (width <= 0 || height <= 0) return
            val corner = ceil(maxOf(radius, REACH_DP * density)).toInt()
            val picture = picture(corner, radius, density)
            val x = minOf(corner, width / 2)
            val y = minOf(corner, height / 2)
            val size = picture.width
            // corners as they are, the row and column between them stretched
            val sourceX = intArrayOf(0, x, corner, corner + 1, size - x, size)
            val sourceY = intArrayOf(0, y, corner, corner + 1, size - y, size)
            val targetX = intArrayOf(0, x, x, width - x, width - x, width)
            val targetY = intArrayOf(0, y, y, height - y, height - y, height)
            for (row in 0..4 step 2) {
                for (column in 0..4 step 2) {
                    from.set(sourceX[column], sourceY[row], sourceX[column + 1], sourceY[row + 1])
                    to.set(targetX[column], targetY[row], targetX[column + 1], targetY[row + 1])
                    if (!to.isEmpty) canvas.drawBitmap(picture, from, to, paint)
                }
            }
        }

        private companion object {
            /** how far in from the rim the lighting reaches */
            const val REACH_DP = 14f

            /** by corner, radius and density: pages reuse a handful of shapes. UI thread only. */
            private val pictures = LruCache<String, Bitmap>(16)

            fun picture(corner: Int, radius: Float, density: Float): Bitmap {
                val key = "$corner/$radius/$density"
                pictures.get(key)?.let { return it }
                val size = corner * 2 + 1
                val half = size / 2f
                val pixels = IntArray(size * size)
                for (row in 0 until size) {
                    for (column in 0 until size) {
                        pixels[row * size + column] = light(
                            column + 0.5f - half, row + 0.5f - half, half, radius, density
                        )
                    }
                }
                return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
                    .also { pictures.put(key, it) }
            }

            /** the colour to lay over the pixel at ([x], [y]) from the centre */
            fun light(x: Float, y: Float, half: Float, radius: Float, density: Float): Int {
                val qx = abs(x) - half + radius
                val qy = abs(y) - half + radius
                val cx = maxOf(qx, 0f)
                val cy = maxOf(qy, 0f)
                val length = sqrt(cx * cx + cy * cy)
                val d = maxOf(radius - length - minOf(maxOf(qx, qy), 0f), 0f) / density
                if (d >= REACH_DP) return 0
                var nx = if (qx > qy) 1f else 0f
                var ny = 1f - nx
                if (qx > 0f && qy > 0f) {
                    nx = cx / length
                    ny = cy / length
                }
                if (x < 0f) nx = -nx
                if (y < 0f) ny = -ny

                val facing = (nx + ny) * -0.7071f
                val near = maxOf(facing, 0f).pow(4.5f)
                val far = maxOf(-facing, 0f).pow(4.5f)
                val hair = (1f - abs(d - 1f) / 1.6f).coerceIn(0f, 1f)
                val glow = ((d - 1f) / 2f).coerceIn(0f, 1f) *
                    (1f - (d - 3f) / 6f).coerceIn(0f, 1f).pow(1.5f)
                val white = (hair * (0.06f + 0.75f * (near + far)) + glow * 0.14f * near)
                    .coerceIn(0f, 1f)
                val shade = 0.18f * (1f - d / REACH_DP).pow(1.5f) *
                    maxOf(-facing, 0f) * (1f - hair)
                // white first, then the shade over it, as one colour
                val alpha = shade + white - shade * white
                if (alpha <= 0f) return 0
                val grey = (white * (1f - shade) / alpha * 255f).toInt().coerceIn(0, 255)
                return Color.argb((alpha * 255f).toInt(), grey, grey, grey)
            }
        }
    }

    /** the corner radius the pill is clipped to right now */
    fun cornerOf(layer: GlassLayer): Float {
        val outline = Outline()
        layer.outlineProvider?.getOutline(layer, outline)
        val pill = minOf(layer.width, layer.height) / 2f
        return if (outline.radius >= 0f) minOf(outline.radius, pill) else pill
    }
}
