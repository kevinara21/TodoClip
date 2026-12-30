package com.example.universalmediainstaller.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.SystemClock
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/**
 * Plays the layers that have a file, each in its own player, following the main one. Videos are
 * played on small views in [holder], hidden behind the preview, and their pictures copied from there.
 */
@OptIn(UnstableApi::class)
class LayerPlayers(private val ctx: Context, private val holder: FrameLayout, private val onPicture: () -> Unit) {

    private companion object {
        /** Phones can only decode a few videos at once; the rest show a still. */
        const val MAX = 4
        const val AHEAD_MS = 1500L
        const val SIDE_PX = 540
    }

    private inner class Slot(val layerId: Long, val media: EditorMedia, val kind: LayerKind) {
        val view = if (kind == LayerKind.VIDEO) TextureView(ctx) else null
        var picture: Bitmap? = null
        var wanted = -1L
        var exact = false
        var fixedAt = 0L
        private var copying = false

        val player = ExoPlayer.Builder(ctx).build().apply {
            trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, view == null).build()
            setMediaItem(MediaItem.fromUri(Uri.fromFile(File(media.path))))
        }

        init {
            view?.let { v ->
                val k = SIDE_PX.toFloat() / max(media.width, media.height).coerceAtLeast(1)
                val w = (media.width * k).toInt().coerceAtLeast(2)
                val h = (media.height * k).toInt().coerceAtLeast(2)
                holder.addView(v, FrameLayout.LayoutParams(w, h))
                player.setVideoTextureView(v)
                // The player has its own listener on the view; the pictures are noticed by wrapping it.
                val inner = v.surfaceTextureListener
                v.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(s: SurfaceTexture, width: Int, height: Int) { inner?.onSurfaceTextureAvailable(s, width, height) }
                    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, width: Int, height: Int) { inner?.onSurfaceTextureSizeChanged(s, width, height) }
                    override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = inner?.onSurfaceTextureDestroyed(s) ?: true
                    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {
                        inner?.onSurfaceTextureUpdated(s)
                        if (copying) return
                        copying = true
                        v.post { copying = false; copy(v, w, h) }
                    }
                }
            }
            player.prepare()
        }

        private fun copy(v: TextureView, w: Int, h: Int) {
            if (!v.isAvailable || slots[layerId] !== this) return
            val b = picture ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { picture = it }
            v.getBitmap(b)
            onPicture()
        }

        fun release() {
            player.release()
            view?.let { (it.parent as? ViewGroup)?.removeView(it) }
            picture = null
        }
    }

    private val slots = HashMap<Long, Slot>()

    fun pictureOf(layer: Layer): Bitmap? = slots[layer.id]?.picture

    /** Call whenever the playhead or the project changes. */
    fun sync(p: EditorProject, ms: Long, playing: Boolean, exact: Boolean) {
        val near = if (!p.hasVideo) emptyList() else p.layers.filter { l ->
            l.kind.isMedia && l.mediaId in p.media && ms < l.endMs && ms >= l.startMs - if (playing) AHEAD_MS else 0L
        }.sortedBy { it.startMs }.take(MAX)
        slots.keys.filter { id -> near.none { it.id == id && it.mediaId == slots[id]?.media?.id } }.forEach { slots.remove(it)?.release() }
        for (l in near) {
            val s = slots.getOrPut(l.id) { Slot(l.id, p.media.getValue(l.mediaId), l.kind) }
            follow(s, l, ms, playing, exact)
        }
    }

    private fun follow(s: Slot, l: Layer, ms: Long, playing: Boolean, exact: Boolean) {
        val active = l.isActiveAt(ms)
        val want = l.inMs + fileTime((ms - l.startMs).coerceIn(0L, l.durationMs), l.speed)
        val parameters = EditorPlayer.parametersOf(l.speed, l.pitch)
        if (s.player.playbackParameters != parameters) s.player.playbackParameters = parameters
        val now = SystemClock.elapsedRealtime()
        s.player.volume = l.volume
        if (playing && active) {
            val drift = abs(s.player.currentPosition - want)
            if (!s.player.playWhenReady || (drift > 150 && now - s.fixedAt > 1500)) {
                s.fixedAt = now
                if (drift > 60) {
                    s.player.setSeekParameters(SeekParameters.EXACT)
                    s.player.seekTo(want)
                }
            }
            s.wanted = -1
            s.player.playWhenReady = true
            return
        }
        s.player.playWhenReady = false
        if (want == s.wanted && (s.exact || !exact)) return
        // Fast scrubbing: skip places while the last one is still being looked for.
        if (!exact && now - s.fixedAt < 80) return
        s.fixedAt = now
        s.wanted = want
        s.exact = exact
        s.player.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        val before = if (s.view != null) s.media.pictureMs.toLong().coerceIn(3, 100) - 3 else 0L
        s.player.seekTo((want - before).coerceAtLeast(0L))
    }

    fun release() {
        slots.values.forEach { it.release() }
        slots.clear()
    }
}
