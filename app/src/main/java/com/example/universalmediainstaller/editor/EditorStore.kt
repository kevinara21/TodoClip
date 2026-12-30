package com.example.universalmediainstaller.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.example.universalmediainstaller.convert.FFmpegRunner
import com.example.universalmediainstaller.core.Engine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** What the timeline draws for a file; filled in little by little in the background. */
class MediaVisuals(val thumbStepMs: Long, val thumbs: Array<Bitmap?>) {
    /** Null while the audio is still being read (or when there is none). */
    @Volatile var peaks: ShortArray? = null
}

/** The projects, each in its own file, and private copies of what they use. Everything here blocks. */
class EditorStore(private val ctx: Context) {
    private val dir = File(ctx.noBackupFilesDir, "editor").apply { mkdirs() }

    /** [id] is the name of its file. The one from before there were several is called "project". */
    data class Info(val id: String, val name: String, val modifiedMs: Long)

    private fun fileOf(id: String) = File(dir, "$id.json")
    private fun projectFiles() = dir.listFiles().orEmpty().filter { it.name.startsWith("project") && it.extension == "json" }
    private val currentFile = File(dir, "project.current")

    /** Last used first. */
    fun list(): List<Info> = projectFiles().map { f ->
        val name = runCatching { JSONObject(f.readText()).optString("name") }.getOrNull().orEmpty()
        Info(f.nameWithoutExtension, name.ifBlank { DEFAULT_NAME }, f.lastModified())
    }.sortedByDescending { it.modifiedMs }

    /** The project that was open, or the last one changed. */
    fun current(): Info? {
        val id = runCatching { currentFile.readText() }.getOrNull()
        return list().let { all -> all.firstOrNull { it.id == id } ?: all.firstOrNull() }
    }

    fun setCurrent(id: String) {
        dir.mkdirs()
        currentFile.writeText(id)
    }

    fun newId() = "project_" + UUID.randomUUID().toString().take(8)
    fun deleteProject(id: String) = fileOf(id).delete()

    // ------------------------------------------------------------------ files

