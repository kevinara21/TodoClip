package com.example.universalmediainstaller.editor

import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.convert.ConvertJob
import com.example.universalmediainstaller.convert.ConvertRepository
import com.example.universalmediainstaller.convert.ConvertService
import com.example.universalmediainstaller.convert.ConvertStatus
import com.example.universalmediainstaller.databinding.DialogAnimationBinding
import com.example.universalmediainstaller.databinding.DialogCurveBinding
import com.example.universalmediainstaller.databinding.DialogEffectsBinding
import com.example.universalmediainstaller.databinding.DialogExportBinding
import com.example.universalmediainstaller.databinding.DialogLayerBinding
import com.example.universalmediainstaller.databinding.DialogMaskBinding
import com.example.universalmediainstaller.databinding.DialogNameBinding
import com.example.universalmediainstaller.databinding.DialogSilenceBinding
import com.example.universalmediainstaller.databinding.DialogTransformBinding
import com.example.universalmediainstaller.databinding.DialogVolumeBinding
import com.example.universalmediainstaller.databinding.FragmentEditorBinding
import com.example.universalmediainstaller.editor.EditorViewModel.Place
import com.example.universalmediainstaller.player.PlayerActivity
import com.example.universalmediainstaller.ui.ShareSheet
import com.example.universalmediainstaller.ui.SpeedDialog
import com.example.universalmediainstaller.ui.setOptions
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/** A file chosen in the library to be edited. */
object EditorInputBus {
    val pending = MutableStateFlow<Uri?>(null)
}

/** Editor tab: joins, trims, mixes and animates videos, audio, text and pictures, and exports the result. */
@OptIn(UnstableApi::class)
class EditorFragment : Fragment(), TimelineView.Listener, StageView.Listener {

    private var _binding: FragmentEditorBinding? = null
    private val b get() = _binding!!
    private val vm by lazy { ViewModelProvider(this)[EditorViewModel::class.java] }
    private var player: EditorPlayer? = null
    private var layerPlayers: LayerPlayers? = null
    /** The cuts and sound the player has; movement is applied apart. */
    private var playing: EditorProject? = null
    private var lastSeekAt = 0L

