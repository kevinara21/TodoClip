package com.example.universalmediainstaller.core

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import com.example.universalmediainstaller.model.DownloadItem
import com.example.universalmediainstaller.model.DownloadSettings
import com.example.universalmediainstaller.model.DownloadStatus
import com.example.universalmediainstaller.model.Formats
import com.example.universalmediainstaller.model.MediaMode
import com.example.universalmediainstaller.model.Quality
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-memory download queue shared by the UI and [com.example.universalmediainstaller.download.DownloadService]. */
object DownloadRepository {
    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    /** Bumped every time a file lands in the library, so the library tab can refresh. */
    private val _completedCount = MutableStateFlow(0)
    val completedCount: StateFlow<Int> = _completedCount.asStateFlow()

    fun get(id: String): DownloadItem? = _items.value.firstOrNull { it.id == id }

    fun add(item: DownloadItem) = _items.update { it + item }

    fun update(id: String, transform: (DownloadItem) -> DownloadItem) = _items.update { list ->
        list.map { if (it.id == id) transform(it) else it }
    }

    fun remove(id: String) = _items.update { list -> list.filterNot { it.id == id } }

    fun clearFinished() = _items.update { list -> list.filterNot { it.status.isFinished } }

    fun nextQueued(): DownloadItem? = _items.value.firstOrNull { it.status == DownloadStatus.QUEUED }

    /** Takes the next queued item and marks it as downloading in one step, so two workers never get the same one. */
    @Synchronized
    fun claimNextQueued(): DownloadItem? {
        val next = nextQueued() ?: return null
        update(next.id) { it.copy(status = DownloadStatus.DOWNLOADING, errorMessage = "") }
        return get(next.id)
    }

    fun hasQueued() = _items.value.any { it.status == DownloadStatus.QUEUED }

    /** True while queued downloads wait for a WiFi connection. */
    val waitingForWifi = MutableStateFlow(false)

    fun markCompleted(id: String, uri: String, fileName: String, mime: String) {
        update(id) {
            it.copy(
                status = DownloadStatus.COMPLETED, progress = 100f, etaSeconds = 0,
                fileUri = uri, fileName = fileName, mimeType = mime, errorMessage = ""
            )
        }
        _completedCount.update { it + 1 }
    }

    fun notifyLibraryChanged() = _completedCount.update { it + 1 }
}

/** Activity log shown in Settings → "Registro de actividad". */
object AppLog {
    enum class Level(val tag: String) { INFO("INFO"), WARN("AVISO"), ERROR("ERROR"), OK("OK") }

    private const val MAX_LINES = 300
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun log(level: Level, message: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        _lines.update { (it + "[$ts] [${level.tag}] $message").takeLast(MAX_LINES) }
    }

    fun clear() = _lines.update { emptyList() }
}

/** Single place that initializes and updates the yt-dlp / FFmpeg engine. */
object Engine {
    sealed class State {
        object Initializing : State()
        object Ready : State()
        object Updating : State()
        data class Error(val message: String) : State()
    }

    private val _state = MutableStateFlow<State>(State.Initializing)
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var initialized = false

    /** Blocking; call from a background thread. Safe to call many times. */
    @Synchronized
    fun ensureInit(context: Context) {
        if (initialized) return
        try {
            YoutubeDL.getInstance().init(context.applicationContext)
            FFmpeg.getInstance().init(context.applicationContext)
            initialized = true
            _state.value = State.Ready
        } catch (e: Exception) {
            _state.value = State.Error(e.message ?: e.toString())
            throw e
        }
    }

    /** Blocking; returns a human readable result. */
    fun update(context: Context): String {
        ensureInit(context)
        _state.value = State.Updating
        return try {
            // Nightly builds get site fixes (YouTube especially) days before the stable release.
            val status = YoutubeDL.getInstance().updateYoutubeDL(context.applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
            AppSettings.markEngineUpdated(context)
            if (status.toString().contains("ALREADY", ignoreCase = true)) "El motor ya está actualizado."
            else "El motor se actualizó correctamente."
        } finally {
            _state.value = State.Ready
        }
    }

    fun version(context: Context): String =
        runCatching { YoutubeDL.getInstance().version(context.applicationContext) }.getOrNull() ?: "desconocida"
}

/** User preferences (SharedPreferences). */
object AppSettings {
    private const val PREFS = "umd_settings"
    private const val ONE_DAY_MS = 24L * 60 * 60 * 1000

    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"

