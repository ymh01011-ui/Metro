package code.name.monkey.retromusic.views

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The "solid piece of glass" look of a pill: near the rim the glass bends what is under it, and
 * a hairline lit from 45 degrees draws the edge.
 *
 * The bend follows the lens of Kyant0/backdrop (Apache 2.0, https://github.com/Kyant0/backdrop):
 * a quarter circle profile that reads from further inside the pill, leaning towards its centre.
 * Android 13+ runs it as an AGSL shader after the blur. Android 12 has no AGSL, so [Rings]
 * imitates it by drawing the same RenderNode again in thin bands along the rim.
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

    /** Android 12: draws the bent rim over an already drawn node. */
    class Rings {
        private val path = Path()
        private val oval = RectF()

        /**
         * The canvas is in the pill's own coordinates and [node] starts [margin] px above and
         * left of the pill.
         */
        @RequiresApi(Build.VERSION_CODES.S)
        fun draw(
            canvas: Canvas,
            node: RenderNode,
            margin: Int,
            width: Float,
            height: Float,
            radius: Float,
            band: Float,
            shift: Float,
            steps: Int,
        ) {
            val w = width
            val h = height
            val r = radius
            val reach = minOf(band, r)
            if (reach <= 0f) return
            for (i in 0 until steps) {
                // the curve is steepest at the rim, so the bands are thinnest there
                val a = reach * (i.toFloat() / steps).pow(2)
                val b = reach * ((i + 1f) / steps).pow(2)
                val mid = (a + b) / 2f
                val x = 1f - mid / band
                val d = shift * (1f - sqrt(1f - x * x))
                if (d < 0.05f) continue
                // the lean towards the centre, as a slight stretch along the edge
                val alongX = w / 2f / (w / 2f - minOf(d * 0.5f, w / 4f))
                val alongY = h / 2f / (h / 2f - minOf(d * 0.5f, h / 4f))

                // flat edges: read straight from further inside
                if (w - 2 * r >= 0.5f) {
                    strip(canvas, node, margin, r, a, w - r, b, 0f, -d, alongX, 1f, w / 2f, h / 2f)
                    strip(canvas, node, margin, r, h - b, w - r, h - a, 0f, d, alongX, 1f, w / 2f, h / 2f)
                }
                if (h - 2 * r >= 0.5f) {
                    strip(canvas, node, margin, a, r, b, h - r, -d, 0f, 1f, alongY, w / 2f, h / 2f)
                    strip(canvas, node, margin, w - b, r, w - a, h - r, d, 0f, 1f, alongY, w / 2f, h / 2f)
                }

                // round parts: scaling around the corner centre reads further in radially
                val mr = r - mid
                if (mr <= 0f) continue
                val scale = mr / maxOf(mr - d, mr * 0.35f)
                val outer = r - a
                val inner = (r - b).coerceAtLeast(0f)
                if (h - 2 * r < 0.5f) {
                    // a pill: each end is one half circle
                    arc(canvas, node, margin, r, h / 2f, outer, inner, 90f, 180f, scale)
                    arc(canvas, node, margin, w - r, h / 2f, outer, inner, 270f, 180f, scale)
                } else {
                    arc(canvas, node, margin, r, r, outer, inner, 180f, 90f, scale)
                    arc(canvas, node, margin, w - r, r, outer, inner, 270f, 90f, scale)
                    arc(canvas, node, margin, w - r, h - r, outer, inner, 0f, 90f, scale)
                    arc(canvas, node, margin, r, h - r, outer, inner, 90f, 90f, scale)
                }
            }
        }

        @RequiresApi(Build.VERSION_CODES.S)
        private fun strip(
            canvas: Canvas, node: RenderNode, margin: Int,
            left: Float, top: Float, right: Float, bottom: Float, dx: Float, dy: Float,
            sx: Float, sy: Float, px: Float, py: Float,
        ) {
            canvas.save()
            canvas.clipRect(left, top, right, bottom)
            canvas.scale(sx, sy, px, py)
            canvas.translate(dx - margin, dy - margin)
            canvas.drawRenderNode(node)
            canvas.restore()
        }

        @RequiresApi(Build.VERSION_CODES.S)
        private fun arc(
            canvas: Canvas, node: RenderNode, margin: Int,
            cx: Float, cy: Float, outer: Float, inner: Float, start: Float, sweep: Float,
            scale: Float,
        ) {
            path.rewind()
            oval.set(cx - outer, cy - outer, cx + outer, cy + outer)
            path.arcTo(oval, start, sweep, true)
            if (inner > 0f) {
                oval.set(cx - inner, cy - inner, cx + inner, cy + inner)
                path.arcTo(oval, start + sweep, -sweep, false)
            } else {
                path.lineTo(cx, cy)
            }
            path.close()
            canvas.save()
            canvas.clipPath(path)
            canvas.scale(scale, scale, cx, cy)
            canvas.translate(-margin.toFloat(), -margin.toFloat())
            canvas.drawRenderNode(node)
            canvas.restore()
        }
    }

    /**
     * The hairline along the edge, lit from 45 degrees: full on the top left and bottom right
     * corners, gone on the two others.
     */
    class Rim {
        private val oval = RectF()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        }

        fun draw(canvas: Canvas, width: Int, height: Int, radius: Float, density: Float) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = radius
            // half of the stroke falls outside the outline and is clipped away
            paint.strokeWidth = 1.3f * density
            paint.color = light(270f)
            if (w > 2 * r) {
                canvas.drawLine(r, 0f, w - r, 0f, paint)
                canvas.drawLine(r, h, w - r, h, paint)
            }
            paint.color = light(180f)
            if (h > 2 * r) {
                canvas.drawLine(0f, r, 0f, h - r, paint)
                canvas.drawLine(w, r, w, h - r, paint)
            }
            corner(canvas, r, r, r, 180f)
            corner(canvas, w - r, r, r, 270f)
            corner(canvas, w - r, h - r, r, 0f)
            corner(canvas, r, h - r, r, 90f)
        }

        private fun corner(canvas: Canvas, cx: Float, cy: Float, r: Float, from: Float) {
            oval.set(cx - r, cy - r, cx + r, cy + r)
            val sweep = 90f / SEGMENTS
            for (i in 0 until SEGMENTS) {
                paint.color = light(from + (i + 0.5f) * sweep)
                canvas.drawArc(oval, from + i * sweep, sweep, false, paint)
            }
        }

        private fun light(normalDegrees: Float): Int {
            val strength = abs(cos(Math.toRadians(normalDegrees - 45.0))).toFloat()
            return Color.argb((128 * strength).toInt(), 255, 255, 255)
        }

        private companion object {
            const val SEGMENTS = 8
        }
    }

    /** The dark outline and the light on the top and bottom edges: the depth of the glass. */
    class Depth {
        private val rect = RectF()
        private val dark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(110, 0, 0, 0)
        }
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val light = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private var shadedHeight = 0f

        fun draw(canvas: Canvas, width: Int, height: Int, radius: Float, density: Float) {
            if (shadedHeight != height.toFloat()) {
                shadedHeight = height.toFloat()
                light.shader = shade(150, 14, 105)
                glow.shader = shade(34, 0, 22)
            }
            ring(canvas, width, height, radius, 2.5f * density, 4f * density, glow)
            ring(canvas, width, height, radius, 1.2f * density, 1f * density, light)
            ring(canvas, width, height, radius, 0.35f * density, 0.7f * density, dark)
        }

        private fun shade(top: Int, side: Int, bottom: Int) = LinearGradient(
            0f, 0f, 0f, shadedHeight,
            intArrayOf(white(top), white(side), white(side), white(bottom)),
            floatArrayOf(0f, 0.3f, 0.72f, 1f),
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
