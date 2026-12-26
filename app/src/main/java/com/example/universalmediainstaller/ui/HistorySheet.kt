package com.example.universalmediainstaller.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.core.AppSettings
import com.example.universalmediainstaller.core.Downloads
import com.example.universalmediainstaller.core.HistoryStore
import com.example.universalmediainstaller.databinding.ItemLibraryBinding
import com.example.universalmediainstaller.databinding.SheetHistoryBinding
import com.example.universalmediainstaller.model.Formats
import com.example.universalmediainstaller.model.MediaMode
import com.example.universalmediainstaller.player.PlayerActivity
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Bottom sheet with every finished download: download again, open, copy the link. */
object HistorySheet {

    fun show(fragment: DownloadFragment) {
        val ctx = fragment.requireContext()
        HistoryStore.load(ctx)
        val dialog = BottomSheetDialog(ctx)
        val b = SheetHistoryBinding.inflate(LayoutInflater.from(ctx))
        dialog.setContentView(b.root)
        dialog.behavior.peekHeight = (ctx.resources.displayMetrics.heightPixels * 0.7).toInt()

        lateinit var refresh: () -> Unit
        val adapter = HistoryAdapter { anchor, entry ->
            PopupMenu(ctx, anchor).apply {
                menu.add(0, 1, 0, R.string.history_download_again)
                menu.add(0, 2, 1, R.string.history_load)
                if (entry.fileUri.isNotBlank()) {
                    menu.add(0, 3, 2, R.string.action_open)
                    menu.add(0, 6, 2, R.string.share)
                }
                menu.add(0, 4, 3, R.string.copy_link)
                menu.add(0, 5, 4, R.string.history_remove)
                setOnMenuItemClickListener {
                    when (it.itemId) {
                        1 -> {
                            val audio = entry.format in Formats.AUDIO
                            val settings = AppSettings.defaultSettings(ctx).copy(
                                outputFormat = entry.format.ifBlank { "MP4" },
                                mediaMode = if (audio) MediaMode.AUDIO_ONLY else MediaMode.VIDEO_AUDIO
                            )
                            val added = Downloads.enqueue(ctx.applicationContext, entry.url, settings, entry.title, entry.thumbnailUrl)
                            Toast.makeText(ctx, if (added) R.string.added_to_queue else R.string.already_queued, Toast.LENGTH_SHORT).show()
                        }
                        2 -> {
                            dialog.dismiss()
                            fragment.loadLink(entry.url)
                        }
                        3 -> ctx.startActivity(PlayerActivity.view(ctx, Uri.parse(entry.fileUri), entry.fileName, entry.mime))
                        6 -> ShareSheet.show(ctx, Uri.parse(entry.fileUri), entry.mime)
                        4 -> {
                            ctx.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("link", entry.url))
                            Toast.makeText(ctx, R.string.link_copied, Toast.LENGTH_SHORT).show()
                        }
                        5 -> {
                            HistoryStore.remove(ctx, entry)
                            refresh()
                        }
                    }
                    true
                }
            }.show()
        }
        b.historyList.layoutManager = LinearLayoutManager(ctx)
        b.historyList.adapter = adapter

        refresh = {
            val q = b.historySearch.text?.toString()?.trim().orEmpty()
            val list = HistoryStore.entries.value.filter {
                q.isEmpty() || it.title.contains(q, true) || it.url.contains(q, true) || it.platform.contains(q, true)
            }
            adapter.submitList(list)
            b.historyEmpty.isVisible = list.isEmpty()
            b.btnClearHistory.isVisible = HistoryStore.entries.value.isNotEmpty()
        }
        b.historySearch.doAfterTextChanged { refresh() }
        b.btnClearHistory.setOnClickListener {
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.clear_history)
                .setMessage(R.string.clear_history_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.clear) { _, _ ->
                    HistoryStore.clear(ctx)
                    refresh()
                }
                .show()
        }
        refresh()
        dialog.show()
    }
}

private class HistoryAdapter(
    private val onClick: (View, HistoryStore.Entry) -> Unit
) : ListAdapter<HistoryStore.Entry, HistoryAdapter.Holder>(object : DiffUtil.ItemCallback<HistoryStore.Entry>() {
    override fun areItemsTheSame(a: HistoryStore.Entry, b: HistoryStore.Entry) = a.timeMs == b.timeMs && a.url == b.url
    override fun areContentsTheSame(a: HistoryStore.Entry, b: HistoryStore.Entry) = a == b
}) {
    class Holder(val b: ItemLibraryBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemLibraryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val e = getItem(position)
        val b = holder.b
        b.name.text = e.title
        b.icon.setImageResource(if (e.format in Formats.AUDIO) R.drawable.ic_music else R.drawable.ic_movie)
        val date = DateUtils.getRelativeTimeSpanString(e.timeMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        b.meta.text = listOf(e.platform, e.format, date).filter { it.isNotEmpty() }.joinToString(" · ")
        b.root.setOnClickListener { onClick(b.btnMore, e) }
        b.btnMore.setOnClickListener { onClick(it, e) }
    }
}
