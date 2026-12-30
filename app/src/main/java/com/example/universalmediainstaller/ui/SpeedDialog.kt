package com.example.universalmediainstaller.ui

import android.net.Uri
import android.view.LayoutInflater
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.convert.SpeedOption
import com.example.universalmediainstaller.databinding.DialogSpeedBinding
import com.example.universalmediainstaller.editor.EditorPlayer
import com.example.universalmediainstaller.editor.playTime
import com.example.universalmediainstaller.util.FormatHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import kotlin.math.roundToInt

/** Speed and tone of a sound, each on its own, heard while they are adjusted. */
object SpeedDialog {

    /** The stretch of [uri] being adjusted. [listenFromMs] is where it starts to be heard. */
    class Source(val uri: Uri, val fromMs: Long, val toMs: Long, val hasAudio: Boolean, val listenFromMs: Long = fromMs)

    @OptIn(UnstableApi::class)
    fun show(inflater: LayoutInflater, source: Source, speed: Float, pitch: Float, onClosed: () -> Unit = {}, onSave: (Float, Float) -> Unit): AlertDialog {
        val ctx = inflater.context
        val d = DialogSpeedBinding.inflate(inflater)
        var value = SpeedOption(speed, pitch)
        val presets = SpeedOption.PRESETS
        val names = presets.map { "${it.first} (${it.second.label})" } + ctx.getString(R.string.speed_custom)
        val length = source.toMs - source.fromMs

        var player: ExoPlayer? = null
        fun showPlaying(on: Boolean) {
            d.btnListen.setText(if (on) R.string.action_pause else R.string.speed_listen)
            d.btnListen.setIconResource(if (on) R.drawable.ic_pause else R.drawable.ic_play)
        }

        fun refresh() {
            d.speedSlider.value = (value.speed * 100).roundToInt().toFloat().coerceIn(d.speedSlider.valueFrom, d.speedSlider.valueTo)
            d.pitchSlider.value = value.pitch.roundToInt().toFloat().coerceIn(d.pitchSlider.valueFrom, d.pitchSlider.valueTo)
            d.speedValue.text = value.speedLabel
            d.pitchValue.text = value.pitchLabel
            val i = presets.indexOfFirst { it.second == value }
            d.presetDropdown.setText(names[if (i < 0) names.lastIndex else i], false)
            d.lengthText.text = ctx.getString(
                R.string.speed_length, FormatHelper.preciseTime(length), FormatHelper.preciseTime(playTime(length, value.speed))
            )
            player?.playbackParameters = EditorPlayer.parametersOf(value.speed, value.pitch)
        }

        d.presetDropdown.setOptions(names)
        d.presetDropdown.setOnItemClickListener { _, _, i, _ -> presets.getOrNull(i)?.let { value = it.second }; refresh() }
        fun bind(s: Slider, less: android.view.View, more: android.view.View, set: (Int) -> Unit) {
            fun put(v: Int) { set(v.coerceIn(s.valueFrom.toInt(), s.valueTo.toInt())); refresh() }
            // Whole steps without the dots a stepped slider would draw.
            s.addOnChangeListener { _, v, user -> if (user) put(v.roundToInt()) }
            less.setOnClickListener { put(s.value.roundToInt() - 1) }
            more.setOnClickListener { put(s.value.roundToInt() + 1) }
        }
        bind(d.speedSlider, d.speedLess, d.speedMore) { value = value.copy(speed = it / 100f) }
        bind(d.pitchSlider, d.pitchLess, d.pitchMore) { value = value.copy(pitch = it.toFloat()) }
        d.speedSlider.setLabelFormatter { SpeedOption(it.roundToInt() / 100f, 0f).speedLabel }
        d.pitchSlider.setLabelFormatter { SpeedOption(1f, it.roundToInt().toFloat()).pitchLabel }

        d.btnListen.isVisible = source.hasAudio
        d.btnListen.setOnClickListener {
            val now = player ?: ExoPlayer.Builder(ctx).build().also { p ->
                player = p
                p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
                p.repeatMode = Player.REPEAT_MODE_ONE
                p.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) = showPlaying(p.playWhenReady)
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = showPlaying(playWhenReady)
                    override fun onPlayerError(error: PlaybackException) { p.playWhenReady = false; d.lengthText.setText(R.string.editor_preview_error) }
                })
                p.setMediaItem(
                    MediaItem.Builder().setUri(source.uri).setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder().setStartPositionMs(source.fromMs).setEndPositionMs(source.toMs).build()
                    ).build(), (source.listenFromMs - source.fromMs).coerceIn(0L, (length - 1).coerceAtLeast(0L))
                )
                p.playbackParameters = EditorPlayer.parametersOf(value.speed, value.pitch)
                p.prepare()
            }
            now.playWhenReady = !now.playWhenReady
        }
        refresh()

        return MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.editor_speed)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ -> onSave(value.speed, value.pitch) }
            .setOnDismissListener { player?.release(); player = null; onClosed() }
            .show()
    }
}
