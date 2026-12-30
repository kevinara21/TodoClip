package com.example.universalmediainstaller.editor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A file imported into the editor (a private copy, so FFmpeg can read it). */
data class EditorMedia(
    val id: String,
    val name: String,
    val path: String,
    val isVideo: Boolean,
    val durationMs: Long,
    val width: Int = 0,
    val height: Int = 0,
    val hasAudio: Boolean = true,
    /** Pictures per second of the file; 0 when unknown. */
    val fps: Float = 0f
) {
    /** How long each picture stays, in ms. */
    val pictureMs get() = 1000f / (if (fps >= 1f) fps else 30f)
}

/** The part [inMs]..[outMs] of a file, placed at [startMs] on the timeline. */
data class Clip(
    val id: Long,
    val mediaId: String,
    val inMs: Long,
    val outMs: Long,
    val startMs: Long = 0,
    val volume: Float = 1f,
    /** Place in the frame, for videos. Keyframes use the file's time, so cutting the clip never moves them. */
    override val base: Pose = Pose(),
    override val keys: List<PoseKey> = emptyList(),
    override val mask: Mask? = null,
    /** 0.5 is half as fast. The sound keeps its tone, which [pitch] changes, in semitones. */
    val speed: Float = 1f,
    val pitch: Float = 0f,
    /** Exact time on the timeline when [speed] is not 1, as it may not match whole milliseconds of the file; 0 to work it out. */
    val lengthMs: Long = 0
) : Posed<Clip> {
    override fun local(ms: Long) = inMs + fileTime(ms - startMs, speed)
    /** The opposite of [local]: when a moment of the file is played. */
    fun timeOf(fileMs: Long) = startMs + playTime(fileMs - inMs, speed)
    override fun withMotion(base: Pose, keys: List<PoseKey>) = copy(base = base, keys = keys)
    val isPosed get() = keys.isNotEmpty() || base != Pose() || mask != null
    /** Without its movement, for whoever only cares about cuts and sound. */
    val plain get() = if (isPosed) copy(base = Pose(), keys = emptyList(), mask = null) else this

    val durationMs get() = if (lengthMs > 0) lengthMs else playTime(fileMs, speed)
    val endMs get() = startMs + durationMs
    /** How much of the file it plays. */
    val fileMs get() = outMs - inMs

    /** Another stretch of the same file, that lasts [lengthMs]. */
    fun part(inMs: Long, outMs: Long, startMs: Long, lengthMs: Long) =
        copy(inMs = inMs, outMs = outMs, startMs = startMs, lengthMs = if (speed == 1f) 0 else lengthMs)
}

const val MIN_SPEED = 0.5f
const val MAX_SPEED = 2f
const val MAX_PITCH = 12f

/** Time of the file that goes by in [ms] of the timeline. */
fun fileTime(ms: Long, speed: Float) = if (speed == 1f) ms else Math.round(ms * speed.toDouble())
/** Time of the timeline that [ms] of the file take. */
fun playTime(ms: Long, speed: Float) = if (speed == 1f) ms else Math.round(ms / speed.toDouble())
/** How much higher the frequencies are after going up [semitones]. */
fun pitchFactor(semitones: Float) = Math.pow(2.0, semitones / 12.0)

/**
 * The timeline. The main track has no gaps: it is the video track, or the audio track when
 * there are no videos. With videos, audio clips can start anywhere but never overlap.
 * Every edit returns a new project, which is what makes undo simple.
 */
