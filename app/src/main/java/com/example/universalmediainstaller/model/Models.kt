package com.example.universalmediainstaller.model

import com.example.universalmediainstaller.player.StreamSource

enum class Platform(val label: String) {
    YOUTUBE("YouTube"),
    YOUTUBE_SHORTS("YouTube Shorts"),
    TIKTOK("TikTok"),
    INSTAGRAM("Instagram"),
    FACEBOOK("Facebook"),
    PINTEREST("Pinterest"),
    TWITTER("X / Twitter"),
    REDDIT("Reddit"),
    VIMEO("Vimeo"),
    TWITCH("Twitch"),
    DAILYMOTION("Dailymotion"),
    SOUNDCLOUD("SoundCloud"),
    BILIBILI("Bilibili"),
    THREADS("Threads"),
    SNAPCHAT("Snapchat"),
    UNKNOWN("Web")
}

enum class MediaMode(val label: String) {
    VIDEO_AUDIO("Video"),
    AUDIO_ONLY("Solo audio"),
    VIDEO_ONLY("Solo video");

    val isAudio get() = this == AUDIO_ONLY
}

enum class DownloadStatus(val label: String) {
    QUEUED("En cola"),
    DOWNLOADING("Descargando"),
    PROCESSING("Procesando"),
    PAUSED("En pausa"),
    COMPLETED("Completado"),
    FAILED("Error"),
    CANCELED("Cancelado");

    val isActive get() = this == DOWNLOADING || this == PROCESSING
    val isFinished get() = this == COMPLETED || this == FAILED || this == CANCELED
}

data class MediaInfo(
    val url: String,
    val platform: Platform = Platform.UNKNOWN,
    val title: String = "",
    val uploader: String = "",
    val durationSeconds: Int = 0,
    val thumbnailUrl: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val viewCount: Long? = null,
    val estimatedFilesize: Long? = null,
    /** Of the version that "Máxima" downloads, e.g. "H.265". */
    val codec: String = "",
    val videoKbps: Int = 0,
    /** Streams whose sound can be played right away, best first. */
    val sound: List<StreamSource> = emptyList()
)

data class DownloadSettings(
    val mediaMode: MediaMode = MediaMode.VIDEO_AUDIO,
    val outputFormat: String = "MP4",
    val videoQuality: String = Quality.BEST,
    val embedThumbnail: Boolean = true,
    val embedMetadata: Boolean = true,
    val downloadSubtitles: Boolean = false,
    val embedSubtitles: Boolean = false,
    val subtitleLanguage: String = "es",
    /** Only download this part (seconds); -1 means the whole video. */
    val sectionStart: Int = -1,
    val sectionEnd: Int = -1,
    /** Save one file per chapter when the video has chapters. */
    val splitChapters: Boolean = false,
    /** Photos / carousels / stories: downloaded with gallery-dl as they are, no format choice. */
    val gallery: Boolean = false,
    /** How many files the analysis found, for the progress bar (0 = unknown). */
    val galleryCount: Int = 0,
    /** Of a photo post with music, only the pictures. */
    val photosOnly: Boolean = false
) {
    val hasSection get() = sectionStart >= 0 && sectionEnd > sectionStart
}

data class DownloadItem(
    val id: String,
    val url: String,
    val settings: DownloadSettings,
    val title: String,
    val thumbnailUrl: String = "",
    val platform: Platform = Platform.UNKNOWN,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val progress: Float = 0f,
    val etaSeconds: Long = 0,
    /** Human readable download speed, e.g. "2.5 MB/s"; empty when unknown. */
    val speed: String = "",
    val fileUri: String = "",
    val fileName: String = "",
    val mimeType: String = "",
    val errorMessage: String = ""
)

object Quality {
    const val BEST = "Máxima"
    val ALL = listOf(BEST, "2160p", "1440p", "1080p", "720p", "480p", "360p", "240p", "144p")

    /** yt-dlp format filter for the chosen quality, e.g. "[height<=1080]". */
    fun heightFilter(quality: String): String {
        val h = quality.removeSuffix("p").toIntOrNull() ?: return ""
        return "[height<=$h]"
    }

    /** yt-dlp sort field: the largest resolution up to the chosen one, e.g. "res:1080". */
    fun resolutionSort(quality: String): String {
        val h = quality.removeSuffix("p").toIntOrNull() ?: return "res"
        return "res:$h"
    }
}

object Formats {
    val VIDEO = listOf("MP4", "MKV", "WEBM", "MOV", "GIF")
    val AUDIO = listOf("MP3", "M4A", "AAC", "FLAC", "WAV", "OGG", "OPUS")
    val SUB_LANGS = listOf("es", "en", "pt", "fr", "de", "it", "ru", "ja", "ko", "zh", "ar")

    /** Containers where yt-dlp can embed a cover image. */
    fun supportsThumbnail(format: String) =
        format.uppercase() in setOf("MP4", "MKV", "MOV", "MP3", "M4A", "FLAC", "OGG", "OPUS")

    /** Containers where yt-dlp can embed subtitles. */
    fun supportsSubtitles(format: String) = format.uppercase() in setOf("MP4", "MKV", "WEBM")
}