    /** Copies a picked file. Throws IllegalStateException with a readable message. */
    fun import(uri: Uri): EditorMedia {
        var name = "archivo"
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) name = c.getString(0) ?: name
        }
        val id = UUID.randomUUID().toString().take(8)
        val ext = name.substringAfterLast('.', "").filter { it.isLetterOrDigit() }.take(5).lowercase().ifBlank { "bin" }
        dir.mkdirs()
        val file = File(dir, "$id.$ext")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { src -> file.outputStream().use { src.copyTo(it) } }
                ?: throw IllegalStateException("No se pudo leer $name")
            return probe(id, name, file) ?: throw IllegalStateException("$name no es un video ni un audio compatible.")
        } catch (e: Exception) {
            file.delete()
            throw when {
                e is IllegalStateException -> e
                e.message.orEmpty().contains("ENOSPC") -> IllegalStateException("No hay espacio suficiente en el teléfono.")
                else -> IllegalStateException("No se pudo leer $name")
            }
        }
    }

    /** Saves an upright copy of a picture, small enough to animate smoothly. Returns its path. */
    fun importImage(uri: Uri): String {
        val picture = runCatching {
            if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val k = minOf(1f, 1600f / maxOf(info.size.width, info.size.height))
                    d.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
                }
            } else {
                ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            }
        }.getOrNull() ?: throw IllegalStateException("No se pudo leer la imagen.")
        dir.mkdirs()
        val file = File(dir, UUID.randomUUID().toString().take(8) + ".png")
        file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        picture.recycle()
        return file.absolutePath
    }

    private fun probe(id: String, name: String, file: File): EditorMedia? {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.absolutePath)
            fun int(key: Int) = mmr.extractMetadata(key)?.toIntOrNull() ?: 0
            val duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val isVideo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            if (duration < EditorProject.MIN_CLIP_MS || (!isVideo && !hasAudio)) return null
            var w = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            var h = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            if (int(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0) { val t = w; w = h; h = t }
            val frames = if (isVideo && Build.VERSION.SDK_INT >= 28) int(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT) else 0
            val fps = when {
                !isVideo -> 0f
                frames > 1 -> frames * 1000f / duration
                else -> declaredFps(file)
            }
            return EditorMedia(id, name, file.absolutePath, isVideo, duration, w, h, hasAudio, fps)
        } catch (_: RuntimeException) {
            return null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun declaredFps(file: File): Float {
        val x = MediaExtractor()
        return try {
            x.setDataSource(file.absolutePath)
            (0 until x.trackCount).map { x.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") && it.containsKey(MediaFormat.KEY_FRAME_RATE) }
                ?.getInteger(MediaFormat.KEY_FRAME_RATE)?.toFloat() ?: 0f
        } catch (_: Exception) {
            0f
        } finally {
            x.release()
        }
    }

    // ------------------------------------------------------------------ project

    fun save(id: String, name: String, p: EditorProject) {
        fun clips(l: List<Clip>) = JSONArray().apply {
            l.forEach {
                put(JSONObject().put("id", it.id).put("media", it.mediaId).put("in", it.inMs).put("out", it.outMs)
                    .put("start", it.startMs).put("volume", it.volume.toDouble()).put("base", toJson(it.base)).put("keys", toJson(it.keys))
                    .putOpt("mask", it.mask?.let(::toJson)).put("speed", it.speed.toDouble()).put("pitch", it.pitch.toDouble()))
            }
        }
        val used = p.pruned()
        val media = JSONArray()
        used.media.values.forEach {
            media.put(JSONObject().put("id", it.id).put("name", it.name).put("path", it.path).put("video", it.isVideo)
                .put("duration", it.durationMs).put("w", it.width).put("h", it.height).put("audio", it.hasAudio).put("fps", it.fps.toDouble()))
        }
        val json = JSONObject().put("name", name).put("fps", p.fps).put("turned", p.turned).put("media", media).put("videoClips", clips(p.video)).put("audioClips", clips(p.audio))
            .put("layers", JSONArray().apply { p.layers.forEach { put(toJson(it)) } })
        dir.mkdirs()
        val tmp = File(dir, "project.tmp")
        tmp.writeText(json.toString())
        tmp.renameTo(fileOf(id))
    }

    /** Null when the file cannot be read; it is never replaced by an empty one. */
    fun load(id: String): EditorProject? = runCatching {
        val o = JSONObject(fileOf(id).readText())
        val media = o.getJSONArray("media").objects().map {
            EditorMedia(it.getString("id"), it.getString("name"), it.getString("path"), it.getBoolean("video"),
                it.getLong("duration"), it.getInt("w"), it.getInt("h"), it.getBoolean("audio"),
                it.optDouble("fps", 0.0).toFloat())
        }.filter { File(it.path).exists() }.associateBy { it.id }
        fun clips(key: String) = o.getJSONArray(key).objects().map {
            Clip(it.getLong("id"), it.getString("media"), it.getLong("in"), it.getLong("out"), it.getLong("start"),
                it.getDouble("volume").toFloat(), it.optJSONObject("base")?.let(::toPose) ?: Pose(),
                it.optJSONArray("keys")?.let(::toKeys).orEmpty(), it.optJSONObject("mask")?.let(::toMask),
                it.optDouble("speed", 1.0).toFloat(), it.optDouble("pitch", 0.0).toFloat())
        }.filter { it.mediaId in media }
        // Projects saved before layers existed do not have them.
        val layers = o.optJSONArray("layers")?.objects().orEmpty().mapNotNull { runCatching { toLayer(it) }.getOrNull() }
            .filter { it.kind != LayerKind.IMAGE || File(it.imagePath).exists() }
            .filter { !it.kind.isMedia || it.mediaId in media }
        val video = clips("videoClips")
        val p = EditorProject(media, video, clips("audioClips"), layers, turned = o.optBoolean("turned"))
        val saved = o.optInt("fps")
        if (saved > 0) p.copy(fps = saved).closeMainGaps() else {
            // From before projects had a rate: the closest to the first video, if it can be known.
            val first = video.firstOrNull()?.let { media[it.mediaId] }
            val rate = first?.let { declaredFps(File(it.path)) }?.takeIf { it >= 1f } ?: 30f
            p.withFps(EditorRenderer.FPS_OPTIONS.minByOrNull { kotlin.math.abs(it - rate) } ?: 30)
        }
    }.getOrNull()

    private fun toJson(p: Pose) = JSONObject().put("x", p.x.toDouble()).put("y", p.y.toDouble()).put("s", p.scale.toDouble())
        .put("r", p.rotation.toDouble()).put("a", p.alpha.toDouble())
        .apply { if (!p.fx.isNone) put("fx", floats(listOf(p.fx.blur, p.fx.glow, p.fx.brightness, p.fx.contrast, p.fx.saturation))) }

    private fun floats(l: List<Float>) = JSONArray(l.map { it.toDouble() })
    private fun toFloats(a: JSONArray) = (0 until a.length()).map { a.getDouble(it).toFloat() }

    private fun toJson(m: Mask) = JSONObject().put("shape", m.shape.name)
        .put("place", floats(listOf(m.x, m.y, m.width, m.height, m.feather))).put("invert", m.invert).put("points", floats(m.points))

    private fun toMask(o: JSONObject): Mask {
        val p = toFloats(o.getJSONArray("place"))
        return Mask(MaskShape.valueOf(o.getString("shape")), p[0], p[1], p[2], p[3], p[4], o.getBoolean("invert"), toFloats(o.getJSONArray("points")))
    }

    private fun toJson(s: Stroke) = JSONObject().put("points", floats(s.points)).put("color", s.color).put("width", s.width.toDouble())
        .put("closed", s.closed).put("filled", s.filled).put("smooth", s.smooth)

    private fun toStroke(o: JSONObject) = Stroke(toFloats(o.getJSONArray("points")), o.getInt("color"), o.getDouble("width").toFloat(),
        o.getBoolean("closed"), o.getBoolean("filled"), o.getBoolean("smooth"))

    private fun toPose(o: JSONObject): Pose {
        fun f(k: String) = o.getDouble(k).toFloat()
        val fx = o.optJSONArray("fx")?.let { a -> toFloats(a).let { Fx(it[0], it[1], it[2], it[3], it[4]) } } ?: Fx.NONE
        return Pose(f("x"), f("y"), f("s"), f("r"), f("a"), fx)
    }

    private fun toJson(l: Layer) = JSONObject().put("id", l.id).put("kind", l.kind.name).put("start", l.startMs)
        .put("duration", l.durationMs).put("text", l.text).put("image", l.imagePath).put("color", l.color).put("box", l.boxColor)
        .put("outline", l.outline).put("font", l.font).put("base", toJson(l.base))
        .put("enter", l.enter.name).put("exit", l.exit.name).put("loop", l.loop.name).put("motion", l.motionMs)
        .put("keys", toJson(l.keys)).putOpt("mask", l.mask?.let(::toJson))
        .put("strokes", JSONArray().apply { l.strokes.forEach { put(toJson(it)) } })
        .put("media", l.mediaId).put("in", l.inMs).put("volume", l.volume.toDouble()).put("aspect", l.aspect.toDouble())
        .put("speed", l.speed.toDouble()).put("pitch", l.pitch.toDouble())

    private fun toJson(keys: List<PoseKey>) = JSONArray().apply {
        keys.forEach { k ->
            val c = k.curve
            put(toJson(k.pose).put("at", k.atMs).put("shape", c.shape.name)
                .put("curve", JSONArray(listOf(c.x1, c.y1, c.x2, c.y2).map { it.toDouble() })))
        }
    }

    private fun toKeys(a: JSONArray) = a.objects().map {
        val c = it.getJSONArray("curve")
        fun f(i: Int) = c.getDouble(i).toFloat()
        PoseKey(it.getLong("at"), toPose(it), Curve(f(0), f(1), f(2), f(3), Curve.Shape.valueOf(it.getString("shape"))))
    }

    private fun toLayer(o: JSONObject) = Layer(
        o.getLong("id"), LayerKind.valueOf(o.getString("kind")), o.getLong("start"), o.getLong("duration"), o.getString("text"),
        o.getString("image"), o.getInt("color"), o.getInt("box"), o.getBoolean("outline"), o.getInt("font"), toPose(o.getJSONObject("base")),
        toKeys(o.getJSONArray("keys")),
        Motion.valueOf(o.getString("enter")), Motion.valueOf(o.getString("exit")), Loop.valueOf(o.getString("loop")), o.getLong("motion"),
        o.optJSONObject("mask")?.let(::toMask), o.optJSONArray("strokes")?.objects().orEmpty().map(::toStroke),
        o.optString("media"), o.optLong("in"), o.optDouble("volume", 1.0).toFloat(), o.optDouble("aspect", 1.0).toFloat(),
        o.optDouble("speed", 1.0).toFloat(), o.optDouble("pitch", 0.0).toFloat()
    )

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

    /** Deletes the copies that no project uses. Does nothing if a project cannot be read, as its files would be lost. */
    fun deleteUnused() {
        val used = mutableSetOf<String>()
        for (f in projectFiles()) {
            val o = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return
            o.optJSONArray("media")?.objects().orEmpty().forEach { used += it.optString("path") }
            o.optJSONArray("layers")?.objects().orEmpty().forEach { used += it.optString("image") }
        }
        dir.listFiles()?.filter { !it.name.startsWith("project") && it.absolutePath !in used }?.forEach { it.delete() }
    }

    // ------------------------------------------------------------------ thumbnails and waveform

    fun newVisuals(m: EditorMedia): MediaVisuals {
        if (!m.isVideo) return MediaVisuals(1000, emptyArray())
        val count = (m.durationMs / 1000 + 1).coerceIn(1, 80).toInt()
        return MediaVisuals((m.durationMs / count).coerceAtLeast(1), arrayOfNulls(count))
    }

    fun loadThumbs(m: EditorMedia, v: MediaVisuals, heightPx: Int, onProgress: () -> Unit) {
        if (v.thumbs.isEmpty()) return
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(m.path)
            val ratio = if (m.width > 0 && m.height > 0) m.width.toFloat() / m.height else 16f / 9
            val w = (heightPx * ratio).toInt().coerceIn(1, heightPx * 3)
            for (i in v.thumbs.indices) {
                if (Thread.interrupted()) return
                val us = (i * v.thumbStepMs + v.thumbStepMs / 2) * 1000
                v.thumbs[i] = runCatching {
                    if (Build.VERSION.SDK_INT >= 27) {
                        mmr.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, heightPx)
                    } else {
                        mmr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?.let { Bitmap.createScaledBitmap(it, w, heightPx, true) }
                    }
                }.getOrNull()
                onProgress()
            }
        } catch (_: RuntimeException) {
            // The clip is drawn without pictures.
        } finally {
            runCatching { mmr.release() }
        }
    }

    companion object {
        const val DEFAULT_NAME = "Mi proyecto"
    }

    fun loadPeaks(m: EditorMedia, v: MediaVisuals) {
        if (!m.hasAudio) return
        Engine.ensureInit(ctx)
        val pcm = File(ctx.cacheDir, "peaks_${m.id}.pcm")
        try {
            FFmpegRunner.run(ctx, Waveform.decodeArgs(m.path, pcm.absolutePath))
            if (pcm.exists()) v.peaks = Waveform.peaks(pcm)
        } finally {
            pcm.delete()
        }
    }
}
