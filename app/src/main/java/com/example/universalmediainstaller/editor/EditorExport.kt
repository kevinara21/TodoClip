package com.example.universalmediainstaller.editor

import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class ExportFormat(val extension: String, val isVideo: Boolean = false) {
    MP4("mp4", true), MP3("mp3"), M4A("m4a"), WAV("wav"), OPUS("opus"), FLAC("flac")
}

/** What to export. [shortSide] sets the resolution (e.g. 720); 0 keeps the first video's size. */
data class EditorExport(
    val project: EditorProject, val format: ExportFormat, val shortSide: Int, val outputName: String, val fps: Int = 30
)

/**
 * Frames with the layers that FFmpeg expects on its standard input, as raw BGRA.
 * [firstFrame] counts from the start of the timeline. With a [picture], the frames are complete
 * (the video, moved, and the layers) and in RGBA.
 */
data class OverlayFeed(
    val firstFrame: Long, val frames: Long, val width: Int, val height: Int, val fps: Int, val picture: PictureFeed? = null,
    val videos: List<LayerVideoFeed> = emptyList()
) {
    /** Rounded up, so a layer appears on the first frame that belongs to it. */
    fun timeOf(i: Long) = ((firstFrame + i) * 1000 + fps - 1) / fps
}

/** Where to get the frames of a [clip] that moves: raw RGBA of [width]×[height], drawn at [shownW]×[shownH]. */
data class PictureFeed(
    val args: List<String>, val width: Int, val height: Int, val shownW: Float, val shownH: Float, val clip: Clip
)

/** Pictures of the video layer [layerId], raw RGBA, one for each of [frames] from [firstFrame] of the timeline. */
data class LayerVideoFeed(
    val layerId: Long, val args: List<String>, val width: Int, val height: Int, val firstFrame: Long, val frames: Long
)

/**
 * Turns a project into FFmpeg commands: every piece is first written on its own with the same
 * size, frame rate and uncompressed audio, and then all are joined. Opening one file at a time
 * keeps memory low on a phone, however many pieces removing silences leaves.
 */
object EditorRenderer {
    /** Choices for the export; all divide the audio rate exactly. */
    val FPS_OPTIONS = listOf(24, 25, 30, 50, 60)
    private const val SLIDESHOW_FPS = 30
    private const val RATE = 48000

    /** One FFmpeg run; [seconds] is how much output it writes and [weight] its share of the progress bar. */
    data class Step(val args: List<String>, val seconds: Double, val weight: Double, val overlay: OverlayFeed? = null)
    /** [lists] are text files that must exist before the last step. */
    data class Plan(val steps: List<Step>, val lists: Map<File, String>)

    fun outputSize(project: EditorProject, shortSide: Int): Pair<Int, Int> {
        val (w, h) = project.frameSize()
        val scale = if (shortSide > 0) shortSide.toDouble() / min(w, h) else 1.0
        fun even(v: Double) = max(2, (v / 2).roundToInt() * 2)
        return even(w * scale) to even(h * scale)
    }

