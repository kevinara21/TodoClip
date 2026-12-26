package com.example.universalmediainstaller.editor

import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.universalmediainstaller.convert.FFmpegRunner
import com.example.universalmediainstaller.convert.TrimMedia
import com.example.universalmediainstaller.core.Engine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.concurrent.thread

/** Real exports with the phone's own FFmpeg and Canvas, in a temporary folder. */
@RunWith(AndroidJUnit4::class)
class EditorDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun ffmpeg(vararg args: String) {
        val r = FFmpegRunner.run(ctx, args.toList(), {}) {}
        assertEquals(r.toString().takeLast(1500), 0, r.exitCode)
    }

    @Test fun exportsLayersKeyframesAndCurves() {
        Engine.ensureInit(ctx)
        val dir = File(ctx.cacheDir, "editor-device-test").apply { deleteRecursively(); mkdirs() }
        val src = File(dir, "src.mp4")
        ffmpeg("-v", "error", "-y", "-f", "lavfi", "-i", "color=blue:s=1280x720:r=30:d=4", "-f", "lavfi", "-i", "sine=d=4",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-c:a", "aac", src.path)
        val m = EditorMedia("m", "m", src.path, true, 4_000, 1280, 720, true)
        var p = EditorProject().addVideo(m)
        p = p.split(p.video[0].id, 2_000)
        val second = p.video[1].id
        // The second piece shrinks with a curve; the first has a star that moves with keyframes.
        p = p.toggleKey(second, 2_100).toggleKey(second, 3_500).setPose(second, 3_500, Pose(scale = 0.4f))
        p = p.setCurve(second, p.video[1].keys[0], Curve.PRESETS[5].second, false)
        p = p.addLayer(Layer(0, LayerKind.TEXT, 0, 4_000, text = "Hola ñandú", color = Color.YELLOW, enter = Motion.TYPE, base = Pose(y = 0.8f)), 0)
        p = p.addLayer(Layer(0, LayerKind.STAR, 0, 2_000, color = Color.RED, enter = Motion.NONE, exit = Motion.NONE), 0)
        val star = p.layers[1].id
        p = p.toggleKey(star, 0).setPose(star, 0, Pose(x = 0.2f, y = 0.4f)).toggleKey(star, 1_500).setPose(star, 1_500, Pose(x = 0.8f, y = 0.4f))
        val out = File(dir, "out.mp4")
        val plan = EditorRenderer.plan(EditorExport(p, ExportFormat.MP4, 1080, out.name, 60), dir, out)
        plan.lists.forEach { (f, t) -> f.writeText(t) }
        val renderer = LayerRenderer()
        val began = System.currentTimeMillis()
        for (s in plan.steps) {
            var error: Throwable? = null
            var feeder: Thread? = null
            val r = FFmpegRunner.run(ctx, s.args, { proc ->
                s.overlay?.let { o ->
                    feeder = thread { try { proc.outputStream.use { renderer.feed(ctx, o, p.layers, it) } } catch (t: Throwable) { error = t; proc.destroy() } }
                }
            }) {}
            feeder?.join()
            assertEquals("$error $r".takeLast(1500), 0, r.exitCode)
        }
        android.util.Log.i("EditorDeviceTest", "4 s a 1080p60 en ${System.currentTimeMillis() - began} ms")
        fun frame(at: String): android.graphics.Bitmap {
            val png = File(dir, "f$at.png")
            ffmpeg("-v", "error", "-y", "-ss", at, "-i", out.path, "-frames:v", "1", png.path)
            return BitmapFactory.decodeFile(png.path)
        }
        val a = frame("0.02")
        assertEquals(1920 to 1080, a.width to a.height)
        fun isRed(c: Int) = Color.red(c) > 180 && Color.green(c) < 80 && Color.blue(c) < 80
        fun isBlue(c: Int) = Color.blue(c) > 180 && Color.red(c) < 80
        assertTrue(isRed(a.getPixel(384, 432)) && isBlue(a.getPixel(1536, 432)))
        val b = frame("1.8")
        assertTrue(isRed(b.getPixel(1536, 432)) && isBlue(b.getPixel(384, 432)))
        assertTrue((700 until 1220 step 2).any { x -> b.getPixel(x, 864).let { Color.red(it) > 200 && Color.green(it) > 200 && Color.blue(it) < 90 } })
        val c = frame("3.8")
        assertTrue(isBlue(c.getPixel(960, 540)))
        assertTrue(c.getPixel(100, 100).let { Color.blue(it) < 40 }) // the clip shrank and left black around it
    }

    @Test fun exportsVideosOverTheVideo() {
        Engine.ensureInit(ctx)
        val dir = File(ctx.cacheDir, "editor-device-test-3").apply { deleteRecursively(); mkdirs() }
        val back = File(dir, "back.mp4")
        val over = File(dir, "over.mp4")
        ffmpeg("-v", "error", "-y", "-f", "lavfi", "-i", "color=blue:s=1280x720:r=30:d=3", "-pix_fmt", "yuv420p", "-c:v", "libx264", back.path)
        // Red the first second, green after it, with sound.
        ffmpeg("-v", "error", "-y", "-f", "lavfi", "-i", "color=red:s=640x360:r=30:d=1", "-f", "lavfi", "-i", "color=lime:s=640x360:r=30:d=1",
            "-f", "lavfi", "-i", "sine=f=500:d=2", "-filter_complex", "[0:v][1:v]concat=n=2:v=1:a=0[v];[2:a]volume=4[a]", "-map", "[v]", "-map", "[a]",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-c:a", "aac", over.path)
        val store = EditorStore(ctx)
        var p = EditorProject().addVideo(EditorMedia("b", "b", back.path, true, 3_000, 1280, 720, false, 30f)).withFps(60)
        val o = EditorMedia("o", "o", over.path, true, 2_000, 640, 360, true, 30f)
        p = p.addMediaLayer(o, LayerKind.VIDEO, 500)
        val top = p.layers[0].id
        p = p.updateLayer(top) { it.copy(enter = Motion.NONE, exit = Motion.NONE) }.extractAudio(top)
        // A saved project comes back the same.
        store.save("project_devicetest", "Prueba", p)
        try {
            assertEquals(p, store.load("project_devicetest"))
            assertEquals("Prueba", store.list().first { it.id == "project_devicetest" }.name)
        } finally {
            store.deleteProject("project_devicetest")
        }
        val out = File(dir, "out.mp4")
        val plan = EditorRenderer.plan(EditorExport(p, ExportFormat.MP4, 720, out.name, 60), dir, out)
        plan.lists.forEach { (f, t) -> f.writeText(t) }
        val renderer = LayerRenderer()
        for (s in plan.steps) {
            var error: Throwable? = null
            var feeder: Thread? = null
            val r = FFmpegRunner.run(ctx, s.args, { proc ->
                s.overlay?.let { f ->
                    feeder = thread { try { proc.outputStream.use { renderer.feed(ctx, f, p.layers, it) } } catch (t: Throwable) { error = t; proc.destroy() } }
                }
            }) {}
            feeder?.join()
            assertEquals("$error $r".takeLast(1500), 0, r.exitCode)
        }
        fun center(at: String): Triple<Int, Int, Int> {
            val png = File(dir, "f$at.png")
            ffmpeg("-v", "error", "-y", "-ss", at, "-i", out.path, "-frames:v", "1", png.path)
            return BitmapFactory.decodeFile(png.path).getPixel(640, 360).let { Triple(Color.red(it), Color.green(it), Color.blue(it)) }
        }
        center("0.40").let { (r, g, b) -> assertTrue("$r $g $b", b > 180 && r < 80) }
        center("0.55").let { (r, g, b) -> assertTrue("$r $g $b", r > 180 && b < 80) }
        center("1.45").let { (r, g, b) -> assertTrue("$r $g $b", r > 180 && g < 80) }
        center("1.55").let { (r, g, b) -> assertTrue("$r $g $b", g > 180 && r < 80) }
        center("2.60").let { (r, g, b) -> assertTrue("$r $g $b", b > 180 && g < 80) }
        // The extracted sound is where the picture is; also checks the waves of the Convert tab.
        val peaks = ShortArray(301)
        assertTrue(TrimMedia.readPeaks(ctx, android.net.Uri.fromFile(out), peaks, { false }, {}))
        assertTrue("${peaks[20]} ${peaks[150]} ${peaks[280]}", peaks[20] < 300 && peaks[150] > 3_000 && peaks[280] < 300)
    }

    /** Projects saved by version 3, when there was only one and it had neither name nor frame rate. */
    @Test fun opensProjectsFromBefore() {
        Engine.ensureInit(ctx)
        val src = File(ctx.cacheDir, "old-project.mp4")
        ffmpeg("-v", "error", "-y", "-f", "lavfi", "-i", "color=red:s=320x180:r=60:d=2", "-pix_fmt", "yuv420p", "-c:v", "libx264", src.path)
        val file = File(ctx.noBackupFilesDir, "editor/project_devicetest.json")
        try {
            file.writeText("""{"media":[{"id":"a","name":"a.mp4","path":"${src.path}","video":true,"duration":2000,"w":320,"h":180,"audio":false}],
                "videoClips":[{"id":1,"media":"a","in":0,"out":1234,"start":0,"volume":1}],"audioClips":[]}""")
            val store = EditorStore(ctx)
            store.deleteUnused()
            assertTrue(src.exists())
            val p = store.load("project_devicetest")!!
            assertEquals(60, p.fps)
            assertEquals(74L, p.frameOf(p.video.single().durationMs)) // whole pictures
            assertEquals(EditorStore.DEFAULT_NAME, store.list().first { it.id == "project_devicetest" }.name)
        } finally {
            file.delete()
            src.delete()
        }
    }

    @Test fun exportsEffectsMasksAndDrawings() {
        Engine.ensureInit(ctx)
        val dir = File(ctx.cacheDir, "editor-device-test-2").apply { deleteRecursively(); mkdirs() }
        val src = File(dir, "src.mp4")
        ffmpeg("-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=s=1280x720:r=30:d=1", "-pix_fmt", "yuv420p", "-c:v", "libx264", src.path)
        var p = EditorProject().addVideo(EditorMedia("m", "m", src.path, true, 1_000, 1280, 720, false))
        val id = p.video[0].id
        p = p.setMask(id, Mask(MaskShape.CIRCLE, feather = 0.1f)).setPose(id, 0, Pose(fx = Fx(blur = 0.3f, saturation = -1f)))
        fun still(layer: Layer) { p = p.addLayer(layer.copy(durationMs = 1_000, enter = Motion.NONE, exit = Motion.NONE), 0) }
        still(Layer(0, LayerKind.TEXT, 0, 0, text = "Neón", color = Color.CYAN, outline = false, base = Pose(0.5f, 0.15f, 1.5f, fx = Fx(glow = 1f))))
        still(Layer(0, LayerKind.RECT, 0, 0, color = Color.RED, base = Pose(0.12f, 0.8f, 0.5f), mask = Mask(MaskShape.HEART, width = 1f, height = 1f)))
        still(Layer(0, LayerKind.DRAW, 0, 0, base = Pose(0.88f, 0.5f), strokes = listOf(
            Stroke(listOf(-100f, -100f, 100f, -100f, 100f, 100f, -100f, 100f), Color.GREEN, 14f, closed = true, filled = true))))
        still(Layer(0, LayerKind.DRAW, 0, 0, base = Pose(0.88f, 0.85f), strokes = listOf(
            Stroke(listOf(-120f, 0f, -60f, -60f, 0f, 0f, 60f, 60f, 120f, 0f), Color.YELLOW, 14f))))
        val out = File(dir, "out.mp4")
        val plan = EditorRenderer.plan(EditorExport(p, ExportFormat.MP4, 1080, out.name, 30), dir, out)
        plan.lists.forEach { (f, t) -> f.writeText(t) }
        val renderer = LayerRenderer()
        val began = System.currentTimeMillis()
        for (s in plan.steps) {
            var error: Throwable? = null
            var feeder: Thread? = null
            val r = FFmpegRunner.run(ctx, s.args, { proc ->
                s.overlay?.let { o ->
                    feeder = thread { try { proc.outputStream.use { renderer.feed(ctx, o, p.layers, it) } } catch (t: Throwable) { error = t; proc.destroy() } }
                }
            }) {}
            feeder?.join()
            assertEquals("$error $r".takeLast(1500), 0, r.exitCode)
        }
        android.util.Log.i("EditorDeviceTest", "efectos: 1 s a 1080p30 en ${System.currentTimeMillis() - began} ms")
        val png = File(dir, "frame.png")
        ffmpeg("-v", "error", "-y", "-ss", "0.5", "-i", out.path, "-frames:v", "1", png.path)
        val f = BitmapFactory.decodeFile(png.path)
        fun rgb(x: Int, y: Int) = f.getPixel(x, y).let { Triple(Color.red(it), Color.green(it), Color.blue(it)) }
        val (r, g, bl) = rgb(960, 640)
        assertTrue("gris en el centro: $r $g $bl", maxOf(r, g, bl) - minOf(r, g, bl) < 25 && r > 20)
        rgb(500, 60).let { (a, b, c) -> assertTrue("fuera de la máscara: $a $b $c", a < 40 && b < 60 && c < 60) }
        rgb(1690, 540).let { (a, b, c) -> assertTrue("dibujo relleno: $a $b $c", b > 180 && a < 80 && c < 80) }
        rgb(230, 864).let { (a, b, c) -> assertTrue("corazón: $a $b $c", a > 180 && b < 80 && c < 80) }
        rgb(110, 930).let { (a, _, _) -> assertTrue("fuera del corazón: $a", a < 60) }
    }
}
