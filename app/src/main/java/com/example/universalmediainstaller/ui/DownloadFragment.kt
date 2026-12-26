package com.example.universalmediainstaller.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import coil.imageLoader
import coil.load
import coil.request.ImageRequest
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.core.AppLog
import com.example.universalmediainstaller.core.AppSettings
import com.example.universalmediainstaller.core.CookieStore
import com.example.universalmediainstaller.core.Downloads
import com.example.universalmediainstaller.core.DownloadRepository
import com.example.universalmediainstaller.core.Engine
import com.example.universalmediainstaller.core.SharedLinkBus
import com.example.universalmediainstaller.databinding.FragmentDownloadBinding
import com.example.universalmediainstaller.download.DownloadService
import com.example.universalmediainstaller.gallery.GalleryDl
import com.example.universalmediainstaller.gallery.TikTokPhotos
import com.example.universalmediainstaller.model.DownloadItem
import com.example.universalmediainstaller.model.DownloadSettings
import com.example.universalmediainstaller.model.DownloadStatus
import com.example.universalmediainstaller.model.Formats
import com.example.universalmediainstaller.model.MediaInfo
import com.example.universalmediainstaller.model.MediaMode
import com.example.universalmediainstaller.model.Platform
import com.example.universalmediainstaller.model.Quality
import com.example.universalmediainstaller.player.PlayerActivity
import com.example.universalmediainstaller.player.PreviewStreams
import com.example.universalmediainstaller.player.SoundPreview
import com.example.universalmediainstaller.player.StreamSource
import com.example.universalmediainstaller.util.ErrorTranslator
import com.example.universalmediainstaller.util.FormatHelper
import com.example.universalmediainstaller.util.PlatformDetector
import com.example.universalmediainstaller.util.ProfilePhoto
import com.example.universalmediainstaller.util.SiteFallback
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.roundToInt

class DownloadFragment : Fragment() {

    private companion object {
        /** Quality slider positions, lowest on the left. */
        val QUALITY_STEPS = Quality.ALL.reversed()

        /** Video formats first, then audio. */
        val ALL_FORMATS = Formats.VIDEO + Formats.AUDIO

        const val SLIDE_MS = 2500L
        const val SLIDES_HEIGHT_DP = 320
    }

    private var _binding: FragmentDownloadBinding? = null
    private val b get() = _binding!!

    private lateinit var queueAdapter: QueueAdapter
    private var analyzeJob: Job? = null
    private var autoAnalyzeJob: Job? = null
    /** Last link we started analyzing, so typing or re-pasting the same link doesn't re-run it. */
    private var lastAnalyzedUrl: String? = null
    private var mediaInfo: MediaInfo? = null

    /** A playlist / channel / profile: what's in it, and its title. */
    private data class PlaylistEntry(val url: String, val title: String, val durationSec: Int)
    private var playlist: List<PlaylistEntry>? = null
    private var playlistTitle = ""

    /** Photos / carousel / story found by gallery-dl for the current link. */
    private var gallery: GalleryDl.Info? = null

    /** gallery-dl could not read the link; its message is already readable. */
    private class GalleryAnalyzeException(message: String) : Exception(message)

    private var mode = MediaMode.VIDEO_AUDIO
    private var quality = Quality.BEST
    private var format = "MP4"

    /** Sound of the analyzed link, and where it comes from. */
    private var soundPreview: SoundPreview? = null
    private var soundSources: List<StreamSource> = emptyList()

