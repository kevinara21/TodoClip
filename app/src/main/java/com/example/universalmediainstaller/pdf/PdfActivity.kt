package com.example.universalmediainstaller.pdf

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.PopupMenu
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.databinding.ActivityPdfBinding
import com.example.universalmediainstaller.databinding.DialogNameBinding
import com.example.universalmediainstaller.databinding.ItemPdfPageBinding
import com.example.universalmediainstaller.ui.ShareSheet
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The sheets of one or more PDFs and photos: put them in order, turn or remove them, and save them as a PDF or as photos. */
class PdfActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_URIS = "uris"
        /** Without [uris] it starts by asking for a file. */
        fun intent(c: Context, uris: List<Uri> = emptyList()): Intent =
            Intent(c, PdfActivity::class.java).putParcelableArrayListExtra(EXTRA_URIS, ArrayList(uris))
    }

    private val vm: PdfViewModel by viewModels()
    private lateinit var b: ActivityPdfBinding
    private val adapter = Adapter()
    private var asking: PdfSource? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.add(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        b = ActivityPdfBinding.inflate(layoutInflater)
        setContentView(b.root)
        ViewCompat.setOnApplyWindowInsetsListener(b.pdfRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        b.pageGrid.layoutManager = GridLayoutManager(this, (resources.configuration.screenWidthDp / 120).coerceAtLeast(2))
        b.pageGrid.adapter = adapter
        dragger.attachToRecyclerView(b.pageGrid)
        b.pageGrid.addOnItemTouchListener(pinch())

        b.btnClose.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        b.btnUndo.setOnClickListener { vm.undo() }
        b.btnAdd.setOnClickListener { pick() }
        b.btnPickFirst.setOnClickListener { pick() }
        b.btnRotate.setOnClickListener { vm.rotate() }
        b.btnDelete.setOnClickListener { vm.delete() }
        b.btnMore.setOnClickListener { showMore(it) }
        b.btnSave.setOnClickListener { showSave(it) }
        b.btnCancel.setOnClickListener { vm.cancel() }
        onBackPressedDispatcher.addCallback(this) { leave() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.state.collect { render(it) } }
                launch { vm.busy.collect { renderBusy(it) } }
                launch {
                    vm.message.collect {
                        if (it != null) { vm.message.value = null; Snackbar.make(b.root, it, Snackbar.LENGTH_LONG).setAnchorView(b.btnSave).show() }
                    }
                }
                launch { vm.saved.collect { if (it != null) { vm.saved.value = null; showSaved(it.files) } } }
                launch { vm.locked.collect { list -> list.firstOrNull()?.let(::askPassword) } }
            }
        }
        if (!vm.opened) {
            vm.opened = true
            val uris = incoming()
            if (uris.isNotEmpty()) vm.add(uris) else pick()
        }
    }

    /** From inside the app, or what another one shared. Only content links: never a path to a private file. */
    private fun incoming(): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> IntentCompat.getParcelableArrayListExtra(intent, EXTRA_URIS, Uri::class.java).orEmpty()
    }.filter { it.scheme == "content" }

    private fun pick() = picker.launch(arrayOf("application/pdf", "image/*"))

    private fun leave() {
        if (vm.busy.value != null) return vm.cancel()
        if (!vm.hasChanges || vm.state.value.pages.isEmpty()) return finish()
        MaterialAlertDialogBuilder(this).setTitle(R.string.pdf_leave_title).setMessage(R.string.pdf_leave_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.pdf_leave) { _, _ -> finish() }.show()
    }

    // ------------------------------------------------------------------ showing

    private fun render(s: PdfViewModel.State) {
        adapter.submit(s.pages, s.selected)
        val any = s.pages.isNotEmpty()
        val chosen = s.selected.isNotEmpty()
        b.pdfTitle.text = if (any) vm.suggestedName else getString(R.string.pdf_tools)
        b.pdfInfo.text = when {
            !any -> ""
            chosen -> resources.getQuantityString(R.plurals.pdf_info_selected, s.selected.size, s.selected.size, s.pages.size)
            else -> resources.getQuantityString(R.plurals.pdf_info, s.pages.size, s.pages.size)
        }
        b.pdfHint.isVisible = any
        b.pdfHint.setText(if (chosen) R.string.pdf_hint_selected else R.string.pdf_hint)
        b.btnUndo.isEnabled = s.canUndo
        b.btnRotate.isEnabled = chosen
        b.btnDelete.isEnabled = chosen
        b.btnMore.isEnabled = any
        b.btnSave.isEnabled = any
        b.emptyState.isVisible = !any && vm.busy.value == null
    }

    private fun renderBusy(busy: PdfViewModel.Busy?) {
        b.busyLayer.isVisible = busy != null
        b.emptyState.isVisible = busy == null && vm.state.value.pages.isEmpty()
        if (busy == null) return
        b.busyText.text = if (busy.total > 1) getString(R.string.pdf_progress, busy.text, busy.done + 1, busy.total) else busy.text
        b.busyBar.isVisible = busy.total > 1
        if (busy.total > 1) { b.busyBar.max = busy.total; b.busyBar.progress = busy.done }
    }

    // ------------------------------------------------------------------ menus

    private fun showMore(anchor: View) {
        val s = vm.state.value
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, R.string.pdf_select_all)
            menu.add(0, 2, 1, R.string.pdf_select_range)
            menu.add(0, 3, 2, R.string.pdf_select_none).isEnabled = s.selected.isNotEmpty()
            menu.add(0, 4, 3, R.string.pdf_view).isEnabled = s.selected.size == 1
            menu.add(0, 5, 4, R.string.pdf_move).isEnabled = s.selected.isNotEmpty() && s.selected.size < s.pages.size
            menu.add(0, 6, 5, R.string.pdf_reverse).isEnabled = s.pages.size > 1
            if (s.pages.any { it.source.isImage }) menu.add(0, 7, 6, R.string.pdf_a4).apply { isCheckable = true; isChecked = vm.photosOnA4 }
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> vm.select(s.pages.mapTo(HashSet()) { p -> p.id })
                    2 -> askText(R.string.pdf_select_range, R.string.pdf_range_hint, "") { text ->
                        val picked = PdfPages.parseRange(text, s.pages.size)
                        if (picked == null) vm.message.value = getString(R.string.pdf_range_bad)
                        else vm.select(picked.mapTo(HashSet()) { i -> s.pages[i].id })
                    }
                    3 -> vm.select(emptySet())
                    4 -> s.pages.firstOrNull { p -> p.id in s.selected }?.let(::showLarge)
                    5 -> askText(R.string.pdf_move, R.string.pdf_move_hint, "", number = true) { text -> text.toIntOrNull()?.let(vm::moveTo) }
                    6 -> vm.reverse()
                    7 -> vm.photosOnA4 = !vm.photosOnA4
                }
                true
            }
        }.show()
    }

    private fun showSave(anchor: View) {
        val s = vm.state.value
        val n = s.selected.size
        val some = n > 0 && n < s.pages.size
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, getString(R.string.pdf_save_all, s.pages.size))
            if (some) menu.add(0, 2, 1, getString(R.string.pdf_save_selected, n))
            val photos = if (some) n else s.pages.size
            menu.add(0, 3, 2, getString(R.string.pdf_save_photos, photos, "JPG"))
            menu.add(0, 4, 3, getString(R.string.pdf_save_photos, photos, "PNG"))
            setOnMenuItemClickListener {
                val output = when (it.itemId) { 3 -> PdfViewModel.Output.JPG; 4 -> PdfViewModel.Output.PNG; else -> PdfViewModel.Output.PDF }
                val only = it.itemId != 1 && some
                askText(R.string.pdf_name_title, R.string.pdf_name, vm.suggestedName) { name -> vm.save(output, only, name) }
                true
            }
        }.show()
    }

    private fun askText(title: Int, hint: Int, value: String, number: Boolean = false, onText: (String) -> Unit) {
        val d = DialogNameBinding.inflate(layoutInflater)
        d.nameLayout.hint = getString(hint)
        if (number) d.nameInput.inputType = InputType.TYPE_CLASS_NUMBER
        d.nameInput.setText(value)
        MaterialAlertDialogBuilder(this).setTitle(title).setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> onText(d.nameInput.text.toString().trim()) }.show()
    }

    private fun askPassword(source: PdfSource) {
        if (asking === source) return
        asking = source
        val d = DialogNameBinding.inflate(layoutInflater)
        d.nameLayout.hint = getString(R.string.pdf_password)
        d.nameInput.filters = emptyArray() // no length limit
        d.nameInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        MaterialAlertDialogBuilder(this).setTitle(R.string.pdf_password_title).setMessage(source.name).setView(d.root).setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> asking = null; vm.skip(source) }
            .setPositiveButton(android.R.string.ok) { _, _ -> asking = null; vm.unlock(source, d.nameInput.text.toString()) }.show()
    }

    private fun showLarge(page: PdfPage) {
        lifecycleScope.launch {
            val picture = vm.large(page) ?: return@launch
            val view = ImageView(this@PdfActivity).apply { setImageBitmap(picture); adjustViewBounds = true; contentDescription = getString(R.string.pdf_view) }
            MaterialAlertDialogBuilder(this@PdfActivity).setView(view).setPositiveButton(R.string.close, null).show()
        }
    }

    private fun showSaved(files: List<com.example.universalmediainstaller.download.MediaStorage.SavedFile>) {
        val one = files.singleOrNull()
        MaterialAlertDialogBuilder(this).setTitle(R.string.pdf_saved)
            .setMessage(one?.name ?: getString(R.string.pdf_saved_photos, files.size))
            .setPositiveButton(R.string.close, null)
            .apply { if (one != null) setNeutralButton(R.string.share) { _, _ -> ShareSheet.show(this@PdfActivity, one.uri, one.mime) } }
            .show()
    }

    // ------------------------------------------------------------------ grid

    private var dragged: Long? = null

    /** Two fingers make the sheets bigger or smaller. */
    private fun pinch(): RecyclerView.OnItemTouchListener {
        val grid = b.pageGrid.layoutManager as GridLayoutManager
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val span = when {
                    d.scaleFactor > 1.25f -> grid.spanCount - 1
                    d.scaleFactor < 0.8f -> grid.spanCount + 1
                    else -> return false // keeps adding up
                }.coerceIn(1, 6)
                if (span != grid.spanCount) {
                    grid.spanCount = span
                    adapter.notifyItemRangeChanged(0, adapter.itemCount, Unit)
                }
                return true
            }
        })
        return object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (dragged != null) return false
                detector.onTouchEvent(e)
                return e.pointerCount > 1
            }
            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) { detector.onTouchEvent(e) }
        }
    }

    /** Long press and drag. The order is kept when the finger lifts. */
    private val dragger = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.START or ItemTouchHelper.END, 0
    ) {
        override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
            adapter.drag(from.bindingAdapterPosition, to.bindingAdapterPosition)
            return true
        }
        /** The place under the middle of the sheet being held; the usual rule asks to go past it. */
        override fun getMoveThreshold(h: RecyclerView.ViewHolder) = 0.2f
        override fun chooseDropTarget(h: RecyclerView.ViewHolder, targets: MutableList<RecyclerView.ViewHolder>, x: Int, y: Int): RecyclerView.ViewHolder? {
            val cx = x + h.itemView.width / 2
            val cy = y + h.itemView.height / 2
            return targets.firstOrNull { cx in it.itemView.left..it.itemView.right && cy in it.itemView.top..it.itemView.bottom }
        }
        override fun onSwiped(h: RecyclerView.ViewHolder, direction: Int) = Unit
        override fun onSelectedChanged(h: RecyclerView.ViewHolder?, action: Int) {
            super.onSelectedChanged(h, action)
            if (action != ItemTouchHelper.ACTION_STATE_DRAG || h == null) return
            dragged = adapter.pages.getOrNull(h.bindingAdapterPosition)?.id
            h.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            h.itemView.animate().scaleX(1.08f).scaleY(1.08f).alpha(0.85f).setDuration(120).start()
        }
        override fun clearView(rv: RecyclerView, h: RecyclerView.ViewHolder) {
            super.clearView(rv, h)
            // At once: the grid stops any animation when it draws the sheets again.
            h.itemView.animate().cancel()
            h.itemView.scaleX = 1f
            h.itemView.scaleY = 1f
            h.itemView.alpha = 1f
            val id = dragged
            dragged = null
            // Once the grid has settled, as it cannot change while it is being laid out.
            rv.post {
                val s = vm.state.value
                val order = adapter.pages.toList()
                // Only if nothing else changed the sheets meanwhile, and it was really moved.
                if (order != s.pages && order.size == s.pages.size) {
                    vm.setPages(if (id != null && id in s.selected) PdfPages.gather(s.pages, order, s.selected, id) else order)
                }
                adapter.refreshNumbers()
            }
        }
    })

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        inner class Holder(val v: ItemPdfPageBinding) : RecyclerView.ViewHolder(v.root) { var job: Job? = null }

        val pages = mutableListOf<PdfPage>()
        private var selected: Set<Long> = emptySet()

        fun submit(fresh: List<PdfPage>, chosen: Set<Long>) {
            val before = pages.toList()
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = before.size
                override fun getNewListSize() = fresh.size
                override fun areItemsTheSame(o: Int, n: Int) = before[o].id == fresh[n].id
                override fun areContentsTheSame(o: Int, n: Int) =
                    o == n && before[o] == fresh[n] && (before[o].id in selected) == (fresh[n].id in chosen)
                override fun getChangePayload(o: Int, n: Int) = Unit // no blink
            })
            pages.clear()
            pages += fresh
            selected = chosen
            diff.dispatchUpdatesTo(this)
        }

        fun drag(from: Int, to: Int) {
            if (from < 0 || to < 0) return
            pages.add(to, pages.removeAt(from))
            notifyItemMoved(from, to)
        }

        fun refreshNumbers() = notifyItemRangeChanged(0, pages.size, Unit)

        override fun getItemCount() = pages.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemPdfPageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            val page = pages[position]
            val on = page.id in selected
            val span = (b.pageGrid.layoutManager as GridLayoutManager).spanCount
            h.v.pageImage.updateLayoutParams { height = (b.pageGrid.width.coerceAtLeast(600) / span * 1.3f).toInt() }
            h.v.pageNumber.text = (position + 1).toString()
            h.v.pageCard.isChecked = on
            h.v.pageCard.strokeWidth = if (on) (3 * resources.displayMetrics.density).toInt() else 0
            h.v.root.contentDescription = getString(R.string.pdf_page, position + 1)
            h.v.root.setOnClickListener { vm.toggle(page.id) }
            h.job?.cancel()
            fun show(picture: android.graphics.Bitmap?) = h.v.pageImage.setImageBitmap(picture?.let { PdfImages.turned(it, page.rotation) })
            val ready = vm.cachedThumb(page)
            show(ready)
            if (ready == null) h.job = lifecycleScope.launch { show(vm.thumb(page)) }
        }

        override fun onViewRecycled(h: Holder) { h.job?.cancel() }
    }
}
