package com.example.universalmediainstaller.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.universalmediainstaller.MainActivity
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.core.AppLog
import com.example.universalmediainstaller.core.Captions
import com.example.universalmediainstaller.core.AppSettings
import com.example.universalmediainstaller.core.CookieStore
import com.example.universalmediainstaller.core.Downloads
import com.example.universalmediainstaller.core.HistoryStore
import com.example.universalmediainstaller.gallery.GalleryDl
import com.example.universalmediainstaller.gallery.TikTokPhotos
import com.example.universalmediainstaller.core.DownloadRepository
import com.example.universalmediainstaller.core.Engine
import com.example.universalmediainstaller.model.DownloadItem
import com.example.universalmediainstaller.model.DownloadStatus
import com.example.universalmediainstaller.model.Formats
import com.example.universalmediainstaller.model.MediaMode
import com.example.universalmediainstaller.model.Platform
import com.example.universalmediainstaller.model.Quality
import com.example.universalmediainstaller.player.PlayerActivity
import com.example.universalmediainstaller.util.ErrorTranslator
import com.example.universalmediainstaller.util.FormatHelper
import com.example.universalmediainstaller.util.SiteFallback
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Foreground service that works through [DownloadRepository]'s queue, several items at a time
 * (Ajustes → descargas simultáneas),
 * running the real yt-dlp engine. Pause and cancel kill the yt-dlp process by id;
 * a paused item keeps its partial file, and yt-dlp continues from it when resumed.
 */
class DownloadService : Service() {

    companion object {
        const val CHANNEL_PROGRESS = "umd_downloads"
        const val CHANNEL_DONE = "umd_finished"
        private const val FOREGROUND_ID = 4201
        private const val CHAPTER_DIR = "chapters"

        private const val ACTION_PROCESS = "umd.action.PROCESS"
        private const val ACTION_PAUSE = "umd.action.PAUSE"
        private const val ACTION_CANCEL = "umd.action.CANCEL"
        private const val EXTRA_ITEM_ID = "item_id"

        /** Starts (or wakes) the service so it picks up queued items. */
        fun processQueue(context: Context) = send(context, ACTION_PROCESS, null)
        fun pause(context: Context, id: String) = send(context, ACTION_PAUSE, id)
        fun cancel(context: Context, id: String) = send(context, ACTION_CANCEL, id)

        private fun send(context: Context, action: String, id: String?) {
            val intent = Intent(context, DownloadService::class.java).setAction(action)
            if (id != null) intent.putExtra(EXTRA_ITEM_ID, id)
            ContextCompat.startForegroundService(context, intent)
        }

        fun createChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_PROGRESS, "Descargas en curso", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_DONE, "Descargas finalizadas", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    /** Worker coroutines alive; only touched under [lock]. */
    private var workers = 0
    private var lastStartId = 0
    /** Items being downloaded right now, in start order. */
    private val active = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val lastNotifyAt = ConcurrentHashMap<String, Long>()
    /** gallery-dl processes by item id, so pause / cancel can stop them. */
    private val galleryProcesses = ConcurrentHashMap<String, Process>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService() call must be followed by startForeground().
        goForeground(getString(R.string.notif_preparing), 0, indeterminate = true)

        val id = intent?.getStringExtra(EXTRA_ITEM_ID)
        when (intent?.action) {
            ACTION_PAUSE -> if (id != null) stopItem(id, DownloadStatus.PAUSED)
            ACTION_CANCEL -> if (id != null) stopItem(id, DownloadStatus.CANCELED)
        }
        ensureWorkers(startId)
        return START_NOT_STICKY
    }

