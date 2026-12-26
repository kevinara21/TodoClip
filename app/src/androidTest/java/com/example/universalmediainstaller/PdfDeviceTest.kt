package com.example.universalmediainstaller

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.universalmediainstaller.pdf.PdfActivity
import com.example.universalmediainstaller.pdf.PdfImages
import com.example.universalmediainstaller.pdf.PdfPage
import com.example.universalmediainstaller.pdf.PdfSource
import com.example.universalmediainstaller.pdf.PdfWriter
import com.example.universalmediainstaller.ui.TrimView
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** What only a phone can do with PDFs: draw them, put photos in them and feel the fingers. Saves nothing outside the cache. */
@RunWith(AndroidJUnit4::class)
class PdfDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val dir = File(ctx.cacheDir, "downloads/pdftest")

    @Before fun start() { dir.mkdirs(); PDFBoxResourceLoader.init(ctx) }
    @After fun end() { dir.deleteRecursively() }

    private fun photo(name: String, w: Int, h: Int, color: Int, png: Boolean = false): PdfSource {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(b).drawRect(0f, 0f, w.toFloat(), h / 2f, Paint().apply { this.color = color }) // the other half: transparent, or black
        val f = File(dir, name)
        f.outputStream().use { b.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 95, it) }
        return PdfSource(f, name, true)
    }

    private fun near(expected: Int, b: Bitmap, x: Float, y: Float) {
        val c = b.getPixel((b.width * x).toInt(), (b.height * y).toInt())
        assertTrue(
            "${Integer.toHexString(c)} at $x,$y",
            listOf(Color.red(c) - Color.red(expected), Color.green(c) - Color.green(expected), Color.blue(c) - Color.blue(expected)).all { it in -12..12 }
        )
    }

    private fun build(name: String, a4: Boolean, vararg pages: PdfPage) =
        File(dir, name).also { f -> PdfWriter.write(pages.toList(), f, { d, p -> PdfImages.addTo(d, p, a4) }) }

    @Test fun photosToPdfAndBack() {
        val red = photo("r.jpg", 600, 900, Color.RED)
        val blue = photo("b.png", 900, 600, Color.BLUE, png = true)
        val pdf = PdfSource(build("o.pdf", false, PdfPage(1, red, 0), PdfPage(2, blue, 0), PdfPage(3, red, 0, 90)), "o", false)
        PdfImages().use { img ->
            assertEquals(3, img.pageCount(pdf))
            val one = img.full(PdfPage(1, pdf, 0))
            assertEquals(1.5f, one.height.toFloat() / one.width, 0.01f)
            near(Color.RED, one, 0.5f, 0.2f); near(Color.BLACK, one, 0.5f, 0.8f)
            val two = img.full(PdfPage(2, pdf, 1))
            assertTrue(two.width > two.height)
            near(Color.BLUE, two, 0.5f, 0.2f); near(Color.WHITE, two, 0.5f, 0.8f)
            val three = img.full(PdfPage(3, pdf, 2)) // turned clockwise: the top goes to the right
            assertTrue(three.width > three.height)
            near(Color.RED, three, 0.8f, 0.5f); near(Color.BLACK, three, 0.2f, 0.5f)
            near(Color.RED, img.full(PdfPage(4, pdf, 0, 180)), 0.5f, 0.8f)
        }
        val a4 = PdfSource(build("a4.pdf", true, PdfPage(1, red, 0)), "a4", false)
        PdfImages().use { near(Color.WHITE, it.full(PdfPage(1, a4, 0)), 0.01f, 0.2f) }
    }

    private fun touch(action: Int, x: Float, y: Float, down: Long) {
        val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        ins.sendPointerSync(e)
        e.recycle()
    }

    private fun centre(v: View): Pair<Float, Float> {
        val at = IntArray(2)
        v.getLocationOnScreen(at)
        return at[0] + v.width / 2f to at[1] + v.height / 2f
    }

    @Test fun fingersSortTheSheets() {
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN)
        val f = build("doc.pdf", false, *colors.mapIndexed { i, c -> PdfPage(i + 1L, photo("$i.jpg", 600, 850, c), 0) }.toTypedArray())
        val uri: Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
        val a = ins.startActivitySync(PdfActivity.intent(ctx, listOf(uri)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as PdfActivity
        try {
            val grid = a.findViewById<RecyclerView>(R.id.pageGrid)
            val until = SystemClock.uptimeMillis() + 10_000
            while (grid.childCount < 5 && SystemClock.uptimeMillis() < until) SystemClock.sleep(100)
            SystemClock.sleep(1000)
            fun title() = a.findViewById<android.widget.TextView>(R.id.pdfInfo).text.toString()
            fun shot(n: String) = ins.uiAutomation.takeScreenshot()?.let { b ->
                File(ctx.cacheDir, "shot_$n.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            /** The color of the sheet in each place, read from the picture shown. */
            fun shown() = (0 until 5).map { i ->
                val v = grid.findViewHolderForAdapterPosition(i)!!.itemView.findViewById<android.widget.ImageView>(R.id.pageImage)
                val b = (v.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                val c = b.getPixel(b.width / 2, b.height / 5)
                colors.indexOfFirst { listOf(Color.red(it) - Color.red(c), Color.green(it) - Color.green(c), Color.blue(it) - Color.blue(c)).all { d -> d in -20..20 } } + 1
            }
            assertEquals(listOf(1, 2, 3, 4, 5), shown())
            shot("0")
            val (x1, y1) = centre(grid.findViewHolderForAdapterPosition(0)!!.itemView)
            val (x3, y3) = centre(grid.findViewHolderForAdapterPosition(2)!!.itemView)
            val down = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, x1, y1, down)
            SystemClock.sleep(800)
            for (i in 1..20) { touch(MotionEvent.ACTION_MOVE, x1 + (x3 - x1) * i / 20, y1 + (y3 - y1) * i / 20, down); SystemClock.sleep(25) }
            shot("1")
            SystemClock.sleep(300)
            touch(MotionEvent.ACTION_UP, x3, y3, down)
            SystemClock.sleep(900)
            assertEquals(listOf(2, 3, 1, 4, 5), shown())
            assertTrue((0 until 5).all { grid.findViewHolderForAdapterPosition(it)!!.itemView.let { v -> v.scaleX == 1f && v.alpha == 1f } })
            // A tap chooses, the button removes, and undo brings it back.
            val tap = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, x1, y1, tap); touch(MotionEvent.ACTION_UP, x1, y1, tap)
            SystemClock.sleep(500)
            assertEquals(ctx.resources.getQuantityString(R.plurals.pdf_info_selected, 1, 1, 5), title())
            shot("2")
            ins.runOnMainSync { a.findViewById<View>(R.id.btnDelete).performClick() }
            SystemClock.sleep(700)
            assertEquals(4, grid.adapter!!.itemCount)
            ins.runOnMainSync { a.findViewById<View>(R.id.btnUndo).performClick() }
            SystemClock.sleep(700)
            assertEquals(listOf(2, 3, 1, 4, 5), shown())
        } finally {
            ins.runOnMainSync { a.finish() }
        }
    }

    @Test fun convertCanBeCleared() {
        val f = File(dir, "tono.wav")
        val pcm = ByteArray(16_000 * 2 * 3)
        val head = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(16_000).putInt(32_000).putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size)
        f.writeBytes(head.array() + pcm)
        val a = ins.startActivitySync(android.content.Intent(ctx, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        ins.runOnMainSync { a.selectTab(R.id.nav_convert) }
        com.example.universalmediainstaller.convert.ConvertInputBus.pending.value = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
        fun seen(id: Int) = a.findViewById<View>(id).isShown
        val until = SystemClock.uptimeMillis() + 8000
        while (!seen(R.id.btnClear) && SystemClock.uptimeMillis() < until) SystemClock.sleep(100)
        assertTrue(seen(R.id.btnClear) && seen(R.id.btnConvert) && seen(R.id.trimView))
        ins.runOnMainSync { a.findViewById<View>(R.id.btnClear).performClick() }
        SystemClock.sleep(700)
        assertTrue(listOf(R.id.btnClear, R.id.btnConvert, R.id.optionsCard, R.id.trimView).none(::seen))
        assertEquals(ctx.getString(R.string.convert_pick), a.findViewById<android.widget.TextView>(R.id.inputName).text.toString())
        assertTrue(f.exists())
    }

    @Test fun theCutMovesWhole() = ins.runOnMainSync {
        val v = TrimView(android.view.ContextThemeWrapper(ctx, R.style.Theme_UniversalMediaInstaller))
        v.setMedia(60_000, ShortArray(6001) { 9000 }, emptyArray())
        v.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        v.layout(0, 0, 1000, v.measuredHeight)
        v.setRange(20_000, 30_000)
        fun go(action: Int, x: Float) = MotionEvent.obtain(0, 0, action, x, 20f, 0).let { v.onTouchEvent(it); it.recycle() }
        go(MotionEvent.ACTION_DOWN, 420f)
        for (x in 420..600 step 20) go(MotionEvent.ACTION_MOVE, x.toFloat())
        go(MotionEvent.ACTION_UP, 600f)
        assertTrue("${v.startMs}", v.startMs in 28_000..36_000)
        assertEquals(10_000L, v.endMs - v.startMs)
        // To the very end: it stops there without shrinking.
        val inside = 420f + 180
        go(MotionEvent.ACTION_DOWN, inside)
        for (x in 600..990 step 30) go(MotionEvent.ACTION_MOVE, x.toFloat())
        go(MotionEvent.ACTION_UP, 990f)
        assertEquals(50_000L to 60_000L, v.startMs to v.endMs)
        // A tap inside only moves the line.
        go(MotionEvent.ACTION_DOWN, 900f); go(MotionEvent.ACTION_UP, 900f)
        assertEquals(50_000L to 60_000L, v.startMs to v.endMs)
        assertTrue(v.positionMs > 50_000L)
    }
}
