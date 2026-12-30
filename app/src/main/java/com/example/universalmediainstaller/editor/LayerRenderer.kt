package com.example.universalmediainstaller.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import com.example.universalmediainstaller.convert.FFmpegRunner
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Draws the layers; the preview and the export both use it, so they look the same.
 * Everything is laid out on a frame whose short side is [UNIT], whatever the real size.
 * Not thread safe: each user has its own.
 */
class LayerRenderer {

    companion object {
        const val UNIT = 1080f
        /** Longest side of a picture or video at scale 1. */
        const val MEDIA_UNITS = 540f
        val FONTS: List<Pair<String, Typeface>> by lazy {
            listOf(
                "Moderna" to Typeface.create("sans-serif-medium", Typeface.BOLD),
                "Gruesa" to Typeface.create("sans-serif-black", Typeface.NORMAL),
                "Estrecha" to Typeface.create("sans-serif-condensed", Typeface.BOLD),
                "Fina" to Typeface.create("sans-serif-light", Typeface.NORMAL),
                "Clásica" to Typeface.create(Typeface.SERIF, Typeface.BOLD),
                "Máquina" to Typeface.create(Typeface.MONOSPACE, Typeface.BOLD),
                "Manuscrita" to Typeface.create("cursive", Typeface.BOLD)
            )
        }
        private const val PAD = 28f
        /** The strongest blur, and how far the glow reaches, in [UNIT]s. */
        private const val BLUR_UNITS = 60f
        private const val GLOW_UNITS = 26f
        /** Longest side of what is blurred for the preview; nobody can tell once it is soft. */
        private const val PREVIEW_PX = 640f
    }

    private val images = HashMap<String, Bitmap?>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    /** The picture a video layer shows now. */
    var videoFrame: (Layer) -> Bitmap? = { null }

    private fun image(path: String) = images.getOrPut(path) { runCatching { BitmapFactory.decodeFile(path) }.getOrNull() }

    fun draw(canvas: Canvas, width: Int, height: Int, layers: List<Layer>, ms: Long) {
        if (width <= 0 || height <= 0) return
        val unit = min(width, height) / UNIT
        val frameW = width / unit
        val frameH = height / unit
        for (layer in layers) {
            if (!layer.isActiveAt(ms) || layer.kind == LayerKind.AUDIO) continue
            val shown = layer.shownAt(ms)
            val p = shown.pose
            if (p.alpha <= 0.003f || p.scale <= 0.001f) continue
            if (!p.fx.isColourOnly || layer.mask != null) {
                drawWithEffects(canvas, width, height, layer, shown, unit)
                continue
            }
            val save = canvas.save()
            canvas.scale(unit, unit)
            canvas.translate(p.x * frameW, p.y * frameH)
            canvas.rotate(p.rotation)
            canvas.scale(p.scale, p.scale)
            if (p.alpha < 0.997f || !p.fx.isNone) {
                // Room for outlines and shadows.
                boundsOf(layer, frameW, rect)
                rect.inset(-40f, -40f)
                group.alpha = (p.alpha * 255).toInt()
                group.colorFilter = colourOf(p.fx)
                canvas.saveLayer(rect, group)
            }
            drawContent(canvas, layer, frameW, shown.typed)
            canvas.restoreToCount(save)
        }
    }

    // ------------------------------------------------------------------ effects

    /** An item with its effects applied, [k] pixels for each of its own units. */
    class Ready(val key: List<Any?>, val bitmap: Bitmap, val left: Float = 0f, val top: Float = 0f, val k: Float = 1f)

    /** The last result for each layer; most of the time nothing changes from one frame to the next. */
    private val ready = HashMap<Long, Ready>()