    fun plan(export: EditorExport, workDir: File, output: File): Plan {
        val project = export.project
        val withVideo = export.format.isVideo && project.hasVideo
        val total = project.durationMs
        val steps = mutableListOf<Step>()
        val lists = mutableMapOf<File, String>()

        val mainFiles = mutableListOf<File>()
        val fps = export.fps
        val size = if (withVideo) outputSize(project, export.shortSide) else null
        EditorProject.merged(project.main).forEachIndexed { i, c ->
            val m = project.mediaOf(c)
            if (size != null) {
                // Whole frames, rounded on the timeline so the pieces never drift from the audio track.
                val from = frameAt(c.startMs, fps)
                val frames = frameAt(c.endMs, fps) - from
                if (frames > 0) {
                    val f = File(workDir, "main$i.mov")
                    steps += if (c.isPosed) posedStep(project, m, c, from, frames, size, fps, f)
                    else videoStep(m, c, frames, size, fps, overlayFor(project, from, frames, size, fps), f)
                    mainFiles += f
                }
            } else {
                val f = File(workDir, "main$i.wav")
                steps += audioStep(m, c, 0, c.durationMs * RATE / 1000, f)
                mainFiles += f
            }
        }
        val mainList = File(workDir, "main.txt")
        lists[mainList] = concatList(mainFiles)

        // The audio track becomes one continuous stream: each piece carries the silence before it.
        val overFiles = mutableListOf<File>()
        var at = 0L
        for (c in EditorProject.merged(project.overlay)) {
            if (c.startMs >= total) break
            val from = c.startMs * RATE / 1000
            val to = min(c.endMs, total) * RATE / 1000
            val f = File(workDir, "over${overFiles.size}.wav")
            steps += audioStep(project.mediaOf(c), c, from - at, to - from, f)
            overFiles += f
            at = to
        }

        // Layers with sound may overlap, so each one is a file of its own.
        val layerFiles = mutableListOf<File>()
        for (l in if (project.hasVideo) project.layers else emptyList()) {
            val m = project.media[l.mediaId]
            if (!l.kind.isMedia || m == null || !m.hasAudio || l.volume <= 0f || l.startMs >= total) continue
            val from = l.startMs * RATE / 1000
            val f = File(workDir, "layer${layerFiles.size}.wav")
            steps += audioStep(m, l.asClip(), from, min(l.endMs, total) * RATE / 1000 - from, f)
            layerFiles += f
        }

        val seconds = total / 1000.0
        val args = base() + listOf("-f", "concat", "-safe", "0", "-i", mainList.absolutePath)
        val sounds = mutableListOf<String>()
        if (overFiles.isNotEmpty()) {
            val overList = File(workDir, "over.txt")
            lists[overList] = concatList(overFiles)
            sounds += listOf("-f", "concat", "-safe", "0", "-i", overList.absolutePath)
        }
        layerFiles.forEach { sounds += listOf("-i", it.absolutePath) }
        val count = 1 + layerFiles.size + if (overFiles.isNotEmpty()) 1 else 0
        val mix = if (count == 1) {
            listOf("-map", "0:a:0")
        } else {
            sounds + listOf(
                "-filter_complex",
                (0 until count).joinToString("") { "[$it:a:0]" } +
                    "amix=inputs=$count:duration=first:dropout_transition=0:normalize=0,alimiter=limit=0.95:level=0[a]",
                "-map", "[a]"
            )
        }
        val video = if (withVideo) listOf("-map", "0:v:0", "-c:v", "copy", "-movflags", "+faststart") else emptyList()
        steps += Step(args + mix + video + audioCodec(export.format) + output.absolutePath, seconds, max(0.1, seconds * 0.15))
        return Plan(steps, lists)
    }

    /** How long each photo stays and how many times the whole set is shown, to last as long as the music. */
    fun slideshowTiming(photos: Int, audioMs: Long): Pair<Long, Int> {
        val total = if (audioMs > 0) audioMs else photos * 3000L
        // Few photos and a long song: go around again. Many photos: 2 s each, and the music repeats.
        val rounds = if (photos == 1) 1 else max(1, (total / (photos * 4000.0)).roundToInt())
        val each = total.toDouble() / (photos * rounds)
        val ms = if (photos == 1) max(each, 1000.0) else max(each, 2000.0)
        return max(1L, (ms * SLIDESHOW_FPS / 1000).roundToLong()) to rounds
    }

