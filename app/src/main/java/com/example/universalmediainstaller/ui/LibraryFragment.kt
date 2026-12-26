package com.example.universalmediainstaller.ui

import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.universalmediainstaller.MainActivity
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.convert.ConvertInputBus
import com.example.universalmediainstaller.core.DownloadRepository
import com.example.universalmediainstaller.databinding.DialogTagsBinding
import com.example.universalmediainstaller.databinding.FragmentLibraryBinding
import com.example.universalmediainstaller.editor.EditorInputBus
import com.example.universalmediainstaller.pdf.PdfActivity
import com.example.universalmediainstaller.player.PlayerActivity
import com.example.universalmediainstaller.databinding.ItemLibraryBinding
import com.example.universalmediainstaller.download.MediaStorage
import com.example.universalmediainstaller.download.MediaStorage.LibraryEntry
import com.example.universalmediainstaller.util.FormatHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Lists the files saved in Downloads/TodoClip. */
class LibraryFragment : Fragment() {

    private companion object {
        const val KEY_FILTER = "filter"
        const val PDF_MIME = "application/pdf"
    }

    private enum class Filter(val label: Int) {
        ALL(R.string.filter_all), VIDEO(R.string.filter_video), AUDIO(R.string.filter_audio),
        GIF(R.string.filter_gif), IMAGE(R.string.filter_images), PDF(R.string.filter_pdf)
    }

    private var filter = Filter.ALL

    private var _binding: FragmentLibraryBinding? = null
    private val b get() = _binding!!

    private val adapter = LibraryAdapter(onOpen = ::play, onMore = ::showMenu)
    private var allEntries: List<LibraryEntry> = emptyList()
    private var shownEntries: List<LibraryEntry> = emptyList()

