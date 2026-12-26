package com.example.universalmediainstaller.editor

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.convert.ConvertRepository
import com.example.universalmediainstaller.core.AppLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class EditorViewModel(app: Application) : AndroidViewModel(app) {

    data class Ui(
        val project: EditorProject = EditorProject(),
        val projectId: String = "",
        val name: String = "",
        val selected: Long? = null,
        /** Shown while files are being copied. */
        val busy: String? = null,
        val canUndo: Boolean = false,
        val canRedo: Boolean = false
    )

    private val store = EditorStore(app)
    private val disk = Dispatchers.IO.limitedParallelism(1)
    private val visualsWork = Dispatchers.IO.limitedParallelism(2)

    val ui = MutableStateFlow(Ui())
    /** Grows whenever thumbnails or waveforms change. */
    val visualsVersion = MutableStateFlow(0)
    val visuals = java.util.concurrent.ConcurrentHashMap<String, MediaVisuals>()
    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()
    /** Completes once the saved project has been read. */
    val loaded = CompletableDeferred<Unit>()

    /** Playhead; survives the player being released in the background. */
    var positionMs = 0L

    private val undo = ArrayDeque<EditorProject>()
    private val redo = ArrayDeque<EditorProject>()

    init {
        viewModelScope.launch {
            val (info, p) = withContext(disk) {
                if (!ConvertRepository.isBusy) store.deleteUnused()
                val open = store.current()
                val read = open?.let { store.load(it.id) }
                // One that cannot be read stays as it is; start another.
                if (open != null && read != null) open to read
                else EditorStore.Info(store.newId(), EditorStore.DEFAULT_NAME, 0) to EditorProject()
            }
            open(info.id, info.name, p)
            loaded.complete(Unit)
        }
    }

    // ------------------------------------------------------------------ projects

    private fun open(id: String, name: String, p: EditorProject) {
        undo.clear()
        redo.clear()
        positionMs = 0
        ui.value = Ui(p, id, name, busy = ui.value.busy)
        viewModelScope.launch(disk) { runCatching { store.setCurrent(id) } }
        loadVisuals(p)
    }

    suspend fun projects(): List<EditorStore.Info> = withContext(disk) { store.list() }

    /** The projects are saved after every change, so there is nothing to save before leaving one. */
    fun openProject(info: EditorStore.Info) {
        if (info.id == ui.value.projectId || ui.value.busy != null) return
        viewModelScope.launch {
            val p = withContext(disk) { store.load(info.id) }
            if (p == null) _messages.trySend(getApplication<Application>().getString(R.string.project_unreadable, info.name))
            else open(info.id, info.name, p)
        }
    }

    fun newProject(name: String, content: EditorProject = EditorProject()) {
        if (ui.value.busy != null) return
        open(store.newId(), name, content)
        save()
    }

    fun rename(name: String) {
        ui.update { it.copy(name = name) }
        save()
    }

    /** Deletes the open project and opens another. Its files go the next time the editor starts. */
    fun deleteProject() {
        if (ui.value.busy != null) return
        val id = ui.value.projectId
        viewModelScope.launch {
            val next = withContext(disk) {
                store.deleteProject(id)
                store.list().firstNotNullOfOrNull { i -> store.load(i.id)?.let { i to it } }
            }
            if (next != null) open(next.first.id, next.first.name, next.second)
            else open(store.newId(), EditorStore.DEFAULT_NAME, EditorProject())
        }
    }

    private fun save() {
        val u = ui.value
        viewModelScope.launch(disk) {
            runCatching { store.save(u.projectId, u.name, u.project) }
                .onFailure { AppLog.log(AppLog.Level.ERROR, "No se pudo guardar el proyecto: ${it.message}") }
        }
    }

    // ------------------------------------------------------------------ edits

    fun select(id: Long?) = ui.update { it.copy(selected = id) }

    /** Applies an edit that can be undone. */
    fun edit(select: Long? = ui.value.selected, change: (EditorProject) -> EditorProject) {
        val before = ui.value.project
        val after = change(before)
        if (after == before) return
        undo.addLast(before)
        if (undo.size > 60) undo.removeFirst()
        redo.clear()
        show(after, select)
    }

    fun undo() { undo.removeLastOrNull()?.let { redo.addLast(ui.value.project); show(it, ui.value.selected) } }
    fun redo() { redo.removeLastOrNull()?.let { undo.addLast(ui.value.project); show(it, ui.value.selected) } }

    private fun show(p: EditorProject, selected: Long?) {
        positionMs = positionMs.coerceIn(0L, p.durationMs)
        ui.update {
            it.copy(project = p, selected = selected.takeIf { id -> p.has(id) }, canUndo = undo.isNotEmpty(), canRedo = redo.isNotEmpty())
        }
        save()
    }

    // ------------------------------------------------------------------ files

    /** Where an imported file goes: after the videos, over them, or only its sound (music, voice, even a video's). */
    enum class Place { NEXT, OVER, AUDIO }

    fun import(uris: List<Uri>, place: Place) {
        if (uris.isEmpty() || ui.value.busy != null) return
        viewModelScope.launch {
            val app = getApplication<Application>()
            uris.forEachIndexed { i, uri ->
                ui.update { it.copy(busy = app.getString(R.string.editor_importing, i + 1, uris.size)) }
                try {
                    val m = withContext(Dispatchers.IO) { store.import(uri) }
                    if (place == Place.AUDIO && !m.hasAudio) throw IllegalStateException(app.getString(R.string.editor_no_audio, m.name))
                    addMedia(m, if (m.isVideo) place else Place.AUDIO)
                } catch (e: IllegalStateException) {
                    AppLog.log(AppLog.Level.ERROR, "Editor: ${e.message}")
                    _messages.trySend(e.message.orEmpty())
                }
            }
            ui.update { it.copy(busy = null) }
        }
    }

    fun addLayer(layer: Layer, atMs: Long = positionMs) {
        val p = ui.value.project.addLayer(layer, atMs)
        // Show it whole, not at the start of its animation.
        p.layers.last().let { l -> positionMs = p.snap(l.startMs + minOf(l.motionMs, l.durationMs / 2)) }
        edit(p.layers.last().id) { p }
    }

    /** Each picture is a layer of its own, all at the playhead. */
    fun addImages(uris: List<Uri>) {
        val at = positionMs
        viewModelScope.launch {
            for (uri in uris) try {
                val path = withContext(Dispatchers.IO) { store.importImage(uri) }
                addLayer(Layer(0, LayerKind.IMAGE, 0, 3000, imagePath = path), at)
            } catch (e: IllegalStateException) {
                _messages.trySend(e.message.orEmpty())
            }
        }
    }

    private fun addMedia(m: EditorMedia, place: Place) {
        val now = ui.value.project
        // At the playhead, unless it is at the end, where it would not be noticed.
        val inside = positionMs < now.durationMs - 100
        when (place) {
            Place.NEXT -> edit { it.addVideo(m) }
            Place.OVER -> now.addMediaLayer(m, LayerKind.VIDEO, if (inside) positionMs else 0L).let { p -> edit(p.layers.last().id) { p } }
            Place.AUDIO -> edit { it.addAudioOver(m, if (inside) positionMs else it.overlay.lastOrNull()?.endMs ?: 0L) }
        }
        loadVisuals(ui.value.project)
    }

    private fun loadVisuals(p: EditorProject) {
        val height = (48 * getApplication<Application>().resources.displayMetrics.density).toInt()
        for (m in p.media.values) {
            if (visuals.containsKey(m.id)) continue
            val v = store.newVisuals(m)
            visuals[m.id] = v
            viewModelScope.launch(visualsWork) {
                runInterruptible { store.loadThumbs(m, v, height) { visualsVersion.update { it + 1 } } }
            }
            viewModelScope.launch(visualsWork) {
                runCatching { store.loadPeaks(m, v) }
                    .onFailure { AppLog.log(AppLog.Level.WARN, "No se pudo leer el audio de ${m.name}: ${it.message}") }
                visualsVersion.update { it + 1 }
            }
        }
    }

    /** The sound of a video on its own, selected. */
    fun extractAudio(id: Long) {
        val p = ui.value.project.extractAudio(id)
        edit(maxOf((p.video + p.audio).maxOf { it.id }, p.layers.maxOfOrNull { it.id } ?: 0L)) { p }
    }

    // ------------------------------------------------------------------ silences

    /** The selected clip, or the whole main track when nothing is selected. */
    fun silenceTargets(): List<Clip> {
        val u = ui.value
        val clips = u.project.clip(u.selected)?.let { listOf(it) } ?: u.project.main
        return clips.filter { u.project.mediaOf(it).hasAudio }
    }

    fun peaksReady(clips: List<Clip>) = clips.all { visuals[it.mediaId]?.peaks != null }

    /** Parts to keep for each clip that has something to remove. Entirely silent clips are left alone. */
    fun findSound(clips: List<Clip>, thresholdDb: Float, minSilenceMs: Long): Map<Clip, List<LongRange>> =
        clips.mapNotNull { c ->
            val peaks = visuals[c.mediaId]?.peaks ?: return@mapNotNull null
            val keep = SilenceDetector.soundRanges(peaks, c.inMs, c.outMs, thresholdDb, minSilenceMs)
            if (keep.isEmpty() || keep == listOf(c.inMs..c.outMs)) null else c to keep
        }.toMap()

    fun removeSilences(found: Map<Clip, List<LongRange>>) =
        edit { p -> found.entries.fold(p) { acc, (c, keep) -> acc.keepRanges(c.id, keep) } }
}