    private fun stopItem(id: String, newStatus: DownloadStatus) {
        val item = DownloadRepository.get(id) ?: return
        if (item.status.isFinished) return
        DownloadRepository.update(id) { it.copy(status = newStatus, etaSeconds = 0, speed = "") }
        if (id in active) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
            galleryProcesses.remove(id)?.destroy()
        }
        if (newStatus == DownloadStatus.CANCELED) {
            tempDirFor(id).deleteRecursively()
            AppLog.log(AppLog.Level.WARN, "Cancelado: ${item.title}")
        } else {
            AppLog.log(AppLog.Level.INFO, "En pausa: ${item.title}")
        }
    }

    /**
     * Starts workers up to the parallel limit. [workers] and [lastStartId] are only touched
     * under [lock], so the last worker to finish never stops the service while a newer start
     * request is being handled.
     */
    private fun ensureWorkers(startId: Int) = synchronized(lock) {
        lastStartId = startId
        val want = AppSettings.maxParallel(this)
        while (workers < want) {
            workers++
            scope.launch { workerLoop() }
        }
    }

    private suspend fun workerLoop() {
        var counted = true
        try {
            Engine.ensureInit(applicationContext)
            while (true) {
                waitForAllowedNetwork()
                val next = synchronized(lock) {
                    DownloadRepository.claimNextQueued() ?: run { workers--; counted = false; null }
                } ?: break
                active += next.id
                try {
                    runDownload(next)
                } finally {
                    active -= next.id
                    lastNotifyAt.remove(next.id)
                    NotificationManagerCompat.from(this).cancel(itemNotifId(next.id))
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("DownloadService", "Worker failed", e)
            AppLog.log(AppLog.Level.ERROR, "El motor no pudo iniciar: ${e.message}")
        } finally {
            synchronized(lock) {
                if (counted) workers--
                if (workers <= 0) {
                    workers = 0
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(lastStartId)
                }
            }
        }
    }

    /** With "solo WiFi" on, queued items wait here until the phone is on an unmetered network. */
    private suspend fun waitForAllowedNetwork() {
        var told = false
        while (AppSettings.wifiOnly(this) && DownloadRepository.hasQueued() && Downloads.isOnMeteredNetwork(this)) {
            if (!told) {
                told = true
                DownloadRepository.waitingForWifi.value = true
                AppLog.log(AppLog.Level.INFO, "A la espera de una red wifi para descargar…")
                if (active.isEmpty()) goForeground(getString(R.string.waiting_wifi), 0, indeterminate = true)
            }
            delay(3000)
        }
        DownloadRepository.waitingForWifi.value = false
    }

    private fun tempDirFor(id: String) = File(cacheDir, "downloads/$id")

    /**
     * Photos, carousels, stories and galleries: gallery-dl saves every file as it is.
     * A paused item keeps its folder; gallery-dl skips the files it already has.
     */
    private fun runGallery(item: DownloadItem) {
        val id = item.id
        val outDir = tempDirFor(id).apply { mkdirs() }
        DownloadRepository.update(id) { it.copy(status = DownloadStatus.DOWNLOADING, errorMessage = "") }
        AppLog.log(AppLog.Level.INFO, "Descargando imágenes: ${item.title}")
        if (active.size <= 1) goForeground(item.title, 0, indeterminate = true)
        val expected = item.settings.galleryCount
        var done = 0
        try {
            val result = GalleryDl.run(
                applicationContext,
                GalleryDl.commonArgs(applicationContext, item.url) +
                    (if (item.settings.photosOnly) GalleryDl.NO_MUSIC else GalleryDl.musicArgs(item.url)) + listOf("--write-info-json", "-D", outDir.absolutePath, item.url),
                onStarted = { galleryProcesses[id] = it }
            ) { line ->
                if (line.isBlank() || line.startsWith("http")) return@run
                done++
                val pct = if (expected > 0) (done * 100f / expected).coerceAtMost(99f) else -1f
                if (DownloadRepository.get(id)?.status != DownloadStatus.DOWNLOADING) return@run
                DownloadRepository.update(id) {
                    it.copy(progress = maxOf(it.progress, pct.coerceAtLeast(0f)), speed = getString(R.string.gallery_files_done, done))
                }
                throttledProgress(id, item.title, pct.coerceAtLeast(0f), 0, getString(R.string.gallery_files_done, done), DownloadStatus.DOWNLOADING)
            }
            galleryProcesses.remove(id)
            val stateAfter = DownloadRepository.get(id)?.status
            if (stateAfter == DownloadStatus.PAUSED || stateAfter == DownloadStatus.CANCELED || stateAfter == null) return

            val files = outDir.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") && it.name != Captions.GALLERY_FILE }.sortedBy { it.name }.toList()
            if (files.isEmpty()) {
                result.errorTail.lines().lastOrNull { it.contains("error", true) }?.let { AppLog.log(AppLog.Level.ERROR, "gallery-dl: ${it.take(300)}") }
                throw IllegalStateException(GalleryDl.friendlyError(result.errorTail, item.url))
            }
            DownloadRepository.update(id) { it.copy(status = DownloadStatus.PROCESSING, progress = 100f, speed = "") }
            throttledProgress(id, item.title, 100f, 0, "", DownloadStatus.PROCESSING)
            val stopped = { DownloadRepository.get(id)?.status != DownloadStatus.PROCESSING }
            val joinDir = tempDirFor("$id-video")
            val video = if (item.settings.photosOnly || item.platform != Platform.TIKTOK && item.platform != Platform.INSTAGRAM) null else try {
                TikTokPhotos.toVideo(applicationContext, files, joinDir, item.platform.label,
                    TikTokPhotos.highlightOf(File(outDir, Captions.GALLERY_FILE)), { galleryProcesses[id] = it }, stopped)
            } catch (e: Exception) {
                AppLog.log(AppLog.Level.WARN, "No se pudieron unir las fotos y la música; se guardan por separado: ${e.message}")
                null
            }
            galleryProcesses.remove(id)
            if (stopped()) {
                joinDir.deleteRecursively()
                return
            }
            // Instagram posts used to be saved as pictures, so those stay too. A song alone is of no use there.
            val instagram = item.platform == Platform.INSTAGRAM
            val keep = when {
                video != null && !instagram -> listOf(video)
                instagram -> listOfNotNull(video) + files.filterNot { TikTokPhotos.isSong(it) }
                else -> files
            }.ifEmpty { files }
            val saved = keep.map { MediaStorage.saveToDownloads(applicationContext, it) }
            Captions.save(applicationContext, saved.map { it.uri.toString() }, Captions.fromGallery(File(outDir, Captions.GALLERY_FILE)))
            joinDir.deleteRecursively()
            outDir.deleteRecursively()
            val first = saved.first()
            val label = if (saved.size > 1) getString(R.string.gallery_saved, saved.size) else first.name
            DownloadRepository.markCompleted(id, first.uri.toString(), label, first.mime)
            AppLog.log(AppLog.Level.OK, "Guardado: $label (${item.title})")
            HistoryStore.add(
                applicationContext,
                HistoryStore.Entry(
                    item.url, item.title, item.platform.label, item.thumbnailUrl, if (video != null) "MP4" else "IMG",
                    first.uri.toString(), label, first.mime, System.currentTimeMillis()
                )
            )
            notifyFinished(id, label, first.uri, first.mime)
        } catch (e: Exception) {
            galleryProcesses.remove(id)
            val stateAfter = DownloadRepository.get(id)?.status
            if (stateAfter == DownloadStatus.PAUSED || stateAfter == DownloadStatus.CANCELED || stateAfter == null) return
            Log.e("DownloadService", "Gallery download failed", e)
            val msg = (e as? IllegalStateException)?.message ?: "No se pudieron descargar las imágenes."
            DownloadRepository.update(id) { it.copy(status = DownloadStatus.FAILED, errorMessage = msg, speed = "") }
            AppLog.log(AppLog.Level.ERROR, "${item.title}: $msg")
            notifyFailed(id, item.title, msg)
        }
    }

    private fun runDownload(item: DownloadItem, allowRetry: Boolean = true, useFallback: Boolean = false) {
        // A photo post shared straight to the app has not been analyzed; yt-dlp would only get its music.
        val photoPost = item.platform == Platform.TIKTOK && TikTokPhotos.isPhotoPost(item.url)
        if (item.settings.gallery || photoPost) return runGallery(item)
        val id = item.id
        val outDir = tempDirFor(id).apply { mkdirs() }
        DownloadRepository.update(id) { it.copy(status = DownloadStatus.DOWNLOADING, errorMessage = "") }
        AppLog.log(AppLog.Level.INFO, "Descargando: ${item.title}")
        if (active.size <= 1) goForeground(item.title, 0, indeterminate = true)

        try {
            val request = buildRequest(item, outDir, useFallback)
            val tracker = ProgressTracker(
                streams = if (item.settings.mediaMode == MediaMode.VIDEO_AUDIO && item.settings.outputFormat != "GIF") 2 else 1,
                startAt = item.progress
            )
            YoutubeDL.getInstance().execute(request, id) { progress, eta, line ->
                val current = DownloadRepository.get(id)?.status
                if (current != DownloadStatus.DOWNLOADING && current != DownloadStatus.PROCESSING) return@execute
                val overall = tracker.update(progress, line)
                val speed = tracker.speed
                // yt-dlp reports 100% and then runs FFmpeg (merge / convert / embed).
                val status = if (tracker.processing) DownloadStatus.PROCESSING else DownloadStatus.DOWNLOADING
                val safeEta = if (status == DownloadStatus.DOWNLOADING) eta.coerceAtLeast(0) else 0
                DownloadRepository.update(id) {
                    it.copy(status = status, progress = overall, etaSeconds = safeEta, speed = speed)
                }
                throttledProgress(id, item.title, overall, safeEta, speed, status)
            }

            val stateAfter = DownloadRepository.get(id)?.status
            if (stateAfter == DownloadStatus.PAUSED || stateAfter == DownloadStatus.CANCELED || stateAfter == null) return

            DownloadRepository.update(id) { it.copy(status = DownloadStatus.PROCESSING, progress = 100f) }
            // One file per chapter when asked for and the video has chapters; otherwise the single result.
            val chapterFiles = File(outDir, CHAPTER_DIR).listFiles()
                ?.filter { it.isFile && isMediaFile(it) }?.sortedBy { it.name }.orEmpty()
            val files = chapterFiles.ifEmpty {
                listOf(pickOutputFile(outDir) ?: throw IllegalStateException("La descarga finalizó sin generar ningún archivo."))
            }
            val caption = Captions.fromYtDlp(File(outDir, Captions.YTDLP_FILE))
            val savedAll = files.map { MediaStorage.saveToDownloads(applicationContext, it) }
            val saved = savedAll.first()
            Captions.save(applicationContext, savedAll.map { it.uri.toString() }, caption)
            outDir.deleteRecursively()
            if (item.title == item.url) {
                val name = saved.name.substringBeforeLast('.').replace(Regex("""\s*\[[^\]]+\]$"""), "")
                DownloadRepository.update(id) { it.copy(title = name) }
            }
            if (savedAll.size > 1) AppLog.log(AppLog.Level.OK, "${savedAll.size} capítulos guardados")
            val finalTitle = DownloadRepository.get(id)?.title ?: item.title
            HistoryStore.add(
                applicationContext,
                HistoryStore.Entry(
                    item.url, finalTitle, item.platform.label, item.thumbnailUrl, item.settings.outputFormat,
                    saved.uri.toString(), if (savedAll.size > 1) getString(R.string.chapters_saved, savedAll.size) else saved.name,
                    saved.mime, System.currentTimeMillis()
                )
            )

            DownloadRepository.markCompleted(id, saved.uri.toString(), saved.name, saved.mime)
            AppLog.log(AppLog.Level.OK, "Guardado en Descargas/${MediaStorage.FOLDER}: ${saved.name}")
            notifyFinished(id, saved.name, saved.uri, saved.mime)
        } catch (e: Exception) {
            val stateAfter = DownloadRepository.get(id)?.status
            if (stateAfter == DownloadStatus.PAUSED || stateAfter == DownloadStatus.CANCELED || stateAfter == null) {
                return // The process was killed on purpose.
            }
            Log.e("DownloadService", "Download failed", e)
            val raw = e.message.orEmpty()
            raw.lineSequence().firstOrNull { it.contains("ERROR") }?.let { AppLog.log(AppLog.Level.ERROR, "yt-dlp: ${it.take(300)}") }

            // One automatic retry: after a 403 the engine is updated first (sites change often),
            // and sites with a known alternative method (X) switch to it.
            val fallback = if (!useFallback) SiteFallback.optionsFor(item.platform) else null
            val is403 = raw.contains("403")
            if (allowRetry && (is403 || fallback != null)) {
                AppLog.log(
                    AppLog.Level.WARN,
                    if (fallback != null) "Reintentando ${item.platform.label} con el método alternativo…"
                    else "Acceso denegado (403). Actualizando el motor y reintentando…"
                )
                DownloadRepository.update(id) { it.copy(status = DownloadStatus.PROCESSING, progress = 0f) }
                throttledProgress(id, item.title, 0f, 0, "", DownloadStatus.PROCESSING)
                if (is403) {
                    runCatching { AppLog.log(AppLog.Level.INFO, Engine.update(applicationContext)) }
                        .onFailure { AppLog.log(AppLog.Level.WARN, "No se pudo actualizar el motor: ${it.message}") }
                }
                outDir.deleteRecursively()
                if (DownloadRepository.get(id)?.status == DownloadStatus.PROCESSING) {
                    runDownload(item, allowRetry = false, useFallback = fallback != null)
                }
                return
            }

            val friendly = ErrorTranslator.translate(e)
            DownloadRepository.update(id) { it.copy(status = DownloadStatus.FAILED, errorMessage = friendly, etaSeconds = 0, speed = "") }
            AppLog.log(AppLog.Level.ERROR, "${item.title}: $friendly")
            notifyFailed(id, item.title, friendly)
        }
    }

    private fun buildRequest(item: DownloadItem, outDir: File, useFallback: Boolean): YoutubeDLRequest {
        val s = item.settings
        val fmt = s.outputFormat.lowercase()
        // TikTok videos are vertical, so a height limit would reject 1080×1920 for "1080p". Its best
        // resolution is often H.265 only. "res" compares the short side and goes before the codec.
        val resolutionFirst = item.platform == Platform.TIKTOK
        val hf = if (resolutionFirst) "" else Quality.heightFilter(s.videoQuality)

        return YoutubeDLRequest(item.url).apply {
            addOption("-o", File(outDir, "%(title).150B [%(id)s].%(ext)s").absolutePath)
            // yt-dlp tries some formats out on a temporary file; without this it would go to "/", which cannot be written.
            addOption("--paths", "temp:" + outDir.absolutePath)
            addOption("--no-playlist")
            addOption("--no-mtime")
            addCommands(listOf("--print-to-file", Captions.YTDLP_TEMPLATE, File(outDir, Captions.YTDLP_FILE).absolutePath))
            addOption("--windows-filenames") // strips characters some file systems reject, keeps accents
            if (useFallback) SiteFallback.optionsFor(item.platform)?.forEach { (k, v) -> addOption(k, v) }
            CookieStore.fileFor(applicationContext, item.platform)?.let { addOption("--cookies", it.absolutePath) }
            if (s.hasSection) addOption("--download-sections", "*${s.sectionStart}-${s.sectionEnd}")
            if (s.splitChapters && !s.hasSection && fmt != "gif") {
                addOption("--split-chapters")
                addOption("-o", "chapter:" + File(outDir, "$CHAPTER_DIR/%(section_number)02d - %(section_title).120B.%(ext)s").absolutePath)
            }
            // No custom --user-agent: YouTube serves video through its Android/iOS clients,
            // each of which yt-dlp must present with its own identity. Forcing a desktop
            // browser user agent makes those requests fail with HTTP 403.

            if (fmt == "gif") {
                // Animated GIF: silent video, capped at 480p / 15 fps with a generated palette
                // so the file stays small and the colours look right.
                val gifFilter = if (hf.isEmpty()) "[height<=480]" else hf
                addOption("-f", "bestvideo$gifFilter/best$gifFilter/best")
                addOption("--recode-video", "gif")
                addOption(
                    "--postprocessor-args",
                    "VideoConvertor:-an -vf fps=15,scale=-2:'min(480\\,ih)':flags=lanczos,split[a][b];[a]palettegen[p];[b][p]paletteuse -loop 0"
                )
                return@apply
            }

            when (s.mediaMode) {
                MediaMode.AUDIO_ONLY -> {
                    addOption("-f", "bestaudio/best")
                    addOption("-x")
                    addOption("--audio-format", if (fmt == "ogg") "vorbis" else fmt)
                    addOption("--audio-quality", "0")
                }
                MediaMode.VIDEO_ONLY -> {
                    addOption("-f", "bestvideo$hf/best$hf/bestvideo/best")
                    addOption("--remux-video", fmt)
                }
                MediaMode.VIDEO_AUDIO -> {
                    // Prefer H.264/AAC for MP4/MOV so the file plays everywhere.
                    val sort = listOfNotNull(
                        if (resolutionFirst) Quality.resolutionSort(s.videoQuality) else null,
                        if (fmt == "mp4" || fmt == "mov") "vcodec:h264,acodec:m4a" else null
                    )
                    if (sort.isNotEmpty()) addOption("-S", sort.joinToString(","))
                    addOption("-f", "bestvideo$hf+bestaudio/best$hf/best")
                    addOption("--merge-output-format", fmt)
                }
            }

            if (s.embedThumbnail && Formats.supportsThumbnail(s.outputFormat)) addOption("--embed-thumbnail")
            if (s.embedMetadata) addOption("--embed-metadata")
            if (s.downloadSubtitles && !s.mediaMode.isAudio) {
                addOption("--write-subs")
                addOption("--write-auto-subs")
                addOption("--sub-langs", "${s.subtitleLanguage}.*")
                if (s.embedSubtitles && Formats.supportsSubtitles(s.outputFormat)) addOption("--embed-subs")
            }
        }
    }

    private val skipExtensions = setOf("part", "ytdl", "vtt", "srt", "ass", "jpg", "jpeg", "png", "webp", "json", "temp")

    private fun isMediaFile(f: File) = f.extension.lowercase() !in skipExtensions && !f.name.contains(".part") && f.name != Captions.YTDLP_FILE

    /** The finished media file is the largest non-partial file in the item's own folder. */
    private fun pickOutputFile(dir: File): File? =
        dir.listFiles()?.filter { it.isFile && isMediaFile(it) }?.maxByOrNull { it.length() }

    // ------------------------------------------------------------------ notifications

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun serviceAction(action: String, id: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this, requestCode,
            Intent(this, DownloadService::class.java).setAction(action).putExtra(EXTRA_ITEM_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    /**
     * Ongoing notification. [progress] < 0 means "not known yet" and shows an
     * indeterminate bar instead of a negative percentage.
     */
    private fun progressNotification(
        title: String, text: String, progress: Int, indeterminate: Boolean, itemId: String? = null
    ) = NotificationCompat.Builder(this, CHANNEL_PROGRESS)
        .setContentTitle(title)
        .setContentText(text)
        .setSmallIcon(R.drawable.ic_stat_download)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(openAppIntent())
        .setProgress(100, progress.coerceIn(0, 100), indeterminate || progress < 0)
        .apply {
            if (itemId != null) {
                addAction(R.drawable.ic_pause, getString(R.string.action_pause), serviceAction(ACTION_PAUSE, itemId, itemId.hashCode() * 2))
                addAction(R.drawable.ic_close, getString(R.string.action_cancel), serviceAction(ACTION_CANCEL, itemId, itemId.hashCode() * 2 + 1))
            }
        }
        .build()

    private fun goForeground(text: String, progress: Int, indeterminate: Boolean) {
        val n = progressNotification(getString(R.string.app_name), text, progress, indeterminate)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FOREGROUND_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(FOREGROUND_ID, n)
        }
    }

    /** Notification for a download that is not the one shown by the foreground notification. */
    private fun itemNotifId(id: String) = 6000 + (id.hashCode() and 0xFFFF)

    private fun throttledProgress(
        id: String, title: String, progress: Float, eta: Long, speed: String, status: DownloadStatus
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now - (lastNotifyAt[id] ?: 0L) < 800 && status != DownloadStatus.PROCESSING) return
        lastNotifyAt[id] = now
        val pct = progress.roundToInt()
        val text = if (status == DownloadStatus.PROCESSING) {
            getString(R.string.status_processing)
        } else {
            listOfNotNull(
                "$pct%",
                speed.ifBlank { null },
                if (eta > 0) getString(R.string.eta_left, FormatHelper.secondsToHuman(eta)) else null
            ).joinToString(" · ")
        }
        // The first running download uses the foreground notification; the others get their own.
        val primary = synchronized(active) { active.firstOrNull() }
        val notifId = if (primary == null || primary == id) FOREGROUND_ID else itemNotifId(id)
        if (notifId == FOREGROUND_ID) NotificationManagerCompat.from(this).cancel(itemNotifId(id))
        postSafely(notifId, progressNotification(title, text, pct, status == DownloadStatus.PROCESSING, itemId = id))
    }

    private fun notifyFinished(id: String, name: String, uri: Uri, mime: String) {
        val view = PlayerActivity.view(this, uri, name, mime).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            this, id.hashCode(), view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setContentTitle(getString(R.string.notif_done))
            .setContentText(name)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        postSafely(id.hashCode(), n)
    }

    private fun notifyFailed(id: String, title: String, message: String) {
        val n = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setContentTitle(getString(R.string.notif_failed, title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSmallIcon(R.drawable.ic_stat_download)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        postSafely(id.hashCode(), n)
    }

    private fun postSafely(notificationId: Int, n: android.app.Notification) {
        try {
            NotificationManagerCompat.from(this).notify(notificationId, n)
        } catch (_: SecurityException) {
            // Notifications permission denied; the in-app list still shows progress.
        }
    }

    override fun onDestroy() {
        synchronized(active) { active.toList() }.forEach { runCatching { YoutubeDL.getInstance().destroyProcessById(it) } }
        galleryProcesses.values.forEach { it.destroy() }
        scope.cancel()
        super.onDestroy()
    }
}

/**
 * Turns yt-dlp's per-file progress into one bar that never goes backwards.
 *
 * For "best video + best audio" yt-dlp downloads two files, each reporting 0→100%,
 * which made the bar jump back and then race through the (small) audio part.
 * Here the video counts for the first 85% and the audio for the rest. The library
 * passes every output line with progress -1 when the line has no percentage;
 * those lines are used to detect file changes and never move the bar.
 */
private class ProgressTracker(private val streams: Int, startAt: Float) {
    private var stream = 0
    private var seenDestination = false
    private var inSidecar = false
    private var shown = startAt.coerceIn(0f, 100f)
    var speed = ""
        private set
    var processing = false
        private set

    private val speedRegex = Regex("""at\s+~?\s*([\d.]+\s*[KMG]?i?B/s)""")
    private val sidecarRegex = Regex("""\.(vtt|srt|ass|lrc|json|jpe?g|png|webp)(\s|$)""", RegexOption.IGNORE_CASE)
    private val unitRegex = Regex("""([\d.]+)\s*([KMG]?B/s)""")
    private val postProcessRegex = Regex("""^\[(Merger|ExtractAudio|VideoConvertor|VideoRemuxer|EmbedThumbnail|EmbedSubtitle|Metadata|FixupM\w*)\]""")

    fun update(raw: Float, line: String?): Float {
        val text = line.orEmpty()
        // Each media file yt-dlp starts (or finds already downloaded, after a resume) is one stream.
        // Subtitle and thumbnail files also print "Destination:", so they are skipped.
        val trimmed = text.trim()
        val startsFile = trimmed.startsWith("[download] Destination:") || trimmed.endsWith("has already been downloaded")
        if (startsFile) {
            // Progress lines for a subtitle file must not move the media bar.
            inSidecar = sidecarRegex.containsMatchIn(trimmed)
            if (!inSidecar) {
                if (seenDestination && streams > 1) stream = (stream + 1).coerceAtMost(streams - 1)
                seenDestination = true
            }
        }
        if (postProcessRegex.containsMatchIn(text.trim())) processing = true

        if (raw >= 0f && !inSidecar) {
            val pct = raw.coerceIn(0f, 100f)
            val overall = if (streams == 1) pct
            else if (stream == 0) pct * VIDEO_SHARE
            else VIDEO_SHARE * 100f + pct * (1f - VIDEO_SHARE)
            shown = maxOf(shown, overall.coerceAtMost(100f))
            if (stream == streams - 1 && raw >= 100f) processing = true
        }
        speedRegex.find(text)?.let { m ->
            // "2.50MiB/s" -> "2.50 MB/s"
            speed = m.groupValues[1].replace("iB/s", "B/s").replace(unitRegex, "$1 $2")
        }
        if (processing) speed = ""
        return shown
    }

    private companion object {
        const val VIDEO_SHARE = 0.85f
    }
}