    private fun prefs(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun theme(c: Context) = prefs(c).getString("theme", THEME_DARK) ?: THEME_DARK
    fun setTheme(c: Context, value: String) {
        prefs(c).edit().putString("theme", value).apply()
        applyTheme(c)
    }

    fun applyTheme(c: Context) {
        AppCompatDelegate.setDefaultNightMode(
            when (theme(c)) {
                THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    fun dynamicColors(c: Context) = prefs(c).getBoolean("dynamic_colors", false)
    fun setDynamicColors(c: Context, v: Boolean) = prefs(c).edit().putBoolean("dynamic_colors", v).apply()

    fun clipboardDetection(c: Context) = prefs(c).getBoolean("clipboard_detect", true)
    fun setClipboardDetection(c: Context, v: Boolean) = prefs(c).edit().putBoolean("clipboard_detect", v).apply()
    /** Play the sound of a link as soon as it is analyzed. */
    fun previewSound(c: Context) = prefs(c).getBoolean("preview_sound", true)
    fun setPreviewSound(c: Context, v: Boolean) = prefs(c).edit().putBoolean("preview_sound", v).apply()

    /** Send what the post said along with the file. */
    fun shareText(c: Context) = prefs(c).getBoolean("share_text", true)
    fun setShareText(c: Context, v: Boolean) = prefs(c).edit().putBoolean("share_text", v).apply()

    /** When the last copied text the app looked at was copied. */
    fun lastClipboardTime(c: Context) = prefs(c).getLong("clipboard_time", -1L)
    fun setLastClipboardTime(c: Context, v: Long) = prefs(c).edit().putLong("clipboard_time", v).apply()

    fun autoUpdateEngine(c: Context) = prefs(c).getBoolean("auto_update", true)
    fun setAutoUpdateEngine(c: Context, v: Boolean) = prefs(c).edit().putBoolean("auto_update", v).apply()

    fun engineUpdateDue(c: Context): Boolean =
        autoUpdateEngine(c) && System.currentTimeMillis() - prefs(c).getLong("last_update", 0) > ONE_DAY_MS

    /** How many downloads run at the same time (1–3). */
    fun maxParallel(c: Context) = prefs(c).getInt("max_parallel", 2).coerceIn(1, 3)
    fun setMaxParallel(c: Context, v: Int) = prefs(c).edit().putInt("max_parallel", v.coerceIn(1, 3)).apply()

    fun wifiOnly(c: Context) = prefs(c).getBoolean("wifi_only", false)
    fun setWifiOnly(c: Context, v: Boolean) = prefs(c).edit().putBoolean("wifi_only", v).apply()

    /** Save into Videos / Música / GIF / Imágenes subfolders. */
    fun organizeFolders(c: Context) = prefs(c).getBoolean("organize_folders", false)
    fun setOrganizeFolders(c: Context, v: Boolean) = prefs(c).edit().putBoolean("organize_folders", v).apply()

    /** Sharing a link to the app downloads it at once with the saved format, without opening the screen. */
    fun quickShare(c: Context) = prefs(c).getBoolean("quick_share", false)
    fun setQuickShare(c: Context, v: Boolean) = prefs(c).edit().putBoolean("quick_share", v).apply()

    fun markEngineUpdated(c: Context) =
        prefs(c).edit().putLong("last_update", System.currentTimeMillis()).apply()

    fun defaultSettings(c: Context): DownloadSettings {
        val p = prefs(c)
        val mode = runCatching { MediaMode.valueOf(p.getString("mode", null) ?: "") }.getOrDefault(MediaMode.VIDEO_AUDIO)
        val videoFormat = p.getString("video_format", "MP4")?.takeIf { it in Formats.VIDEO } ?: "MP4"
        val audioFormat = p.getString("audio_format", "MP3")?.takeIf { it in Formats.AUDIO } ?: "MP3"
        return DownloadSettings(
            mediaMode = mode,
            outputFormat = if (mode.isAudio) audioFormat else videoFormat,
            videoQuality = p.getString("quality", Quality.BEST)?.takeIf { it in Quality.ALL } ?: Quality.BEST,
            embedThumbnail = p.getBoolean("embed_thumb", true),
            embedMetadata = p.getBoolean("embed_meta", true),
            downloadSubtitles = p.getBoolean("subs", false),
            embedSubtitles = p.getBoolean("embed_subs", false),
            subtitleLanguage = p.getString("sub_lang", "es") ?: "es"
        )
    }

    fun defaultFormatFor(c: Context, mode: MediaMode): String =
        if (mode.isAudio) prefs(c).getString("audio_format", "MP3") ?: "MP3"
        else prefs(c).getString("video_format", "MP4") ?: "MP4"

    /** Remembers the last choices so the next download starts with them. */
    fun saveAsDefaults(c: Context, s: DownloadSettings) {
        prefs(c).edit().apply {
            putString("mode", s.mediaMode.name)
            putString(if (s.mediaMode.isAudio) "audio_format" else "video_format", s.outputFormat)
            putString("quality", s.videoQuality)
            putBoolean("embed_thumb", s.embedThumbnail)
            putBoolean("embed_meta", s.embedMetadata)
            putBoolean("subs", s.downloadSubtitles)
            putBoolean("embed_subs", s.embedSubtitles)
            putString("sub_lang", s.subtitleLanguage)
        }.apply()
    }
}

/** A link shared into the app (Share → TodoClip) waiting for the download screen. */
object SharedLinkBus {
    val pending = MutableStateFlow<String?>(null)
}