data class EditorProject(
    val media: Map<String, EditorMedia> = emptyMap(),
    val video: List<Clip> = emptyList(),
    val audio: List<Clip> = emptyList(),
    /** Text, pictures and shapes over the video; the last one is on top. */
    val layers: List<Layer> = emptyList(),
    /** Pictures per second of the result. Everything on the timeline starts and ends on one of them. */
    val fps: Int = 30,
    /** The frame has the first video's shape turned on its side: a wide one becomes tall. */
    val turned: Boolean = false
) {
    /** Start of picture [n]. Rounded up, like the export does, so it never falls on the one before. */
    fun msOf(n: Long) = -Math.floorDiv(-n * 1000, fps.toLong())
    fun frameOf(ms: Long) = Math.round(ms * fps / 1000.0)
    /** The closest start of a picture. */
    fun snap(ms: Long) = msOf(frameOf(ms))
    val frameMs get() = msOf(1)

    /** Minutes, seconds and pictures: "1:04:17". */
    fun timecode(ms: Long): String {
        val n = frameOf(ms)
        val s = n / fps
        return String.format(java.util.Locale.US, "%d:%02d:%02d", s / 60, s % 60, n % fps)
    }

    fun withFps(rate: Int): EditorProject = copy(fps = rate).normalized().let { p ->
        p.copy(layers = p.layers.map { l -> p.onGrid(l, l.startMs, l.endMs) })
    }

    /** [l] from the picture closest to [from] to the one closest to [to], at least one picture long. */
    private fun onGrid(l: Layer, from: Long, to: Long): Layer {
        val first = max(0L, frameOf(from))
        val start = msOf(first)
        return l.copy(startMs = start, durationMs = msOf(max(frameOf(to), first + 1)) - start)
    }

    val hasVideo get() = video.isNotEmpty()
    val isEmpty get() = video.isEmpty() && audio.isEmpty()
    val main get() = if (hasVideo) video else audio
    /** Audio laid over the video; empty when audio is the main track. */
    val overlay get() = if (hasVideo) audio else emptyList()
    /** The result lasts as long as the main track; audio past the end of the video is cut. */
    val durationMs get() = main.lastOrNull()?.endMs ?: 0L

    fun clip(id: Long?) = (video + audio).firstOrNull { it.id == id }
    fun mediaOf(c: Clip) = media.getValue(c.mediaId)
    fun isMain(id: Long) = main.any { it.id == id }
    fun mainClipAt(ms: Long) = main.firstOrNull { ms >= it.startMs && ms < it.endMs } ?: main.lastOrNull()

    fun layer(id: Long?) = layers.firstOrNull { it.id == id }
    fun has(id: Long?) = clip(id) != null || layer(id) != null

    /** Clips and layers share the numbering, so one selection serves both. */
    private fun nextId() = max((video + audio).maxOfOrNull { it.id } ?: 0L, layers.maxOfOrNull { it.id } ?: 0L) + 1

    /** [c] starting at [atMs], which is on the grid, and lasting whole pictures without going past its file. */
    private fun place(c: Clip, atMs: Long): Clip {
        val first = frameOf(atMs)
        var last = max(frameOf(atMs + c.durationMs), first + 1)
        val total = media[c.mediaId]?.durationMs ?: Long.MAX_VALUE / 4
        if (msOf(last) - atMs > playTime(total - c.inMs, c.speed) && last - 1 > first) last--
        val length = msOf(last) - atMs
        val end = c.inMs + fileTime(length, c.speed)
        return c.part(c.inMs, if (c.speed == 1f) end else min(end, max(total, c.inMs + 1)), atMs, length)
    }

    private fun pack(clips: List<Clip>): List<Clip> {
        var at = 0L
        return clips.map { c -> place(c, at).also { at = it.endMs } }
    }

    /** Sorts by start and pushes clips right until none overlap. */
    private fun spread(clips: List<Clip>): List<Clip> {
        var end = 0L
        return clips.sortedBy { it.startMs }.map { c -> place(c, max(snap(c.startMs), end)).also { end = it.endMs } }
    }

    private fun normalized(): EditorProject =
        if (hasVideo) copy(video = pack(video), audio = spread(audio)) else copy(audio = pack(audio))

    /** Replaces clip [id] with whatever [transform] returns, in place. */
    private fun replace(id: Long, transform: (Clip) -> List<Clip>): EditorProject {
        fun List<Clip>.apply() = flatMap { if (it.id == id) transform(it) else listOf(it) }
        return copy(video = video.apply(), audio = audio.apply()).normalized()
    }

    /** The first video sets the pictures per second of the project. */
    fun addVideo(m: EditorMedia): EditorProject {
        val rate = if (hasVideo || m.fps < 1f) fps else EditorRenderer.FPS_OPTIONS.minByOrNull { abs(it - m.fps) } ?: fps
        val added = copy(media = media + (m.id to m), video = video + Clip(nextId(), m.id, 0, m.durationMs))
        return if (rate == fps) added.normalized() else added.withFps(rate)
    }

    /** With videos, the audio goes to [atMs] (or the nearest free spot after it); otherwise to the end. */
    fun addAudio(m: EditorMedia, atMs: Long): EditorProject {
        val clip = Clip(nextId(), m.id, 0, m.durationMs, startMs = Long.MAX_VALUE / 4)
        val added = copy(media = media + (m.id to m), audio = audio + clip)
        return if (hasVideo) added.moveOverlay(clip.id, atMs) else added.normalized()
    }

    /** Audio at exactly [atMs], on a layer of its own when the audio track is taken there. */
    fun addAudioOver(m: EditorMedia, atMs: Long): EditorProject {
        val at = snap(atMs)
        val end = min(at + m.durationMs, durationMs)
        if (!hasVideo || audio.none { it.startMs < end && it.endMs > at }) return addAudio(m, atMs)
        return addMediaLayer(m, LayerKind.AUDIO, atMs)
    }

    /** A video over the video (or its sound alone). */
    fun addMediaLayer(m: EditorMedia, kind: LayerKind, atMs: Long): EditorProject = copy(media = media + (m.id to m)).addLayer(
        Layer(0, kind, 0, m.durationMs, enter = Motion.NONE, exit = Motion.NONE, mediaId = m.id,
            aspect = if (m.width > 0 && m.height > 0) m.width.toFloat() / m.height else 1f), atMs
    )

    /** The file a clip or layer plays, if any. */
    fun mediaOf(id: Long?): EditorMedia? = (clip(id)?.mediaId ?: layer(id)?.mediaId)?.let { media[it] }
    fun volumeOf(id: Long?): Float? = clip(id)?.volume ?: layer(id)?.takeIf { it.kind.isMedia }?.volume

    /** True for a video whose sound can be taken out. */
    fun canExtractAudio(id: Long?) =
        (video.any { it.id == id } || layer(id)?.kind == LayerKind.VIDEO) && mediaOf(id)?.hasAudio == true

    /** Puts the sound of a video on its own, at the same place, and mutes the video. The new item has the highest id. */
    fun extractAudio(id: Long): EditorProject {
        if (!canExtractAudio(id)) return this
        val from = clip(id) ?: layer(id)?.asClip() ?: return this
        val volume = if (from.volume > 0f) from.volume else 1f
        val sound = from.plain.copy(id = nextId(), volume = volume)
        val muted = setVolume(id, 0f)
        return if (audio.none { it.startMs < sound.endMs && it.endMs > sound.startMs }) muted.copy(audio = audio + sound).normalized()
        else muted.copy(layers = muted.layers + Layer(
            sound.id, LayerKind.AUDIO, sound.startMs, sound.durationMs, enter = Motion.NONE, exit = Motion.NONE,
            mediaId = sound.mediaId, inMs = sound.inMs, volume = volume, speed = sound.speed, pitch = sound.pitch
        ))
    }

    fun delete(id: Long) = if (layer(id) != null) copy(layers = layers.filter { it.id != id }) else replace(id) { emptyList() }

    /**
     * Moments worth jumping to. For the item with this id: its start, its keyframes and its last
     * picture, where it can still be seen and take a keyframe. Without one: every cut and edge.
     */
    fun stops(id: Long?): List<Long> {
        fun of(start: Long, end: Long, keys: List<Long>) = listOf(start, max(start, msOf(frameOf(end) - 1))) + keys.filter { it in start until end }
        val l = layer(id)
        val c = clip(id)
        val all = when {
            l != null -> of(l.startMs, l.endMs, l.keys.map { l.startMs + it.atMs })
            c != null -> of(c.startMs, c.endMs, c.keys.map { c.timeOf(it.atMs) })
            else -> (video + audio).flatMap { listOf(it.startMs, it.endMs) } + layers.flatMap { listOf(it.startMs, it.endMs) } + durationMs
        }
        return all.filter { it in 0..durationMs }.distinct().sorted()
    }

    /** The layer or video clip with this id, if it can be moved around the frame. */
    fun posed(id: Long?): Posed<*>? = layer(id)?.takeIf { it.kind != LayerKind.AUDIO } ?: video.firstOrNull { it.id == id }

    fun setPose(id: Long, ms: Long, pose: Pose) = changePosed(id, { it.withPose(ms, pose) }, { it.withPose(ms, pose) })
    fun toggleKey(id: Long, ms: Long) = changePosed(id,
        { if (it.keyNear(ms) != null) it.withoutKey(ms) else it.withKey(ms) },
        { if (it.keyNear(ms) != null) it.withoutKey(ms) else it.withKey(ms) })
    fun setCurve(id: Long, from: PoseKey, curve: Curve, everywhere: Boolean) =
        changePosed(id, { it.withCurve(from, curve, everywhere) }, { it.withCurve(from, curve, everywhere) })

    fun setMask(id: Long, mask: Mask?) = changePosed(id, { it.copy(mask = mask) }, { it.copy(mask = mask) })

    private fun changePosed(id: Long, onLayer: (Layer) -> Layer, onClip: (Clip) -> Clip) =
        if (layer(id) != null) updateLayer(id, onLayer) else copy(video = video.map { if (it.id == id) onClip(it) else it })

    // ---- turning and centring

    /** Size of the frame at its original resolution. */
    fun frameSize(): Pair<Int, Int> {
        val first = mediaOf(video.first())
        val w = if (first.width > 0) first.width else 1280
        val h = if (first.height > 0) first.height else 720
        return if (turned) h to w else w to h
    }

    /** Size at scale 1 of a clip of the video track, in the units of [frameSize]. */
    private fun shownSize(c: Clip): Pair<Float, Float> {
        val (w, h) = frameSize()
        val m = mediaOf(c)
        val mw = if (m.width > 0) m.width.toFloat() else w.toFloat()
        val mh = if (m.height > 0) m.height.toFloat() else h.toFloat()
        val fit = min(w / mw, h / mh)
        return mw * fit to mh * fit
    }

    /** Scale that makes a clip turned by [rotation] fit in the frame, or cover it when [fill]. */
    fun fitScale(c: Clip, rotation: Float, fill: Boolean = false): Float {
        val (w, h) = frameSize()
        val (sw, sh) = shownSize(c)
        return fitScale(sw, sh, rotation, w.toFloat(), h.toFloat(), fill)
    }

    /**
     * Turns an item [quarters] times 90° clockwise, with all its keyframes. A clip of the video
     * track keeps fitting in the frame and, when it is the only one, the frame turns with it.
     */
    fun turn(id: Long, quarters: Int): EditorProject {
        layer(id)?.let { l -> return updateLayer(id) { l.turned(quarters) { it.scale } } }
        val c = video.firstOrNull { it.id == id } ?: return this
        val after = if (video.size == 1 && quarters % 2 != 0) copy(turned = !turned) else this
        val now = after.video.first { it.id == id }
        return after.copy(video = after.video.map { v ->
            if (v.id != id) v else now.turned(quarters) { p -> p.scale * after.fitScale(now, p.rotation + 90 * quarters) / fitScale(c, p.rotation) }
        })
    }

    /** Swaps the width and height of the frame. What filled it before does so again. */
    fun turnFrame(): EditorProject {
        if (!hasVideo) return this
        val after = copy(turned = !turned)
        return after.copy(video = after.video.map { v ->
            v.turned(0) { p -> p.scale * after.fitScale(v, p.rotation) / fitScale(v, p.rotation) }
        })
    }

    private fun <T> Posed<T>.turned(quarters: Int, scale: (Pose) -> Float): T {
        // Everything moves by the same whole turns, so animated turns keep their direction.
        val from = (keys.firstOrNull()?.pose ?: base).rotation + 90 * quarters
        val turns = Math.floor((from + 180.0 - 0.01) / 360).toInt()
        fun Pose.next() = copy(rotation = rotation + 90 * quarters - 360 * turns, scale = scale(this))
        return withMotion(base.next(), keys.map { it.copy(pose = it.pose.next()) })
    }

    // ---- speed and tone

    fun speedOf(id: Long?): Pair<Float, Float>? =
        clip(id)?.let { it.speed to it.pitch } ?: layer(id)?.takeIf { it.kind.isMedia }?.let { it.speed to it.pitch }

    /** Plays the same stretch of the file at another [speed] and [pitch]; it gets longer or shorter on the timeline. */
    fun setSpeed(id: Long, speed: Float, pitch: Float): EditorProject {
        val s = speed.coerceIn(MIN_SPEED, MAX_SPEED)
        val t = pitch.coerceIn(-MAX_PITCH, MAX_PITCH)
        val l = layer(id) ?: return replace(id) {
            listOf(if (it.speed == s) it.copy(pitch = t) else it.copy(speed = s, pitch = t, lengthMs = 0))
        }
        if (!l.kind.isMedia) return this
        if (l.speed == s) return updateLayer(id) { it.copy(pitch = t) }
        val length = playTime(fileTime(l.durationMs, l.speed), s)
        // Its keyframes stay on the same pictures.
        val keys = l.keys.map { it.copy(atMs = playTime(fileTime(it.atMs, l.speed), s)) }
        return updateLayer(id) { onGrid(it.copy(speed = s, pitch = t, keys = keys), it.startMs, it.startMs + length) }
    }

    // ---- layers

    /** Adds [layer] at [atMs], or a little before when there is no room until the end of the video. */
    fun addLayer(layer: Layer, atMs: Long): EditorProject {
        val length = min(layer.durationMs, max(durationMs, Layer.MIN_MS))
        val start = snap(min(atMs, max(0L, durationMs - min(length, 1000L))))
        return copy(layers = layers + onGrid(layer.copy(id = nextId()), start, start + min(length, max(durationMs - start, Layer.MIN_MS))))
    }

    fun updateLayer(id: Long, change: (Layer) -> Layer) = copy(layers = layers.map { if (it.id == id) change(it) else it })

    fun moveLayer(id: Long, startMs: Long) = updateLayer(id) { l ->
        val first = max(0L, frameOf(startMs))
        onGrid(l, msOf(first), msOf(first + frameOf(l.endMs) - frameOf(l.startMs)))
    }

    /** Keyframes stay at the same moment of the video when the start moves. */
    fun trimLayer(id: Long, startMs: Long, endMs: Long) = updateLayer(id) { l ->
        var start = startMs.coerceIn(0L, max(0L, l.endMs - frameMs))
        var end = max(endMs, start + frameMs)
        val m = media[l.mediaId]
        if (m != null) {
            // It cannot show more than the file has.
            start = max(start, l.startMs - playTime(l.inMs, l.speed))
            end = min(end, l.startMs + playTime(m.durationMs - l.inMs, l.speed))
        }
        cut(l, onGrid(l, start, end))
    }

    /** [to] is [from] with other edges: what was seen at each moment stays there. */
    private fun cut(from: Layer, to: Layer): Layer {
        val moved = to.startMs - from.startMs
        return to.copy(
            inMs = if (from.kind.isMedia) max(0L, from.inMs + fileTime(moved, from.speed)) else 0L,
            keys = from.keys.map { it.copy(atMs = it.atMs - moved) }
        )
    }

    fun bringToFront(id: Long): EditorProject {
        val l = layer(id) ?: return this
        return copy(layers = layers.filter { it.id != id } + l)
    }

    // ---- clips

    fun setVolume(id: Long, volume: Float) = if (layer(id) != null) updateLayer(id) { it.copy(volume = volume.coerceIn(0f, 1f)) } else replace(id) { listOf(it.copy(volume = volume.coerceIn(0f, 1f))) }

    fun duplicate(id: Long): EditorProject {
        val newId = nextId()
        layer(id)?.let { l ->
            val p = l.base
            return copy(layers = layers + l.copy(id = newId, base = p.copy(y = if (p.y < 0.8f) p.y + 0.08f else p.y - 0.08f)))
        }
        return replace(id) { listOf(it, it.copy(id = newId, startMs = it.endMs)) }
    }

    /** True when [atMs] is far enough inside the clip to leave two usable pieces. */
    fun canSplit(id: Long, atMs: Long): Boolean {
        val (start, end) = clip(id)?.let { it.startMs to it.endMs } ?: layer(id)?.let { it.startMs to it.endMs } ?: return false
        return frameOf(atMs) in frameOf(start) + 1 until frameOf(end)
    }

    fun split(id: Long, wantedMs: Long): EditorProject {
        if (!canSplit(id, wantedMs)) return this
        val atMs = snap(wantedMs)
        val newId = nextId()
        layer(id)?.let { l ->
            val first = l.copy(durationMs = atMs - l.startMs, exit = Motion.NONE)
            val second = cut(l, l.copy(id = newId, startMs = atMs, durationMs = l.endMs - atMs, enter = Motion.NONE))
            return copy(layers = layers.flatMap { if (it.id == id) listOf(first, second) else listOf(it) })
        }
        return replace(id) { c ->
            val cut = c.local(atMs)
            listOf(c.part(c.inMs, cut, c.startMs, atMs - c.startMs), c.part(cut, c.outMs, atMs, c.endMs - atMs).copy(id = newId))
        }
    }

    /** Moves the edges of a clip, given in time of its file. An audio clip over a video keeps its other edge where it was. */
    fun trim(id: Long, newInMs: Long, newOutMs: Long): EditorProject {
        val c = clip(id) ?: return this
        val total = mediaOf(c).durationMs
        // Whole pictures on the timeline.
        val picture = fileTime(frameMs, c.speed)
        val wantedIn = c.inMs + fileTime(snap(c.startMs + playTime(newInMs - c.inMs, c.speed)) - c.startMs, c.speed)
        val wantedOut = c.outMs + fileTime(snap(c.endMs + playTime(newOutMs - c.outMs, c.speed)) - c.endMs, c.speed)
        var start = wantedIn.coerceIn(0L, max(0L, c.outMs - picture))
        val end = wantedOut.coerceIn(min(start + picture, total), total)
        val floating = !isMain(id)
        if (floating) {
            // Growing to the left stops at the previous clip.
            val room = c.startMs - (audio.lastOrNull { it.endMs <= c.startMs && it.id != id }?.endMs ?: 0L)
            start = max(start, c.inMs - fileTime(room, c.speed))
        }
        return replace(id) {
            listOf(it.copy(inMs = start, outMs = end, startMs = if (floating) it.timeOf(start) else it.startMs, lengthMs = 0))
        }
    }

    /** Moves a clip of the main track so it ends up at [index]. */
    fun moveMain(id: Long, index: Int): EditorProject {
        val c = main.firstOrNull { it.id == id } ?: return this
        val rest = main.filter { it.id != id }.toMutableList()
        rest.add(index.coerceIn(0, rest.size), c)
        return (if (hasVideo) copy(video = rest) else copy(audio = rest)).normalized()
    }

    /** Moves an audio clip over the video to [startMs]; clips in the way are pushed right. */
    fun moveOverlay(id: Long, startMs: Long): EditorProject {
        val c = audio.firstOrNull { it.id == id } ?: return this
        val wanted = snap(startMs.coerceAtLeast(0))
        val rest = audio.filter { it.id != id }
        val hit = rest.firstOrNull { wanted >= it.startMs && wanted < it.endMs }
        val at = hit?.endMs ?: wanted
        // The moved clip goes first when another one starts at the same point.
        val before = rest.filter { it.startMs < at }
        val after = rest.filter { it.startMs >= at }
        return copy(audio = before + c.copy(startMs = at) + after).normalized()
    }

    /** Keeps only [ranges] (in source time) of a clip and joins them. Later audio clips move left too. */
    fun keepRanges(id: Long, ranges: List<LongRange>): EditorProject {
        val c = clip(id) ?: return this
        if (ranges.isEmpty()) return this
        var newId = nextId()
        var at = c.startMs
        val pieces = ranges.mapIndexed { i, r ->
            c.copy(id = if (i == 0) c.id else newId++, inMs = r.first, outMs = r.last, startMs = at, lengthMs = 0).also { at = it.endMs }
        }
        val removed = c.durationMs - pieces.sumOf { it.durationMs }
        val shifted = if (isMain(id)) this else copy(
            audio = audio.map { if (it.startMs >= c.endMs) it.copy(startMs = it.startMs - removed) else it }
        )
        return shifted.replace(id) { pieces }
    }

    /** Joins the audio clips one after another from the start. */
    fun closeAudioGaps() = copy(audio = pack(audio)).normalized()
    val hasAudioGaps get() = pack(audio) != audio

    /** Rebuilds the positions, for projects read from disk. */
    fun closeMainGaps() = normalized()

    /** Forgets files no clip uses. */
    fun pruned(): EditorProject {
        val used = (video + audio).map { it.mediaId }.toSet() + layers.map { it.mediaId }
        return copy(media = media.filterKeys { it in used })
    }

    companion object {
        /** Shorter files and shorter stretches of sound are not worth using. */
        const val MIN_CLIP_MS = 100L

        /** Merges neighbours that are really one uninterrupted piece (e.g. after a split), for smooth playback. */
        fun merged(clips: List<Clip>): List<Clip> = clips.fold(mutableListOf()) { out, c ->
            val p = out.lastOrNull()
            if (p != null && p.mediaId == c.mediaId && p.outMs == c.inMs && p.endMs == c.startMs && p.volume == c.volume &&
                p.base == c.base && p.keys == c.keys && p.mask == c.mask && p.speed == c.speed && p.pitch == c.pitch
            ) {
                out[out.lastIndex] = p.part(p.inMs, c.outMs, p.startMs, p.durationMs + c.durationMs)
            } else {
                out += c
            }
            out
        }
    }
}

