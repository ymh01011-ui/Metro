package code.name.monkey.retromusic.views

import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * The bending of the page along the rim of a glass pill.
 *
 * Android 13+ does it per pixel with an AGSL shader chained after the blur. Android 12 has no
 * AGSL, so [drawRings] imitates it: the same RenderNode is drawn again in thin rings along the
 * rim, each one shrunk a little more than the one inside it.
 */
object GlassRefraction {

    /** how far inwards from the rim the bending reaches */
    const val BAND_DP = 20f

    /** how far outside itself the rim reads at strength 100 */
    const val MAX_SHIFT_DP = 22f

    private const val RINGS = 20

    private const val AGSL = """
        uniform shader content;
        uniform float2 center;
        uniform float2 halfSize;
        uniform float radius;
        uniform float band;
        uniform float shift;

        half4 main(float2 p) {
            float2 local = p - center;
            float2 q = abs(local) - halfSize + float2(radius);
            float2 corner = max(q, float2(0.0));
            float inside = radius - length(corner) - min(max(q.x, q.y), 0.0);
            if (inside >= band || inside < 0.0) return content.eval(p);
            float2 normal = q.x > 0.0 && q.y > 0.0 ? normalize(corner)
                : (q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
            float t = 1.0 - inside / band;
            return content.eval(p + normal * sign(local) * (shift * t * t));
        }
    """

    /** Android 13+: holds the compiled shader of one layer. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    class Lens {
        private val shader = RuntimeShader(AGSL)

        fun effect(
            blurred: RenderEffect,
            margin: Int,
            width: Int,
            height: Int,
            radius: Float,
            band: Float,
            shift: Float,
        ): RenderEffect {
            shader.setFloatUniform("center", margin + width / 2f, margin + height / 2f)
            shader.setFloatUniform("halfSize", width / 2f, height / 2f)
            shader.setFloatUniform("radius", radius)
            shader.setFloatUniform("band", band)
            shader.setFloatUniform("shift", shift)
            return RenderEffect.createChainEffect(
                RenderEffect.createRuntimeShaderEffect(shader, "content"), blurred
            )
        }
    }

    /**
     * Android 12: draws the rings over an already drawn [node]. The canvas is in the pill's own
     * coordinates and [node] starts [margin] px above and left of the pill.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    fun drawRings(
        canvas: Canvas,
        node: RenderNode,
        margin: Int,
        width: Int,
        height: Int,
        radius: Float,
        band: Float,
        shift: Float,
        outer: Path,
        inner: Path,
        rect: RectF,
    ) {
        val halfW = width / 2f
        val halfH = height / 2f
        val step = band / RINGS
        for (i in 0 until RINGS) {
            val from = i * step
            val to = from + step
            // same falloff as the shader, taken in the middle of the ring
            val t = 1f - (from + step / 2f) / band
            val s = shift * t * t

            setRound(outer, rect, from, width, height, radius)
            setRound(inner, rect, to, width, height, radius)

            canvas.save()
            canvas.clipPath(outer)
            canvas.clipOutPath(inner)
            canvas.scale(halfW / (halfW + s), halfH / (halfH + s), halfW, halfH)
            canvas.translate(-margin.toFloat(), -margin.toFloat())
            canvas.drawRenderNode(node)
            canvas.restore()
        }
    }

    /** the corner radius the pill is clipped to right now */
    fun cornerOf(layer: GlassLayer): Float {
        val outline = Outline()
        layer.outlineProvider?.getOutline(layer, outline)
        val pill = minOf(layer.width, layer.height) / 2f
        return if (outline.radius >= 0f) minOf(outline.radius, pill) else pill
    }

    private fun setRound(
        path: Path, rect: RectF, inset: Float, width: Int, height: Int, radius: Float,
    ) {
        rect.set(inset, inset, width - inset, height - inset)
        val r = (radius - inset).coerceAtLeast(0f)
        path.rewind()
        path.addRoundRect(rect, r, r, Path.Direction.CW)
    }
}