    private val videoPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.import(it, Place.NEXT) }
    private val overPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.import(it, Place.OVER) }
    private val audioPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.import(it, Place.AUDIO) }
    private val imagePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.addImages(it) }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentEditorBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.timeline.listener = this
        b.timeline.visuals = vm.visuals
        b.stage.listener = this
        b.stage.video = { _binding?.preview?.videoSurfaceView as? TextureView }
        b.stage.layerPicture = { l -> layerPlayers?.pictureOf(l) ?: stillOf(l) }
        // The clip's own size inside the frame changes with each file.
        b.preview.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (_binding != null) applyClipPose() }
        setupButtons()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.ui.collect { render(it) } }
                launch { vm.visualsVersion.collect { b.timeline.invalidate() } }
                launch { vm.messages.collect { message(it) } }
                launch { ConvertRepository.job.collect { renderJob(it) } }
                launch {
                    EditorInputBus.pending.collect { uri ->
                        if (uri != null) {
                            EditorInputBus.pending.value = null
                            vm.loaded.await()
                            addFromLibrary(uri)
                        }
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun addFromLibrary(uri: Uri) {
        if (vm.ui.value.project.isEmpty) return vm.import(listOf(uri), Place.NEXT)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.editor_draft_title, vm.ui.value.name))
            .setMessage(R.string.editor_draft_message)
            .setPositiveButton(R.string.editor_draft_add) { _, _ -> vm.import(listOf(uri), Place.NEXT) }
            .setNegativeButton(R.string.project_new) { _, _ ->
                askName(R.string.project_new, "") {
                    vm.newProject(it)
                    vm.import(listOf(uri), Place.NEXT)
                }
            }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ projects

    private fun chooseProject(anchor: View) {
        viewLifecycleOwner.lifecycleScope.launch {
            val all = vm.projects()
            if (_binding == null) return@launch
            val current = vm.ui.value
            PopupMenu(requireContext(), anchor).apply {
                val shown = all.map { if (it.id == current.projectId) it.copy(name = current.name) else it }
                shown.forEachIndexed { i, info ->
                    menu.add(1, i, i, info.name).setCheckable(true).setChecked(info.id == current.projectId)
                        .setOnMenuItemClickListener { player?.pause(); vm.openProject(info); true }
                }
                menu.add(2, 1000, 1000, R.string.project_new_more).setOnMenuItemClickListener {
                    player?.pause()
                    askName(R.string.project_new, "") { vm.newProject(it) }
                    true
                }
            }.show()
        }
    }

    private fun projectMenu(anchor: View) {
        val ui = vm.ui.value
        PopupMenu(requireContext(), anchor).apply {
            menu.add(R.string.project_rename).setOnMenuItemClickListener { askName(R.string.project_rename, ui.name) { vm.rename(it) }; true }
            menu.add(R.string.project_duplicate).setOnMenuItemClickListener {
                askName(R.string.project_duplicate, getString(R.string.project_copy_of, ui.name)) { vm.newProject(it, ui.project) }
                true
            }
            menu.add(R.string.project_delete).setOnMenuItemClickListener { confirmDeleteProject(); true }
        }.show()
    }

    private fun askName(title: Int, current: String, onName: (String) -> Unit) {
        val d = DialogNameBinding.inflate(layoutInflater)
        d.nameInput.setText(current)
        d.nameInput.setSelection(current.length)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ -> onName(d.nameInput.text.toString().trim().ifBlank { EditorStore.DEFAULT_NAME }) }
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        d.nameInput.requestFocus()
    }

    private fun confirmDeleteProject() {
        // The export reads the project's files.
        if (ConvertRepository.isBusy) return message(getString(R.string.convert_busy))
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.project_delete_title, vm.ui.value.name))
            .setMessage(R.string.project_delete_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ -> vm.deleteProject() }
            .show()
    }

    private fun message(text: String) {
        val binding = _binding ?: return
        Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG).setAnchorView(binding.timeline).show()
    }

    /** While its player gets ready, or when there are too many: the closest thumbnail. */
    private fun stillOf(l: Layer): android.graphics.Bitmap? {
        val v = vm.visuals[l.mediaId]?.takeIf { it.thumbs.isNotEmpty() } ?: return null
        return v.thumbs[(l.asClip().local(vm.positionMs) / v.thumbStepMs).toInt().coerceIn(v.thumbs.indices)]
    }

    // ------------------------------------------------------------------ player

    override fun onStart() {
        super.onStart()
        if (!isHidden) openPlayer()
    }

    override fun onStop() {
        closePlayer()
        super.onStop()
    }

    /** The other tabs stay alive behind; give the decoders back while they are shown. */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (view == null) return
        if (hidden) closePlayer() else if (viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) openPlayer()
    }

    private fun openPlayer() {
        // Sideways there is no room for the picture and the tracks.
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (player != null) return
        val p = EditorPlayer(requireContext(), onPlayingChanged = ::onPlayingChanged) { message(getString(R.string.editor_preview_error)) }
        player = p
        layerPlayers = LayerPlayers(requireContext(), b.layerVideos) { _binding?.stage?.invalidate() }
        b.preview.player = p.main
        watchPictures()
        playing = null
        showProject(vm.ui.value.project)
    }

    /** The listener the player put on the video view. */
    private var pictureListener: TextureView.SurfaceTextureListener? = null

    /** Tells the stage when the video shows a new picture, so effects are only prepared then. */
    private fun watchPictures() {
        val v = b.preview.videoSurfaceView as? TextureView ?: return
        val inner = v.surfaceTextureListener ?: return
        pictureListener = inner
        v.surfaceTextureListener = object : TextureView.SurfaceTextureListener by inner {
            override fun onSurfaceTextureUpdated(s: android.graphics.SurfaceTexture) {
                inner.onSurfaceTextureUpdated(s)
                _binding?.stage?.onVideoFrame()
            }
        }
    }

    private fun closePlayer() {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        // Give the video view back as the player left it, or it would not let it go.
        (_binding?.preview?.videoSurfaceView as? TextureView)?.let { v -> pictureListener?.let { v.surfaceTextureListener = it } }
        pictureListener = null
        _binding?.preview?.player = null
        // Forget it first: its last events must not move the playhead.
        val old = player
        player = null
        old?.release()
        layerPlayers?.release()
        layerPlayers = null
        if (_binding != null) onPlayingChanged(false)
    }

    private val ticker = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (!p.isPlaying || _binding == null) return
            p.tick()
            setPosition(p.positionMs())
            b.root.postDelayed(this, 16)
        }
    }

    private fun onPlayingChanged(isPlaying: Boolean) {
        val b = _binding ?: return
        b.root.keepScreenOn = isPlaying
        b.btnPlay.setIconResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        b.btnPlay.contentDescription = getString(if (isPlaying) R.string.action_pause else R.string.action_play)
        b.root.removeCallbacks(ticker)
        if (isPlaying) b.root.post(ticker) else player?.let { setPosition(vm.ui.value.project.snap(it.positionMs())) }
    }

    private fun setPosition(ms: Long) {
        vm.positionMs = ms
        b.timeline.positionMs = ms
        refreshMoment()
    }

    /** Everything that depends on where the playhead is. */
    private fun refreshMoment(exact: Boolean = true) {
        val ms = vm.positionMs
        val ui = vm.ui.value
        val p = ui.project
        b.timeText.text = getString(R.string.editor_time, p.timecode(ms), p.timecode(p.durationMs), p.fps)
        layerPlayers?.sync(p, ms, player?.isPlaying == true, exact)
        b.btnPrevFrame.isEnabled = ms > 0
        b.btnNextFrame.isEnabled = ms < p.durationMs
        b.stage.positionMs = ms
        applyClipPose()
        b.btnSplit.isEnabled = splitTarget() != null
        val stops = stops()
        b.btnPrevStop.isEnabled = stops.any { it < ms }
        b.btnNextStop.isEnabled = stops.any { it > ms }
        val item = posedNow()
        b.btnKey.isEnabled = item != null
        b.btnKey.setText(if (item?.keyNear(ms) != null) R.string.editor_key_remove else R.string.editor_key_add)
        b.btnCurve.isEnabled = item?.stretchAt(ms) != null
        b.btnTransform.isEnabled = item != null
        b.btnEffects.isEnabled = item != null
    }

    private fun stops() = vm.ui.value.let { it.project.stops(it.selected) }

    /** The selected layer or video clip, if the playhead is on it. */
    private fun posedNow(): Posed<*>? {
        val ui = vm.ui.value
        val ms = vm.positionMs
        ui.project.layer(ui.selected)?.let { return it.takeIf { l -> l.isActiveAt(ms) && l.kind != LayerKind.AUDIO } }
        return ui.project.mainClipAt(ms)?.takeIf { ui.project.hasVideo && it.id == ui.selected }
    }

    /** Moves the video on screen like the export will. */
    private fun applyClipPose(pose: Pose? = null) {
        val p = vm.ui.value.project
        val q = pose ?: p.mainClipAt(vm.positionMs)?.takeIf { p.hasVideo }?.poseAt(vm.positionMs) ?: Pose()
        val v = b.preview
        v.translationX = (q.x - 0.5f) * v.width
        v.translationY = (q.y - 0.5f) * v.height
        v.scaleX = q.scale
        v.scaleY = q.scale
        v.rotation = q.rotation
        v.alpha = q.alpha
    }

    private fun showProject(p: EditorProject) {
        b.timeline.project = p
        b.timeline.positionMs = vm.positionMs
        b.stage.project = p
        if (p.hasVideo) {
            val (w, h) = EditorRenderer.outputSize(p, 0)
            b.stageFrame.setAspectRatio(w.toFloat() / h)
        }
        val cuts = p.copy(video = p.video.map { it.plain }, layers = emptyList()).pruned()
        val pl = player
        if (pl != null && cuts != playing) {
            playing = cuts
            pl.load(cuts, vm.positionMs)
        } else if (pl != null && !pl.isPlaying && pl.positionMs() != vm.positionMs) {
            pl.seek(vm.positionMs, exact = true)
        }
        refreshMoment()
    }

    // ------------------------------------------------------------------ screen

    private fun render(ui: EditorViewModel.Ui) {
        val p = ui.project
        b.projectName.text = ui.name
        b.projectName.isEnabled = ui.busy == null
        b.btnMore.isEnabled = ui.busy == null
        b.timeline.selected = ui.selected
        b.stage.selected = ui.selected
        showProject(p)
        b.emptyState.isVisible = p.isEmpty && ui.busy == null
        b.audioArt.isVisible = !p.isEmpty && !p.hasVideo
        b.stageFrame.isVisible = p.hasVideo
        b.busyBar.isVisible = ui.busy != null
        b.busyText.isVisible = ui.busy != null
        b.busyText.text = ui.busy
        b.btnUndo.isEnabled = ui.canUndo
        b.btnRedo.isEnabled = ui.canRedo
        b.btnPlay.isEnabled = !p.isEmpty

        // The toolbar shows what can be done with the selection.
        val layer = p.layer(ui.selected)
        val clip = p.clip(ui.selected)
        val nothing = layer == null && clip == null
        b.btnAdd.isEnabled = ui.busy == null
        b.btnSilence.isVisible = layer == null
        b.btnSilence.isEnabled = !p.isEmpty
        b.btnGaps.isVisible = nothing && p.overlay.isNotEmpty() && p.hasAudioGaps
        b.btnVolume.isVisible = p.volumeOf(ui.selected) != null
        b.btnSpeed.isVisible = speedTarget() != null
        b.btnExtract.isVisible = p.canExtractAudio(ui.selected)
        b.btnEditLayer.isVisible = layer != null && layer.kind != LayerKind.IMAGE && !layer.kind.isMedia
        b.btnFront.isVisible = layer != null && layer.kind != LayerKind.AUDIO && p.layers.size > 1
        val movable = p.posed(ui.selected) != null
        b.btnKey.isVisible = movable
        b.btnCurve.isVisible = movable
        b.btnTransform.isVisible = movable
        b.btnEffects.isVisible = movable
        refreshSketchBar()
        b.btnDuplicate.isVisible = !nothing
        b.btnDelete.isVisible = !nothing
        b.btnDeselect.isVisible = !nothing
        refreshExportButton()
    }

    private fun refreshExportButton() {
        b.btnExport.isEnabled = !vm.ui.value.project.isEmpty && vm.ui.value.busy == null && !ConvertRepository.isBusy
    }

    private fun onSelected(action: (Long) -> Unit) = View.OnClickListener { vm.ui.value.selected?.let(action) }

    private fun setupButtons() {
        b.btnUndo.setOnClickListener { vm.undo() }
        b.btnRedo.setOnClickListener { vm.redo() }
        b.projectName.setOnClickListener { chooseProject(it) }
        b.btnMore.setOnClickListener { projectMenu(it) }
        b.timeText.setOnClickListener { anchor ->
            player?.pause()
            PopupMenu(requireContext(), anchor).apply {
                for (rate in EditorRenderer.FPS_OPTIONS) {
                    menu.add(1, rate, rate, "$rate FPS").setCheckable(true).setChecked(rate == vm.ui.value.project.fps)
                        .setOnMenuItemClickListener { changeFps(rate); true }
                }
            }.show()
        }
        b.btnPrevFrame.setOnClickListener { stepFrame(-1) }
        b.btnNextFrame.setOnClickListener { stepFrame(1) }
        b.btnExport.setOnClickListener { chooseExport() }
        b.btnPlay.setOnClickListener { player?.toggle() }
        b.btnPrevStop.setOnClickListener { stops().lastOrNull { it < vm.positionMs }?.let(::onJump) }
        b.btnNextStop.setOnClickListener { stops().firstOrNull { it > vm.positionMs }?.let(::onJump) }
        val pickVideo = View.OnClickListener { videoPicker.launch(arrayOf("video/*")) }
        b.btnEmptyVideo.setOnClickListener(pickVideo)
        // A video can be picked too: only its sound is used.
        val pickAudio = View.OnClickListener { audioPicker.launch(arrayOf("audio/*", "video/*")) }
        b.btnEmptyAudio.setOnClickListener(pickAudio)
        b.btnAdd.setOnClickListener { anchor ->
            val overVideo = vm.ui.value.project.hasVideo
            PopupMenu(requireContext(), anchor).apply {
                fun item(name: Int, enabled: Boolean, action: () -> Unit) {
                    menu.add(name).setEnabled(enabled).setOnMenuItemClickListener { player?.pause(); action(); true }
                }
                item(if (overVideo) R.string.editor_add_next else R.string.editor_add_video, true) { pickVideo.onClick(anchor) }
                item(R.string.editor_add_over, overVideo) { overPicker.launch(arrayOf("video/*")) }
                item(R.string.editor_add_image_over, overVideo) { imagePicker.launch(arrayOf("image/*")) }
                item(R.string.editor_add_audio, true) { pickAudio.onClick(anchor) }
                item(R.string.editor_add_text, overVideo) { editLayer(null) }
                item(R.string.editor_add_shape, overVideo) { chooseShape(anchor) }
                item(R.string.editor_add_drawing, overVideo) { startSketch(null) }
            }.show()
        }
        b.btnEffects.setOnClickListener { anchor ->
            val isLayer = vm.ui.value.project.layer(vm.ui.value.selected) != null
            PopupMenu(requireContext(), anchor).apply {
                menu.add(R.string.editor_fx_title).setOnMenuItemClickListener { chooseEffects(); true }
                menu.add(R.string.mask_title).setOnMenuItemClickListener { chooseMask(); true }
                if (isLayer) menu.add(R.string.editor_animation).setOnMenuItemClickListener { chooseAnimation(); true }
            }.show()
        }
        setupSketchBar()
        b.btnSplit.setOnClickListener {
            val id = splitTarget() ?: return@setOnClickListener
            vm.edit { it.split(id, vm.positionMs) }
        }
        b.btnDelete.setOnClickListener(onSelected { id -> vm.edit(null) { it.delete(id) } })
        b.btnDuplicate.setOnClickListener(onSelected { id -> vm.edit { it.duplicate(id) } })
        b.btnFront.setOnClickListener(onSelected { id -> vm.edit { it.bringToFront(id) } })
        b.btnDeselect.setOnClickListener { vm.select(null) }
        b.btnEditLayer.setOnClickListener { vm.ui.value.project.layer(vm.ui.value.selected)?.let { if (it.kind == LayerKind.DRAW) startSketch(it) else editLayer(it) } }
        b.btnKey.setOnClickListener(onSelected { id ->
            player?.pause()
            if (posedNow() != null) vm.edit { it.toggleKey(id, vm.positionMs) }
        })
        b.btnCurve.setOnClickListener { chooseCurve() }
        b.btnTransform.setOnClickListener { transformMenu(it) }
        b.btnSpeed.setOnClickListener { chooseSpeed() }
        b.btnVolume.setOnClickListener { chooseVolume() }
        b.btnSilence.setOnClickListener { chooseSilences() }
        b.btnExtract.setOnClickListener(onSelected { id ->
            vm.extractAudio(id)
            message(getString(R.string.editor_extracted))
        })
        b.btnGaps.setOnClickListener { vm.edit { it.closeAudioGaps() } }

        b.btnJobCancel.setOnClickListener { ConvertService.cancel(requireContext()) }
        b.btnJobClose.setOnClickListener { ConvertRepository.set(null) }
        b.btnJobOpen.setOnClickListener { openResult(share = false) }
        b.btnJobShare.setOnClickListener { openResult(share = true) }
    }

    /** The selected clip if the playhead is on it, otherwise the one on the main track. */
    private fun splitTarget(): Long? {
        val ui = vm.ui.value
        return listOfNotNull(ui.selected, ui.project.mainClipAt(vm.positionMs)?.id)
            .firstOrNull { ui.project.canSplit(it, vm.positionMs) }
    }

    // ------------------------------------------------------------------ timeline and stage

    override fun onSelect(id: Long?) = vm.select(id)

    override fun onScrubStart() { player?.pause() }

    /** Moves the playhead a picture at a time. */
    private fun stepFrame(by: Int) {
        val p = vm.ui.value.project
        onJump(p.msOf(p.frameOf(vm.positionMs) + by).coerceIn(0L, p.durationMs))
    }

    private fun changeFps(rate: Int) {
        vm.edit { it.withFps(rate) }
        onJump(vm.ui.value.project.snap(vm.positionMs))
    }

    override fun onScrub(ms: Long, done: Boolean) = scrub(vm.ui.value.project.snap(ms), done)

    private fun scrub(ms: Long, done: Boolean) {
        vm.positionMs = ms
        if (done) b.timeline.positionMs = ms
        refreshMoment(exact = done)
        val now = System.currentTimeMillis()
        if (!done && now - lastSeekAt < 80) return
        lastSeekAt = now
        player?.seek(ms, exact = done)
    }

    override fun onJump(ms: Long) {
        player?.pause()
        player?.seek(ms, exact = true)
        setPosition(ms)
    }

    override fun onTrim(id: Long, inMs: Long, outMs: Long, atStart: Boolean) {
        // Show the picture at the new edge.
        val after = vm.ui.value.project.trim(id, inMs, outMs)
        if (after.isMain(id)) after.clip(id)?.let { vm.positionMs = if (atStart) it.startMs else (it.endMs - after.frameMs).coerceAtLeast(it.startMs) }
        vm.edit { it.trim(id, inMs, outMs) }
        setPosition(vm.positionMs)
    }

    override fun onTrimLayer(id: Long, startMs: Long, endMs: Long) = vm.edit { it.trimLayer(id, startMs, endMs) }
    override fun onMoveMain(id: Long, index: Int) = vm.edit { it.moveMain(id, index) }
    override fun onMoveFree(id: Long, startMs: Long) =
        vm.edit { if (it.layer(id) != null) it.moveLayer(id, startMs) else it.moveOverlay(id, startMs) }

    override fun onStageTap(hit: Long?) { if (hit != null) vm.select(hit) else player?.toggle() }

    override fun onStageDragStart(id: Long) {
        player?.pause()
        if (vm.ui.value.selected != id) vm.select(id)
    }

    override fun onStageLive(id: Long, pose: Pose) { if (vm.ui.value.project.layer(id) == null) applyClipPose(pose) }
    override fun onStagePose(id: Long, pose: Pose) = savePose(id, vm.positionMs, pose)

    private fun savePose(id: Long, ms: Long, pose: Pose) = vm.edit(id) { it.setPose(id, ms, pose) }

    // ------------------------------------------------------------------ layers

    private fun chooseShape(anchor: View) {
        val shapes = listOf(
            LayerKind.RECT to R.string.shape_rect, LayerKind.CIRCLE to R.string.shape_circle, LayerKind.STAR to R.string.shape_star,
            LayerKind.TRIANGLE to R.string.shape_triangle, LayerKind.LINE to R.string.shape_line
        )
        PopupMenu(requireContext(), anchor).apply {
            for ((kind, name) in shapes) menu.add(name).setOnMenuItemClickListener {
                player?.pause()
                vm.addLayer(Layer(0, kind, 0, 3000, color = COLORS[3]))
                true
            }
        }.show()
    }

    /** Text and colours of [layer], or a new text when it is null. */
    private fun editLayer(layer: Layer?) {
        val d = DialogLayerBinding.inflate(layoutInflater)
        var edited = layer ?: Layer(0, LayerKind.TEXT, 0, 3000)
        val isText = edited.kind == LayerKind.TEXT
        d.textSection.isVisible = isText
        d.textInput.setText(edited.text)
        menu(d.fontDropdown, LayerRenderer.FONTS.map { it.first }, edited.font) { edited = edited.copy(font = it) }
        d.outlineSwitch.isChecked = edited.outline
        swatches(d.colorRow, COLORS, edited.color) { edited = edited.copy(color = it) }
        swatches(d.boxRow, listOf(0) + COLORS, edited.boxColor) { edited = edited.copy(boxColor = it) }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (isText) R.string.editor_add_text else R.string.editor_edit)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val text = d.textInput.text?.toString()?.trim().orEmpty()
                if (isText && text.isEmpty()) return@setPositiveButton
                val result = edited.copy(text = text, outline = d.outlineSwitch.isChecked)
                if (layer == null) vm.addLayer(result) else vm.edit { p ->
                    p.updateLayer(layer.id) {
                        it.copy(text = result.text, font = result.font, outline = result.outline, color = result.color, boxColor = result.boxColor)
                    }
                }
            }
            .show()
        if (layer == null) d.textInput.requestFocus()
    }

    private fun menu(view: MaterialAutoCompleteTextView, items: List<String>, selected: Int, onPick: (Int) -> Unit) {
        view.setOptions(items)
        view.setText(items[selected.coerceIn(items.indices)], false)
        view.setOnItemClickListener { _, _, i, _ -> onPick(i) }
    }

    /** A row of colours to tap; 0 is "none". */
    private fun swatches(row: LinearLayout, colors: List<Int>, selected: Int, onPick: (Int) -> Unit) {
        val dp = resources.displayMetrics.density
        val accent = MaterialColors.getColor(row, com.google.android.material.R.attr.colorPrimary)
        val soft = MaterialColors.getColor(row, com.google.android.material.R.attr.colorOutline)
        fun mark(chosen: Int) = colors.forEachIndexed { i, c ->
            row.getChildAt(i).background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c)
                if (c == chosen) setStroke((4 * dp).toInt(), accent) else setStroke(dp.toInt(), soft)
            }
        }
        for (c in colors) row.addView(View(row.context).apply {
            layoutParams = LinearLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt()).apply { marginEnd = (8 * dp).toInt() }
            contentDescription = if (c == 0) getString(R.string.editor_no_box) else String.format("#%06X", c and 0xFFFFFF)
            setOnClickListener { onPick(c); mark(c) }
        })
        mark(selected)
    }

    private fun chooseAnimation() {
        val layer = vm.ui.value.project.layer(vm.ui.value.selected) ?: return
        player?.pause()
        val d = DialogAnimationBinding.inflate(layoutInflater)
        var edited = layer
        // Only text can be typed, and only drawings traced.
        val motions = Motion.values().filter { it != Motion.TYPE || layer.kind == LayerKind.TEXT || layer.kind == LayerKind.DRAW }
        val names = motions.map { if (it == Motion.TYPE && layer.kind == LayerKind.DRAW) getString(R.string.motion_trace) else it.label }
        menu(d.enterDropdown, names, motions.indexOf(layer.enter)) { edited = edited.copy(enter = motions[it]) }
        menu(d.exitDropdown, names, motions.indexOf(layer.exit)) { edited = edited.copy(exit = motions[it]) }
        menu(d.loopDropdown, Loop.values().map { it.label }, layer.loop.ordinal) { edited = edited.copy(loop = Loop.values()[it]) }
        d.motionSlider.value = (layer.motionMs / 100).toInt().coerceIn(1, 20) / 10f
        d.motionSlider.setLabelFormatter { String.format(Locale.US, "%.1f s", it) }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.editor_animation)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.editor_animation_apply) { _, _ ->
                val length = (d.motionSlider.value * 10).roundToInt() * 100L
                vm.edit { p -> p.updateLayer(layer.id) { it.copy(enter = edited.enter, exit = edited.exit, loop = edited.loop, motionMs = length) } }
                onJump(layer.startMs)
                player?.toggle()
            }
            .show()
    }

    // ------------------------------------------------------------------ movement

    /** A slider and what it changes. */
    private class Knob(val slider: Slider, val unit: String, val get: (Pose) -> Float, val set: (Pose, Float) -> Pose)

    /** A panel at the bottom that changes the selected item's pose while it is seen. */
    private fun adjustPose(title: Int, root: View, knobs: List<Knob>, reset: (Pose) -> Pose) {
        player?.pause()
        val id = vm.ui.value.selected ?: return
        val ms = vm.positionMs
        var pose = (posedNow() ?: return).poseAt(ms)
        val before = pose
        for (k in knobs) {
            k.slider.value = k.get(pose).coerceIn(k.slider.valueFrom, k.slider.valueTo)
            k.slider.setLabelFormatter { "${it.roundToInt()}${k.unit}" }
            k.slider.addOnChangeListener { _, v, user ->
                if (!user) return@addOnChangeListener
                pose = k.set(pose, v)
                b.stage.showLive(id, pose)
                onStageLive(id, pose)
            }
        }
        var saved = false
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setView(root)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.editor_transform_reset) { _, _ -> saved = true; savePose(id, ms, reset(before)) }
            .setPositiveButton(R.string.save) { _, _ -> saved = true; if (pose != before) savePose(id, ms, pose) }
            .setOnDismissListener {
                if (_binding == null) return@setOnDismissListener
                b.stage.showLive(id, null)
                if (!saved) applyClipPose()
            }
            .show()
        keepPictureVisible(dialog)
    }

    private fun keepPictureVisible(dialog: androidx.appcompat.app.AlertDialog) {
        dialog.window?.apply {
            setDimAmount(0f)
            setGravity(android.view.Gravity.BOTTOM)
            // The controls scroll; the video above stays in sight.
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels / 2)
        }
    }

    private fun transformMenu(anchor: View) {
        player?.pause()
        val id = vm.ui.value.selected ?: return
        val p = vm.ui.value.project
        PopupMenu(requireContext(), anchor).apply {
            fun item(name: Int, action: () -> Unit) { menu.add(name).setOnMenuItemClickListener { action(); true } }
            item(R.string.editor_turn_right) { vm.edit { it.turn(id, 1) } }
            item(R.string.editor_turn_left) { vm.edit { it.turn(id, -1) } }
            item(R.string.editor_turn_half) { vm.edit { it.turn(id, 2) } }
            item(R.string.editor_centre) { place(id, null) }
            item(R.string.editor_fit) { place(id, false) }
            item(R.string.editor_fill) { place(id, true) }
            if (p.isMain(id)) {
                val (w, h) = p.frameSize()
                item(if (w >= h) R.string.editor_frame_tall else R.string.editor_frame_wide) { vm.edit { it.turnFrame() } }
            }
            item(R.string.editor_transform_more) { chooseTransform() }
        }.show()
    }

    /** Puts the item in the middle; [fill] null keeps its size, false makes it fit in the frame and true cover it. */
    private fun place(id: Long, fill: Boolean?) {
        val p = vm.ui.value.project
        val ms = vm.positionMs
        val pose = (posedNow() ?: return).poseAt(ms)
        val scale = if (fill == null) pose.scale else p.clip(id)?.let { p.fitScale(it, pose.rotation, fill) } ?: run {
            val (w, h) = b.stage.sizeOf(id) ?: return
            val side = min(b.stage.width, b.stage.height).toFloat()
            fitScale(w, h, pose.rotation, b.stage.width / side, b.stage.height / side, fill)
        }
        savePose(id, ms, pose.copy(x = 0.5f, y = 0.5f, scale = scale))
    }

    private fun chooseTransform() {
        val d = DialogTransformBinding.inflate(layoutInflater)
        adjustPose(R.string.editor_transform, d.root, listOf(
            Knob(d.xSlider, " %", { it.x * 100 }) { p, v -> p.copy(x = v / 100) },
            Knob(d.ySlider, " %", { it.y * 100 }) { p, v -> p.copy(y = v / 100) },
            Knob(d.scaleSlider, " %", { it.scale * 100 }) { p, v -> p.copy(scale = v / 100) },
            Knob(d.rotationSlider, "°", { it.rotation }) { p, v -> p.copy(rotation = v) },
            Knob(d.alphaSlider, " %", { it.alpha * 100 }) { p, v -> p.copy(alpha = v / 100) }
        )) { Pose(fx = it.fx) }
    }

    private fun chooseEffects() {
        val d = DialogEffectsBinding.inflate(layoutInflater)
        adjustPose(R.string.editor_fx_title, d.root, listOf(
            Knob(d.blurSlider, " %", { it.fx.blur * 100 }) { p, v -> p.copy(fx = p.fx.copy(blur = v / 100)) },
            Knob(d.glowSlider, " %", { it.fx.glow * 100 }) { p, v -> p.copy(fx = p.fx.copy(glow = v / 100)) },
            Knob(d.brightnessSlider, " %", { it.fx.brightness * 100 }) { p, v -> p.copy(fx = p.fx.copy(brightness = v / 100)) },
            Knob(d.contrastSlider, " %", { it.fx.contrast * 100 }) { p, v -> p.copy(fx = p.fx.copy(contrast = v / 100)) },
            Knob(d.saturationSlider, " %", { it.fx.saturation * 100 }) { p, v -> p.copy(fx = p.fx.copy(saturation = v / 100)) }
        )) { it.copy(fx = Fx.NONE) }
    }

    private fun chooseMask() {
        player?.pause()
        val id = vm.ui.value.selected ?: return
        val before = (posedNow() ?: return).mask
        var mask = before
        var draw = false
        val d = DialogMaskBinding.inflate(layoutInflater)
        fun show() {
            d.maskOptions.isVisible = mask != null && !draw
            b.stage.draft = vm.ui.value.project.setMask(id, mask)
        }
        fun bind(s: Slider, get: (Mask) -> Float, set: (Mask, Float) -> Mask) {
            s.value = (get(mask ?: Mask(MaskShape.CIRCLE)) * 100).coerceIn(s.valueFrom, s.valueTo)
            s.setLabelFormatter { "${it.roundToInt()} %" }
            s.addOnChangeListener { _, v, user -> if (user) { mask = mask?.let { set(it, v / 100) }; show() } }
        }
        bind(d.maskX, { it.x }) { m, v -> m.copy(x = v) }
        bind(d.maskY, { it.y }) { m, v -> m.copy(y = v) }
        bind(d.maskWidth, { it.width }) { m, v -> m.copy(width = v) }
        bind(d.maskHeight, { it.height }) { m, v -> m.copy(height = v) }
        bind(d.maskFeather, { it.feather }) { m, v -> m.copy(feather = v) }
        d.maskInvert.isChecked = before?.invert == true
        d.maskInvert.setOnCheckedChangeListener { _, on -> mask = mask?.copy(invert = on); show() }
        val shapes = MaskShape.values()
        menu(d.maskDropdown, listOf(getString(R.string.mask_none)) + shapes.map { it.label }, before?.let { it.shape.ordinal + 1 } ?: 0) { i ->
            val shape = shapes.getOrNull(i - 1)
            draw = shape == MaskShape.DRAWN
            mask = if (shape == null || draw) null else Mask(
                shape, d.maskX.value / 100, d.maskY.value / 100, d.maskWidth.value / 100, d.maskHeight.value / 100,
                d.maskFeather.value / 100, d.maskInvert.isChecked
            )
            show()
        }
        show()
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.mask_title)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                if (draw) startMaskSketch(id) else if (mask != before) vm.edit { it.setMask(id, mask) }
            }
            .setOnDismissListener { _binding?.stage?.draft = null }
            .show()
        keepPictureVisible(dialog)
    }

    private fun chooseCurve() {
        player?.pause()
        val id = vm.ui.value.selected ?: return
        val from = posedNow()?.stretchAt(vm.positionMs) ?: return
        val d = DialogCurveBinding.inflate(layoutInflater)
        d.curveView.curve = from.curve
        val names = Curve.PRESETS.map { it.first } + getString(R.string.editor_curve_custom)
        val current = Curve.PRESETS.indexOfFirst { it.second == from.curve }.let { if (it < 0) names.lastIndex else it }
        menu(d.curveDropdown, names, current) { i -> Curve.PRESETS.getOrNull(i)?.let { d.curveView.curve = it.second } }
        d.curveView.onEdited = { d.curveDropdown.setText(names.last(), false) }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.editor_curve)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ -> vm.edit { it.setCurve(id, from, d.curveView.curve, d.curveAll.isChecked) } }
            .show()
    }

    // ------------------------------------------------------------------ drawing

    private fun startSketch(layer: Layer?) {
        player?.pause()
        if (layer != null && !layer.isActiveAt(vm.positionMs)) onJump(layer.startMs + layer.durationMs / 2)
        if (!b.stage.startSketch(layer, null)) return message(getString(R.string.sketch_hidden))
        refreshSketchBar()
        sketchHint()
    }

    private fun startMaskSketch(id: Long) {
        if (!b.stage.startSketch(null, id)) return message(getString(R.string.sketch_hidden))
        refreshSketchBar()
        message(getString(R.string.mask_draw_hint))
    }

    private fun sketchHint() =
        message(getString(if (b.stage.tool == StageView.Tool.FREE) R.string.sketch_free_hint else R.string.sketch_points_hint))

    private fun refreshSketchBar() {
        val k = b.stage.sketch
        b.toolBar.isVisible = k == null
        b.drawBar.isVisible = k != null
        for (v in listOf(b.btnSketchDone, b.btnSketchTool, b.btnSketchWidth, b.btnSketchColor, b.btnSketchFill, b.btnSketchUndo)) {
            v.isVisible = k?.maskOf == null
        }
        b.btnSketchFill.setText(if (b.stage.penFilled) R.string.sketch_fill_on else R.string.sketch_fill)
    }

    private fun setupSketchBar() {
        b.btnSketchTool.setOnClickListener { anchor ->
            PopupMenu(requireContext(), anchor).apply {
                for (t in StageView.Tool.values()) menu.add(t.label).setOnMenuItemClickListener { b.stage.tool = t; sketchHint(); true }
            }.show()
        }
        b.btnSketchWidth.setOnClickListener { anchor ->
            PopupMenu(requireContext(), anchor).apply {
                for ((name, width) in listOf("Fino" to 6f, "Medio" to 14f, "Grueso" to 28f, "Muy grueso" to 56f)) {
                    menu.add(name).setOnMenuItemClickListener { b.stage.penWidth = width; true }
                }
            }.show()
        }
        b.btnSketchColor.setOnClickListener {
            val row = LinearLayout(requireContext())
            val pad = (24 * resources.displayMetrics.density).toInt()
            row.setPadding(pad, pad / 2, pad, 0)
            val dialog = MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.editor_color)
                .setView(HorizontalScrollView(requireContext()).apply { addView(row) })
                .setPositiveButton(R.string.close, null).create()
            swatches(row, COLORS, b.stage.penColor) { b.stage.penColor = it; dialog.dismiss() }
            dialog.show()
        }
        b.btnSketchFill.setOnClickListener { b.stage.penFilled = !b.stage.penFilled; refreshSketchBar() }
        b.btnSketchUndo.setOnClickListener { b.stage.undoSketch() }
        b.btnSketchCancel.setOnClickListener { b.stage.sketch = null; refreshSketchBar() }
        b.btnSketchDone.setOnClickListener { finishSketch() }
    }

    override fun onSketchDone() = finishSketch()

    private fun finishSketch() {
        val k = b.stage.sketch ?: return
        val strokes = k.strokes.toList()
        if (k.maskOf != null) {
            val mask = strokes.lastOrNull()?.let { Mask.drawn(it.points, k.box.left, k.box.top, k.box.width(), k.box.height()) }
            // Too small to be on purpose: leave the pen ready for another try.
            if (mask == null) return message(getString(R.string.mask_draw_small))
            vm.edit { it.setMask(k.maskOf, mask) }
        } else if (strokes.isNotEmpty() && k.layerId != null) {
            vm.edit { p -> p.updateLayer(k.layerId) { it.copy(strokes = strokes) } }
        } else if (strokes.isNotEmpty()) {
            // Turn and grow around the middle of the drawing, not of the video.
            val box = RectF().also { LayerRenderer().boundsOf(strokes, it) }
            val unit = min(b.stage.width, b.stage.height) / LayerRenderer.UNIT
            vm.addLayer(Layer(
                0, LayerKind.DRAW, 0, 3000, strokes = strokes.map { it.moved(-box.centerX(), -box.centerY()) },
                base = Pose(0.5f + box.centerX() * unit / b.stage.width, 0.5f + box.centerY() * unit / b.stage.height),
                enter = Motion.TYPE, motionMs = 1000
            ))
        }
        b.stage.sketch = null
        refreshSketchBar()
    }

    // ------------------------------------------------------------------ sound

    /** The selected item or, when there is only sound, what is under the playhead. */
    private fun speedTarget(): Long? {
        val ui = vm.ui.value
        val id = ui.selected ?: if (ui.project.hasVideo) null else ui.project.mainClipAt(vm.positionMs)?.id
        return id?.takeIf { ui.project.speedOf(it) != null }
    }

    private fun chooseSpeed() {
        player?.pause()
        val id = speedTarget() ?: return
        val p = vm.ui.value.project
        val (speed, pitch) = p.speedOf(id) ?: return
        val m = p.mediaOf(id) ?: return
        val c = p.clip(id) ?: p.layer(id)?.asClip() ?: return
        SpeedDialog.show(
            layoutInflater,
            SpeedDialog.Source(Uri.fromFile(java.io.File(m.path)), c.inMs, c.outMs, m.hasAudio, c.local(vm.positionMs.coerceIn(c.startMs, c.endMs - 1))),
            speed, pitch
        ) { s, t -> vm.edit { it.setSpeed(id, s, t) } }
    }

    private fun chooseVolume() {
        val id = vm.ui.value.selected ?: return
        val volume = vm.ui.value.project.volumeOf(id) ?: return
        val d = DialogVolumeBinding.inflate(layoutInflater)
        d.volumeSlider.value = (volume * 100).roundToInt().toFloat()
        d.volumeSlider.setLabelFormatter { "${it.roundToInt()} %" }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.editor_volume)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ -> vm.edit { it.setVolume(id, d.volumeSlider.value / 100f) } }
            .show()
    }

    private fun chooseSilences() {
        player?.pause()
        val clips = vm.silenceTargets()
        if (clips.isEmpty()) return message(getString(R.string.editor_silence_no_audio))
        if (!vm.peaksReady(clips)) return message(getString(R.string.editor_silence_wait))

        val d = DialogSilenceBinding.inflate(layoutInflater)
        var found: Map<Clip, List<LongRange>> = emptyMap()
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.editor_silence_title)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.editor_silence_apply) { _, _ -> vm.removeSilences(found) }
            .show()
        fun refresh() {
            found = vm.findSound(clips, d.levelSlider.value, (d.lengthSlider.value * 1000).toLong())
            val removed = found.entries.sumOf { (c, keep) -> playTime(c.fileMs - keep.sumOf { it.last - it.first }, c.speed) }
            d.silenceResult.text = if (found.isEmpty()) getString(R.string.editor_silence_none)
            else getString(R.string.editor_silence_found, String.format(Locale.US, "%.1f", removed / 1000f))
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).isEnabled = found.isNotEmpty()
        }
        d.silenceScope.setText(if (vm.ui.value.selected != null) R.string.editor_silence_one else R.string.editor_silence_all)
        d.levelSlider.setLabelFormatter { "${it.roundToInt()} dB" }
        d.lengthSlider.setLabelFormatter { String.format(Locale.US, "%.1f s", it) }
        d.levelSlider.addOnChangeListener { _, _, _ -> refresh() }
        d.lengthSlider.addOnChangeListener { _, _, _ -> refresh() }
        refresh()
    }

    // ------------------------------------------------------------------ export

    private fun chooseExport() {
        player?.pause()
        val p = vm.ui.value.project.pruned()
        val d = DialogExportBinding.inflate(layoutInflater)
        val formats = ExportFormat.values().filter { p.hasVideo || !it.isVideo }
        var format = formats.first()
        var side = 0
        var fps = p.fps
        fun refresh() {
            d.videoOptions.isVisible = format.isVideo
            if (!format.isVideo) return
            val (w, h) = EditorRenderer.outputSize(p, side)
            val (ow, oh) = EditorRenderer.outputSize(p, 0)
            d.exportHint.text = listOfNotNull(
                getString(R.string.editor_export_result, w, h, fps),
                if (min(w, h) > min(ow, oh)) getString(R.string.editor_export_upscaled) else null,
                if (min(w, h) > 1080 || fps > 30) getString(R.string.editor_export_slow) else null
            ).joinToString(" ")
        }
        menu(d.formatDropdown, formats.map { if (it.isVideo) "Video MP4" else getString(R.string.format_audio, it.name) }, 0) {
            format = formats[it]
            refresh()
        }
        if (p.hasVideo) {
            val sides = listOf(0, 2160, 1440, 1080, 720, 480, 360)
            val names = sides.map {
                when (it) {
                    0 -> EditorRenderer.outputSize(p, 0).let { (w, h) -> getString(R.string.editor_export_original, w, h) }
                    2160 -> "4K (2160p)"
                    1440 -> "2K (1440p)"
                    else -> "${it}p"
                }
            }
            menu(d.sizeDropdown, names, 0) { side = sides[it]; refresh() }
            val rates = EditorRenderer.FPS_OPTIONS
            menu(d.fpsDropdown, rates.map { "$it FPS" }, rates.indexOf(fps)) { fps = rates[it]; refresh() }
        }
        refresh()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.editor_export)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.editor_export) { _, _ ->
                // What is edited and what is exported always share the pictures per second.
                if (format.isVideo && fps != p.fps) changeFps(fps)
                if (ConvertRepository.isBusy) return@setPositiveButton message(getString(R.string.convert_busy))
                val base = vm.ui.value.name.replace(Regex("""[\\/:*?"<>|]"""), "_").take(80).ifBlank { "video" }
                ConvertService.startEdit(requireContext(), EditorExport(vm.ui.value.project.pruned(), format, side, "$base.${format.extension}", fps))
            }
            .show()
    }

    private fun renderJob(job: ConvertJob?) {
        refreshExportButton()
        b.jobCard.isVisible = job?.isEdit == true
        if (job?.isEdit != true) return
        val running = !job.status.isFinished
        b.jobStatus.text = when (job.status) {
            ConvertStatus.PREPARING -> getString(R.string.convert_preparing)
            ConvertStatus.RUNNING -> getString(R.string.editor_exporting, job.progress.roundToInt().coerceAtLeast(0))
            ConvertStatus.SAVING -> getString(R.string.convert_saving)
            ConvertStatus.DONE -> getString(R.string.editor_exported, job.outputName)
            ConvertStatus.FAILED -> job.message
            ConvertStatus.CANCELED -> getString(R.string.status_canceled)
        }
        b.jobProgress.isVisible = running
        b.jobProgress.setProgressCompat(job.progress.roundToInt().coerceAtLeast(0), true)
        b.btnJobCancel.isVisible = running
        b.btnJobClose.isVisible = !running
        b.btnJobOpen.isVisible = job.status == ConvertStatus.DONE
        b.btnJobShare.isVisible = job.status == ConvertStatus.DONE
    }

    private fun openResult(share: Boolean) {
        val job = ConvertRepository.job.value ?: return
        val uri = job.result ?: return
        if (share) ShareSheet.show(requireContext(), uri, job.resultMime)
        else startActivity(PlayerActivity.view(requireContext(), uri, job.outputName, job.resultMime))
    }

    private companion object {
        val COLORS = listOf(
            "#FFFFFF", "#000000", "#FFD60A", "#FF453A", "#FF9F0A", "#30D158", "#40C8E0", "#0A84FF",
            "#5E5CE6", "#BF5AF2", "#FF375F", "#AC8E68", "#8E8E93"
        ).map { Color.parseColor(it) }
    }
}
