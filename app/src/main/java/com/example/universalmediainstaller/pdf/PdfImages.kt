package com.example.universalmediainstaller.pdf

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Sheets as pictures, and pictures as sheets. Android's renderer takes one page at a time, hence the locks. */
class PdfImages : Closeable {
    private class Opened(val fd: ParcelFileDescriptor, val renderer: PdfRenderer)

    private val opened = HashMap<PdfSource, Opened>()
    private var closed = false

    /** Throws SecurityException when the file asks for a password. */
    @Synchronized
    fun pageCount(source: PdfSource): Int = if (source.isImage) 1 else open(source).renderer.pageCount

    private fun open(source: PdfSource): Opened {
        check(!closed)
        return opened.getOrPut(source) {
            val fd = ParcelFileDescriptor.open(source.file, ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                Opened(fd, PdfRenderer(fd))
            } catch (e: Throwable) {
                runCatching { fd.close() }
                throw e
            }
        }
    }

    /** The sheet without the user's turn, about [longSide] pixels at most. */
    fun small(page: PdfPage, longSide: Int): Bitmap =
        if (page.source.isImage) photo(page.source.file, longSide) else sheet(page) { w, h -> longSide / max(w, h) }

    /** The sheet ready to be saved as a photo: 200 dots per inch, as a good scan. */
    fun full(page: PdfPage): Bitmap {
        val b = if (page.source.isImage) photo(page.source.file, MAX_SIDE)
        else sheet(page) { w, h -> min(200f / 72, MAX_SIDE / max(w, h)) }
        return turned(b, page.rotation)
    }

    @Synchronized
    private fun sheet(page: PdfPage, scale: (Float, Float) -> Float): Bitmap =
        open(page.source).renderer.openPage(page.index).use { p ->
            val s = scale(p.width.toFloat(), p.height.toFloat())
            val b = Bitmap.createBitmap(max(1, (p.width * s).roundToInt()), max(1, (p.height * s).roundToInt()), Bitmap.Config.ARGB_8888)
            b.eraseColor(Color.WHITE)
            p.render(b, null, null, if (s > 1.5f) PdfRenderer.Page.RENDER_MODE_FOR_PRINT else PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            b
        }

    @Synchronized
    override fun close() {
        closed = true
        opened.values.forEach { runCatching { it.renderer.close() }; runCatching { it.fd.close() } }
        opened.clear()
    }

    companion object {
        const val MAX_SIDE = 4000

        fun turned(b: Bitmap, degrees: Int): Bitmap =
            if (degrees == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)

        private fun orientation(file: File) = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        fun isPhoto(file: File): Boolean {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, o)
            return o.outWidth > 0 && o.outHeight > 0
        }

        /** Upright, on white, and no longer than [longSide]. */
        private fun photo(file: File, longSide: Int): Bitmap {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, o)
            val long = max(o.outWidth, o.outHeight)
            var sample = 1
            while (long / (sample * 2) >= longSide) sample *= 2
            val raw = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw IllegalStateException("No se pudo leer la foto")
            val m = Matrix()
            when (orientation(file)) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            }
            val s = min(1f, longSide.toFloat() / max(raw.width, raw.height))
            m.postScale(s, s)
            val b = if (m.isIdentity) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            if (!b.hasAlpha()) return b
            return Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888).also {
                Canvas(it).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
            }
        }

        /** A photo as a sheet: of its own shape, or centered on an A4. Upright JPEGs go in untouched. */
        fun addTo(doc: PDDocument, page: PdfPage, a4: Boolean) {
            val file = page.source.file
            val bytes = if (file.length() < 40L * 1024 * 1024) file.readBytes() else ByteArray(0)
            val o = orientation(file)
            val upright = o == ExifInterface.ORIENTATION_NORMAL || o == ExifInterface.ORIENTATION_UNDEFINED
            val image = if (upright && PdfPages.jpegComponents(bytes) == 3) JPEGFactory.createFromStream(doc, ByteArrayInputStream(bytes))
            else JPEGFactory.createFromImage(doc, photo(file, MAX_SIDE), 0.92f)
            val w = image.width.toFloat()
            val h = image.height.toFloat()
            val short = PDRectangle.A4.width
            val long = PDRectangle.A4.height
            val box = when {
                a4 -> if (w > h) PDRectangle(long, short) else PDRectangle(short, long)
                w > h -> PDRectangle(short * w / h, short)
                else -> PDRectangle(short, short * h / w)
            }
            val margin = if (a4) 24f else 0f
            val s = min((box.width - 2 * margin) / w, (box.height - 2 * margin) / h)
            val sheet = PDPage(box)
            doc.addPage(sheet)
            PDPageContentStream(doc, sheet).use {
                it.drawImage(image, (box.width - w * s) / 2, (box.height - h * s) / 2, w * s, h * s)
            }
            sheet.rotation = page.rotation
        }
    }
}