    /** A video of [photos] with [audio]. Each photo is encoded once, however many times it is shown. */
    fun slideshow(photos: List<File>, audio: File, audioMs: Long, size: Pair<Int, Int>, workDir: File, output: File, audioFromMs: Long = 0): Plan {
        val (frames, rounds) = slideshowTiming(photos.size, audioMs)
        val (w, h) = size
        val seconds = frames / SLIDESHOW_FPS.toDouble()
        val pieces = photos.indices.map { File(workDir, "photo$it.mov") }
        val steps = photos.mapIndexed { i, photo ->
            val picture = "scale=$w:$h:force_original_aspect_ratio=decrease,pad=$w:$h:(ow-iw)/2:(oh-ih)/2,setsar=1," +
                "format=yuv420p,loop=loop=-1:size=1:start=0,setpts=N/$SLIDESHOW_FPS/TB,trim=end_frame=$frames"
            Step(
                base() + listOf(
                    "-i", photo.absolutePath, "-vf", picture, "-r", "$SLIDESHOW_FPS", "-an", "-c:v", "libx264", "-preset", "veryfast",
                    "-tune", "stillimage", "-crf", "20", "-bf", "0", "-video_track_timescale", "30000", pieces[i].absolutePath
                ), seconds, seconds
            )
        }
        val list = File(workDir, "photos.txt")
        val total = seconds * photos.size * rounds
        val join = Step(
            base() + listOf(
                "-f", "concat", "-safe", "0", "-i", list.absolutePath, "-stream_loop", "-1"
            ) + (if (audioFromMs > 0) listOf("-ss", sec(audioFromMs)) else emptyList()) + listOf(
                "-i", audio.absolutePath,
                "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy", "-c:a", "aac", "-b:a", "192k",
                "-t", String.format(Locale.US, "%.3f", total), "-movflags", "+faststart", output.absolutePath
            ), total, max(0.1, total * 0.1)
        )
        return Plan(steps + join, mapOf(list to concatList(List(rounds) { pieces }.flatten())))
    }

    private fun frameAt(ms: Long, fps: Int) = (ms * fps / 1000.0).roundToLong()

    /** From the first to the last frame of the piece that shows a layer; null when none does. */
    private fun overlayFor(project: EditorProject, from: Long, frames: Long, size: Pair<Int, Int>, fps: Int): OverlayFeed? {
        // First frame at or after a time, matching OverlayFeed.timeOf and Layer.isActiveAt.
        fun first(ms: Long) = ms * fps / 1000
        val spans = project.layers.filter { it.kind != LayerKind.AUDIO }.map { max(first(it.startMs), from) to min(first(it.endMs) + 1, from + frames) }.filter { it.first < it.second }
        if (spans.isEmpty()) return null
        val start = spans.minOf { it.first }
        return withVideos(OverlayFeed(start, spans.maxOf { it.second } - start, size.first, size.second, fps), project)
    }

    /** Adds how to read the video layers seen during [feed]. */
    private fun withVideos(feed: OverlayFeed, project: EditorProject): OverlayFeed {
        val videos = project.layers.filter { it.kind == LayerKind.VIDEO }.mapNotNull { l ->
            val m = project.media[l.mediaId] ?: return@mapNotNull null
            val seen = (0 until feed.frames).filter { l.isActiveAt(feed.timeOf(it)) }
            if (seen.isEmpty()) return@mapNotNull null
            // As big as it gets on the frame, but no bigger than the file.
            val zoom = max(l.base.scale, l.keys.maxOfOrNull { it.pose.scale } ?: 0f)
            val longest = LayerRenderer.MEDIA_UNITS * min(feed.width, feed.height) / LayerRenderer.UNIT * zoom
            val limit = min(max(m.width, m.height).let { if (it > 0) it else 1280 }.toFloat(), max(feed.width, feed.height) * 1.5f)
            val side = min(longest, limit).coerceAtLeast(16f)
            fun even(v: Float) = max(2, (v / 2).roundToInt() * 2)
            val w = even(if (l.aspect >= 1f) side else side * l.aspect)
            val h = even(if (l.aspect >= 1f) side / l.aspect else side)
            val at = l.inMs + fileTime(feed.timeOf(seen.first()) - l.startMs, l.speed)
            val args = listOf("-v", "error", "-nostdin") + (if (at > 0) listOf("-ss", sec(at)) else emptyList()) + listOf(
                "-t", sec(fileTime(seen.size * 1000L / feed.fps, l.speed) + 200), "-i", m.path, "-map", "0:v:0", "-an", "-vf",
                "${pace(l.speed)}fps=${feed.fps}:start_time=0,scale=$w:$h,setsar=1,format=rgba,tpad=stop=-1:stop_mode=clone,trim=end_frame=${seen.size}",
                "-f", "rawvideo", "pipe:1"
            )
            LayerVideoFeed(l.id, args, w, h, feed.firstFrame + seen.first(), seen.size.toLong())
        }
        return feed.copy(videos = videos)
    }

