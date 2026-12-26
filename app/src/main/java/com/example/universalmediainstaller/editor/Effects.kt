package com.example.universalmediainstaller.editor

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Effects that keyframes can animate. [blur] and [glow] go from 0 to 1, the rest from -1 to 1. */
data class Fx(
    val blur: Float = 0f, val glow: Float = 0f, val brightness: Float = 0f, val contrast: Float = 0f, val saturation: Float = 0f
) {
    val isNone get() = this == NONE

    companion object {
        val NONE = Fx()
        fun mix(a: Fx, b: Fx, f: Float): Fx {
            if (a == b) return a
            fun m(p: Float, q: Float, lo: Float) = (p + (q - p) * f).coerceIn(lo, 1f)
            return Fx(m(a.blur, b.blur, 0f), m(a.glow, b.glow, 0f), m(a.brightness, b.brightness, -1f),
                m(a.contrast, b.contrast, -1f), m(a.saturation, b.saturation, -1f))
        }
    }
}

enum class MaskShape(val label: String) {
    CIRCLE("Círculo"), RECT("Rectángulo"), TRIANGLE("Triángulo"), STAR("Estrella"), HEART("Corazón"), DRAWN("Dibujada a mano")
}

/**
 * Shows only the part of an item inside a shape (or outside it, when [invert]). [x] and [y] are its
 * centre, from 0 to 1 of the item; [width] and [height] are relative to the item's short side.
 * [points] are x,y pairs from -0.5 to 0.5, for [MaskShape.DRAWN].
 */
data class Mask(
    val shape: MaskShape, val x: Float = 0.5f, val y: Float = 0.5f, val width: Float = 0.8f, val height: Float = 0.8f,
    val feather: Float = 0f, val invert: Boolean = false, val points: List<Float> = emptyList()
) {
    companion object {
        /** From points drawn on an item that spans [left],[top] and is [w] by [h]. Null when they enclose nothing. */
        fun drawn(points: List<Float>, left: Float, top: Float, w: Float, h: Float): Mask? {
            if (points.size < 6) return null
            val xs = points.filterIndexed { i, _ -> i % 2 == 0 }
            val ys = points.filterIndexed { i, _ -> i % 2 == 1 }
            val bw = xs.max() - xs.min()
            val bh = ys.max() - ys.min()
            val side = min(w, h)
            if (bw < side * 0.02f || bh < side * 0.02f) return null
            val cx = (xs.max() + xs.min()) / 2
            val cy = (ys.max() + ys.min()) / 2
            return Mask(MaskShape.DRAWN, (cx - left) / w, (cy - top) / h, bw / side, bh / side,
                points = points.mapIndexed { i, v -> if (i % 2 == 0) (v - cx) / bw else (v - cy) / bh })
        }
    }
}

/** A line of a drawing: x,y pairs from its layer's centre, in [LayerRenderer.UNIT]s, so it stays sharp at any size. */
data class Stroke(
    val points: List<Float>, val color: Int, val width: Float,
    val closed: Boolean = false, val filled: Boolean = false, val smooth: Boolean = true
) {
    val count get() = points.size / 2
    fun moved(dx: Float, dy: Float) = copy(points = points.mapIndexed { i, v -> if (i % 2 == 0) v + dx else v + dy })
}

object Blur {
    /** Radius that, applied three times, looks like a Gaussian blur of [sigma]. */
    fun radiusFor(sigma: Float) = (sqrt(4 * sigma * sigma + 1) - 1) / 2

    /**
     * Blurs premultiplied pixels in place. The radius can have decimals, so animated blurs do not jump.
     * With [clamp] the edges repeat outwards, so opaque pictures keep solid edges; otherwise they fade.
     */
    fun box(px: IntArray, w: Int, h: Int, radius: Float, clamp: Boolean) {
        val tmp = IntArray(px.size)
        repeat(3) {
            for (y in 0 until h) line(px, tmp, y * w, 1, w, radius, clamp)
            for (x in 0 until w) line(tmp, px, x, w, h, radius, clamp)
        }
    }

    private fun line(src: IntArray, dst: IntArray, start: Int, step: Int, n: Int, radius: Float, clamp: Boolean) {
        val r = radius.toInt()
        val f = radius - r
        val k = 1 / (2 * r + 1 + 2 * f)
        fun at(i: Int) = if (i in 0 until n) src[start + i * step] else if (clamp) src[start + max(0, min(n - 1, i)) * step] else 0
        var a = 0; var b = 0; var c = 0; var d = 0
        for (i in -r..r) {
            val p = at(i)
            a += p ushr 24; b += p shr 16 and 255; c += p shr 8 and 255; d += p and 255
        }
        for (i in 0 until n) {
            val p = at(i - r - 1)
            val q = at(i + r + 1)
            // The two pixels just outside count only for the decimal part of the radius.
            val e = ((a + f * ((p ushr 24) + (q ushr 24))) * k + 0.5f).toInt()
            val g = ((b + f * ((p shr 16 and 255) + (q shr 16 and 255))) * k + 0.5f).toInt()
            val m = ((c + f * ((p shr 8 and 255) + (q shr 8 and 255))) * k + 0.5f).toInt()
            val o = ((d + f * ((p and 255) + (q and 255))) * k + 0.5f).toInt()
            dst[start + i * step] = (e shl 24) or (g shl 16) or (m shl 8) or o
            val out = at(i - r)
            a += (q ushr 24) - (out ushr 24)
            b += (q shr 16 and 255) - (out shr 16 and 255)
            c += (q shr 8 and 255) - (out shr 8 and 255)
            d += (q and 255) - (out and 255)
        }
    }
}