/** Scale for a box of [w] by [h], turned by [rotation] degrees, to fit in a frame, or to cover it when [fill]. */
fun fitScale(w: Float, h: Float, rotation: Float, frameW: Float, frameH: Float, fill: Boolean): Float {
    val a = Math.toRadians(rotation.toDouble())
    val c = abs(Math.cos(a)).toFloat()
    val s = abs(Math.sin(a)).toFloat()
    if (w <= 0f || h <= 0f) return 1f
    return if (fill) max((frameW * c + frameH * s) / w, (frameW * s + frameH * c) / h)
    else min(frameW / (w * c + h * s), frameH / (w * s + h * c))
}

/** Finds the parts of a clip that have sound, from the peaks drawn on the timeline. */
object SilenceDetector {
    /** Sound kept around each part so words are not clipped. */
    private const val PAD_MS = 100L

    fun dbToPeak(db: Float) = (Math.pow(10.0, db / 20.0) * Short.MAX_VALUE).toInt()

    /**
     * [peaks] holds the loudest sample of every [Waveform.BIN_MS]. Returns the ranges of
     * [inMs]..[outMs] to keep (first = start, last = end); empty when everything is silent.
     */
    fun soundRanges(peaks: ShortArray, inMs: Long, outMs: Long, thresholdDb: Float, minSilenceMs: Long): List<LongRange> {
        val bin = Waveform.BIN_MS
        val limit = dbToPeak(thresholdDb)
        val sounds = mutableListOf<LongRange>()
        var i = (inMs / bin).toInt()
        while (i * bin < outMs) {
            if (i < peaks.size && peaks[i] >= limit) {
                val from = max(inMs, i * bin)
                val to = min(outMs, (i + 1) * bin)
                val prev = sounds.lastOrNull()
                if (prev != null && from - prev.last < max(minSilenceMs, 2 * PAD_MS + bin)) {
                    sounds[sounds.lastIndex] = prev.first..to
                } else {
                    sounds += from..to
                }
            }
            i++
        }
        // A quiet start or end shorter than the minimum is not worth cutting either.
        return sounds.mapIndexed { n, r ->
            val from = if (n == 0 && r.first - inMs < minSilenceMs) inMs else max(inMs, r.first - PAD_MS)
            val to = if (n == sounds.lastIndex && outMs - r.last < minSilenceMs) outMs else min(outMs, r.last + PAD_MS)
            from..to
        }.filter { it.last - it.first >= EditorProject.MIN_CLIP_MS }
    }
}

