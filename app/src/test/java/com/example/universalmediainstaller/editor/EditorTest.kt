package com.example.universalmediainstaller.editor

import com.example.universalmediainstaller.convert.ConvertOp
import com.example.universalmediainstaller.convert.ConvertRequest
import com.example.universalmediainstaller.convert.FFmpegArgs
import com.example.universalmediainstaller.convert.InputInfo
import com.example.universalmediainstaller.convert.InputKind
import com.example.universalmediainstaller.convert.SpeedOption
import com.example.universalmediainstaller.gallery.TikTokPhotos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

class EditorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun media(id: String, ms: Long, video: Boolean) = EditorMedia(id, id, id, video, ms, 640, 360)
    private val v1 = media("v1", 10_000, true)
    private val v2 = media("v2", 5_000, true)
    private val a1 = media("a1", 4_000, false)
    private val a2 = media("a2", 3_000, false)

    private fun starts(l: List<Clip>) = l.map { it.startMs }

    @Test fun mainTrackHasNoGaps() {
        var p = EditorProject().addVideo(v1).addVideo(v2)
        assertEquals(listOf(0L, 10_000L), starts(p.video))
        p = p.split(p.video[0].id, 4_000)
        assertEquals(listOf(0L, 4_000L, 10_000L), starts(p.video))
        assertEquals(4_000L, p.video[1].inMs)
        p = p.delete(p.video[0].id)
        assertEquals(listOf(0L, 6_000L), starts(p.video))
        assertEquals(11_000L, p.durationMs)
        p = p.moveMain(p.video[1].id, 0)
        assertEquals(listOf("v2", "v1"), p.video.map { it.mediaId })
        assertEquals(listOf(0L, 5_000L), starts(p.video))
    }

    @Test fun audioOnlyIsJoinedInOrder() {
        val p = EditorProject().addAudio(a1, 0).addAudio(a2, 0)
        assertEquals(listOf("a1", "a2"), p.audio.map { it.mediaId })
        assertEquals(listOf(0L, 4_000L), starts(p.audio))
        assertEquals(7_000L, p.durationMs)
    }

    @Test fun overlayMovesFreelyWithoutOverlap() {
        var p = EditorProject().addVideo(v1).addAudio(a1, 2_000)
        assertEquals(2_000L, p.audio[0].startMs)
        p = p.addAudio(a2, 3_000) // lands on a1, goes after it
        assertEquals(listOf(2_000L, 6_000L), starts(p.audio))
        p = p.moveOverlay(p.audio[1].id, 0) // needs 3 s, pushes a1
        assertEquals(listOf("a2", "a1"), p.audio.map { it.mediaId })
        assertEquals(listOf(0L, 3_000L), starts(p.audio))
        assertEquals(10_000L, p.durationMs)
    }

    @Test fun trimmingOverlayKeepsOtherEdge() {
        var p = EditorProject().addVideo(v1).addAudio(a1, 2_000)
        val id = p.audio[0].id
        p = p.trim(id, 1_000, 4_000)
        assertEquals(3_000L, p.audio[0].startMs)
        assertEquals(6_000L, p.audio[0].endMs)
        p = p.trim(id, -500, 9_000)
        assertEquals(2_000L, p.audio[0].startMs)
        assertEquals(4_000L, p.audio[0].outMs)
        p = p.trim(id, 3_990, 4_000)
        assertEquals(33L, p.audio[0].durationMs) // one picture at least
    }

    @Test fun closingGapsAndMerging() {
        var p = EditorProject().addVideo(v1).addAudio(a1, 1_000).addAudio(a2, 6_000)
        assertTrue(p.hasAudioGaps)
        p = p.closeAudioGaps()
        assertEquals(listOf(0L, 4_000L), starts(p.audio))
        val s = p.split(p.video[0].id, 5_000)
        assertEquals(1, EditorProject.merged(s.video).size)
        assertEquals(2, EditorProject.merged(s.setVolume(s.video[0].id, 0.5f).video).size)
    }

    private fun peaks(vararg parts: Pair<Int, Int>) =
        parts.flatMap { (ms, level) -> List(ms / Waveform.BIN_MS.toInt()) { level.toShort() } }.toShortArray()

    @Test fun silencesAreFoundAndRemoved() {
        val pk = peaks(1000 to 0, 1000 to 9000, 200 to 0, 800 to 9000, 1000 to 10, 1000 to 9000)
        val r = SilenceDetector.soundRanges(pk, 0, 5_000, -38f, 500)
        assertEquals(listOf(900L..3100L, 3900L..5000L), r)
        assertTrue(SilenceDetector.soundRanges(peaks(1000 to 0), 0, 1000, -38f, 500).isEmpty())

        val m = media("s", 5_000, false)
        var p = EditorProject().addVideo(v1).addAudio(m, 1_000).addAudio(a2, 7_000)
        p = p.keepRanges(p.audio[0].id, r)
        assertEquals(listOf(1_000L, 3_200L, 5_300L), starts(p.audio))
        assertEquals(3, (p.audio).map { it.id }.toSet().size)
    }

    // ---- real FFmpeg, when the computer has it

    private fun exec(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(out.takeLast(1500), 0, p.waitFor())
        return out
    }

    private fun probe(f: File, stream: String, entry: String) =
        exec("ffprobe", "-v", "error", "-select_streams", stream, "-count_packets", "-show_entries", entry, "-of", "csv=p=0", f.path).trim().trim(',')

    private fun render(p: EditorProject, format: ExportFormat, shortSide: Int = 0): File {
        val dir = tmp.newFolder()
        val out = File(dir, "out.${format.extension}")
        val plan = EditorRenderer.plan(EditorExport(p, format, shortSide, out.name), dir, out)
        plan.lists.forEach { (f, t) -> f.writeText(t) }
        plan.steps.forEach { exec("ffmpeg", *it.args.toTypedArray()) }
        return out
    }

    private fun peaksOf(f: File): ShortArray {
        val pcm = File(tmp.newFolder(), "x.pcm")
        exec("ffmpeg", *Waveform.decodeArgs(f.path, pcm.path).toTypedArray())
        return Waveform.peaks(pcm)
    }

    private fun loudness(pk: ShortArray, ms: Long) = pk[(ms / Waveform.BIN_MS).toInt()].toInt()

    private fun near(a: Float, b: Float) = assertEquals(a, b, 0.001f)

    @Test fun layerKeyframes() {
        var p = EditorProject().addVideo(v1).addLayer(Layer(0, LayerKind.TEXT, 0, 3000, text = "a"), 2_000)
        val id = p.layers[0].id
        assertTrue(p.clip(id) == null && p.has(id))
        p = p.updateLayer(id) { it.withPose(2_500, Pose(x = 0.2f)) } // no keyframes: moves the whole layer
        assertTrue(p.layers[0].keys.isEmpty()); near(0.2f, p.layers[0].poseAt(4_000).x)
        p = p.updateLayer(id) { it.withKey(2_000).withKey(4_000).withPose(4_000, Pose(x = 0.8f, scale = 3f)) }
        p = p.setCurve(id, p.layers[0].keys[0], Curve.PRESETS[1].second, false)
        near(0.5f, p.layers[0].poseAt(3_000).x); near(2f, p.layers[0].poseAt(3_000).scale)
        near(0.8f, p.layers[0].poseAt(4_900).x)
        p = p.trimLayer(id, 2_500, 5_000) // the keyframes stay where they were in the video
        near(0.5f, p.layers[0].poseAt(3_000).x)
        assertEquals(1, p.layers[0].withoutKey(4_000).keys.size)
        near(0.2f, p.layers[0].withoutKey(4_000).withoutKey(2_000).base.x)
        assertEquals(1_000L, p.addLayer(Layer(0, LayerKind.STAR, 0, 3000), 9_990).layers.last().durationMs)
        assertEquals(0, p.delete(id).layers.size)
        assertEquals(3, p.duplicate(id).duplicate(p.video[0].id).let { q -> (q.video.map { it.id } + q.layers.map { it.id }).toSet().size + q.video.size - 3 })
    }

    @Test fun layerAnimationsStartAwayAndSettle() {
        for (m in Motion.values()) {
            val l = Layer(1, LayerKind.TEXT, 1_000, 2_000, text = "a", enter = m, exit = m)
            val mid = l.shownAt(2_000)
            near(0.5f, mid.pose.x); near(0.5f, mid.pose.y); near(1f, mid.pose.scale); near(1f, mid.pose.alpha); near(1f, mid.typed)
            for (at in listOf(1_000L, 3_000L)) if (m != Motion.NONE) {
                val s = l.shownAt(at)
                assertTrue("$m", s.pose.alpha < 0.01f || s.pose.x !in -0.4f..1.4f || s.pose.y !in -0.4f..1.4f || s.typed < 0.01f)
            }
        }
    }

    @Test fun curves() {
        for ((name, c) in Curve.PRESETS) { near(0f, c.at(0f)); near(1f, c.at(1f)); assertTrue(name, abs(c.at(0.999f) - 1f) < 0.03f) }
        for (i in 0..10) near(i / 10f, Curve.PRESETS[1].second.at(i / 10f))
        near(0.5f, Curve.SMOOTH.at(0.5f))
        assertTrue(Curve(0.34f, 1.45f, 0.64f, 1f).at(0.5f) > 1f)
    }

    @Test fun clipKeyframesSurviveCuts() {
        var p = EditorProject().addVideo(v1)
        val id = p.video[0].id
        p = p.toggleKey(id, 2_000).toggleKey(id, 6_000).setPose(id, 6_000, Pose(scale = 3f))
        val before = (0L..9_000L step 500).map { p.mainClipAt(it)!!.poseAt(it) }
        assertEquals(1, EditorProject.merged(p.split(id, 4_000).video).size)
        val s = p.split(id, 4_000)
        assertEquals(before, (0L..9_000L step 500).map { s.mainClipAt(it)!!.poseAt(it) })
        val t = p.trim(id, 1_000, 10_000) // one second less before the same pictures
        assertEquals(p.video[0].poseAt(4_000), t.video[0].poseAt(3_000))
        assertTrue(p.video[0].stretchAt(3_000) != null && p.video[0].stretchAt(8_000) == null)
        assertTrue(!p.toggleKey(id, 2_000).toggleKey(id, 6_000).video[0].keys.any())
    }

    @Test fun speedChangesTheLength() {
        var p = EditorProject().addVideo(v1).addAudio(a1, 1_000)
        val id = p.audio[0].id
        p = p.setSpeed(id, 0.85f, -3f)
        val c = p.audio[0]
        assertTrue("${c.durationMs}", abs(c.durationMs - 4_000 / 0.85) <= p.frameMs)
        assertEquals(p.snap(c.endMs), c.endMs)
        // Rebuilding the positions, as when it is opened again, changes nothing.
        assertEquals(p, p.closeMainGaps())
        assertEquals(p.audio, p.copy(audio = p.audio.map { it.copy(lengthMs = 0) }).closeMainGaps().audio)
        // Cutting it leaves both halves together, playing on from the same place.
        val q = p.split(id, 3_000)
        assertEquals(2, q.audio.size)
        assertEquals(q.audio[0].endMs, q.audio[1].startMs)
        assertEquals(q.audio[0].outMs, q.audio[1].inMs)
        assertTrue(abs(q.audio[0].outMs - 1_700) <= 1)
        assertEquals(1, EditorProject.merged(q.audio).size)
        assertEquals(c.durationMs, EditorProject.merged(q.audio)[0].durationMs)
        // An edge moves as much as the finger does on the timeline.
        val t = p.trim(id, 850, c.outMs).audio[0]
        assertTrue("${t.startMs}", abs(t.startMs - 2_000) <= p.frameMs)
        assertTrue(abs(t.endMs - c.endMs) <= p.frameMs)
        // Back to normal it is as it was.
        assertEquals(EditorProject().addVideo(v1).addAudio(a1, 1_000).audio, p.setSpeed(id, 1f, 0f).trim(id, 0, 4_000).audio)
        for (s in listOf(0.5f, 0.77f, 1.33f, 2f)) {
            val r = EditorProject().addVideo(v1).addVideo(v2).let { it.setSpeed(it.video[0].id, s, 0f) }
            assertEquals(r.video[0].endMs, r.video[1].startMs)
            assertEquals(r, r.closeMainGaps())
            assertTrue(r.video[0].outMs <= 10_000)
            for (ms in listOf(400L, 1_000L)) assertTrue(abs(r.video[0].timeOf(r.video[0].local(ms)) - ms) <= 1)
        }
    }

    @Test fun layersChangeSpeedToo() {
        var p = EditorProject().addVideo(v1).addMediaLayer(a1, LayerKind.AUDIO, 0)
        val id = p.layers[0].id
        p = p.setSpeed(id, 2f, 5f)
        assertEquals(2_000L, p.layers[0].durationMs)
        assertEquals(4_000L, p.layers[0].asClip().outMs)
        val q = p.split(id, 1_000)
        assertEquals(2_000L, q.layers[1].inMs)
        assertEquals(p.layers[0], p.setSpeed(id, 1f, 5f).setSpeed(id, 2f, 5f).layers[0])
    }

    @Test fun turningAndCentring() {
        val p = EditorProject().addVideo(v1)
        val id = p.video[0].id
        // On its own the frame turns with it, and it still fills it.
        val a = p.turn(id, 1)
        assertEquals(360 to 640, a.frameSize())
        near(90f, a.video[0].base.rotation)
        near(640 / 360f, a.video[0].base.scale)
        val again = a.turn(id, -1)
        assertEquals(p.frameSize(), again.frameSize())
        near(1f, again.video[0].base.scale); near(0f, again.video[0].base.rotation)
        near(-90f, p.turn(id, 1).turn(id, 1).turn(id, 1).video[0].base.rotation)
        near(180f, p.turn(id, 2).video[0].base.rotation); near(1f, p.turn(id, 2).video[0].base.scale)
        // Next to another one the frame stays, and it shrinks to fit.
        val two = p.addVideo(v2).turn(id, 1)
        assertEquals(640 to 360, two.frameSize())
        near(360 / 640f, two.video[0].base.scale)
        assertEquals(Pose(), two.video[1].base)
        near(640 / 360f, p.fitScale(p.video[0], 90f, fill = true))
        near(1f, fitScale(100f, 50f, 45f, 150 / 1.41421356f, 150 / 1.41421356f, false))
        // Every keyframe turns.
        val k = p.toggleKey(id, 0).toggleKey(id, 1_000).turn(id, 1)
        assertEquals(listOf(90f, 90f), k.video[0].keys.map { it.pose.rotation })
        assertEquals(360 to 640, EditorRenderer.outputSize(a, 360))
    }

    /** How many times per second the sound goes up through zero. */
    private fun frequency(f: File): Double {
        val pcm = File(tmp.newFolder(), "f.pcm")
        exec("ffmpeg", "-v", "error", "-ss", "0.5", "-t", "1", "-i", f.path, "-ac", "1", "-ar", "48000", "-f", "s16le", pcm.path)
        val s = java.nio.ByteBuffer.wrap(pcm.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val n = s.remaining()
        return (1 until n).count { s[it - 1] < 0 && s[it] >= 0 } * 48000.0 / n
    }

    /** Off the phone there are no Uri, so it is made without one. */
    private fun audioInfo(name: String, seconds: Double): InputInfo {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val info = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, InputInfo::class.java) as InputInfo
        for ((k, v) in mapOf("name" to name, "mime" to "audio/wav", "kind" to InputKind.AUDIO, "durationSec" to seconds)) {
            InputInfo::class.java.getDeclaredField(k).apply { isAccessible = true }.set(info, v)
        }
        return info
    }

    @Test fun speedAndToneWithFfmpeg() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false))
        val d = tmp.newFolder(); val tone = File(d, "tone.wav"); val film = File(d, "film.mp4")
        exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=f=1000:r=44100:d=4", tone.path)
        val mT = EditorMedia("t", "t", tone.path, false, 4_000)
        for ((speed, pitch) in listOf(0.85f to -3f, 0.85f to 0f, 1f to 5f, 0.5f to 12f, 2f to -12f)) {
            val p = EditorProject().addAudio(mT, 0).let { it.setSpeed(it.audio[0].id, speed, pitch) }
            val out = render(p, ExportFormat.WAV)
            val seconds = probe(out, "a:0", "stream=duration").toDouble()
            assertTrue("$speed $seconds", abs(seconds - 4 / speed) < 0.05)
            val wanted = 1000 * pitchFactor(pitch)
            assertTrue("$speed $pitch ${frequency(out)}", abs(frequency(out) / wanted - 1) < 0.01)
            assertTrue(loudness(peaksOf(out), p.durationMs - 100) > 1_000)
        }
        // The same through the converter.
        val request = ConvertRequest(audioInfo("t.wav", 4.0), ConvertOp.SPEED, "Slowed: 0.85× · −3 semitonos", 0.0, 4.0)
        val made = File(d, "c.wav")
        exec("ffmpeg", *FFmpegArgs.build(request, tone, made).toTypedArray())
        assertTrue(abs(frequency(made) / (1000 * pitchFactor(-3f)) - 1) < 0.01)
        assertEquals("t_x0.85_tono-3.wav", FFmpegArgs.outputName(request))
        // A video at half speed lasts twice as long, and what follows it is not touched.
        exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=red:s=320x180:r=30:d=2", "-f", "lavfi", "-i", "sine=d=2", "-pix_fmt", "yuv420p", film.path)
        val mF = EditorMedia("f", "f", film.path, true, 2_000, 320, 180, true)
        val v = EditorProject().addVideo(mF).addVideo(mF.copy(id = "g")).let { it.setSpeed(it.video[0].id, 0.5f, 0f) }
        assertEquals(6_000L, v.durationMs)
        assertEquals(180L, probe(render(v, ExportFormat.MP4), "v:0", "stream=nb_read_packets").toLong())
    }

    @Test fun speedOptions() {
        for ((_, o) in SpeedOption.PRESETS) assertEquals(o, SpeedOption.parse(o.label))
        assertEquals("0.85× · −3 semitonos", SpeedOption(0.85f, -3f).label)
        assertEquals("1.5×", SpeedOption(1.5f, 0f).label)
        assertEquals(SpeedOption(2f, 1f), SpeedOption.parse("2× · +1 semitono"))
    }

    @Test fun movingClipWithFfmpeg() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false))
        val d = tmp.newFolder(); val src = File(d, "red.mp4")
        exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=red:s=320x180:r=30:d=2", "-f", "lavfi", "-i", "sine=d=2", "-pix_fmt", "yuv420p", src.path)
        var p = EditorProject().addVideo(EditorMedia("k", "k", src.path, true, 2_000, 320, 180, true))
        p = p.setPose(p.video[0].id, 0, Pose(scale = 1.5f))
        val dir = tmp.newFolder(); val out = File(dir, "o.mp4")
        val plan = EditorRenderer.plan(EditorExport(p, ExportFormat.MP4, 0, out.name, 25), dir, out)
        plan.lists.forEach { (f, t) -> f.writeText(t) }
        for (s in plan.steps) {
            val proc = ProcessBuilder(listOf("ffmpeg") + s.args).redirectErrorStream(true).start()
            val feeder = s.overlay?.let { o ->
                val pic = o.picture!!
                assertEquals(320 to 180, pic.width to pic.height)
                kotlin.concurrent.thread {
                    val dec = ProcessBuilder(listOf("ffmpeg") + pic.args).start()
                    proc.outputStream.use { w -> assertEquals(o.frames * o.width * o.height * 4, dec.inputStream.copyTo(w)) }
                }
            }
            val log = proc.inputStream.bufferedReader().readText()
            assertEquals(log.takeLast(1500), 0, proc.waitFor()); feeder?.join()
        }
        assertEquals(50L, probe(out, "v:0", "stream=nb_read_packets").toLong())
        assertTrue(loudness(peaksOf(out), 1_000) > 1_000)
        val raw = File(dir, "g.raw")
        exec("ffmpeg", "-v", "error", "-i", out.path, "-frames:v", "1", "-vf", "crop=2:2,format=rgb24", "-f", "rawvideo", raw.path)
        val px = raw.readBytes().take(3).map { it.toInt() and 0xFF }
        assertTrue("$px", px[0] > 230 && px[1] < 30 && px[2] < 30)
    }

    @Test fun layersAndFpsWithFfmpeg() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false))
        val d = tmp.newFolder(); val src = File(d, "black.mp4")
        exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=black:s=320x180:r=30:d=4", "-pix_fmt", "yuv420p", src.path)
        val m = EditorMedia("k", "k", src.path, true, 4_000, 320, 180, false)
        for (fps in listOf(24, 60)) {
            // Two layers, one across the cut at 2 s.
            var p = EditorProject().addVideo(m)
            p = p.split(p.video[0].id, 2_000).let { it.setVolume(it.video[0].id, 0.5f) }
            p = p.copy(layers = listOf(Layer(8, LayerKind.RECT, 500, 500), Layer(9, LayerKind.RECT, 1_500, 1_000)))
            val dir = tmp.newFolder(); val out = File(dir, "o.mp4")
            val plan = EditorRenderer.plan(EditorExport(p, ExportFormat.MP4, 360, out.name, fps), dir, out)
            plan.lists.forEach { (f, t) -> f.writeText(t) }
            assertEquals(2, plan.steps.count { it.overlay != null })
            for (s in plan.steps) {
                val proc = ProcessBuilder(listOf("ffmpeg") + s.args).redirectErrorStream(true).start()
                val feeder = s.overlay?.let { o ->
                    kotlin.concurrent.thread {
                        // Half transparent white wherever a layer is active.
                        val on = ByteArray(o.width * o.height * 4) { if (it % 4 == 3) 128.toByte() else 255.toByte() }
                        val off = ByteArray(on.size)
                        proc.outputStream.use { w -> for (i in 0 until o.frames) w.write(if (p.layers.any { it.isActiveAt(o.timeOf(i)) }) on else off) }
                    }
                }
                val log = proc.inputStream.bufferedReader().readText()
                assertEquals(log.takeLast(1500), 0, proc.waitFor()); feeder?.join()
            }
            assertEquals("640,360,$fps/1", probe(out, "v:0", "stream=width,height,r_frame_rate"))
            assertEquals(4L * fps, probe(out, "v:0", "stream=nb_read_packets").toLong())
            val raw = File(dir, "g.raw")
            exec("ffmpeg", "-v", "error", "-i", out.path, "-vf", "crop=2:2,format=gray", "-f", "rawvideo", raw.path)
            val gray = raw.readBytes().toList().chunked(4).map { it[0].toInt() and 0xFF }
            gray.forEachIndexed { i, g ->
                val ms = i * 1000.0 / fps
                val lit = (ms >= 500 && ms < 1_000) || (ms >= 1_500 && ms < 2_500)
                assertTrue("fps $fps cuadro $i = $g", if (lit) g in 110..145 else g < 25)
            }
        }
    }

    @Test fun effectsAndMasksInTheModel() {
        var p = EditorProject().addVideo(v1)
        val id = p.video[0].id
        p = p.toggleKey(id, 0).toggleKey(id, 4_000).setPose(id, 4_000, Pose(fx = Fx(blur = 1f, saturation = -1f)))
        p = p.setCurve(id, p.video[0].keys[0], Curve.PRESETS[1].second, false)
        near(0.5f, p.video[0].poseAt(2_000).fx.blur); near(-0.5f, p.video[0].poseAt(2_000).fx.saturation)
        val m = EditorProject().addVideo(v1).setMask(id, Mask(MaskShape.CIRCLE))
        assertTrue(m.video[0].isPosed && !m.video[0].plain.isPosed)
        assertTrue(m.split(id, 4_000).video.all { it.mask != null })
        assertEquals(2, EditorProject.merged(m.split(id, 4_000).let { it.setMask(it.video[0].id, null) }.video).size)
        val d = Mask.drawn(listOf(-100f, -50f, 100f, -50f, 100f, 50f), -200f, -100f, 400f, 200f)!!
        near(0.5f, d.x); near(0.5f, d.y); near(1f, d.width); near(0.5f, d.height); near(-0.5f, d.points[0]); near(0.5f, d.points[5])
        assertTrue(Mask.drawn(listOf(0f, 0f, 1f, 1f, 2f, 0f), -200f, -100f, 400f, 200f) == null)
    }

    @Test fun jumpsToEdgesAndKeyframes() {
        var p = EditorProject().addVideo(v1).addLayer(Layer(0, LayerKind.STAR, 0, 3_000), 1_000)
        val clip = p.video[0].id
        val star = p.layers[0].id
        p = p.toggleKey(star, 1_500).toggleKey(star, 2_500)
        assertEquals(listOf(1_000L, 1_500L, 2_500L, 3_967L), p.stops(star)) // the last picture
        assertTrue(p.stops(star).all { p.layers[0].isActiveAt(it) })
        p = p.toggleKey(clip, 6_000).split(clip, 5_000)
        val second = p.video[1]
        assertEquals(listOf(5_000L, 6_000L, 9_967L), p.stops(second.id))
        assertEquals(second.id, p.mainClipAt(second.endMs - 1)!!.id)
        assertEquals(listOf(0L, 4_967L), p.stops(clip)) // the other half's keyframe is not here
        assertEquals(listOf(0L, 1_000L, 4_000L, 5_000L, p.durationMs), p.stops(null))
    }

    @Test fun adjustingNeverAddsKeyframes() {
        var p = EditorProject().addVideo(v1)
        val id = p.video[0].id
        p = p.toggleKey(id, 1_000).toggleKey(id, 3_000).setPose(id, 3_000, Pose(x = 0.7f, scale = 2f))
        val curve = Curve.PRESETS[1].second
        p = p.setCurve(id, p.video[0].keys[0], curve, false)
        // Between keyframes: shown as asked there, and everything moves alike.
        val asked = p.video[0].poseAt(2_000).let { it.copy(x = it.x + 0.1f, scale = it.scale * 2, rotation = 30f) }
        val c = p.setPose(id, 2_000, asked).video[0]
        assertEquals(listOf(1_000L, 3_000L), c.keys.map { it.atMs })
        near(asked.x, c.poseAt(2_000).x); near(asked.scale, c.poseAt(2_000).scale); near(30f, c.poseAt(2_000).rotation)
        near(0.6f, c.keys[0].pose.x); near(0.8f, c.keys[1].pose.x); near(2f, c.keys[0].pose.scale); near(4f, c.keys[1].pose.scale)
        assertEquals(curve, c.keys[0].curve)
        // After the last one too; and on a keyframe only that one changes.
        assertEquals(2, p.setPose(id, 9_000, Pose()).video[0].keys.size)
        val on = p.setPose(id, 1_005, Pose(x = 0.1f)).video[0]
        near(0.1f, on.keys[0].pose.x); near(0.7f, on.keys[1].pose.x); assertEquals(2, on.keys.size)
    }

    @Test fun everythingFallsOnFrames() {
        var p = EditorProject().addVideo(v1.copy(fps = 30f)).withFps(60)
        assertEquals(60, p.fps)
        for (n in 0L..600L) assertEquals(n, p.frameOf(p.msOf(n)))
        assertEquals("0:01:30", p.timecode(1_500))
        val id = p.video[0].id
        p = p.split(id, 4_012)
        assertTrue(p.video.all { p.snap(it.startMs) == it.startMs && p.snap(it.endMs) == it.endMs })
        p = p.withFps(24)
        assertTrue(p.video.all { p.snap(it.startMs) == it.startMs && p.snap(it.endMs) == it.endMs })
    }

    @Test fun videosOverTheVideo() {
        val over = v2.copy(hasAudio = true, fps = 30f)
        var p = EditorProject().addVideo(v1).addMediaLayer(over, LayerKind.VIDEO, 2_000)
        p = p.addMediaLayer(over, LayerKind.VIDEO, 2_000)
        assertEquals(2, p.layers.size) // one over another, at the same time
        val id = p.layers[0].id
        assertEquals(2_000L..7_000L, p.layers[0].startMs..p.layers[0].endMs)
        p = p.split(id, 4_000)
        assertEquals(3, p.layers.size)
        assertEquals(2_000L, p.layers.first { it.startMs == 4_000L }.inMs)
        assertEquals(0.5f, p.setVolume(id, 0.5f).volumeOf(id))
        assertTrue(p.trimLayer(id, 0, 9_000).layers.all { it.inMs >= 0 && it.inMs + it.durationMs <= over.durationMs })
    }

    @Test fun extractingTheSound() {
        val loud = v1.copy(hasAudio = true)
        var p = EditorProject().addVideo(loud)
        val id = p.video[0].id
        assertTrue(p.canExtractAudio(id) && !EditorProject().addVideo(v1.copy(hasAudio = false)).let { it.canExtractAudio(it.video[0].id) })
        p = p.extractAudio(id)
        assertEquals(0f, p.volumeOf(id))
        val sound = p.audio.map { it.startMs to it.durationMs } + p.layers.filter { it.kind == LayerKind.AUDIO }.map { it.startMs to it.durationMs }
        assertEquals(listOf(0L to 10_000L), sound)
    }

    @Test fun boxBlur() {
        val white = IntArray(30 * 20) { -1 }
        Blur.box(white, 30, 20, 3.4f, true)
        assertTrue(white.all { it == -1 }) // solid pictures keep solid edges
        val dot = IntArray(41 * 41).also { a -> for (y in 18..22) for (x in 18..22) a[y * 41 + x] = -1 }
        Blur.box(dot, 41, 41, 2.5f, false)
        fun a(x: Int, y: Int) = dot[y * 41 + x] ushr 24
        assertTrue(a(20, 20) in 1..254 && a(20, 20) > a(25, 20) && a(25, 20) > a(28, 20) && a(0, 0) == 0)
        assertEquals(a(14, 20), a(26, 20)); assertEquals(a(20, 14), a(26, 20))
        assertEquals(25 * 255.0, dot.sumOf { it ushr 24 }.toDouble(), 25 * 255 * 0.05)
        near(0f, Blur.radiusFor(0f))
    }

    @Test fun slideshowTiming() {
        assertEquals(120L to 5, EditorRenderer.slideshowTiming(3, 60_000)) // 5 rounds of 4 s each
        assertEquals(90L to 1, EditorRenderer.slideshowTiming(5, 15_000))
        assertEquals(60L to 1, EditorRenderer.slideshowTiming(35, 10_000)) // the music repeats
        assertEquals(1800L to 1, EditorRenderer.slideshowTiming(1, 60_000))
        assertEquals("Mi 100% título [123]" + ".mp4", TikTokPhotos.videoName("123_01 Mi 100% título [abc]"))
        assertEquals("TikTok [123].mp4", TikTokPhotos.videoName("123_02 [abc]"))
        assertTrue(TikTokPhotos.isPhotoLink("https://www.tiktok.com/@a.b/photo/123?_r=1"))
        assertTrue(!TikTokPhotos.isPhotoLink("https://www.tiktok.com/@a.b/video/123"))
        assertTrue(TikTokPhotos.isShortLink("https://vm.tiktok.com/ZM123/"))
    }

    @Test fun slideshowTakesTheTallestShape() {
        val size = TikTokPhotos::frameSize
        assertEquals(1080 to 1440, size(listOf(1440 to 1440, 1080 to 1440))) // a square cover used to win
        assertEquals(1080 to 1920, size(listOf(1080 to 1080, 1080 to 1920, 720 to 1280)))
        assertEquals(1080 to 1920, size(listOf(1080 to 1080, 1080 to 4000)))
        assertEquals(1080 to 1080, size(listOf(1080 to 1080, 1920 to 1080)).let { (w, h) -> w to h })
        assertEquals(1920 to 1080, size(listOf(1920 to 1080, 1280 to 720)))
        assertEquals(1080 to 1920, size(listOf(-1 to -1)))
        assertEquals(0L to 30_000L, TikTokPhotos.excerpt(3, 30_000, 9_000))
        assertEquals(45_000L to 15_000L, TikTokPhotos.excerpt(3, 180_000, 45_000))
        assertEquals(140_000L to 40_000L, TikTokPhotos.excerpt(10, 180_000, 170_000))
        assertEquals("Instagram [123].mp4", TikTokPhotos.videoName("123_456", "Instagram"))
    }

    /** A square cover and vertical pictures: the vertical ones must fill the video. */
    @Test fun mixedShapesWithFfmpeg() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false))
        val d = tmp.newFolder()
        val sizes = listOf(1440 to 1440, 1080 to 1440)
        val photos = sizes.mapIndexed { i, (w, h) ->
            File(d, "$i.png").also { exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=white:s=${w}x$h", "-frames:v", "1", it.path) }
        }
        val song = File(d, "song.mp3")
        exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=f=500:d=8", "-af", "volume='if(lt(t,4),0,4)':eval=frame", song.path)
        val dir = tmp.newFolder(); val out = File(dir, "out.mp4")
        val plan = EditorRenderer.slideshow(photos, song, 4_000, TikTokPhotos.frameSize(sizes), dir, out, 4_000)
        plan.lists.forEach { (f, t) -> f.writeText(t) }
        plan.steps.forEach { exec("ffmpeg", *it.args.toTypedArray()) }
        assertEquals("1080,1440", probe(out, "v:0", "stream=width,height"))
        assertTrue(loudness(peaksOf(out), 500) > 5000) // the song starts where it was asked
        fun corner(at: String): Int {
            val raw = File(dir, "c$at.raw")
            exec("ffmpeg", "-v", "error", "-ss", at, "-i", out.path, "-frames:v", "1", "-vf", "crop=2:2:0:0,format=gray", "-f", "rawvideo", raw.path)
            return raw.readBytes()[0].toInt() and 0xFF
        }
        assertTrue(corner("1") < 30)   // the square one has bars above and below
        assertTrue(corner("3") > 220)  // the vertical one fills everything
    }

    @Test fun instagramKinds() {
        val pic = "https://x.cdn/a.jpg?s=1"; val song = "https://x.cdn/m.mp4?s=2"; val clip = "https://x.cdn/v.mp4?s=3"
        val post = com.example.universalmediainstaller.gallery.GalleryDl.parseKinds(listOf("noise", "UMD I $pic ", "UMD I $pic&b ", "UMD A $song I https://x.cdn/cover.jpg "))!!
        assertEquals(listOf(pic, "$pic&b", song), post.urls)
        assertEquals(song, post.song)
        val mixed = com.example.universalmediainstaller.gallery.GalleryDl.parseKinds(listOf("UMD I $pic ", "UMD V $clip I $pic ", "UMD A $song "))!!
        assertEquals(listOf(pic, clip), mixed.urls)
        assertEquals(null, com.example.universalmediainstaller.gallery.GalleryDl.parseKinds(emptyList()))
    }

    @Test fun slideshowWithFfmpeg() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false))
        val d = tmp.newFolder()
        val photos = listOf("a.jpg" to "red:s=1080x1920", "b.webp" to "green:s=1080x1440", "c.png" to "blue:s=801x601").map { (n, c) ->
            File(d, n).also { exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=$c", "-frames:v", "1", it.path) }
        }
        val song = File(d, "song.mp3")
        for ((songSec, wanted) in listOf(20 to 20.0, 4 to 6.0)) {
            exec("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=f=500:d=$songSec", "-af", "volume=4", song.path)
            val dir = tmp.newFolder(); val out = File(dir, "out.mp4")
            val plan = EditorRenderer.slideshow(photos, song, songSec * 1000L, 1080 to 1920, dir, out)
            plan.lists.forEach { (f, t) -> f.writeText(t) }
            plan.steps.forEach { exec("ffmpeg", *it.args.toTypedArray()) }
            assertEquals("1080,1920", probe(out, "v:0", "stream=width,height"))
            assertTrue(abs(probe(out, "v:0", "stream=duration").toDouble() - wanted) < 0.15)
            assertTrue(abs(probe(out, "a:0", "stream=duration").toDouble() - wanted) < 0.15)
            assertTrue(loudness(peaksOf(out), (wanted * 1000).toLong() - 500) > 5000)
            // Middle of the frame, half way through each photo.
            val each = plan.steps[0].seconds
            val seen = (0 until (wanted / each).roundToInt()).map { i ->
                val raw = File(dir, "p$i.rgb")
                exec("ffmpeg", "-v", "error", "-ss", "${(i + 0.5) * each}", "-i", out.path, "-frames:v", "1",
                    "-vf", "crop=2:2,format=rgb24", "-f", "rawvideo", raw.path)
                val px = raw.readBytes().take(3).map { it.toInt() and 0xFF }
                "rgb"[px.indexOf(px.maxOrNull())]
            }.joinToString("")
            assertEquals("rgb".repeat(seen.length / 3), seen)
        }
    }

    @Test fun rendersWithFfmpeg() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false))
        val d = tmp.newFolder("it's src")
        val land = File(d, "land.mp4"); val port = File(d, "port.mp4"); val beeps = File(d, "beeps.mp3")
        exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=640x360:r=25:d=6", "-f", "lavfi", "-i", "sine=f=300:d=6",
            "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", land.path)
        // Vertical and without any audio track.
        exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=360x640:r=60:d=4", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", port.path)
        // 1 s of tone, 1 s of silence, three times.
        exec("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=f=800:d=6", "-af", "volume='if(lt(mod(t,2),1),4,0)':eval=frame", beeps.path)
        val mL = EditorMedia("l", "l", land.path, true, 6_000, 640, 360, true)
        val mP = EditorMedia("p", "p", port.path, true, 4_000, 360, 640, false)
        val mB = EditorMedia("b", "b", beeps.path, false, 6_000)

        val pk = peaksOf(beeps)
        assertTrue(loudness(pk, 500) > 5000); assertTrue(loudness(pk, 1500) < 50)
        val sound = SilenceDetector.soundRanges(pk, 0, 6_000, -38f, 500)
        assertEquals(3, sound.size)

        var p = EditorProject().addVideo(mL).addVideo(mP)
        p = p.trim(p.video[0].id, 1_017, 4_050) // odd lengths on purpose
        p = p.setVolume(p.video[0].id, 0f)
        p = p.addAudio(mB, 1_000)
        p = p.keepRanges(p.audio[0].id, sound)
        val out = render(p, ExportFormat.MP4)
        assertEquals("640,360", probe(out, "v:0", "stream=width,height"))
        assertEquals(211L, probe(out, "v:0", "stream=nb_read_packets").toLong()) // 7.033 s at 30 fps
        assertTrue(abs(probe(out, "a:0", "stream=duration").toDouble() - 7.033) < 0.05)
        val mixed = peaksOf(out)
        assertTrue(loudness(mixed, 500) < 200)   // muted video, audio not started
        assertTrue(loudness(mixed, 1_500) > 5000) // audio starts at 1 s
        val joinQuiet = sound[0].last - sound[0].first
        assertTrue(joinQuiet in 1_000L..1_250L)
        assertTrue(loudness(mixed, 1_000 + joinQuiet + 500) > 5000) // second beep right after the first
        assertTrue(loudness(mixed, 6_500) < 200)

        assertEquals("320,180", probe(render(p, ExportFormat.MP4, 180), "v:0", "stream=width,height"))
        for (f in listOf(ExportFormat.MP3, ExportFormat.WAV)) {
            val a = render(p, f)
            assertTrue(abs(probe(a, "a:0", "stream=duration").toDouble() - 7.033) < 0.06)
        }
        // Audio only: two files joined, silences removed.
        var q = EditorProject().addAudio(mB, 0).addAudio(mB.copy(id = "b2"), 0)
        q = q.keepRanges(q.audio[0].id, sound)
        for (f in listOf(ExportFormat.M4A, ExportFormat.OPUS, ExportFormat.FLAC)) {
            val a = render(q, f)
            val secs = exec("ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", a.path).trim().toDouble()
            assertTrue("$f $secs", abs(secs - q.durationMs / 1000.0) < 0.06)
        }
        // Many pieces from the same file must not drift.
        var many = EditorProject().addVideo(mL).addAudio(mB, 0)
        many = many.keepRanges(many.video[0].id, List(20) { (it * 290L)..(it * 290L + 217L) })
        val m = render(many, ExportFormat.MP4)
        assertEquals(140L, probe(m, "v:0", "stream=nb_read_packets").toLong()) // 7 whole pictures each
        assertTrue(abs(many.durationMs - 4_667L) <= 1)
        assertTrue(abs(probe(m, "v:0", "stream=duration").toDouble() - 4.667) < 0.04)
        assertTrue(abs(probe(m, "a:0", "stream=duration").toDouble() - 4.667) < 0.05)
    }
}
