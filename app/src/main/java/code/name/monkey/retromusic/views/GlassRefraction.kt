package code.name.monkey.retromusic.views

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * The "solid piece of glass" look of a pill: near the rim the glass bends what is under it, and
 * a hairline lit from 45 degrees draws the edge.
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
     * The lit edge of the glass for when [GlassGlView] is not drawing (which does it in its
     * shader): bright along the top and the bottom, with a soft glow inside.
     */
    class Edges {
        private val rect = RectF()
        private val hair = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private var shadedHeight = 0f

        fun draw(canvas: Canvas, width: Int, height: Int, radius: Float, density: Float) {
            if (shadedHeight != height.toFloat()) {
                shadedHeight = height.toFloat()
                hair.shader = shade(215, 28, 175)
                glow.shader = shade(40, 0, 32)
            }
            ring(canvas, width, height, radius, 3f * density, 4f * density, glow)
            ring(canvas, width, height, radius, 0.9f * density, 1.4f * density, hair)
        }

        private fun shade(top: Int, side: Int, bottom: Int) = LinearGradient(
            0f, 0f, 0f, shadedHeight,
            intArrayOf(white(top), white(side), white(side), white(bottom)),
            floatArrayOf(0f, 0.35f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )

        private fun white(alpha: Int) = Color.argb(alpha, 255, 255, 255)

        private fun ring(
            canvas: Canvas, width: Int, height: Int, radius: Float,
            inset: Float, stroke: Float, paint: Paint,
        ) {
            paint.strokeWidth = stroke
            rect.set(inset, inset, width - inset, height - inset)
            val r = (radius - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(rect, r, r, paint)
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
