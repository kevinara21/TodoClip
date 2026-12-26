package com.example.universalmediainstaller.player

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import com.example.universalmediainstaller.databinding.ActivityPlayerBinding
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.ui.ShareSheet
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.common.util.concurrent.MoreExecutors

/** Keeps playing (with a media notification) when the player screen is closed or the phone is locked. */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, PlayerActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaSession.Builder(this, player).setSessionActivity(open).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}

/** Full-screen player for the library's videos and music. */
class PlayerActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_NAMES = "names"
        private const val EXTRA_INDEX = "index"
        private const val EXTRA_IMAGE = "image"

        /** Shows one file of any kind the app saves. */
        fun view(c: Context, uri: Uri, name: String, mime: String): Intent =
            if (mime.startsWith("image/")) Intent(c, PlayerActivity::class.java).putExtra(EXTRA_IMAGE, uri.toString()).putExtra(EXTRA_NAMES, name)
            else intent(c, listOf(uri), listOf(name), 0)

        /** Plays [uris] starting at [index]; the rest follow as a queue. */
        fun intent(c: Context, uris: List<Uri>, names: List<String>, index: Int) =
            Intent(c, PlayerActivity::class.java)
                .putStringArrayListExtra(EXTRA_URIS, ArrayList(uris.map { it.toString() }))
                .putStringArrayListExtra(EXTRA_NAMES, ArrayList(names))
                .putExtra(EXTRA_INDEX, index)
    }

    private lateinit var b: ActivityPlayerBinding
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val image get() = intent.getStringExtra(EXTRA_IMAGE)
    private val controller get() = controllerFuture?.takeIf { it.isDone }?.get()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        b = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(b.root)
        ViewCompat.setOnApplyWindowInsetsListener(b.playerTop) { v, insets ->
            v.updatePadding(top = insets.getInsets(WindowInsetsCompat.Type.systemBars()).top)
            insets
        }
        b.btnPlayerClose.setOnClickListener { finish() }
        b.btnPlayerShare.setOnClickListener {
            val uri = (image ?: controller?.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() })?.let(Uri::parse) ?: return@setOnClickListener
            if (image == null) controller?.pause()
            ShareSheet.show(this, uri, contentResolver.getType(uri) ?: "video/*")
        }
    }

    override fun onStart() {
        super.onStart()
        if (!showImage()) connect()
    }

    /** Photos and GIFs. False when the screen is for playing instead. */
    private fun showImage(): Boolean {
        val uri = image?.let(Uri::parse)
        b.imageView.isVisible = uri != null
        b.playerView.isVisible = uri == null
        uri ?: return false
        b.audioArt.isVisible = false
        b.playerTitle.text = intent.getStringExtra(EXTRA_NAMES)?.substringBeforeLast('.')
        lifecycleScope.launch {
            val picture = withContext(Dispatchers.IO) { runCatching { decode(uri) }.getOrNull() }
            b.imageView.setImageDrawable(picture)
            if (picture == null) Toast.makeText(this@PlayerActivity, R.string.view_failed, Toast.LENGTH_SHORT).show()
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && picture is AnimatedImageDrawable) picture.start()
        }
        return true
    }

    private fun decode(uri: Uri): Drawable {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeDrawable(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                // Huge photos do not fit in a texture.
                val side = maxOf(info.size.width, info.size.height)
                if (side > 4096) d.setTargetSampleSize((side + 4095) / 4096)
            }
        }
        val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        val o = BitmapFactory.Options().apply { inSampleSize = (maxOf(size.outWidth, size.outHeight) + 4095) / 4096 }
        return BitmapDrawable(resources, BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)!!)
    }

    private fun connect() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({ onConnected(future.get()) }, MoreExecutors.directExecutor())
    }

    private fun onConnected(c: MediaController) {
        b.playerView.player = c
        c.addListener(object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = showTitle(c)
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) = showTitle(c)
        })
        // Only a fresh launch replaces the queue; reopening from the notification keeps it.
        val uris = intent.getStringArrayListExtra(EXTRA_URIS)
        if (!uris.isNullOrEmpty()) {
            val names = intent.getStringArrayListExtra(EXTRA_NAMES).orEmpty()
            val items = uris.mapIndexed { i, u ->
                MediaItem.Builder()
                    .setUri(u)
                    .setMediaId(u)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(names.getOrNull(i)?.substringBeforeLast('.')).build())
                    .build()
            }
            c.setMediaItems(items, intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, items.size - 1), 0L)
            c.prepare()
            c.play()
            intent.removeExtra(EXTRA_URIS)
        }
        showTitle(c)
    }

    private fun showTitle(c: MediaController) {
        b.playerTitle.text = c.mediaMetadata.title ?: c.currentMediaItem?.mediaMetadata?.title ?: ""
        // Music shows a big icon instead of a black screen.
        val hasVideo = c.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
        b.audioArt.isVisible = !hasVideo && c.mediaItemCount > 0
        // Videos start over when they end; music goes on to the next song.
        if (!c.currentTracks.isEmpty) c.repeatMode = if (hasVideo) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (showImage()) controller?.pause()
        else controller?.let { onConnected(it) } ?: connect()
    }

    override fun onStop() {
        b.playerView.player = null
        // With the screen closed only the sound is left: let it end instead of repeating forever.
        controller?.repeatMode = Player.REPEAT_MODE_OFF
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }
}
