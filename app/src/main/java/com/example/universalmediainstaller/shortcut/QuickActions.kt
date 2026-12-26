package com.example.universalmediainstaller.shortcut

import android.app.Activity
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import android.widget.Toast
import com.example.universalmediainstaller.MainActivity
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.core.AppSettings
import com.example.universalmediainstaller.core.Downloads
import com.example.universalmediainstaller.util.PlatformDetector

/**
 * Invisible screen behind "Compartir → app", the "Descargar enlace copiado" shortcut
 * and the quick settings button. It queues the link and closes, or hands it to the
 * main screen when quick share is off.
 */
class QuickDownloadActivity : Activity() {

    companion object {
        const val ACTION_CLIPBOARD = "umd.action.DOWNLOAD_CLIPBOARD"
    }

    private var waitingForClipboard = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                val url = PlatformDetector.extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT))
                when {
                    url == null -> toast(R.string.share_no_link)
                    AppSettings.quickShare(this) -> queue(url)
                    else -> startActivity(
                        Intent(this, MainActivity::class.java)
                            .setAction(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, url)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
                finish()
            }
            // Android only lets the focused app read the clipboard: wait for focus.
            ACTION_CLIPBOARD -> waitingForClipboard = true
            else -> finish()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !waitingForClipboard) return
        waitingForClipboard = false
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        val url = PlatformDetector.extractUrl(text)
        if (url == null) toast(R.string.clipboard_empty) else queue(url)
        finish()
    }

    private fun queue(url: String) {
        val added = Downloads.enqueue(applicationContext, url)
        toast(if (added) R.string.quick_download_started else R.string.already_queued)
    }

    private fun toast(res: Int) = Toast.makeText(applicationContext, res, Toast.LENGTH_SHORT).show()
}

/** Quick settings button: downloads the link in the clipboard. */
class ClipboardTileService : TileService() {
    override fun onClick() {
        super.onClick()
        val intent = Intent(this, QuickDownloadActivity::class.java)
            .setAction(QuickDownloadActivity.ACTION_CLIPBOARD)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
