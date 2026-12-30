package com.example.universalmediainstaller.editor

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import java.io.File
import kotlin.math.abs
import kotlin.math.min

/**
 * Plays the timeline without rendering it: one player goes through the main track and a second
 * one follows it with the audio track, where gaps are played as silence.
 */
@OptIn(UnstableApi::class)
class EditorPlayer(ctx: Context, private val onPlayingChanged: (Boolean) -> Unit, private val onError: () -> Unit) {

    /** A stretch of a track; [clip] is null for a gap. */
    private class Piece(val startMs: Long, val durationMs: Long, val clip: Clip?, val pictureMs: Long) {
        /** The players count time of the file. */
        private val speed get() = clip?.speed ?: 1f
        fun played(fileMs: Long) = playTime(fileMs, speed)
        fun inFile(ms: Long) = fileTime(ms, speed)
        val parameters get() = parametersOf(speed, clip?.pitch ?: 0f)
    }

    private val sources = DefaultMediaSourceFactory(ctx, DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))
    private var mainPieces: List<Piece> = emptyList()
    private var overlayPieces: List<Piece> = emptyList()
    private var lastFixAt = 0L
    /** Where the user left the playhead; the player itself is a little before (see [seekTrack]). */
    private var held: Long? = null

    private val overlay = ExoPlayer.Builder(ctx).build().apply {
        trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
    }
    val main: ExoPlayer = ExoPlayer.Builder(ctx)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true
        )
        .setHandleAudioBecomingNoisy(true)
        .build()

    init {
        main.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    align(force = true)
                    held = null
                }
                overlay.playWhenReady = isPlaying
                onPlayingChanged(isPlaying)
            }

            override fun onPlaybackStateChanged(state: Int) {
                // Otherwise the next seek would start playing by itself.
                if (state == Player.STATE_ENDED) main.pause()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = applyVolumes()

            override fun onPlayerError(error: PlaybackException) = onError()
        })
    }

    val isPlaying get() = main.isPlaying
    private val durationMs get() = mainPieces.lastOrNull()?.let { it.startMs + it.durationMs } ?: 0L

    fun load(p: EditorProject, atMs: Long) {
        main.pause()
        mainPieces = pieces(p, EditorProject.merged(p.main.map { it.plain }))
        overlayPieces = pieces(p, EditorProject.merged(p.overlay))
        main.trackSelectionParameters =
            main.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !p.hasVideo).build()
        fill(main, mainPieces, p)
        fill(overlay, overlayPieces, p)
        seek(atMs, exact = true)
    }

    private fun pieces(p: EditorProject, clips: List<Clip>): List<Piece> = buildList {
        var at = 0L
        for (c in clips) {
            if (c.startMs > at) add(Piece(at, c.startMs - at, null, 3))
            add(Piece(c.startMs, c.durationMs, c, if (p.hasVideo) p.mediaOf(c).pictureMs.toLong().coerceIn(3, 100) else 3))
            at = c.endMs
        }
    }

    private fun fill(player: ExoPlayer, pieces: List<Piece>, p: EditorProject) {
        if (pieces.isEmpty()) {
            player.clearMediaItems()
            return
        }
        player.setMediaSources(pieces.map { source(it, p) })
        player.prepare()
    }

    private fun source(piece: Piece, p: EditorProject): MediaSource {
        val c = piece.clip ?: return SilenceMediaSource.Factory().setDurationUs(piece.durationMs * 1000).createMediaSource()
        val m = p.mediaOf(c)
        val clipping = MediaItem.ClippingConfiguration.Builder().setStartPositionMs((c.inMs - 2).coerceAtLeast(0L)) // times are rounded up; do not miss the first picture
        if (c.outMs < m.durationMs) clipping.setEndPositionMs(c.outMs)
        return sources.createMediaSource(
            MediaItem.Builder().setUri(Uri.fromFile(File(m.path))).setClippingConfiguration(clipping.build()).build()
        )
    }

    fun positionMs(): Long {
        held?.let { return it }
        if (main.playbackState == Player.STATE_ENDED) return durationMs
        val piece = mainPieces.getOrNull(main.currentMediaItemIndex) ?: return 0L
        return piece.startMs + piece.played(main.currentPosition).coerceIn(0L, piece.durationMs)
    }

    /** [exact] false jumps to the nearest key frame, fast enough to follow a finger. */
    fun seek(ms: Long, exact: Boolean) {
        main.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        held = ms.coerceIn(0L, durationMs)
        seekTrack(main, mainPieces, ms.coerceIn(0L, durationMs))
        if (exact) align(force = true)
        applyVolumes()
    }

    private fun seekTrack(player: ExoPlayer, pieces: List<Piece>, ms: Long) {
        if (pieces.isEmpty()) return
        if (player.playbackState == Player.STATE_IDLE) player.prepare() // after an error
        val i = pieces.indexOfLast { it.startMs <= ms }.coerceAtLeast(0)
        val piece = pieces[i]
        // The player shows the first picture at or after the place asked for: ask a little earlier
        // to get the one that is on screen then, and to still see the last one at the end.
        val before = if (player === main) piece.pictureMs - 3 else 0L
        val length = piece.inFile(piece.durationMs)
        player.seekTo(i, (min(piece.inFile(ms - piece.startMs), length - before / 2) - before).coerceIn(0L, length))
        applyParameters(player, piece)
    }

    fun toggle() {
        if (main.playWhenReady && main.playbackState != Player.STATE_ENDED) {
            main.pause()
            return
        }
        if (mainPieces.isEmpty()) return
        if (positionMs() >= durationMs - 60) seek(0, exact = true)
        main.play()
    }

    fun pause() = main.pause()

    /** Call regularly while playing. */
    fun tick() {
        align(force = false)
        applyVolumes()
    }

    /** Brings the audio track back in step with the main one. */
    private fun align(force: Boolean) {
        if (overlayPieces.isEmpty()) return
        val want = positionMs()
        val piece = overlayPieces.getOrNull(overlay.currentMediaItemIndex)
        val end = overlayPieces.last().let { it.startMs + it.durationMs }
        val now = SystemClock.elapsedRealtime()
        if (!force) {
            if (want >= end || now - lastFixAt < 1500) return
            val at = (piece?.startMs ?: 0L) + (piece?.played(overlay.currentPosition) ?: 0L)
            if (abs(at - want) < 150) return
        }
        lastFixAt = now
        seekTrack(overlay, overlayPieces, want)
    }

    /** Volume, speed and tone of the piece each player is on. */
    private fun applyVolumes() {
        for ((player, pieces) in listOf(main to mainPieces, overlay to overlayPieces)) {
            val piece = pieces.getOrNull(player.currentMediaItemIndex)
            player.volume = piece?.clip?.volume ?: 1f
            if (piece != null) applyParameters(player, piece)
        }
    }

    private fun applyParameters(player: ExoPlayer, piece: Piece) {
        val wanted = piece.parameters
        if (player.playbackParameters != wanted) player.playbackParameters = wanted
    }

    companion object {
        fun parametersOf(speed: Float, pitch: Float) = PlaybackParameters(speed, pitchFactor(pitch).toFloat())
    }

    fun release() {
        main.release()
        overlay.release()
    }
}