    /** The tag dialog waiting for a cover image from the picker. */
    private var onCoverPicked: ((Uri) -> Unit)? = null
    private val coverPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) onCoverPicked?.invoke(uri)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentLibraryBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.libraryList.layoutManager = LinearLayoutManager(requireContext())
        b.libraryList.adapter = adapter
        b.swipeRefresh.setOnRefreshListener { reload() }
        b.searchInput.doAfterTextChanged { applyFilter() }
        savedInstanceState?.getInt(KEY_FILTER)?.let { filter = Filter.values()[it] }
        b.filterDropdown.setOptions(Filter.values().map { getString(it.label) })
        b.filterDropdown.setText(getString(filter.label), false)
        b.filterDropdown.setOnItemClickListener { _, _, position, _ ->
            filter = Filter.values()[position]
            applyFilter()
        }
        b.btnGoDownload.setOnClickListener { (activity as? MainActivity)?.selectTab(R.id.nav_download) }

        // Reload whenever a download finishes.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadRepository.completedCount.collect { reload() }
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_FILTER, filter.ordinal)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun reload() {
        viewLifecycleOwner.lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                runCatching { MediaStorage.listLibrary(requireContext().applicationContext) }.getOrDefault(emptyList())
            }
            val binding = _binding ?: return@launch
            allEntries = entries
            binding.swipeRefresh.isRefreshing = false
            val total = entries.sumOf { it.size }
            binding.libraryInfo.text = getString(
                R.string.library_info, entries.size, FormatHelper.bytesToHuman(total), MediaStorage.FOLDER
            )
            applyFilter()
        }
    }

    private fun applyFilter() {
        val binding = _binding ?: return
        val query = binding.searchInput.text?.toString()?.trim().orEmpty()
        val filtered = allEntries.filter { e ->
            val typeOk = when (filter) {
                Filter.VIDEO -> e.isVideo
                Filter.AUDIO -> e.isAudio
                Filter.GIF -> e.mime == "image/gif"
                Filter.IMAGE -> e.mime.startsWith("image/") && e.mime != "image/gif"
                Filter.PDF -> e.mime == PDF_MIME
                Filter.ALL -> true
            }
            typeOk && (query.isEmpty() || e.name.contains(query, ignoreCase = true))
        }
        shownEntries = filtered
        adapter.submitList(filtered)
        binding.emptyState.isVisible = filtered.isEmpty()
        val noFilesAtAll = allEntries.isEmpty()
        binding.emptyTitle.setText(if (noFilesAtAll) R.string.library_empty_title else R.string.library_no_match)
        binding.emptyBody.isVisible = noFilesAtAll
        binding.btnGoDownload.isVisible = noFilesAtAll
    }

    /** Everything opens in the app; videos and music with the rest of the same kind queued after. */
    private fun play(entry: LibraryEntry) {
        if (entry.mime == PDF_MIME) return startActivity(PdfActivity.intent(requireContext(), listOf(entry.uri)))
        if (!entry.isAudio && !entry.isVideo) {
            startActivity(PlayerActivity.view(requireContext(), entry.uri, entry.name, entry.mime))
            return
        }
        val queue = shownEntries.filter { if (entry.isAudio) it.isAudio else it.isVideo }
        startActivity(
            PlayerActivity.intent(requireContext(), queue.map { it.uri }, queue.map { it.name }, queue.indexOf(entry).coerceAtLeast(0))
        )
    }

    private fun editTags(entry: LibraryEntry) {
        val ctx = requireContext()
        val d = DialogTagsBinding.inflate(layoutInflater)
        var cover: Uri? = null
        d.btnCover.isVisible = TagEditor.canSetCover(entry)
        d.btnCover.setOnClickListener {
            onCoverPicked = { uri ->
                cover = uri
                d.coverName.text = getString(R.string.tag_cover_chosen)
            }
            coverPicker.launch("image/*")
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val tags = withContext(Dispatchers.IO) { TagEditor.read(ctx.applicationContext, entry.uri) }
            d.tagTitle.setText(tags.title.ifBlank { entry.name.substringBeforeLast('.') })
            d.tagArtist.setText(tags.artist)
            d.tagAlbum.setText(tags.album)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.tag_edit)
            .setView(d.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val tags = TagEditor.Tags(
                    d.tagTitle.text?.toString()?.trim().orEmpty(),
                    d.tagArtist.text?.toString()?.trim().orEmpty(),
                    d.tagAlbum.text?.toString()?.trim().orEmpty()
                )
                val pickedCover = cover
                _binding?.let { Snackbar.make(it.root, R.string.tag_saving, Snackbar.LENGTH_SHORT).show() }
                viewLifecycleOwner.lifecycleScope.launch {
                    val error = withContext(Dispatchers.IO) { TagEditor.write(ctx.applicationContext, entry, tags, pickedCover) }
                    _binding?.let { Snackbar.make(it.root, error ?: getString(R.string.tag_saved), Snackbar.LENGTH_LONG).show() }
                    reload()
                }
            }
            .setOnDismissListener { onCoverPicked = null }
            .show()
    }

    private fun confirmDelete(entry: LibraryEntry) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.delete_title)
            .setMessage(getString(R.string.delete_message, entry.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching { MediaStorage.delete(requireContext().applicationContext, entry) }.getOrDefault(false)
                    }
                    _binding?.let {
                        Snackbar.make(it.root, if (ok) R.string.deleted else R.string.delete_failed, Snackbar.LENGTH_SHORT).show()
                    }
                    reload()
                }
            }
            .show()
    }

    private fun showMenu(anchor: View, entry: LibraryEntry) {
        PopupMenu(requireContext(), anchor).apply {
            menu.add(0, 5, 0, if (entry.isAudio || entry.isVideo) R.string.action_play else R.string.action_open)
            if (entry.isAudio || entry.isVideo) menu.add(0, 7, 1, R.string.action_edit)
            menu.add(0, 2, 2, R.string.share)
            if (entry.mime != PDF_MIME) menu.add(0, 4, 3, R.string.action_convert)
            if (entry.mime.startsWith("image/") && entry.mime != "image/gif") menu.add(0, 8, 3, R.string.to_pdf)
            if (TagEditor.canEdit(entry)) menu.add(0, 6, 4, R.string.tag_edit)
            menu.add(0, 3, 5, R.string.delete)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    5 -> play(entry)
                    6 -> editTags(entry)
                    7 -> {
                        EditorInputBus.pending.value = entry.uri
                        (activity as? MainActivity)?.selectTab(R.id.nav_editor)
                    }
                    2 -> ShareSheet.show(requireContext(), entry.uri, entry.mime)
                    3 -> confirmDelete(entry)
                    8 -> startActivity(PdfActivity.intent(requireContext(), listOf(entry.uri)))
                    4 -> {
                        ConvertInputBus.pending.value = entry.uri
                        (activity as? MainActivity)?.selectTab(R.id.nav_convert)
                    }
                }
                true
            }
        }.show()
    }
}

private class LibraryAdapter(
    private val onOpen: (LibraryEntry) -> Unit,
    private val onMore: (View, LibraryEntry) -> Unit
) : ListAdapter<LibraryEntry, LibraryAdapter.Holder>(object : DiffUtil.ItemCallback<LibraryEntry>() {
    override fun areItemsTheSame(a: LibraryEntry, b: LibraryEntry) = a.uri == b.uri
    override fun areContentsTheSame(a: LibraryEntry, b: LibraryEntry) = a == b
}) {
    class Holder(val b: ItemLibraryBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemLibraryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val e = getItem(position)
        val b = holder.b
        b.name.text = e.name
        b.icon.setImageResource(
            when {
                e.isAudio -> R.drawable.ic_music
                e.isVideo -> R.drawable.ic_movie
                e.mime.startsWith("image/") -> R.drawable.ic_image
                else -> R.drawable.ic_file
            }
        )
        val ext = e.name.substringAfterLast('.', "").uppercase()
        val date = DateUtils.getRelativeTimeSpanString(e.dateAddedMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        b.meta.text = listOf(ext, FormatHelper.bytesToHuman(e.size), date).filter { it.isNotEmpty() }.joinToString(" · ")
        b.root.setOnClickListener { onOpen(e) }
        b.btnMore.setOnClickListener { onMore(it, e) }
    }
}