    private fun base() = listOf("-hide_banner", "-nostdin", "-y", "-progress", "pipe:1", "-nostats")

    /** Seeks before opening the file: fast, and exact because the piece is decoded again. */
    private fun input(m: EditorMedia, c: Clip, extraMs: Long) =
        (if (c.inMs > 0) listOf("-ss", sec(c.inMs)) else emptyList()) + listOf("-t", sec(c.fileMs + extraMs), "-i", m.path)

    private fun audioFilter(c: Clip, samples: Long): String {
        val vol = String.format(Locale.US, "%.3f", c.volume)
        val length = samples.toDouble() / RATE
        val fadeOut = String.format(Locale.US, "%.4f", max(0.0, length - FADE))
        // Tiny fades avoid a click where two pieces meet.
        return "aresample=$RATE:async=1:first_pts=0,aformat=sample_fmts=fltp:channel_layouts=stereo,${soundFilter(c.speed, c.pitch)}volume=$vol," +
            "apad,atrim=end_sample=$samples,afade=t=in:d=$FADE,afade=t=out:st=$fadeOut:d=$FADE"
    }

    /** Filter for the pictures of a clip at another speed; ends with a comma unless it is empty. */
    private fun pace(speed: Float) = if (speed == 1f) "" else String.format(Locale.US, "setpts=PTS/%.4f,", speed)

    /**
     * Changes speed and tone, each on its own, of sound at [RATE]: played faster or slower both change
     * together, and the length is then put right without touching the tone. Ends with a comma unless it is empty.
     */
    fun soundFilter(speed: Float, pitch: Float): String {
        if (speed == 1f && pitch == 0f) return ""
        val tone = pitchFactor(pitch)
        val rate = (RATE * tone).roundToInt()
        // Each step can only halve the speed.
        var left = speed / (rate / RATE.toDouble())
        val steps = StringBuilder()
        if (pitch != 0f) steps.append("asetrate=$rate,aresample=$RATE,")
        while (left < 0.5) { steps.append("atempo=0.5,"); left /= 0.5 }
        if (kotlin.math.abs(left - 1) > 0.0001) steps.append(String.format(Locale.US, "atempo=%.6f,", left))
        return steps.toString()
    }

    /** A clip that moves is decoded apart and drawn by the app, exactly like in the preview. */
    private fun posedStep(project: EditorProject, m: EditorMedia, c: Clip, from: Long, frames: Long, size: Pair<Int, Int>, fps: Int, out: File): Step {
        val (w, h) = size
        val mw = if (m.width > 0) m.width else w
        val mh = if (m.height > 0) m.height else h
        val fit = min(w.toDouble() / mw, h.toDouble() / mh)
        // Zooming in uses the detail the file has, up to twice the frame.
        val zoom = max(c.base.scale, c.keys.maxOfOrNull { it.pose.scale } ?: 0f).toDouble()
        val detail = min(min(zoom, 1 / fit), 2.0).coerceAtLeast(1.0)
        fun even(v: Double) = max(2, (v / 2).roundToInt() * 2)
        val pw = even(mw * fit * detail)
        val ph = even(mh * fit * detail)
        val decode = listOf("-v", "error", "-nostdin") + input(m, c, 200) + listOf(
            "-map", "0:v:0", "-an", "-vf",
            "${pace(c.speed)}fps=$fps:start_time=0,scale=$pw:$ph,setsar=1,format=rgba,tpad=stop=-1:stop_mode=clone,trim=end_frame=$frames",
            "-f", "rawvideo", "pipe:1"
        )
        val feed = withVideos(OverlayFeed(from, frames, w, h, fps, PictureFeed(decode, pw, ph, (mw * fit).toFloat(), (mh * fit).toFloat(), c)), project)
        val seconds = frames / fps.toDouble()
        return Step(
            base() + input(m, c, 200) + rawInput(feed) + listOf(
                "-filter_complex",
                "[1:v:0]scale=out_color_matrix=${matrixFor(w, h)}:out_range=tv,setsar=1,format=yuv420p[v];" + sound(m, c, frames * RATE / fps),
                "-map", "[v]", "-map", "[a]"
            ) + pieceCodec(out),
            seconds, seconds * 3, feed
        )
    }

