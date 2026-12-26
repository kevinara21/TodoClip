package com.example.universalmediainstaller.pdf

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.core.AppLog
import com.example.universalmediainstaller.core.DownloadRepository
import com.example.universalmediainstaller.download.MediaStorage
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class PdfViewModel(app: Application) : AndroidViewModel(app) {

    data class State(val pages: List<PdfPage> = emptyList(), val selected: Set<Long> = emptySet(), val canUndo: Boolean = false)
    data class Busy(val text: String, val done: Int = 0, val total: Int = 0)
    data class Saved(val files: List<MediaStorage.SavedFile>)
    enum class Output { PDF, JPG, PNG }

    val state = MutableStateFlow(State())
    val busy = MutableStateFlow<Busy?>(null)
    /** Shown once; the screen clears them. */
    val message = MutableStateFlow<String?>(null)
    val saved = MutableStateFlow<Saved?>(null)
    /** Files waiting for their password. */
    val locked = MutableStateFlow<List<PdfSource>>(emptyList())

    var photosOnA4 = false
    /** Nothing to lose when it is false. */
    var hasChanges = false
        private set
    var opened = false

    private val images = PdfImages()
    private val root = File(app.cacheDir, "pdf")
    private val dir = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
    private val undo = ArrayDeque<List<PdfPage>>()
    private var nextId = 1L
    private var job: Job? = null
    private val thumbs = object : LruCache<Pair<PdfSource, Int>, Bitmap>(24 * 1024) {
        override fun sizeOf(key: Pair<PdfSource, Int>, value: Bitmap) = value.byteCount / 1024
    }

    init {
        PDFBoxResourceLoader.init(app)
        // Left by a screen the system closed.
        val old = System.currentTimeMillis() - 24 * 3600_000L
        root.listFiles()?.filter { it != dir && it.lastModified() < old }?.forEach { it.deleteRecursively() }
    }

    val suggestedName get() = PdfPages.cleanName(state.value.pages.firstOrNull()?.source?.let { if (it.isImage) "Fotos" else it.name } ?: "")

    private fun text(id: Int, vararg args: Any) = getApplication<Application>().getString(id, *args)

    private fun work(what: Busy, block: suspend CoroutineScope.() -> Unit) {
        if (busy.value != null) return
        busy.value = what
        job = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO, block)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // a huge page can also run out of memory
                AppLog.log(AppLog.Level.ERROR, "PDF: ${e.message ?: e.javaClass.simpleName}")
                message.value = text(R.string.pdf_failed)
            } finally {
                busy.value = null
            }
        }
    }

    fun cancel() { job?.cancel() }

    // ------------------------------------------------------------------ adding

    fun add(uris: List<Uri>) = work(Busy(text(R.string.pdf_opening))) {
        val fresh = mutableListOf<PdfPage>()
        val asking = mutableListOf<PdfSource>()
        val failed = mutableListOf<String>()
        for (uri in uris) {
            ensureActive()
            val name = nameOf(uri)
            try {
                val file = File(dir, UUID.randomUUID().toString())
                getApplication<Application>().contentResolver.openInputStream(uri)!!.use { i -> file.outputStream().use { i.copyTo(it) } }
                val source = PdfSource(file, name, isImage = PdfImages.isPhoto(file))
                try {
                    fresh += pagesOf(source)
                } catch (e: SecurityException) {
                    asking += source
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += name
            }
        }
        append(fresh)
        locked.update { it + asking }
        if (failed.isNotEmpty()) message.value = text(R.string.pdf_not_opened, failed.joinToString(", "))
    }

    fun unlock(source: PdfSource, password: String) {
        locked.update { it - source }
        work(Busy(text(R.string.pdf_opening))) {
            val file = File(dir, UUID.randomUUID().toString())
            try {
                PdfWriter.unlock(source.file, password, file)
                append(pagesOf(PdfSource(file, source.name, false)))
            } catch (e: InvalidPasswordException) {
                message.value = text(R.string.pdf_wrong_password)
                locked.update { it + source }
            }
        }
    }

    fun skip(source: PdfSource) = locked.update { it - source }

    private fun pagesOf(source: PdfSource) = List(images.pageCount(source)) { PdfPage(0, source, it) }

    private suspend fun append(fresh: List<PdfPage>) = withContext(Dispatchers.Main) {
        if (fresh.isEmpty()) return@withContext
        val first = state.value.pages.isEmpty()
        setPages(state.value.pages + fresh.map { it.copy(id = nextId++) })
        // Opening a document is not a change yet; putting photos or several together is.
        if (first) {
            undo.clear()
            state.update { it.copy(canUndo = false) }
            hasChanges = fresh.first().source.isImage || fresh.distinctBy { it.source }.size > 1
        }
    }

    private fun nameOf(uri: Uri): String = runCatching {
        getApplication<Application>().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: "Documento"

    // ------------------------------------------------------------------ arranging

    fun setPages(pages: List<PdfPage>) {
        val now = state.value.pages
        if (pages == now) return
        undo.addLast(now)
        if (undo.size > 50) undo.removeFirst()
        show(pages)
    }

    private fun show(pages: List<PdfPage>) {
        hasChanges = true
        val ids = pages.mapTo(HashSet()) { it.id }
        state.update { State(pages, it.selected.filterTo(HashSet()) { id -> id in ids }, undo.isNotEmpty()) }
    }

    fun undo() { undo.removeLastOrNull()?.let(::show) }

    fun select(ids: Set<Long>) = state.update { it.copy(selected = ids) }
    fun toggle(id: Long) = state.update { it.copy(selected = if (id in it.selected) it.selected - id else it.selected + id) }

    fun rotate() = state.value.let { setPages(PdfPages.rotate(it.pages, it.selected)) }
    fun delete() = state.value.let { s -> setPages(s.pages.filter { it.id !in s.selected }) }
    fun moveTo(position: Int) = state.value.let { setPages(PdfPages.moveTo(it.pages, it.selected, position)) }
    fun reverse() = setPages(state.value.pages.reversed())

    // ------------------------------------------------------------------ pictures of the sheets

    fun cachedThumb(page: PdfPage): Bitmap? = thumbs.get(page.source to page.index)

    suspend fun thumb(page: PdfPage): Bitmap? = cachedThumb(page) ?: withContext(Dispatchers.IO) {
        runCatching { images.small(page, 420) }.getOrNull()?.also { thumbs.put(page.source to page.index, it) }
    }

    suspend fun large(page: PdfPage): Bitmap? = withContext(Dispatchers.IO) {
        try { PdfImages.turned(images.small(page, 2000), page.rotation) } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
    }

    // ------------------------------------------------------------------ saving

    /** Always new files; the ones the user opened are not touched. */
    fun save(output: Output, onlySelected: Boolean, name: String) {
        val s = state.value
        val pages = if (onlySelected) s.pages.filter { it.id in s.selected } else s.pages
        if (pages.isEmpty()) return
        val clean = PdfPages.cleanName(name)
        val a4 = photosOnA4
        val label = text(R.string.pdf_saving)
        work(Busy(label, 0, pages.size)) {
            val ctx = getApplication<Application>()
            val files = mutableListOf<MediaStorage.SavedFile>()
            val out = File(dir, "out").apply { mkdirs() }
            try {
                if (output == Output.PDF) {
                    val file = File(out, "$clean.pdf")
                    PdfWriter.write(pages, file, { doc, p -> PdfImages.addTo(doc, p, a4) }) {
                        ensureActive()
                        busy.value = Busy(label, it, pages.size)
                    }
                    ensureActive()
                    files += MediaStorage.saveToDownloads(ctx, file)
                } else {
                    val digits = pages.size.toString().length.coerceAtLeast(2)
                    pages.forEachIndexed { i, page ->
                        ensureActive()
                        busy.value = Busy(label, i, pages.size)
                        val number = if (pages.size == 1) "" else " - " + (i + 1).toString().padStart(digits, '0')
                        val file = File(out, clean + number + if (output == Output.PNG) ".png" else ".jpg")
                        val b = images.full(page)
                        file.outputStream().use {
                            check(b.compress(if (output == Output.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 92, it))
                        }
                        b.recycle()
                        files += MediaStorage.saveToDownloads(ctx, file)
                    }
                }
                if (output == Output.PDF && !onlySelected) hasChanges = false
                AppLog.log(AppLog.Level.OK, "PDF: ${files.size} archivo(s) guardado(s)")
                saved.value = Saved(files)
            } finally {
                out.deleteRecursively()
                if (files.isNotEmpty()) DownloadRepository.notifyLibraryChanged()
            }
        }
    }

    override fun onCleared() {
        // Off the main thread: a sheet may still be drawing.
        Thread { images.close(); dir.deleteRecursively() }.start()
    }
}
