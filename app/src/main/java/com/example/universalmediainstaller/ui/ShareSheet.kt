package com.example.universalmediainstaller.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.isVisible
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.core.AppSettings
import com.example.universalmediainstaller.core.Captions
import com.example.universalmediainstaller.databinding.ItemShareAppBinding
import com.example.universalmediainstaller.databinding.SheetShareBinding
import com.google.android.material.bottomsheet.BottomSheetDialog

/** "Compartir en…": sends the file, and what the post said if the user wants, to an app that takes it. */
object ShareSheet {
    /** Social networks first, in this order; everything else follows by name. */
    private val social = listOf(
        "com.whatsapp", "com.whatsapp.w4b", "com.instagram.android", "com.facebook.katana", "com.facebook.orca",
        "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "org.telegram.messenger", "com.twitter.android", "com.instagram.barcelona",
        "com.google.android.youtube", "com.snapchat.android", "com.discord", "com.pinterest", "com.reddit.frontpage"
    )

    private class Target(val component: ComponentName, val label: CharSequence, val icon: android.graphics.drawable.Drawable)

    private fun intent(uri: Uri, mime: String, text: String = "") = Intent(Intent.ACTION_SEND).setType(mime.ifBlank { "*/*" })
        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        .apply { if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT, text) }

    fun show(ctx: Context, uri: Uri, mime: String) {
        val pm = ctx.packageManager
        val targets = pm.queryIntentActivities(intent(uri, mime), PackageManager.MATCH_DEFAULT_ONLY)
            .filter { it.activityInfo.packageName != ctx.packageName && it.activityInfo.exported }
            .map {
                // "Reels" alone does not say whose: Instagram and Facebook both have them.
                val app = it.activityInfo.applicationInfo.loadLabel(pm).toString()
                val own = it.loadLabel(pm).toString()
                val label = if (own.contains(app, true) || app.contains(own, true)) own else "$app\n$own"
                Target(ComponentName(it.activityInfo.packageName, it.activityInfo.name), label, it.loadIcon(pm))
            }
            .sortedWith(compareBy({ social.indexOf(it.component.packageName).let { i -> if (i < 0) social.size else i } }, { it.label.toString().lowercase() }))
        if (targets.isEmpty()) {
            Toast.makeText(ctx, R.string.share_no_app, Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = BottomSheetDialog(ctx)
        val b = SheetShareBinding.inflate(LayoutInflater.from(ctx))
        dialog.setContentView(b.root)
        b.shareTitle.setText(
            when {
                mime.startsWith("video/") -> R.string.share_video
                mime.startsWith("audio/") -> R.string.share_audio
                mime == "application/pdf" -> R.string.share_pdf
                else -> R.string.share_image
            }
        )
        val caption = Captions.of(ctx, uri.toString())
        fun showText() { b.shareTextLayout.isVisible = b.shareTextSwitch.isChecked && caption.isNotEmpty() }
        b.shareTextSwitch.isVisible = caption.isNotEmpty()
        b.shareTextSwitch.isChecked = AppSettings.shareText(ctx)
        b.shareTextSwitch.setOnCheckedChangeListener { _, on -> AppSettings.setShareText(ctx, on); showText() }
        b.shareText.setText(caption)
        b.shareTextLayout.setEndIconOnClickListener {
            ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("text", b.shareText.text.toString()))
            Toast.makeText(ctx, R.string.share_text_copied, Toast.LENGTH_SHORT).show()
        }
        showText()
        b.shareApps.layoutManager = GridLayoutManager(ctx, 4)
        b.shareApps.adapter = Adapter(targets) { t ->
            dialog.dismiss()
            runCatching { ctx.startActivity(intent(uri, mime, if (b.shareTextLayout.isVisible) b.shareText.text.toString().trim() else "").setComponent(t.component)) }
                .onFailure { Toast.makeText(ctx, R.string.share_failed, Toast.LENGTH_SHORT).show() }
        }
        dialog.show()
    }

    private class Adapter(val targets: List<Target>, val onPick: (Target) -> Unit) : RecyclerView.Adapter<Adapter.Holder>() {
        class Holder(val b: ItemShareAppBinding) : RecyclerView.ViewHolder(b.root)

        override fun getItemCount() = targets.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemShareAppBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val t = targets[position]
            holder.b.appIcon.setImageDrawable(t.icon)
            holder.b.appName.text = t.label
            holder.b.root.setOnClickListener { onPick(t) }
        }
    }
}