    private fun matrixFor(w: Int, h: Int) = if (min(w, h) >= 720) "bt709" else "bt601"

    private fun rawInput(f: OverlayFeed) = listOf(
        "-f", "rawvideo", "-pix_fmt", if (f.picture != null) "rgba" else "bgra",
        "-video_size", "${f.width}x${f.height}", "-framerate", "${f.fps}", "-i", "pipe:0"
    )

    private fun sound(m: EditorMedia, c: Clip, samples: Long) =
        if (m.hasAudio) "[0:a:0]${audioFilter(c, samples)}[a]" else "anullsrc=r=$RATE:cl=stereo,atrim=end_sample=$samples[a]"

    /** Without B-frames every piece starts and ends cleanly, so they join without re-encoding. */
    private fun pieceCodec(out: File) = listOf(
        "-c:v", "libx264", "-preset", "veryfast", "-crf", "21", "-bf", "0", "-video_track_timescale", "30000",
        "-c:a", "pcm_s16le", out.absolutePath
    )

    private fun videoStep(
        m: EditorMedia, c: Clip, frames: Long, size: Pair<Int, Int>, fps: Int, overlay: OverlayFeed?, out: File
    ): Step {
        val (w, h) = size
        val samples = frames * RATE / fps
        val picture = "[0:v:0]${pace(c.speed)}fps=$fps:start_time=0,scale=$w:$h:force_original_aspect_ratio=decrease," +
            "pad=$w:$h:(ow-iw)/2:(oh-ih)/2,setsar=1,format=yuv420p,tpad=stop=-1:stop_mode=clone,trim=end_frame=$frames" +
            if (overlay == null) "[v]" else {
                val offset = (overlay.firstFrame - frameAt(c.startMs, fps)).toDouble() / fps
                String.format(
                    Locale.US, "[p];[1:v:0]setpts=PTS+%.6f/TB,scale=out_color_matrix=%s:out_range=tv,format=yuva420p[o];" +
                        "[p][o]overlay=eof_action=pass:repeatlast=0,format=yuv420p[v]", offset, matrixFor(w, h)
                )
            }
        val seconds = frames / fps.toDouble()
        return Step(
            base() + input(m, c, 200) + (overlay?.let { rawInput(it) } ?: emptyList()) +
                listOf("-filter_complex", "$picture;${sound(m, c, samples)}", "-map", "[v]", "-map", "[a]") + pieceCodec(out),
            seconds, seconds * (if (overlay != null) 2 else 1), overlay
        )
    }

    private fun audioStep(m: EditorMedia, c: Clip, gapSamples: Long, samples: Long, out: File): Step {
        val sound = if (m.hasAudio) "[0:a:0]${audioFilter(c, samples)}" else "anullsrc=r=$RATE:cl=stereo,atrim=end_sample=$samples"
        val delay = if (gapSamples > 0) ",adelay=delays=${gapSamples}S:all=1" else ""
        val seconds = (gapSamples + samples) / RATE.toDouble()
        return Step(
            base() + input(m, c, 200) + listOf("-filter_complex", "$sound$delay[a]", "-map", "[a]", "-c:a", "pcm_s16le", out.absolutePath),
            seconds, max(0.05, seconds * 0.1)
        )
    }

    private fun concatList(files: List<File>) =
        files.joinToString("\n", postfix = "\n") { "file '${it.absolutePath.replace('\\', '/').replace("'", "'\\''")}'" }

    private fun audioCodec(f: ExportFormat) = when (f) {
        ExportFormat.MP4, ExportFormat.M4A -> listOf("-c:a", "aac", "-b:a", "192k")
        ExportFormat.MP3 -> listOf("-c:a", "libmp3lame", "-q:a", "2")
        ExportFormat.OPUS -> listOf("-c:a", "libopus", "-b:a", "128k")
        ExportFormat.FLAC -> listOf("-c:a", "flac")
        ExportFormat.WAV -> listOf("-c:a", "pcm_s16le")
    }

    private fun sec(ms: Long) = String.format(Locale.US, "%.3f", ms / 1000.0)
    private const val FADE = 0.005
}
