package code.name.monkey.retromusic.views

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * The "solid piece of glass" look of a pill: the page is bent along its rim, a thin dark line
 * separates it from the page and light catches its top and bottom edges.
 *
 * Android 13+ bends per pixel with an AGSL shader chained after the blur. Android 12 has no AGSL,
 * so [Rings] imitates it by drawing the same RenderNode again in thin bands along the rim: moved
 * straight outwards along the flat edges and scaled around the corner centres on the round parts.
 */
object GlassRefraction {

    /** how far inwards from the rim the bending reaches */
    const val BAND_DP = 26f

    /** how far outside itself the rim reads at strength 100 */
    const val MAX_SHIFT_DP = 34f

    private const val STEPS = 18

    private const val AGSL = """
        uniform shader content;
        uniform float2 center;
        uniform float2 halfSize;
        uniform float radius;
        uniform float band;
        uniform float shift;
        uniform float2 low;
        uniform float2 high;

        half4 main(float2 p) {
            float2 local = p - center;
            float2 q = abs(local) - halfSize + float2(radius);
            float2 corner = max(q, float2(0.0));
            float inside = radius - length(corner) - min(max(q.x, q.y), 0.0);
            if (inside >= band || inside < 0.0) return content.eval(p);
            float2 normal = q.x > 0.0 && q.y > 0.0 ? normalize(corner)
                : (q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
            float t = 1.0 - inside / band;
            float2 from = p + normal * sign(local) * (shift * t * t);
            // never read past the edge of the page: there is only black there
            return content.eval(clamp(from, low, high));
        }
    """

    /** How far the page goes on beyond each side of the pill, in px. */
    class Room {
        var left = 0f
        var top = 0f
        var right = 0f
        var bottom = 0f

        fun set(l: Float, t: Float, r: Float, b: Float) {
            left = l.coerceAtLeast(0f)
            top = t.coerceAtLeast(0f)
            right = r.coerceAtLeast(0f)
            bottom = b.coerceAtLeast(0f)
        }
    }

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
            room: Room,
        ): RenderEffect {
            shader.setFloatUniform("center", margin + width / 2f, margin + height / 2f)
            shader.setFloatUniform("halfSize", width / 2f, height / 2f)
            shader.setFloatUniform("radius", radius)
            shader.setFloatUniform("band", band)
            shader.setFloatUniform("shift", shift)
            shader.setFloatUniform("low", margin - room.left, margin - room.top)
            shader.setFloatUniform(
                "high", margin + width + room.right - 1f, margin + height + room.bottom - 1f
            )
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
            width: Int,
            height: Int,
            radius: Float,
            band: Float,
            shift: Float,
            room: Room,
        ) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = radius
            val reach = minOf(band, r)
            if (reach <= 0f) return
            val step = reach / STEPS
            for (i in 0 until STEPS) {
                val a = i * step
                val b = a + step
                val mid = a + step / 2f
                val t = 1f - mid / band
                val s = shift * t * t
                val l = minOf(s, room.left)
                val up = minOf(s, room.top)
                val rt = minOf(s, room.right)
                val dn = minOf(s, room.bottom)

                // flat edges: the page is read straight outwards
                if (w - 2 * r >= 1f) {
                    strip(canvas, node, margin, r, a, w - r, b, 0f, up)
                    strip(canvas, node, margin, r, h - b, w - r, h - a, 0f, -dn)
                }
                if (h - 2 * r >= 1f) {
                    strip(canvas, node, margin, a, r, b, h - r, l, 0f)
                    strip(canvas, node, margin, w - b, r, w - a, h - r, -rt, 0f)
                }

                // round parts: scaling around the corner centre reads further out radially
                val mr = r - mid
                if (mr <= 0f) continue
                val outer = r - a
                val inner = (r - b).coerceAtLeast(0f)
                if (h - 2 * r < 1f) {
                    // a pill: each end is one half circle
                    arc(canvas, node, margin, r, h / 2f, outer, inner, 90f, 180f, mr, l, up)
                    arc(canvas, node, margin, w - r, h / 2f, outer, inner, 270f, 180f, mr, rt, up)
                } else {
                    arc(canvas, node, margin, r, r, outer, inner, 180f, 90f, mr, l, up)
                    arc(canvas, node, margin, w - r, r, outer, inner, 270f, 90f, mr, rt, up)
                    arc(canvas, node, margin, w - r, h - r, outer, inner, 0f, 90f, mr, rt, dn)
                    arc(canvas, node, margin, r, h - r, outer, inner, 90f, 90f, mr, l, dn)
                }
            }
        }

        @RequiresApi(Build.VERSION_CODES.S)
        private fun strip(
            canvas: Canvas, node: RenderNode, margin: Int,
            left: Float, top: Float, right: Float, bottom: Float, dx: Float, dy: Float,
        ) {
            canvas.save()
            canvas.clipRect(left, top, right, bottom)
            canvas.translate(dx - margin, dy - margin)
            canvas.drawRenderNode(node)
            canvas.restore()
        }

        @RequiresApi(Build.VERSION_CODES.S)
        private fun arc(
            canvas: Canvas, node: RenderNode, margin: Int,
            cx: Float, cy: Float, outer: Float, inner: Float, start: Float, sweep: Float,
            mr: Float, sx: Float, sy: Float,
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
            canvas.scale(mr / (mr + sx), mr / (mr + sy), cx, cy)
            canvas.translate(-margin.toFloat(), -margin.toFloat())
            canvas.drawRenderNode(node)
            canvas.restore()
        }
    }

    /** The dark outline and the light on the top and bottom edges. */
    class Rim {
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