    /** Link the app pasted on its own; the field stays tinted while it still holds it. */
    private var autoPastedUrl: String? = null
    private var plainFieldColor = 0

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentDownloadBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        loadDefaults()
        setupInput()
        setupOptions()
        setupQueue()
        setupSound()
        observeState()
    }

    override fun onStop() {
        soundPreview?.stop()
        super.onStop()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        soundPreview?.stop()
        soundPreview = null
        _binding = null
    }

    // ------------------------------------------------------------------ setup

    private fun loadDefaults() {
        val d = AppSettings.defaultSettings(requireContext())
        // "Solo video" was removed from the screen; old saved choices fall back to video.
        mode = if (d.mediaMode.isAudio) MediaMode.AUDIO_ONLY else MediaMode.VIDEO_AUDIO
        quality = d.videoQuality
        format = d.outputFormat
        b.swThumb.isChecked = d.embedThumbnail
        b.swMetadata.isChecked = d.embedMetadata
        b.swSubs.isChecked = d.downloadSubtitles
        b.swEmbedSubs.isChecked = d.embedSubtitles
        b.subLang.setText(d.subtitleLanguage, false)
    }

    private fun setupInput() {
        plainFieldColor = b.urlInputLayout.boxBackgroundColor
        b.urlInputLayout.setEndIconOnClickListener { pasteFromClipboard() }
        b.urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) { analyze(); true } else false
        }
        // Analyze on its own as soon as the field holds a link (pasted or typed).
        b.urlInput.doAfterTextChanged { text ->
            b.urlInputLayout.error = null
            autoAnalyzeJob?.cancel()
            val raw = text?.toString()?.trim().orEmpty()
            tintField(raw.isNotEmpty() && raw == autoPastedUrl)
            if (raw.isEmpty()) {
                analyzeJob?.cancel()
                lastAnalyzedUrl = null
                mediaInfo = null
                playlist = null
                gallery = null
                clearSound()
                refreshDownloadButton()
                b.previewCard.isVisible = false
                return@doAfterTextChanged
            }
            val url = PlatformDetector.extractUrl(raw) ?: return@doAfterTextChanged
            if (url == lastAnalyzedUrl) return@doAfterTextChanged
            // Short wait so we don't analyze half-typed links on every keystroke.
            autoAnalyzeJob = viewLifecycleOwner.lifecycleScope.launch {
                delay(700)
                analyze()
            }
        }
        b.btnDownload.setOnClickListener {
            when {
                playlist != null -> showPlaylistDialog()
                gallery != null -> enqueueGallery()
                else -> enqueue()
            }
        }
        b.btnPhotos.setOnClickListener { enqueueGallery(photosOnly = true) }
        b.btnHistory.setOnClickListener { HistorySheet.show(this) }
        b.btnProfilePhoto.setOnClickListener {
            b.urlInput.setText(ProfilePhoto.linkFor(lastAnalyzedUrl ?: return@setOnClickListener) ?: return@setOnClickListener)
            analyze()
        }
        b.btnPlaylist.setOnClickListener {
            val listId = Uri.parse(lastAnalyzedUrl ?: return@setOnClickListener).getQueryParameter("list") ?: return@setOnClickListener
            b.urlInput.setText("https://www.youtube.com/playlist?list=$listId")
            analyze()
        }
    }

    /** The speaker on the preview: turns the sound on or off, and remembers it for the next links. */
    private fun setupSound() {
        soundPreview = SoundPreview(requireContext().applicationContext) { playing ->
            val button = _binding?.btnSound ?: return@SoundPreview
            button.setIconResource(if (playing) R.drawable.ic_volume else R.drawable.ic_volume_off)
            button.contentDescription = getString(if (playing) R.string.sound_off else R.string.sound_on)
        }
        b.btnSound.setOnClickListener {
            val preview = soundPreview ?: return@setOnClickListener
            val turnOn = !preview.isPlaying
            AppSettings.setPreviewSound(requireContext(), turnOn)
            if (turnOn) preview.play(soundSources) else preview.stop()
        }
    }

    private fun offerSound(sources: List<StreamSource>) {
        soundSources = sources
        b.btnSound.isVisible = sources.isNotEmpty()
        if (sources.isNotEmpty() && AppSettings.previewSound(requireContext()) && isResumed && !isHidden) soundPreview?.play(sources)
    }

    private var slidesJob: Job? = null
    private var slide = 0

    /** Shows the photos of a post whole and one after another, like the video will. A tap goes to the next. */
    private fun showSlides(photos: List<String>) {
        slidesJob?.cancel()
        slide = 0
        b.thumbnail.scaleType = ImageView.ScaleType.FIT_CENTER
        b.thumbnail.updateLayoutParams { height = (SLIDES_HEIGHT_DP * resources.displayMetrics.density).toInt() }
        fun show() {
            val before = b.thumbnail.drawable
            b.thumbnail.load(photos[slide]) {
                placeholder(before)
                error(before)
            }
            b.durationBadge.isVisible = photos.size > 1
            b.durationBadge.text = getString(R.string.slide_count, slide + 1, photos.size)
            // Ready by the time it is its turn.
            val ctx = requireContext()
            photos.getOrNull(slide + 1)?.let { ctx.imageLoader.enqueue(ImageRequest.Builder(ctx).data(it).size(b.thumbnail.width.coerceAtLeast(480)).build()) }
        }
        fun run(first: Boolean) {
            slidesJob?.cancel()
            slidesJob = viewLifecycleOwner.lifecycleScope.launch {
                if (!first) { slide = (slide + 1) % photos.size }
                show()
                while (photos.size > 1) {
                    delay(SLIDE_MS)
                    if (isHidden || !isResumed) continue
                    slide = (slide + 1) % photos.size
                    show()
                }
            }
        }
        run(true)
        if (photos.size > 1) b.thumbnail.setOnClickListener { run(false) }
    }

    private fun clearSlides() {
        slidesJob?.cancel()
        slidesJob = null
        b.thumbnail.setOnClickListener(null)
        b.thumbnail.isClickable = false
        b.thumbnail.scaleType = ImageView.ScaleType.CENTER_CROP
        b.thumbnail.updateLayoutParams { height = (190 * resources.displayMetrics.density).toInt() }
    }

    private fun clearSound() {
        clearSlides()
        soundPreview?.stop()
        soundSources = emptyList()
        b.btnSound.isVisible = false
    }

    private fun setupOptions() {
        // One menu: the format decides whether the download is video or audio.
        b.formatDropdown.setOptions(ALL_FORMATS.map { formatLabel(it) })
        b.formatDropdown.setOnItemClickListener { _, _, position, _ ->
            format = ALL_FORMATS[position]
            mode = if (format in Formats.AUDIO) MediaMode.AUDIO_ONLY else MediaMode.VIDEO_AUDIO
            refreshModeDependentOptions()
        }

        // Slider runs from lowest quality (left) to "Máxima" (right).
        val steps = QUALITY_STEPS
        b.qualitySlider.valueTo = (steps.size - 1).toFloat()
        b.qualitySlider.value = steps.indexOf(quality).coerceAtLeast(0).toFloat()
        b.qualitySlider.setLabelFormatter { value -> steps[value.toInt()] }
        b.qualityValue.text = quality
        b.qualitySlider.addOnChangeListener { _, value, _ ->
            quality = steps[value.toInt()]
            b.qualityValue.text = quality
        }

        refreshModeDependentOptions()

        b.btnMoreOptions.setOnClickListener {
            val show = !b.moreOptions.isVisible
            b.moreOptions.isVisible = show
            b.btnMoreOptions.setIconResource(if (show) R.drawable.ic_expand_less else R.drawable.ic_expand)
        }
        b.subLang.setOptions(Formats.SUB_LANGS)
        b.swSubs.setOnCheckedChangeListener { _, _ -> refreshModeDependentOptions() }

        // "Descargar solo una parte": range over the analyzed video's length.
        b.swSection.setOnCheckedChangeListener { _, checked ->
            b.sectionOptions.isVisible = checked
            if (checked) b.swChapters.isChecked = false
        }
        b.swChapters.setOnCheckedChangeListener { _, checked -> if (checked) b.swSection.isChecked = false }
        b.sectionSlider.values = listOf(0f, b.sectionSlider.valueTo) // a range needs two thumbs from the start
        b.sectionSlider.setLabelFormatter { FormatHelper.secondsToHuman(it.toLong()) }
        b.sectionSlider.addOnChangeListener { _, _, _ -> refreshSectionLabel() }
    }

    private fun formatLabel(f: String) = when {
        f == "GIF" -> getString(R.string.format_gif, f)
        f in Formats.AUDIO -> getString(R.string.format_audio, f)
        else -> getString(R.string.format_video, f)
    }

    private fun refreshModeDependentOptions() {
        val formats = if (mode.isAudio) Formats.AUDIO else Formats.VIDEO
        if (format !in formats) format = formats.first()
        b.formatDropdown.setText(formatLabel(format), false)
        val isGif = format == "GIF"
        b.qualitySection.isVisible = !mode.isAudio
        b.swSubs.isVisible = !mode.isAudio && !isGif
        b.subsOptions.isVisible = !mode.isAudio && !isGif && b.swSubs.isChecked
        b.swThumb.isVisible = Formats.supportsThumbnail(format)
        b.swChapters.isVisible = !isGif
    }

    private fun refreshSectionLabel() {
        val v = b.sectionSlider.values
        b.sectionValue.text = getString(
            R.string.convert_trim_value,
            FormatHelper.secondsToHuman(v[0].toLong()),
            FormatHelper.secondsToHuman(v[1].toLong()),
            FormatHelper.secondsToHuman((v[1] - v[0]).toLong())
        )
    }

    /** Shows the part slider only when we know how long the video is. */
    private fun setupSection(durationSec: Int) {
        val usable = durationSec >= 5
        b.swSection.isVisible = usable
        if (!usable) {
            b.swSection.isChecked = false
            b.sectionOptions.isVisible = false
            return
        }
        b.sectionSlider.valueFrom = 0f
        b.sectionSlider.valueTo = durationSec.toFloat()
        b.sectionSlider.values = listOf(0f, durationSec.toFloat())
        refreshSectionLabel()
    }

    private fun refreshDownloadButton() {
        val list = playlist
        val g = gallery
        b.btnDownload.text = when {
            list != null -> getString(R.string.playlist_choose, list.size)
            g != null && isSlideshow(g) -> getString(R.string.slideshow_download)
            g != null -> getString(R.string.gallery_download, g.urls.size)
            else -> getString(R.string.download)
        }
        b.btnPhotos.isVisible = g != null && isSlideshow(g)
        // Photos are saved as they are: no format or quality to choose.
        b.optionsCard.isVisible = g == null
    }

    private fun setupQueue() {
        queueAdapter = QueueAdapter { item, action -> onQueueAction(item, action) }
        b.queueList.layoutManager = LinearLayoutManager(requireContext())
        b.queueList.adapter = queueAdapter
        b.queueList.itemAnimator?.changeDuration = 0 // no flicker on every progress tick
        b.btnClearFinished.setOnClickListener { DownloadRepository.clearFinished() }
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadRepository.items.collect { items ->
                        queueAdapter.submitList(items.asReversed())
                        b.queueEmpty.isVisible = items.isEmpty()
                        b.btnClearFinished.isVisible = items.any { it.status.isFinished }
                    }
                }
                launch {
                    DownloadRepository.waitingForWifi.collect { b.wifiWaiting.isVisible = it }
                }
                launch {
                    Engine.state.collect { state ->
                        b.engineStatus.text = when (state) {
                            Engine.State.Initializing -> getString(R.string.engine_starting)
                            Engine.State.Ready -> getString(R.string.engine_ready)
                            Engine.State.Updating -> getString(R.string.engine_updating)
                            is Engine.State.Error -> getString(R.string.engine_error)
                        }
                    }
                }
                launch {
                    SharedLinkBus.pending.collect { url ->
                        if (url != null) {
                            SharedLinkBus.pending.value = null
                            b.urlInput.setText(url)
                            analyze()
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ clipboard

    private val clipboard get() = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private fun readClipboardUrl(): String? {
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(requireContext())
        return PlatformDetector.extractUrl(text?.toString())
    }

    private fun pasteFromClipboard() {
        val url = readClipboardUrl()
        if (url == null) {
            Snackbar.make(b.root, R.string.clipboard_empty, Snackbar.LENGTH_SHORT).show()
            return
        }
        b.urlInput.setText(url)
        analyze()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) soundPreview?.stop() else checkClipboardForLink()
    }

    /**
     * Pastes a newly copied link on its own and tints the field. Called when the screen gains
     * focus (the only moment Android 10+ allows reading the clipboard). Each copy is used once,
     * told apart by its time, which can be read without Android's "pasted from clipboard" notice.
     */
    fun checkClipboardForLink() {
        if (_binding == null || !AppSettings.clipboardDetection(requireContext())) return
        val ctx = requireContext()
        val copiedAt = runCatching { clipboard.primaryClipDescription }.getOrNull()?.timestamp ?: return
        if (copiedAt == AppSettings.lastClipboardTime(ctx)) return
        val url = runCatching { readClipboardUrl() }.getOrNull()
        AppSettings.setLastClipboardTime(ctx, copiedAt)
        if (url == null || url == b.urlInput.text?.toString()?.trim()) return
        autoPastedUrl = url
        b.urlInput.setText(url)
        analyze()
    }

    private fun tintField(on: Boolean) {
        b.urlInputLayout.boxBackgroundColor =
            if (on) MaterialColors.getColor(b.urlInputLayout, com.google.android.material.R.attr.colorPrimaryContainer)
            else plainFieldColor
    }

    // ------------------------------------------------------------------ analyze

    private fun currentUrl(): String? {
        val raw = b.urlInput.text?.toString()?.trim().orEmpty()
        val url = PlatformDetector.extractUrl(raw)
        if (url == null) {
            b.urlInputLayout.error = getString(R.string.error_invalid_url)
            return null
        }
        if (url != raw) b.urlInput.setText(url)
        return url
    }

    private fun analyze() {
        val url = currentUrl() ?: return
        hideKeyboard()
        autoAnalyzeJob?.cancel()
        analyzeJob?.cancel()
        lastAnalyzedUrl = url
        playlist = null
        gallery = null
        clearSound()
        refreshDownloadButton()
        setupSection(0)
        b.btnPlaylist.isVisible = false
        // Offered at once: listing a whole profile can take a while or need a session.
        b.btnProfilePhoto.isVisible = ProfilePhoto.linkFor(url) != null
        b.previewCard.isVisible = true
        b.analyzeProgress.isVisible = true
        b.thumbnail.setImageDrawable(null)
        b.thumbnail.isVisible = true
        b.durationBadge.isVisible = false
        b.infoTitle.text = getString(R.string.analyzing)
        b.infoSubtitle.text = PlatformDetector.detect(url).label
        b.infoDetails.text = ""

        analyzeJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val appContext = requireContext().applicationContext
                val photoPost = PlatformDetector.detect(url) == Platform.TIKTOK &&
                    withContext(Dispatchers.IO) { TikTokPhotos.isPhotoPost(url) }
                if (photoPost || GalleryDl.prefers(url)) {
                    showGallery(url, withContext(Dispatchers.IO) { analyzeGallery(appContext, url) })
                    return@launch
                }
                if (isCollectionUrl(url)) {
                    val (title, entries) = withContext(Dispatchers.IO) { extractPlaylist(appContext, url) }
                    if (entries.isNotEmpty()) {
                        playlist = entries
                        playlistTitle = title
                        mediaInfo = null
                        if (_binding != null) renderPlaylist(title, entries)
                        AppLog.log(AppLog.Level.OK, "Playlist analizada: $title (${entries.size})")
                        return@launch
                    }
                }
                val info = try {
                    withContext(Dispatchers.IO) { extractMediaInfo(appContext, url) }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    // No video here (a photo tweet, a Reddit gallery, an image pin…): try the image downloader.
                    val g = withContext(Dispatchers.IO) { runCatching { GalleryDl.analyze(appContext, url) }.getOrNull() }
                    if (g != null) {
                        showGallery(url, g)
                        return@launch
                    }
                    throw e
                }
                mediaInfo = info
                if (_binding != null) renderMediaInfo(info)
                AppLog.log(AppLog.Level.OK, "Analizado: ${info.title}")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val friendly = if (e is GalleryAnalyzeException) e.message.orEmpty() else ErrorTranslator.translate(e)
                mediaInfo = null
                b.thumbnail.isVisible = false
                b.infoTitle.text = getString(R.string.analyze_failed)
                b.infoDetails.text = friendly
                AppLog.log(AppLog.Level.ERROR, "No se pudo analizar $url: $friendly")
            } finally {
                _binding?.let {
                    it.analyzeProgress.isVisible = false
                }
            }
        }
    }

    private fun extractMediaInfo(appContext: Context, url: String): MediaInfo {
        Engine.ensureInit(appContext)
        val platform = PlatformDetector.detect(url)
        val cookies = CookieStore.fileFor(appContext, platform)
        fun ask(extra: List<Pair<String, String>>) = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--dump-json")
            addOption("--paths", "temp:" + appContext.cacheDir.absolutePath)
            // The same choice "Máxima" makes, so the size shown is the one that will be saved.
            if (platform == Platform.TIKTOK) addOption("-S", "res,vcodec:h264,acodec:m4a")
            cookies?.let { addOption("--cookies", it.absolutePath) }
            extra.forEach { (k, v) -> addOption(k, v) }
        }.let { YoutubeDL.getInstance().execute(it).out }
        val out = try {
            ask(emptyList())
        } catch (e: Exception) {
            // Sites like X sometimes reject the normal method; try their alternative once.
            val fallback = SiteFallback.optionsFor(platform) ?: throw e
            AppLog.log(AppLog.Level.WARN, "Reintentando ${platform.label} con el método alternativo…")
            ask(fallback)
        }
        // A post with several videos prints one line each; the first is the one shown.
        val info = JSONObject(out.lineSequence().firstOrNull { it.startsWith("{") } ?: throw IllegalStateException(getString(R.string.analyze_failed)))
        fun text(key: String) = if (info.isNull(key)) "" else info.optString(key)
        fun number(key: String) = info.optDouble(key).takeIf { !it.isNaN() && it > 0 }
        return MediaInfo(
            url = url,
            platform = platform,
            title = text("title").ifBlank { url },
            uploader = text("uploader"),
            durationSeconds = number("duration")?.toInt() ?: 0,
            thumbnailUrl = text("thumbnail"),
            width = info.optInt("width"),
            height = info.optInt("height"),
            viewCount = number("view_count")?.toLong(),
            estimatedFilesize = (number("filesize") ?: number("filesize_approx"))?.toLong(),
            codec = when {
                Regex("^(h264|avc)").containsMatchIn(text("vcodec")) -> "H.264"
                Regex("^(h265|hevc|hvc|hev|bytevc1)").containsMatchIn(text("vcodec")) -> "H.265"
                else -> ""
            },
            videoKbps = (number("vbr") ?: number("tbr"))?.roundToInt() ?: 0,
            sound = PreviewStreams.from(info, soundTrackIsMusic = platform == Platform.TIKTOK)
        )
    }

    private fun renderMediaInfo(info: MediaInfo) {
        b.infoTitle.text = info.title
        b.infoSubtitle.text = listOf(info.platform.label, info.uploader).filter { it.isNotBlank() }.joinToString(" · ")
        b.infoDetails.text = buildList {
            if (info.platform == Platform.TIKTOK && info.height > 0) {
                add("${info.width}×${info.height}")
                if (info.codec.isNotEmpty()) add(info.codec)
                if (info.videoKbps > 0) add("${info.videoKbps} kbps")
            } else if (info.height > 0) add("${info.height}p")
            info.estimatedFilesize?.let { add("≈ " + FormatHelper.bytesToHuman(it)) }
            info.viewCount?.let { add(getString(R.string.views, java.text.NumberFormat.getInstance().format(it))) }
        }.joinToString(" · ") + if (info.platform == Platform.TIKTOK && minOf(info.width, info.height) in 1 until 1080) {
            "\n" + getString(R.string.tiktok_low_res)
        } else ""
        offerSound(info.sound)
        if (info.durationSeconds > 0) {
            b.durationBadge.text = FormatHelper.secondsToHuman(info.durationSeconds.toLong())
            b.durationBadge.isVisible = true
        }
        if (info.thumbnailUrl.isNotBlank()) b.thumbnail.load(info.thumbnailUrl) { crossfade(true) }
        setupSection(info.durationSeconds)
        // A video opened from inside a YouTube playlist: offer the whole list.
        b.btnPlaylist.isVisible = Uri.parse(info.url).getQueryParameter("list") != null
    }

    // ------------------------------------------------------------------ photos & galleries

    private fun analyzeGallery(appContext: Context, url: String): GalleryDl.Info = try {
        GalleryDl.analyze(appContext, url)
    } catch (e: IllegalStateException) {
        throw GalleryAnalyzeException(e.message ?: getString(R.string.analyze_failed))
    }

    private fun showGallery(url: String, info: GalleryDl.Info) {
        gallery = info
        mediaInfo = null
        AppLog.log(AppLog.Level.OK, "Analizado: ${info.urls.size} archivos en $url")
        if (_binding == null) return
        b.infoTitle.text = galleryTitle(url, info)
        b.infoSubtitle.text = PlatformDetector.detect(url).label
        b.infoDetails.text = getString(
            if (!isSlideshow(info)) R.string.gallery_details
            else if (PlatformDetector.detect(url) == Platform.INSTAGRAM) R.string.slideshow_details_instagram else R.string.slideshow_details
        )
        val thumb = info.firstImage
        b.thumbnail.isVisible = thumb != null
        if (thumb != null) showSlides(info.pictures)
        setupSection(0)
        refreshDownloadButton()
        // A photo post brings its song.
        offerSound(if (isSlideshow(info)) listOfNotNull(info.song).map { StreamSource(it) } else emptyList())
    }

    private fun isSlideshow(g: GalleryDl.Info) =
        g.isSlideshow && PlatformDetector.detect(lastAnalyzedUrl.orEmpty()) in setOf(Platform.TIKTOK, Platform.INSTAGRAM)

    /** e.g. "3 fotos y 1 video" (or "300+ archivos" when the list was cut). */
    private fun galleryTitle(url: String, info: GalleryDl.Info): String {
        val parts = buildList {
            if (info.images > 0) add(resources.getQuantityString(R.plurals.gallery_photos, info.images, info.images))
            if (info.videos > 0) add(resources.getQuantityString(R.plurals.gallery_videos, info.videos, info.videos))
        }
        val what = parts.joinToString(" y ").ifBlank { getString(R.string.gallery_files, info.urls.size) }
        val kind = when {
            ProfilePhoto.isPhotoLink(url) -> getString(R.string.profile_photo)
            url.contains("/stories/") -> getString(R.string.gallery_story)
            url.contains("/s/") || url.contains("/highlights/") -> getString(R.string.gallery_highlight)
            else -> null
        }
        return listOfNotNull(kind, what).joinToString(" · ") + if (info.urls.size >= 300) "+" else ""
    }

    private fun enqueueGallery(photosOnly: Boolean = false) {
        val url = currentUrl() ?: return
        val g = gallery ?: return
        val settings = AppSettings.defaultSettings(requireContext()).copy(
            gallery = true, galleryCount = if (photosOnly) g.images else g.urls.size, photosOnly = photosOnly
        )
        val platform = PlatformDetector.detect(url)
        val added = Downloads.enqueue(
            requireContext().applicationContext, url, settings,
            title = "${platform.label} · ${galleryTitle(url, g)}",
            thumbnailUrl = g.firstImage.orEmpty(),
            platform = platform
        )
        if (!added) {
            Snackbar.make(b.root, R.string.already_queued, Snackbar.LENGTH_SHORT).show()
            return
        }
        clearAfterEnqueue()
        Snackbar.make(b.root, R.string.added_to_queue, Snackbar.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ playlists

    /** Links that point to many videos: playlists, channels, profiles, albums. */
    private fun isCollectionUrl(url: String): Boolean {
        val u = Uri.parse(url)
        val host = u.host.orEmpty()
        val path = u.path.orEmpty()
        return when {
            host.contains("youtube.com") || host.contains("youtu.be") ->
                path.startsWith("/playlist") || path.startsWith("/@") || path.startsWith("/channel/") ||
                    path.startsWith("/c/") || path.startsWith("/user/") ||
                    (u.getQueryParameter("list") != null && u.getQueryParameter("v") == null)
            host.contains("soundcloud.com") -> path.contains("/sets/") || path.trim('/').count { it == '/' } == 0
            host.contains("tiktok.com") -> path.startsWith("/@") && !path.contains("/video/")
            host.contains("vimeo.com") -> path.contains("/showcase/") || path.contains("/album/") || path.contains("/channels/")
            host.contains("bandcamp.com") -> path.contains("/album/")
            else -> false
        }
    }

    private fun extractPlaylist(appContext: Context, url: String): Pair<String, List<PlaylistEntry>> {
        Engine.ensureInit(appContext)
        val request = YoutubeDLRequest(url).apply {
            addOption("--flat-playlist")
            addOption("-J")
            addOption("--playlist-end", "300")
            CookieStore.fileFor(appContext, PlatformDetector.detect(url))?.let { addOption("--cookies", it.absolutePath) }
        }
        val json = JSONObject(YoutubeDL.getInstance().execute(request).out)
        val entries = json.optJSONArray("entries") ?: return "" to emptyList()
        val list = (0 until entries.length()).mapNotNull { i ->
            val e = entries.optJSONObject(i) ?: return@mapNotNull null
            val id = e.optString("id")
            val entryUrl = e.optString("url").takeIf { it.startsWith("http") }
                ?: e.optString("webpage_url").takeIf { it.startsWith("http") }
                ?: if (id.isNotBlank() && url.contains("youtu")) "https://www.youtube.com/watch?v=$id" else return@mapNotNull null
            PlaylistEntry(entryUrl, e.optString("title").ifBlank { entryUrl }, e.optDouble("duration", 0.0).roundToInt())
        }
        return json.optString("title").ifBlank { url } to list
    }

    private fun renderPlaylist(title: String, entries: List<PlaylistEntry>) {
        b.infoTitle.text = title
        b.infoSubtitle.text = getString(R.string.playlist_count, entries.size)
        val total = entries.sumOf { it.durationSec }
        b.infoDetails.text = if (total > 0) getString(R.string.playlist_total, FormatHelper.secondsToHuman(total.toLong())) else ""
        b.thumbnail.isVisible = false
        refreshDownloadButton()
    }

    private fun showPlaylistDialog() {
        val list = playlist ?: return
        val checked = BooleanArray(list.size) { true }
        val labels = list.map { e ->
            if (e.durationSec > 0) "${e.title}  ·  ${FormatHelper.secondsToHuman(e.durationSec.toLong())}" else e.title
        }.toTypedArray()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(playlistTitle)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.download) { _, _ ->
                val settings = collectSettings().copy(sectionStart = -1, sectionEnd = -1)
                AppSettings.saveAsDefaults(requireContext(), settings)
                val count = list.filterIndexed { i, _ -> checked[i] }.count { e ->
                    Downloads.enqueue(requireContext().applicationContext, e.url, settings, e.title)
                }
                clearAfterEnqueue()
                Snackbar.make(b.root, getString(R.string.playlist_added, count), Snackbar.LENGTH_SHORT).show()
            }
            .show()
    }

    // ------------------------------------------------------------------ enqueue

    private fun collectSettings(): DownloadSettings {
        val v = b.sectionSlider.values
        val useSection = b.swSection.isVisible && b.swSection.isChecked &&
            (v[0] > 0.5f || v[1] < b.sectionSlider.valueTo - 0.5f)
        return DownloadSettings(
            mediaMode = mode,
            outputFormat = format,
            videoQuality = quality,
            embedThumbnail = b.swThumb.isChecked,
            embedMetadata = b.swMetadata.isChecked,
            downloadSubtitles = b.swSubs.isChecked,
            embedSubtitles = b.swEmbedSubs.isChecked,
            subtitleLanguage = b.subLang.text?.toString()?.takeIf { it.isNotBlank() } ?: "es",
            sectionStart = if (useSection) v[0].toInt() else -1,
            sectionEnd = if (useSection) v[1].roundToInt() else -1,
            splitChapters = b.swChapters.isVisible && b.swChapters.isChecked
        )
    }

    private fun enqueue() {
        val url = currentUrl() ?: return
        val settings = collectSettings()
        val info = mediaInfo?.takeIf { it.url == url }
        val added = Downloads.enqueue(
            requireContext().applicationContext, url, settings,
            title = info?.title ?: url,
            thumbnailUrl = info?.thumbnailUrl ?: "",
            platform = info?.platform ?: PlatformDetector.detect(url)
        )
        if (!added) {
            Snackbar.make(b.root, R.string.already_queued, Snackbar.LENGTH_SHORT).show()
            return
        }
        AppSettings.saveAsDefaults(requireContext(), settings)
        clearAfterEnqueue()
        Snackbar.make(b.root, R.string.added_to_queue, Snackbar.LENGTH_SHORT).show()
    }

    /** Ready for the next link. */
    private fun clearAfterEnqueue() {
        analyzeJob?.cancel()
        mediaInfo = null
        playlist = null
        gallery = null
        clearSound()
        b.urlInput.setText("")
        b.previewCard.isVisible = false
        b.swSection.isChecked = false
        refreshDownloadButton()
        hideKeyboard()
    }

    /** Puts a link in the field and analyzes it (used by the history). */
    fun loadLink(url: String) {
        if (_binding == null) return
        b.urlInput.setText(url)
        analyze()
    }

    // ------------------------------------------------------------------ queue actions

    private fun onQueueAction(item: DownloadItem, action: QueueAction) {
        val ctx = requireContext()
        when (action) {
            QueueAction.PAUSE -> DownloadService.pause(ctx, item.id)
            QueueAction.CANCEL -> DownloadService.cancel(ctx, item.id)
            QueueAction.RESUME, QueueAction.RETRY -> {
                DownloadRepository.update(item.id) {
                    it.copy(
                        status = DownloadStatus.QUEUED,
                        progress = if (action == QueueAction.RETRY) 0f else it.progress,
                        errorMessage = ""
                    )
                }
                DownloadService.processQueue(ctx)
            }
            QueueAction.OPEN -> openFile(item)
            QueueAction.SHARE -> if (item.fileUri.isNotBlank()) ShareSheet.show(ctx, Uri.parse(item.fileUri), item.mimeType)
            QueueAction.REMOVE -> DownloadRepository.remove(item.id)
        }
    }

    private fun openFile(item: DownloadItem) {
        if (item.fileUri.isBlank()) return
        startActivity(PlayerActivity.view(requireContext(), Uri.parse(item.fileUri), item.fileName, item.mimeType))
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(b.urlInput.windowToken, 0)
        b.urlInput.clearFocus()
    }
}
