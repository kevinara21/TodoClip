package com.example.universalmediainstaller.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.convert.TrimMedia
import com.example.universalmediainstaller.convert.ConvertInputBus
import com.example.universalmediainstaller.convert.ConvertJob
import com.example.universalmediainstaller.convert.ConvertOp
import com.example.universalmediainstaller.convert.ConvertRepository
import com.example.universalmediainstaller.convert.ConvertRequest
import com.example.universalmediainstaller.convert.ConvertService
import com.example.universalmediainstaller.convert.ConvertStatus
import com.example.universalmediainstaller.convert.FFmpegArgs
import com.example.universalmediainstaller.convert.InputInfo
import com.example.universalmediainstaller.convert.InputKind
import com.example.universalmediainstaller.convert.SpeedOption
import com.example.universalmediainstaller.databinding.FragmentConvertBinding
import com.example.universalmediainstaller.pdf.PdfActivity
import com.example.universalmediainstaller.player.PlayerActivity
import com.example.universalmediainstaller.util.FormatHelper
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Convert tab: pick one or more files, choose what to do with them, run FFmpeg. */
class ConvertFragment : Fragment() {

    private var _binding: FragmentConvertBinding? = null
    private val b get() = _binding!!

    /** Picked files; more than one means a batch (or a merge). */
    private var inputs: List<InputInfo> = emptyList()
    private val input get() = inputs.firstOrNull()
    private val isMulti get() = inputs.size > 1
    private var ops: List<ConvertOp> = emptyList()
    private var op: ConvertOp? = null
    private var options: List<String> = emptyList()
    private var option: String = ""

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) loadInputs(uris)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentConvertBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.pickCard.setOnClickListener { openPicker() }
        b.btnClear.setOnClickListener { clearInputs() }
        b.pdfCard.setOnClickListener { startActivity(PdfActivity.intent(requireContext())) }
        b.opDropdown.setOnItemClickListener { _, _, position, _ -> selectOp(ops[position]) }
        b.optionDropdown.setOnItemClickListener { _, _, position, _ ->
            val picked = options.getOrNull(position) ?: ""
            if (picked == ConvertOp.SPEED_CUSTOM) chooseSpeed() else option = picked
            refreshHint()
        }
        setupTrim()
        b.btnConvert.setOnClickListener { startConversion() }
        b.btnJobCancel.setOnClickListener { ConvertService.cancel(requireContext()) }
        b.btnJobOpen.setOnClickListener { ConvertRepository.job.value?.let { openResult(it, share = false) } }
        b.btnJobShare.setOnClickListener { ConvertRepository.job.value?.let { openResult(it, share = true) } }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { ConvertRepository.job.collect { renderJob(it) } }
                launch {
                    ConvertInputBus.pending.collect { uri ->
                        if (uri != null) {
                            ConvertInputBus.pending.value = null
                            loadInputs(listOf(uri))
                        }
                    }
                }
                launch {
                    ConvertInputBus.openPicker.collect { open ->
                        if (open) {
                            ConvertInputBus.openPicker.value = false
                            openPicker()
                        }
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        closePreview()
        stripJob?.cancel()
        _binding = null
    }

    private fun openPicker() = picker.launch(arrayOf("video/*", "audio/*", "image/*", "application/pdf"))

    // ------------------------------------------------------------------ input

    private fun loadInputs(uris: List<Uri>) {
        val resolver = requireContext().contentResolver
        val types = uris.associateWith { runCatching { resolver.getType(it) }.getOrNull().orEmpty() }
        if ("application/pdf" in types.values) {
            // PDFs have their own screen; photos chosen with them become sheets.
            startActivity(PdfActivity.intent(requireContext(), uris.filter { types[it] == "application/pdf" || types[it]!!.startsWith("image/") }))
            return
        }
        b.inputName.text = getString(R.string.analyzing)
        b.inputMeta.text = ""
        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val appContext = requireContext().applicationContext
            val infos = withContext(Dispatchers.IO) {
                uris.mapNotNull { runCatching { readInfo(appContext, it) }.getOrNull() }
            }
            val binding = _binding ?: return@launch
            // A batch needs files of one kind; keep the kind of the first file.
            val kind = infos.firstOrNull()?.kind
            val usable = infos.filter { it.kind == kind }
            if (usable.isEmpty()) {
                clearInputs()
                binding.inputMeta.setText(R.string.convert_unsupported)
                return@launch
            }
            if (usable.size < uris.size) {
                Snackbar.make(binding.root, R.string.convert_mixed_kinds, Snackbar.LENGTH_LONG).show()
            }
            inputs = usable
            renderInputs()
        }
    }

    private var loadJob: Job? = null

    /** Leaves the tab as if it had just been opened. The file itself is not touched, nor a conversion under way. */
    private fun clearInputs() {
        loadJob?.cancel()
        stripJob?.cancel()
        closePreview()
        inputs = emptyList()
        op = null
        b.inputIcon.setImageResource(R.drawable.ic_file_upload)
        b.inputName.setText(R.string.convert_pick)
        b.inputMeta.setText(R.string.convert_pick_hint)
        b.btnClear.isVisible = false
        b.trimSection.isVisible = false
        b.optionsCard.isVisible = false
        b.btnConvert.isVisible = false
        if (!ConvertRepository.isBusy) ConvertRepository.set(null)
    }

    private fun readInfo(ctx: Context, uri: Uri): InputInfo? {
        val resolver = ctx.contentResolver
        var name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { '.' in it } ?: "archivo"
        var size = 0L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0) ?: name
                size = if (c.isNull(1)) 0L else c.getLong(1)
            }
        }
        val mime = resolver.getType(uri) ?: FormatHelper.mimeTypeFor(name)
        val kind = when {
            mime.startsWith("video/") -> InputKind.VIDEO
            mime.startsWith("audio/") -> InputKind.AUDIO
            mime.startsWith("image/") && mime != "image/gif" -> InputKind.IMAGE
            mime == "image/gif" -> InputKind.VIDEO // a GIF can be turned into MP4, compressed, trimmed…
            else -> return null
        }
        var duration = 0.0
        var width = 0
        var height = 0
        if (kind != InputKind.IMAGE) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(ctx, uri)
                duration = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0
                width = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rotation == 90 || rotation == 270) { val t = width; width = height; height = t }
            } catch (_: Exception) {
            } finally {
                runCatching { mmr.release() }
            }
        }
        return InputInfo(uri, name, mime, size, kind, duration, width, height)
    }

    private fun renderInputs() {
        val info = input ?: return
        b.inputIcon.setImageResource(
            when (info.kind) {
                InputKind.VIDEO -> R.drawable.ic_movie
                InputKind.AUDIO -> R.drawable.ic_music
                InputKind.IMAGE -> R.drawable.ic_image
            }
        )
        if (isMulti) {
            b.inputName.text = getString(R.string.convert_files_count, inputs.size)
            val totalSize = inputs.sumOf { it.size }
            val totalDuration = inputs.sumOf { it.durationSec }
            b.inputMeta.text = buildList {
                add(inputs.joinToString(", ") { it.name }.take(80))
                if (totalSize > 0) add(FormatHelper.bytesToHuman(totalSize))
                if (totalDuration > 0) add(FormatHelper.secondsToHuman(totalDuration.roundToLong()))
                add(getString(R.string.convert_change))
            }.joinToString(" · ")
        } else {
            b.inputName.text = info.name
            b.inputMeta.text = buildList {
                add(info.extension.uppercase())
                if (info.size > 0) add(FormatHelper.bytesToHuman(info.size))
                if (info.durationSec > 0) add(FormatHelper.secondsToHuman(info.durationSec.roundToLong()))
                if (info.height > 0) add("${info.width}×${info.height}")
                add(getString(R.string.convert_change))
            }.joinToString(" · ")
        }

        ops = ConvertOp.forInput(info.kind, inputs.size)
        b.opDropdown.setOptions(ops.map { it.label })

        loadStrip(info)

        b.btnClear.isVisible = true
        b.optionsCard.isVisible = true
        b.btnConvert.isVisible = true
        selectOp(ops.first())
    }

    private fun selectOp(newOp: ConvertOp) {
        val info = input ?: return
        op = newOp
        b.opDropdown.setText(newOp.label, false)
        options = newOp.options(info.kind)
        b.optionLayout.isVisible = options.isNotEmpty()
        b.optionLayout.hint = newOp.optionLabel
        option = options.firstOrNull() ?: ""
        if (options.isNotEmpty()) {
            b.optionDropdown.setOptions(options)
            b.optionDropdown.setText(option, false)
        }
        b.trimSection.isVisible = newOp.supportsTrim && canTrim()
        val oneMoment = newOp == ConvertOp.FRAME
        b.trimView.single = oneMoment
        for (v in listOf(b.btnEndBack, b.btnEndForward, b.endTime)) v.visibility = if (oneMoment) View.INVISIBLE else View.VISIBLE
        if (b.trimSection.isVisible) openPreview() else closePreview()
        b.trimLabel.setText(
            when (newOp) {
                ConvertOp.TRIM -> R.string.convert_trim
                ConvertOp.FRAME -> R.string.convert_frame_moment
                else -> R.string.convert_trim_optional
            }
        )
        b.btnConvert.text = when {
            newOp == ConvertOp.MERGE -> getString(R.string.convert_merge_start, inputs.size)
            isMulti -> getString(R.string.convert_batch_start, inputs.size)
            else -> getString(R.string.convert_start)
        }
        refreshTrimLabel()
        refreshHint()
    }

    /** Any speed and tone, heard on the chosen stretch of the file. */
    private fun chooseSpeed() {
        // It is not an option by itself: until something is saved, the last one stays.
        b.optionDropdown.setText(option, false)
        val info = input ?: return
        closePreview()
        val (start, end) = trimRange()
        val now = SpeedOption.parse(option)
        SpeedDialog.show(
            layoutInflater, SpeedDialog.Source(info.uri, (start * 1000).toLong(), (end * 1000).toLong().coerceAtLeast(1), true), now.speed, now.pitch,
            onClosed = { if (_binding != null && b.trimSection.isVisible) openPreview() }
        ) { speed, pitch ->
            if (_binding == null) return@show
            option = SpeedOption(speed, pitch).label
            b.optionDropdown.setText(option, false)
            refreshHint()
        }
    }

    private fun trimRange(): Pair<Double, Double> {
        val info = input ?: return 0.0 to 0.0
        if (!b.trimSection.isVisible) return 0.0 to info.durationSec
        // A photo is taken where the playhead is.
        if (op == ConvertOp.FRAME) return b.trimView.positionMs / 1000.0 to info.durationSec
        // The edges of the file are exact, not rounded to thousandths.
        return b.trimView.startMs / 1000.0 to if (b.trimView.endMs >= b.trimView.durationMs) info.durationSec else b.trimView.endMs / 1000.0
    }

    private fun refreshTrimLabel() {
        val v = b.trimView
        val frame = op == ConvertOp.FRAME
        b.trimValue.text = FormatHelper.preciseTime(if (frame) v.positionMs else v.endMs - v.startMs)
        b.startTime.text = FormatHelper.preciseTime(if (frame) v.positionMs else v.startMs)
        b.endTime.text = FormatHelper.preciseTime(v.endMs)
    }

    // ------------------------------------------------------------------ trimming

    private var preview: ExoPlayer? = null
    private var stripJob: Job? = null
    /** A place asked for while the player was still looking for the last one. */
    private var pendingSeek: Long? = null

    private fun canTrim() = !isMulti && (input?.durationSec ?: 0.0) >= 0.3

    private fun setupTrim() {
        b.trimView.onRange = { at, _ -> seekPreview(at); refreshTrimLabel(); refreshHint() }
        b.trimView.onSeek = { at, _ -> seekPreview(at); if (op == ConvertOp.FRAME) refreshTrimLabel() }
        fun nudge(start: Long, end: Long) {
            val v = b.trimView
            if (op == ConvertOp.FRAME) v.positionMs += start else v.setRange(v.startMs + start, v.endMs + end)
            val at = if (op == ConvertOp.FRAME) v.positionMs else if (start != 0L) v.startMs else v.endMs
            v.positionMs = at
            seekPreview(at)
            refreshTrimLabel()
            refreshHint()
        }
        b.btnStartBack.setOnClickListener { nudge(-step(), 0) }
        b.btnStartForward.setOnClickListener { nudge(step(), 0) }
        b.btnEndBack.setOnClickListener { nudge(0, -step()) }
        b.btnEndForward.setOnClickListener { nudge(0, step()) }
        b.btnTrimPlay.setOnClickListener { togglePreview() }
        b.trimPreview.setOnClickListener { togglePreview() }
    }

    /** About one picture of a video; finer for sound. */
    private fun step() = if (input?.kind == InputKind.VIDEO) 33L else TrimMedia.BIN_MS.toLong()

    private fun togglePreview() {
        val p = preview ?: return
        if (p.playWhenReady) return p.pause()
        val v = b.trimView
        // Plays the part that will be kept.
        if (op != ConvertOp.FRAME && (v.positionMs < v.startMs || v.positionMs >= v.endMs - 30)) v.positionMs = v.startMs
        p.seekTo(v.positionMs)
        p.play()
    }

    private fun seekPreview(ms: Long) {
        val p = preview ?: return
        p.pause()
        if (p.playbackState == Player.STATE_BUFFERING) pendingSeek = ms else p.seekTo(ms)
    }

    private fun openPreview() {
        val info = input ?: return
        if (preview != null || isHidden || !viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        b.trimPreview.isVisible = info.kind == InputKind.VIDEO
        val p = ExoPlayer.Builder(requireContext())
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true).build()
        preview = p
        b.trimPreview.player = p
        p.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = showPlaying(playWhenReady)
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) p.pause()
                if (state == Player.STATE_READY) pendingSeek?.let { pendingSeek = null; p.seekTo(it) }
            }
        })
        p.setMediaItem(MediaItem.fromUri(info.uri))
        p.seekTo(b.trimView.positionMs)
        p.prepare()
        showPlaying(false)
    }

    private fun closePreview() {
        val p = preview ?: return
        preview = null
        pendingSeek = null
        _binding?.trimPreview?.player = null
        p.release()
        if (_binding != null) showPlaying(false)
    }

    private val follower = object : Runnable {
        override fun run() {
            val binding = _binding ?: return
            val p = preview?.takeIf { it.playWhenReady } ?: return
            val v = binding.trimView
            v.positionMs = p.currentPosition
            if (op == ConvertOp.FRAME) refreshTrimLabel()
            else if (v.positionMs >= v.endMs) {
                p.pause()
                v.positionMs = v.startMs
                p.seekTo(v.startMs)
            }
            binding.root.postDelayed(this, 16)
        }
    }

    private fun showPlaying(on: Boolean) {
        val binding = _binding ?: return
        binding.btnTrimPlay.setIconResource(if (on) R.drawable.ic_pause else R.drawable.ic_play)
        binding.btnTrimPlay.contentDescription = getString(if (on) R.string.action_pause else R.string.action_play)
        binding.root.removeCallbacks(follower)
        if (on) binding.root.post(follower)
    }

    /** Pictures and waves appear little by little. */
    private fun loadStrip(info: InputInfo) {
        stripJob?.cancel()
        closePreview()
        if (!canTrim()) return
        val ms = (info.durationSec * 1000).toLong()
        val peaks = ShortArray((ms / TrimMedia.BIN_MS + 1).toInt())
        val thumbs = arrayOfNulls<Bitmap>(if (info.kind == InputKind.VIDEO) 8 else 0)
        b.trimView.setMedia(ms, peaks, thumbs)
        val ctx = requireContext().applicationContext
        val side = (96 * resources.displayMetrics.density).toInt()
        stripJob = viewLifecycleOwner.lifecycleScope.launch {
            val redraw = { _binding?.trimView?.postInvalidate(); Unit }
            launch(Dispatchers.IO) { TrimMedia.readThumbs(ctx, info.uri, ms, thumbs, side, { !isActive }, redraw) }
            val heard = withContext(Dispatchers.IO) { TrimMedia.readPeaks(ctx, info.uri, peaks, { !isActive }, redraw) }
            _binding?.trimView?.let { if (heard) it.invalidate() else it.clearPeaks() }
        }
    }

    override fun onStart() {
        super.onStart()
        if (b.trimSection.isVisible) openPreview()
    }

    override fun onStop() {
        closePreview()
        super.onStop()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (_binding == null) return
        if (hidden) closePreview() else if (b.trimSection.isVisible) openPreview()
    }

    /** Explains what the chosen option will produce, e.g. the resolution after compressing. */
    private fun refreshHint() {
        val info = input
        val hint = when {
            info == null -> null
            op == ConvertOp.MERGE -> getString(R.string.convert_merge_hint)
            isMulti -> getString(R.string.convert_batch_hint)
            op == ConvertOp.COMPRESS -> {
                val (start, end) = trimRange()
                val mb = option.substringBefore(' ').toIntOrNull() ?: 16
                val plan = FFmpegArgs.compressPlan(mb, end - start, info.width, info.height)
                val res = if (plan.width > 0) "${plan.width}×${plan.height}" else if (info.height > 0) "${info.width}×${info.height}" else null
                getString(R.string.convert_compress_hint, mb, listOfNotNull(res, "${plan.videoKbps} kbps").joinToString(" · "))
            }
            op == ConvertOp.TRIM -> getString(if (option == ConvertOp.CUT_FAST) R.string.convert_trim_hint else R.string.convert_trim_exact_hint)
            op == ConvertOp.MUTE -> getString(R.string.convert_mute_hint)
            op == ConvertOp.FRAME -> getString(R.string.convert_frame_hint)
            op == ConvertOp.SPEED -> getString(R.string.convert_speed_hint)
            op == ConvertOp.CONVERT_VIDEO && option == "MKV" -> getString(R.string.convert_mkv_hint)
            op == ConvertOp.MAKE_GIF && info.durationSec > 20 -> getString(R.string.convert_gif_hint)
            else -> null
        }
        b.optionHint.isVisible = hint != null
        b.optionHint.text = hint
    }

    private fun startConversion() {
        val info = input ?: return
        val currentOp = op ?: return
        if (ConvertRepository.isBusy) {
            Snackbar.make(b.root, R.string.convert_busy, Snackbar.LENGTH_SHORT).show()
            return
        }
        val requests = when {
            currentOp == ConvertOp.MERGE ->
                listOf(ConvertRequest(info, currentOp, option, 0.0, info.durationSec, extraInputs = inputs.drop(1)))
            isMulti -> inputs.map { ConvertRequest(it, currentOp, option, 0.0, it.durationSec) }
            else -> {
                val (start, end) = trimRange()
                listOf(ConvertRequest(info, currentOp, option, start, end))
            }
        }
        ConvertService.start(requireContext(), requests)
    }

    // ------------------------------------------------------------------ job

    private fun renderJob(job: ConvertJob?) {
        val binding = _binding ?: return
        binding.jobCard.isVisible = job != null
        binding.btnConvert.isEnabled = job == null || job.status.isFinished
        job ?: return

        val batch = job.total > 1
        binding.jobTitle.text = if (batch && !job.status.isFinished) "${job.outputName} (${job.index}/${job.total})" else job.outputName
        binding.jobStatus.text = when (job.status) {
            ConvertStatus.PREPARING -> getString(R.string.convert_preparing)
            ConvertStatus.RUNNING ->
                if (job.progress < 0) getString(R.string.convert_running) else getString(R.string.convert_progress, job.progress.roundToInt())
            ConvertStatus.SAVING -> getString(R.string.convert_saving)
            ConvertStatus.DONE -> job.message.ifBlank {
                if (batch) getString(R.string.convert_batch_done, job.savedCount) else getString(R.string.convert_saved)
            }
            ConvertStatus.FAILED -> job.message
            ConvertStatus.CANCELED -> getString(R.string.status_canceled)
        }
        val running = !job.status.isFinished
        binding.jobProgress.isVisible = running
        // Switch to/from indeterminate only while hidden, as Material requires.
        val wantIndeterminate = job.progress < 0 || job.status == ConvertStatus.PREPARING
        if (binding.jobProgress.isIndeterminate != wantIndeterminate) {
            binding.jobProgress.visibility = View.INVISIBLE
            binding.jobProgress.isIndeterminate = wantIndeterminate
            binding.jobProgress.visibility = if (running) View.VISIBLE else View.GONE
        }
        if (!wantIndeterminate) binding.jobProgress.setProgressCompat(job.progress.roundToInt(), true)

        binding.btnJobCancel.isVisible = running
        // In a batch, Open acts on the last file; the others are in the library.
        binding.btnJobOpen.isVisible = job.status == ConvertStatus.DONE
        binding.btnJobShare.isVisible = job.status == ConvertStatus.DONE && !batch
    }

    private fun openResult(job: ConvertJob, share: Boolean) {
        val uri = job.result ?: return
        if (share) ShareSheet.show(requireContext(), uri, job.resultMime)
        else startActivity(PlayerActivity.view(requireContext(), uri, job.outputName, job.resultMime))
    }
}