/** Loudest sample per [BIN_MS] of a mono PCM stream. */
object Waveform {
    const val BIN_MS = 20L
    const val SAMPLE_RATE = 8000
    private const val SAMPLES_PER_BIN = (SAMPLE_RATE * BIN_MS / 1000).toInt()

    /** Reads signed 16-bit little-endian mono samples at [SAMPLE_RATE]. */
    fun peaks(pcm: java.io.File): ShortArray {
        val bytesPerBin = SAMPLES_PER_BIN * 2
        val out = ShortArray(((pcm.length() + bytesPerBin - 1) / bytesPerBin).toInt())
        val buf = ByteArray(bytesPerBin)
        pcm.inputStream().buffered(1 shl 16).use { input ->
            for (n in out.indices) {
                var len = 0
                while (len < bytesPerBin) {
                    val r = input.read(buf, len, bytesPerBin - len)
                    if (r < 0) break
                    len += r
                }
                var peak = 0
                var i = 0
                while (i + 1 < len) {
                    val v = (buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)
                    peak = max(peak, if (v < 0) -v else v)
                    i += 2
                }
                out[n] = min(peak, Short.MAX_VALUE.toInt()).toShort()
            }
        }
        return out
    }

    fun decodeArgs(input: String, output: String) = listOf(
        "-hide_banner", "-nostdin", "-y", "-i", input, "-vn", "-map", "0:a:0",
        "-af", "aresample=async=1:first_pts=0", "-ac", "1", "-ar", SAMPLE_RATE.toString(), "-f", "s16le", output
    )
}