    /**
     * Set by the preview: blurring takes too long for the thread that draws the screen, so it is
     * done apart, with fewer pixels, and what was ready last is shown meanwhile.
     */
    var worker: EffectsWorker? = null
    private val group = Paint()
    private val pixels = Paint(Paint.FILTER_BITMAP_FLAG)
    private val screen = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN) }
    private val keep = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    private fun drawWithEffects(canvas: Canvas, width: Int, height: Int, layer: Layer, shown: Layer.Shown, unit: Float) {
        val p = shown.pose
        val frameW = width / unit
        val box = RectF().also { boundsOf(layer, frameW, it) }
        // Never draws more pixels than one and a half frames, however big the layer gets.
        val real = unit * p.scale
        val soft = worker != null && !p.fx.isColourOnly
        val k = min(real, (if (soft) PREVIEW_PX else 1.5f * max(width, height)) / max(box.width(), box.height()).coerceAtLeast(1f))
        val key = listOf(layer.copy(startMs = 0, base = Pose(), keys = emptyList()), p.fx, k, shown.typed, frameW, real,
            if (layer.kind == LayerKind.VIDEO) videoFrame(layer)?.generationId else null)
        fun prepare(by: LayerRenderer): Ready {
            val blurPx = p.fx.blur * BLUR_UNITS * unit * k / real
            val glowPx = GLOW_UNITS * k
            // Pictures keep solid edges; everything else needs room around it.
            val solid = (layer.kind == LayerKind.IMAGE || layer.kind == LayerKind.VIDEO) && p.fx.glow == 0f
            val pad = if (solid) 0f else 40 * k + 3 * blurPx + if (p.fx.glow > 0) 3 * glowPx else 0f
            val w = ceil(box.width() * k + 2 * pad).toInt().coerceAtLeast(1)
            val h = ceil(box.height() * k + 2 * pad).toInt().coerceAtLeast(1)
            val bitmap = by.process(w, h, p.fx, blurPx, glowPx, solid, layer.mask, RectF(pad, pad, pad + box.width() * k, pad + box.height() * k)) { c ->
                c.translate(pad - box.left * k, pad - box.top * k)
                c.scale(k, k)
                by.drawContent(c, layer, frameW, shown.typed)
            }
            return Ready(key, bitmap, box.left * k - pad, box.top * k - pad, k)
        }
        val w = worker
        val r = if (w != null) {
            w.get(layer.id, key) {
                // The player goes on writing on its picture.
                val picture = if (layer.kind == LayerKind.VIDEO) videoFrame(layer)?.let { it.copy(Bitmap.Config.ARGB_8888, false) } else null
                ({ by: LayerRenderer ->
                    by.videoFrame = { picture }
                    prepare(by).also { picture?.recycle() }
                })
            } ?: return
        } else {
            ready[layer.id]?.takeIf { it.key == key } ?: prepare(this).also { ready.put(layer.id, it)?.bitmap?.recycle() }
        }
        val save = canvas.save()
        canvas.translate(p.x * width, p.y * height)
        canvas.rotate(p.rotation)
        canvas.scale(real / r.k, real / r.k)
        pixels.alpha = (p.alpha * 255).toInt()
        canvas.drawBitmap(r.bitmap, r.left, r.top, pixels)
        canvas.restoreToCount(save)
    }

    /** A video [picture], [shownW] by [shownH] when it is not moved, with the clip's movement, effects and mask. */
    fun drawPicture(canvas: Canvas, width: Int, height: Int, picture: Bitmap, shownW: Float, shownH: Float, clip: Clip, pose: Pose) {
        if (pose.alpha <= 0.003f || pose.scale <= 0.001f) return
        val save = canvas.save()
        canvas.translate(pose.x * width, pose.y * height)
        canvas.rotate(pose.rotation)
        canvas.scale(pose.scale, pose.scale)
        rect.set(-shownW / 2, -shownH / 2, shownW / 2, shownH / 2)
        pixels.alpha = (pose.alpha * 255).toInt()
        if (pose.fx.isColourOnly && clip.mask == null) {
            pixels.colorFilter = colourOf(pose.fx)
            canvas.drawBitmap(picture, null, rect, pixels)
            pixels.colorFilter = null
        } else {
            val done = pictureWithEffects(width, height, picture, shownW, shownH, clip.mask, pose)
            pixels.alpha = (pose.alpha * 255).toInt()
            canvas.drawBitmap(done, null, rect, pixels)
            done.recycle()
        }
        canvas.restoreToCount(save)
    }

    /** The slow part of [drawPicture]: a copy of [picture] with the effects of [pose] and the [mask]. */
    fun pictureWithEffects(width: Int, height: Int, picture: Bitmap, shownW: Float, shownH: Float, mask: Mask?, pose: Pose): Bitmap {
        val k = min(1f, picture.width / (shownW * pose.scale)) * pose.scale
        val limit = min(k, 1.5f * max(width, height) / max(shownW, shownH))
        val w = (shownW * limit).toInt().coerceAtLeast(1)
        val h = (shownH * limit).toInt().coerceAtLeast(1)
        val unit = min(width, height) / UNIT * limit / pose.scale
        val whole = RectF(0f, 0f, w.toFloat(), h.toFloat())
        return process(w, h, pose.fx, pose.fx.blur * BLUR_UNITS * unit, GLOW_UNITS * unit, true, mask, whole) { c ->
            pixels.alpha = 255
            c.drawBitmap(picture, null, whole, pixels)
        }
    }

    /** Draws [content] and applies, in order: colour, blur, mask and glow. [item] is where the item is in the result. */
    private fun process(
        w: Int, h: Int, fx: Fx, blurPx: Float, glowPx: Float, solid: Boolean, mask: Mask?, item: RectF, content: (Canvas) -> Unit
    ): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val whole = RectF(0f, 0f, w.toFloat(), h.toFloat())
        val colour = colourOf(fx)
        c.save()
        if (colour != null) c.saveLayer(null, Paint().apply { colorFilter = colour })
        content(c)
        c.restoreToCount(1)
        pixels.alpha = 255
        if (blurPx > 0.2f) {
            val soft = blurred(out, blurPx, solid)
            out.eraseColor(Color.TRANSPARENT)
            c.drawBitmap(soft, null, whole, pixels)
            soft.recycle()
        }
        if (mask != null) c.drawBitmap(maskOf(mask, w, h, item), 0f, 0f, keep)
        if (fx.glow > 0.005f) {
            val soft = blurred(out, glowPx, false)
            screen.alpha = (min(1f, fx.glow * 1.5f) * 255).toInt()
            repeat(if (fx.glow > 0.5f) 2 else 1) { c.drawBitmap(soft, null, whole, screen) }
            soft.recycle()
        }
        return out
    }

    fun colourOf(fx: Fx): ColorMatrixColorFilter? {
        if (fx.brightness == 0f && fx.contrast == 0f && fx.saturation == 0f) return null
        val m = ColorMatrix().apply { setSaturation(1 + fx.saturation) }
        val k = 1 + fx.contrast
        val t = (1 - k) * 127.5f + fx.brightness * 128
        m.postConcat(ColorMatrix(floatArrayOf(k, 0f, 0f, 0f, t, 0f, k, 0f, 0f, t, 0f, 0f, k, 0f, t, 0f, 0f, 0f, 1f, 0f)))
        return ColorMatrixColorFilter(m)
    }

    /** A blurred copy, smaller the stronger the blur: it looks the same once stretched and is much faster. */
    private fun blurred(source: Bitmap, sigma: Float, clamp: Boolean): Bitmap {
        val s = min(1f, 2.5f / sigma)
        val w = max(1, (source.width * s).roundToInt())
        val h = max(1, (source.height * s).roundToInt())
        var small = source
        // In halves, so no pixel is skipped and moving pictures do not flicker.
        while (small.width > 2 * w && small.height > 2 * h) small = scaled(small, small.width / 2, small.height / 2, source)
        small = scaled(small, w, h, source)
        val px = IntArray(w * h)
        small.copyPixelsToBuffer(IntBuffer.wrap(px))
        Blur.box(px, w, h, Blur.radiusFor(sigma * w / source.width), clamp)
        small.copyPixelsFromBuffer(IntBuffer.wrap(px))
        return small
    }

    /** Always a new bitmap; frees [from] unless it is the [original]. */
    private fun scaled(from: Bitmap, w: Int, h: Int, original: Bitmap): Bitmap {
        val to = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(to).drawBitmap(from, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        if (from !== original) from.recycle()
        return to
    }

    private var maskKey: List<Any>? = null
    private var maskBitmap: Bitmap? = null

    private fun maskOf(m: Mask, w: Int, h: Int, item: RectF): Bitmap {
        val key = listOf(m, w, h, RectF(item))
        maskBitmap?.let { if (key == maskKey) return it }
        val side = min(item.width(), item.height())
        val path = Path()
        when (m.shape) {
            MaskShape.CIRCLE -> path.addOval(-0.5f, -0.5f, 0.5f, 0.5f, Path.Direction.CW)
            MaskShape.RECT -> path.addRoundRect(-0.5f, -0.5f, 0.5f, 0.5f, 0.06f, 0.06f, Path.Direction.CW)
            MaskShape.TRIANGLE -> { path.moveTo(0f, -0.5f); path.lineTo(0.5f, 0.5f); path.lineTo(-0.5f, 0.5f); path.close() }
            MaskShape.STAR -> path.addPath(polygon(10, 0.45f), Matrix().apply { setScale(1 / 380f, 1 / 380f) })
            MaskShape.HEART -> {
                path.moveTo(0f, 0.5f)
                path.cubicTo(-0.75f, 0f, -0.5f, -0.5f, -0.25f, -0.5f)
                path.cubicTo(-0.1f, -0.5f, 0f, -0.4f, 0f, -0.25f)
                path.cubicTo(0f, -0.4f, 0.1f, -0.5f, 0.25f, -0.5f)
                path.cubicTo(0.5f, -0.5f, 0.75f, 0f, 0f, 0.5f)
                path.close()
            }
            MaskShape.DRAWN -> path.addPath(pathOf(Stroke(m.points, 0, 0f, closed = true)))
        }
        path.transform(Matrix().apply {
            setScale(m.width * side, m.height * side)
            postTranslate(item.left + m.x * item.width(), item.top + m.y * item.height())
        })
        var bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        if (m.invert) {
            bitmap.eraseColor(Color.WHITE)
            fill.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        Canvas(bitmap).drawPath(path, fill)
        val sigma = m.feather * side * 0.15f
        if (sigma > 0.3f) {
            val soft = blurred(bitmap, sigma, true)
            bitmap.recycle()
            bitmap = scaled(soft, w, h, bitmap)
        }
        maskBitmap?.recycle()
        maskBitmap = bitmap
        maskKey = key
        return bitmap
    }

    // ------------------------------------------------------------------ drawings

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    /** [progress] below 1 draws only the beginning, as if a pen were still tracing it. */
    fun drawStrokes(canvas: Canvas, strokes: List<Stroke>, progress: Float = 1f) {
        val paths = strokes.map { pathOf(it) }
        val measures = if (progress < 1f) paths.map { PathMeasure(it, false) } else emptyList()
        var left = measures.sumOf { it.length.toDouble() }.toFloat() * progress
        strokes.forEachIndexed { i, s ->
            strokePaint.color = s.color
            strokePaint.strokeWidth = s.width
            var path = paths[i]
            var complete = 1f
            if (progress < 1f) {
                val length = measures[i].length
                if (left <= 0f) return
                complete = if (length > 0) min(1f, left / length) else 1f
                path = Path().also { measures[i].getSegment(0f, min(left, length), it, true) }
                left -= length
            }
            if (s.filled && complete >= 1f) {
                strokePaint.style = Paint.Style.FILL
                canvas.drawPath(paths[i], strokePaint)
            }
            strokePaint.style = Paint.Style.STROKE
            canvas.drawPath(path, strokePaint)
        }
    }

    /** Through all the points, with curves when it is smooth. */
    private fun pathOf(s: Stroke) = Path().apply {
        val n = s.count
        if (n == 0) return@apply
        fun x(i: Int) = s.points[2 * (if (s.closed) (i + n) % n else i.coerceIn(0, n - 1))]
        fun y(i: Int) = s.points[2 * (if (s.closed) (i + n) % n else i.coerceIn(0, n - 1)) + 1]
        moveTo(x(0), y(0))
        // A lone point is still a dot.
        if (n == 1) { lineTo(x(0) + 0.1f, y(0)); return@apply }
        for (i in 0 until if (s.closed) n else n - 1) {
            if (s.smooth && n > 2) {
                cubicTo(x(i) + (x(i + 1) - x(i - 1)) / 6, y(i) + (y(i + 1) - y(i - 1)) / 6,
                    x(i + 1) - (x(i + 2) - x(i)) / 6, y(i + 1) - (y(i + 2) - y(i)) / 6, x(i + 1), y(i + 1))
            } else {
                lineTo(x(i + 1), y(i + 1))
            }
        }
        if (s.closed) close()
    }

    fun boundsOf(strokes: List<Stroke>, out: RectF) {
        out.setEmpty()
        val one = RectF()
        strokes.forEachIndexed { i, s ->
            pathOf(s).computeBounds(one, true)
            one.inset(-s.width / 2 - 1, -s.width / 2 - 1)
            if (i == 0) out.set(one) else out.union(one)
        }
    }

    /** Where a layer is at scale 1; 0,0 is the point it turns around. */
    fun boundsOf(layer: Layer, frameW: Float, out: RectF) {
        if (layer.kind == LayerKind.DRAW) return boundsOf(layer.strokes, out)
        val (w, h) = when (layer.kind) {
            LayerKind.DRAW -> 0f to 0f
            LayerKind.TEXT -> textLayout(layer, frameW, 1f).let { it.width + 2 * PAD to it.height + PAD }
            LayerKind.IMAGE -> image(layer.imagePath)?.let {
                val s = MEDIA_UNITS / max(it.width, it.height)
                it.width * s to it.height * s
            } ?: (300f to 300f)
            LayerKind.VIDEO -> if (layer.aspect >= 1f) MEDIA_UNITS to MEDIA_UNITS / layer.aspect else MEDIA_UNITS * layer.aspect to MEDIA_UNITS
            LayerKind.AUDIO -> 0f to 0f
            LayerKind.RECT -> 540f to 300f
            LayerKind.LINE -> 600f to 14f
            LayerKind.CIRCLE, LayerKind.TRIANGLE, LayerKind.STAR -> 380f to 380f
        }
        out.set(-w / 2, -h / 2, w / 2, h / 2)
    }

    private fun drawContent(canvas: Canvas, layer: Layer, frameW: Float, typed: Float) {
        boundsOf(layer, frameW, rect)
        paint.color = layer.color
        when (layer.kind) {
            LayerKind.TEXT -> drawText(canvas, layer, frameW, typed)
            LayerKind.IMAGE -> image(layer.imagePath)?.let { canvas.drawBitmap(it, null, rect, paint) }
            LayerKind.VIDEO -> videoFrame(layer)?.let {
                paint.color = Color.WHITE
                canvas.drawBitmap(it, null, rect, paint)
            }
            LayerKind.AUDIO -> Unit
            LayerKind.RECT -> canvas.drawRoundRect(rect, 24f, 24f, paint)
            LayerKind.LINE -> canvas.drawRoundRect(rect, 7f, 7f, paint)
            LayerKind.CIRCLE -> canvas.drawOval(rect, paint)
            LayerKind.TRIANGLE -> canvas.drawPath(polygon(3, 1f), paint)
            LayerKind.STAR -> canvas.drawPath(polygon(10, 0.45f), paint)
            LayerKind.DRAW -> drawStrokes(canvas, layer.strokes, typed)
        }
    }

    /** Points on a circle, every second one pulled in to [inner]. */
    private fun polygon(points: Int, inner: Float) = Path().apply {
        for (i in 0 until points) {
            val r = 190f * if (i % 2 == 1) inner else 1f
            val a = 2 * PI * i / points - PI / 2
            val x = (r * cos(a)).toFloat()
            val y = (r * sin(a)).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }

    private fun drawText(canvas: Canvas, layer: Layer, frameW: Float, typed: Float) {
        if (layer.boxColor != 0) {
            paint.color = layer.boxColor
            canvas.drawRoundRect(rect, 22f, 22f, paint)
        }
        val layout = textLayout(layer, frameW, typed)
        canvas.translate(-layout.width / 2f, -layout.height / 2f)
        if (layer.outline) {
            textPaint.style = Paint.Style.STROKE
            textPaint.strokeWidth = 14f
            textPaint.strokeJoin = Paint.Join.ROUND
            val light = Color.red(layer.color) + Color.green(layer.color) + Color.blue(layer.color) > 200
            textPaint.color = if (light) Color.BLACK else Color.WHITE
            layout.draw(canvas)
        }
        textPaint.style = Paint.Style.FILL
        textPaint.color = layer.color
        layout.draw(canvas)
    }

    /** The untyped part is there but transparent, so lines never jump. */
    private fun textLayout(layer: Layer, frameW: Float, typed: Float): StaticLayout {
        textPaint.style = Paint.Style.FILL
        textPaint.textSize = 96f
        textPaint.typeface = FONTS[layer.font.coerceIn(FONTS.indices)].second
        val text = SpannableString(layer.text.ifEmpty { " " })
        val visible = ceil(text.length * typed).toInt().coerceIn(0, text.length)
        if (visible < text.length) {
            text.setSpan(ForegroundColorSpan(Color.TRANSPARENT), visible, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val width = min(ceil(Layout.getDesiredWidth(text, textPaint)), frameW * 0.9f).toInt().coerceAtLeast(1)
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .build()
    }

    /** Writes everything [feed] promises, decoding the moving clip when there is one. */
    fun feed(ctx: Context, feed: OverlayFeed, layers: List<Layer>, out: OutputStream) {
        readers = feed.videos.map { Reader(ctx, it) }
        videoFrame = { l -> readers.firstOrNull { it.feed.layerId == l.id }?.picture }
        var decoder: Process? = null
        try {
            val picture = feed.picture ?: return write(feed, layers, out)
            decoder = FFmpegRunner.open(ctx, picture.args)
            writeWithPicture(feed, picture, layers, decoder.inputStream, out)
        } finally {
            decoder?.destroy()
            readers.forEach { it.close() }
            readers = emptyList()
        }
    }

    /** Decodes a video layer only while it is on screen. */
    private class Reader(val ctx: Context, val feed: LayerVideoFeed) {
        var picture: Bitmap? = null
        private var process: Process? = null
        private var bytes = ByteArray(0)

        /** Reads the picture for this frame of the timeline, seen or not, so it never falls behind. */
        fun advance(frame: Long) {
            if (frame !in feed.firstFrame until feed.firstFrame + feed.frames) return close()
            val p = process ?: FFmpegRunner.open(ctx, feed.args).also {
                process = it
                bytes = ByteArray(feed.width * feed.height * 4)
            }
            if (!readFully(p.inputStream, bytes)) return
            val b = picture ?: Bitmap.createBitmap(feed.width, feed.height, Bitmap.Config.ARGB_8888).also { picture = it }
            b.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        }

        fun close() {
            process?.destroy()
            process = null
            picture?.recycle()
            picture = null
            bytes = ByteArray(0)
        }
    }

    private var readers: List<Reader> = emptyList()

    /** The frames of a moving clip read from [input], with the layers on top. */
    fun writeWithPicture(feed: OverlayFeed, source: PictureFeed, layers: List<Layer>, input: InputStream, out: OutputStream) {
        val frame = Bitmap.createBitmap(feed.width, feed.height, Bitmap.Config.ARGB_8888)
        val picture = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(frame)
            val inBytes = ByteArray(source.width * source.height * 4)
            val outBytes = ByteArray(feed.width * feed.height * 4)
            val outBuffer = ByteBuffer.wrap(outBytes)
            for (i in 0 until feed.frames) {
                readers.forEach { it.advance(feed.firstFrame + i) }
                // If the file ends early, its last picture stays.
                if (readFully(input, inBytes)) picture.copyPixelsFromBuffer(ByteBuffer.wrap(inBytes))
                else if (i == 0L) throw IllegalStateException("No se pudo leer el video.")
                val ms = feed.timeOf(i)
                canvas.drawColor(Color.BLACK)
                drawPicture(canvas, feed.width, feed.height, picture, source.shownW, source.shownH, source.clip, source.clip.poseAt(ms))
                draw(canvas, feed.width, feed.height, layers, ms)
                outBuffer.rewind()
                frame.copyPixelsToBuffer(outBuffer)
                out.write(outBytes)
            }
        } finally {
            frame.recycle()
            picture.recycle()
        }
    }

    /** Writes the frames of [feed] as straight-alpha BGRA, the way FFmpeg was told to expect them. */
    fun write(feed: OverlayFeed, layers: List<Layer>, out: OutputStream) {
        val bitmap = Bitmap.createBitmap(feed.width, feed.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val pixels = IntArray(feed.width * feed.height)
            val bytes = ByteArray(pixels.size * 4)
            val ints = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            var blank = false
            for (i in 0 until feed.frames) {
                val ms = feed.timeOf(i)
                readers.forEach { it.advance(feed.firstFrame + i) }
                val empty = layers.none { it.isActiveAt(ms) }
                if (!empty || !blank) {
                    bitmap.eraseColor(Color.TRANSPARENT)
                    draw(canvas, feed.width, feed.height, layers, ms)
                    bitmap.getPixels(pixels, 0, feed.width, 0, 0, feed.width, feed.height)
                    ints.rewind()
                    ints.put(pixels)
                }
                blank = empty
                out.write(bytes)
            }
        } finally {
            bitmap.recycle()
        }
    }
}

/** False when the stream ends first. */
private fun readFully(input: InputStream, into: ByteArray): Boolean {
    var n = 0
    while (n < into.size) {
        val r = input.read(into, n, into.size - n)
        if (r < 0) return false
        n += r
    }
    return true
}
