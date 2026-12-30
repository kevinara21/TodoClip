package com.example.universalmediainstaller.editor

import java.util.stream.IntStream
import kotlin.math.min
import kotlin.math.sqrt

/** Effects that keyframes can animate. [blur] and [glow] go from 0 to 1, the rest from -1 to 1. */
data class Fx(
    val blur: Float = 0f, val glow: Float = 0f, val brightness: Float = 0f, val contrast: Float = 0f, val saturation: Float = 0f
) {
    val isNone get() = this == NONE
    /** Without blur or glow the graphics chip can apply it by itself. */
    val isColourOnly get() = blur == 0f && glow == 0f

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
            pass(px, tmp, w, h, radius, clamp)
            pass(tmp, px, h, w, radius, clamp)
        }
    }

    /** Blurs the rows of [src] and leaves them as the columns of [dst]: reading always goes in order, which is much faster. */
    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Float, clamp: Boolean) {
        val r = radius.toInt()
        val f = radius - r
        val k = 1 / (2 * r + 1 + 2 * f)
        // No row needs another one, so they are shared out among the cores.
        val parts = if (w * h < 20_000) 1 else min(h, CORES)
        val part = { n: Int -> rows(src, dst, w, h, h * n / parts, h * (n + 1) / parts, r, f, k, clamp) }
        if (parts == 1) part(0) else IntStream.range(0, parts).parallel().forEach { part(it) }
    }

    private val CORES = Runtime.getRuntime().availableProcessors().coerceIn(1, 6)

    private fun rows(src: IntArray, dst: IntArray, w: Int, h: Int, from: Int, until: Int, r: Int, f: Float, k: Float, clamp: Boolean) {
        for (y in from until until) {
            val row = y * w
            val first = if (clamp) src[row] else 0
            val last = if (clamp) src[row + w - 1] else 0
            var a = 0; var b = 0; var c = 0; var d = 0
            for (i in -r..r) {
                val p = if (i < 0) first else if (i < w) src[row + i] else last
                a += p ushr 24; b += p shr 16 and 255; c += p shr 8 and 255; d += p and 255
            }
            var to = y
            for (x in 0 until w) {
                val p = if (x > r) src[row + x - r - 1] else first
                val q = if (x + r + 1 < w) src[row + x + r + 1] else last
                val out = if (x >= r) src[row + x - r] else first
                val pa = p ushr 24; val pb = p shr 16 and 255; val pc = p shr 8 and 255; val pd = p and 255
                val qa = q ushr 24; val qb = q shr 16 and 255; val qc = q shr 8 and 255; val qd = q and 255
                // The two pixels just outside count only for the decimal part of the radius.
                dst[to] = ((a + f * (pa + qa)) * k + 0.5f).toInt() shl 24 or
                    (((b + f * (pb + qb)) * k + 0.5f).toInt() shl 16) or
                    (((c + f * (pc + qc)) * k + 0.5f).toInt() shl 8) or
                    ((d + f * (pd + qd)) * k + 0.5f).toInt()
                a += qa - (out ushr 24)
                b += qb - (out shr 16 and 255)
                c += qc - (out shr 8 and 255)
                d += qd - (out and 255)
                to += h
            }
        }
    }
}
