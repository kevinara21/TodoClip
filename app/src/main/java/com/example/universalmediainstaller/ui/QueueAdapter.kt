package com.example.universalmediainstaller.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.databinding.ItemDownloadBinding
import com.example.universalmediainstaller.model.DownloadItem
import com.example.universalmediainstaller.model.DownloadStatus
import com.example.universalmediainstaller.model.Quality
import com.example.universalmediainstaller.util.FormatHelper
import com.google.android.material.button.MaterialButton
import kotlin.math.roundToInt

/** One action the row can offer; the adapter maps it to an icon and a callback. */
enum class QueueAction(val icon: Int, val label: Int) {
    PAUSE(R.drawable.ic_pause, R.string.action_pause),
    RESUME(R.drawable.ic_play, R.string.action_resume),
    CANCEL(R.drawable.ic_close, R.string.action_cancel),
    RETRY(R.drawable.ic_refresh, R.string.action_retry),
    OPEN(R.drawable.ic_play, R.string.action_open),
    SHARE(R.drawable.ic_share, R.string.share),
    REMOVE(R.drawable.ic_delete, R.string.action_remove)
}

class QueueAdapter(
    private val onAction: (DownloadItem, QueueAction) -> Unit
) : ListAdapter<DownloadItem, QueueAdapter.Holder>(Diff) {

    class Holder(val b: ItemDownloadBinding) : RecyclerView.ViewHolder(b.root) {
        var boundThumb: String? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemDownloadBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        val b = holder.b
        val ctx = b.root.context
        val s = item.settings

        b.title.text = item.title
        b.typeIcon.setImageResource(if (s.mediaMode.isAudio) R.drawable.ic_music else R.drawable.ic_movie)
        if (holder.boundThumb != item.thumbnailUrl) {
            holder.boundThumb = item.thumbnailUrl
            if (item.thumbnailUrl.isNotBlank()) b.thumb.load(item.thumbnailUrl) { crossfade(true) }
            else b.thumb.setImageDrawable(null)
        }

        val formatInfo = buildString {
            append(s.outputFormat)
            if (!s.mediaMode.isAudio && s.videoQuality != Quality.BEST) append(" · ").append(s.videoQuality)
        }
        b.status.text = when (item.status) {
            DownloadStatus.QUEUED -> ctx.getString(R.string.status_queued, formatInfo)
            DownloadStatus.DOWNLOADING -> {
                val pct = item.progress.roundToInt()
                if (pct <= 0 && item.speed.isBlank()) ctx.getString(R.string.status_connecting)
                else listOfNotNull(
                    "$pct%",
                    item.speed.ifBlank { null },
                    if (item.etaSeconds > 0) ctx.getString(R.string.eta_left, FormatHelper.secondsToHuman(item.etaSeconds)) else null
                ).joinToString(" · ")
            }
            DownloadStatus.PROCESSING -> ctx.getString(R.string.status_processing)
            DownloadStatus.PAUSED -> ctx.getString(R.string.status_paused, item.progress.roundToInt())
            DownloadStatus.COMPLETED -> ctx.getString(R.string.status_completed, item.fileName)
            DownloadStatus.FAILED -> item.errorMessage.ifBlank { ctx.getString(R.string.status_failed) }
            DownloadStatus.CANCELED -> ctx.getString(R.string.status_canceled)
        }
        b.status.setTextColor(
            com.google.android.material.color.MaterialColors.getColor(
                b.status,
                if (item.status == DownloadStatus.FAILED) androidx.appcompat.R.attr.colorError
                else com.google.android.material.R.attr.colorOnSurfaceVariant
            )
        )

        val showProgress = item.status == DownloadStatus.DOWNLOADING ||
            item.status == DownloadStatus.PROCESSING || item.status == DownloadStatus.PAUSED
        b.progress.visibility = if (showProgress) View.VISIBLE else View.GONE
        b.progress.setProgressCompat(item.progress.roundToInt(), true)

        val (primary, secondary) = when (item.status) {
            DownloadStatus.QUEUED -> null to QueueAction.CANCEL
            DownloadStatus.DOWNLOADING -> QueueAction.PAUSE to QueueAction.CANCEL
            DownloadStatus.PROCESSING -> null to QueueAction.CANCEL
            DownloadStatus.PAUSED -> QueueAction.RESUME to QueueAction.CANCEL
            DownloadStatus.COMPLETED -> QueueAction.SHARE to QueueAction.REMOVE
            DownloadStatus.FAILED, DownloadStatus.CANCELED -> QueueAction.RETRY to QueueAction.REMOVE
        }
        b.playBadge.visibility = if (item.status == DownloadStatus.COMPLETED) View.VISIBLE else View.GONE
        bindAction(b.btnPrimary, item, primary)
        bindAction(b.btnSecondary, item, secondary)

        b.root.setOnClickListener {
            if (item.status == DownloadStatus.COMPLETED) onAction(item, QueueAction.OPEN)
        }
    }

    private fun bindAction(button: MaterialButton, item: DownloadItem, action: QueueAction?) {
        if (action == null) {
            button.visibility = View.GONE
            return
        }
        button.visibility = View.VISIBLE
        button.setIconResource(action.icon)
        button.contentDescription = button.context.getString(action.label)
        button.setOnClickListener { onAction(item, action) }
    }

    private object Diff : DiffUtil.ItemCallback<DownloadItem>() {
        override fun areItemsTheSame(a: DownloadItem, b: DownloadItem) = a.id == b.id
        override fun areContentsTheSame(a: DownloadItem, b: DownloadItem) = a == b
    }
}
