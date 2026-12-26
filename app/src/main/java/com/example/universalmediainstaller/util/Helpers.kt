package com.example.universalmediainstaller.util

import android.webkit.MimeTypeMap
import com.example.universalmediainstaller.model.Platform
import java.util.Locale
import java.util.regex.Pattern

object PlatformDetector {
    private val patterns = linkedMapOf(
        Platform.YOUTUBE_SHORTS to Pattern.compile("youtube\\.com/shorts/", Pattern.CASE_INSENSITIVE),
        Platform.YOUTUBE to Pattern.compile("(youtube\\.com|youtu\\.be)", Pattern.CASE_INSENSITIVE),
        Platform.TIKTOK to Pattern.compile("tiktok\\.com", Pattern.CASE_INSENSITIVE),
        Platform.INSTAGRAM to Pattern.compile("instagram\\.com", Pattern.CASE_INSENSITIVE),
        Platform.FACEBOOK to Pattern.compile("(facebook\\.com|fb\\.watch)", Pattern.CASE_INSENSITIVE),
        Platform.PINTEREST to Pattern.compile("(pinterest\\.[a-z.]{2,6}|pin\\.it)", Pattern.CASE_INSENSITIVE),
        Platform.TWITTER to Pattern.compile("(twitter\\.com|//x\\.com|\\.x\\.com)", Pattern.CASE_INSENSITIVE),
        Platform.REDDIT to Pattern.compile("(reddit\\.com|redd\\.it)", Pattern.CASE_INSENSITIVE),
        Platform.VIMEO to Pattern.compile("vimeo\\.com", Pattern.CASE_INSENSITIVE),
        Platform.TWITCH to Pattern.compile("twitch\\.tv", Pattern.CASE_INSENSITIVE),
        Platform.DAILYMOTION to Pattern.compile("(dailymotion\\.com|dai\\.ly)", Pattern.CASE_INSENSITIVE),
        Platform.SOUNDCLOUD to Pattern.compile("soundcloud\\.com", Pattern.CASE_INSENSITIVE),
        Platform.BILIBILI to Pattern.compile("(bilibili\\.(com|tv)|b23\\.tv)", Pattern.CASE_INSENSITIVE),
        Platform.THREADS to Pattern.compile("threads\\.(net|com)", Pattern.CASE_INSENSITIVE),
        Platform.SNAPCHAT to Pattern.compile("snapchat\\.com", Pattern.CASE_INSENSITIVE)
    )
    private val urlInText = Pattern.compile("https?://[^\\s<>\"']+", Pattern.CASE_INSENSITIVE)

    fun detect(url: String): Platform {
        for ((platform, pattern) in patterns) {
            if (pattern.matcher(url).find()) return platform
        }
        return Platform.UNKNOWN
    }

    /** Pulls the first http(s) link out of arbitrary text (apps often share "Look at this! https://…"). */
    fun extractUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = urlInText.matcher(text)
        return if (m.find()) m.group().trimEnd('.', ',', ')', ']') else null
    }

    fun isValidUrl(url: String): Boolean = extractUrl(url) == url.trim()
}

/** Profile links whose photo gallery-dl can fetch. */
object ProfilePhoto {
    private val instagram = Regex("""^https?://(?:www\.|m\.)?instagram\.com/([\w.]+)/?(?:[?#].*)?$""", RegexOption.IGNORE_CASE)
    private val tiktok = Regex("""^https?://(?:www\.|m\.)?tiktok\.com/@([\w.-]+)/?(?:[?#].*)?$""", RegexOption.IGNORE_CASE)
    private val x = Regex("""^https?://(?:www\.|mobile\.|m\.)?(?:x|twitter)\.com/(\w+)/?(?:[?#].*)?$""", RegexOption.IGNORE_CASE)
    private val photo = Regex("""(instagram\.com/[\w.]+/avatar|tiktok\.com/@[\w.-]+/avatar|//x\.com/\w+/photo)/?$""", RegexOption.IGNORE_CASE)

    /** Pages that look like a user name but are not one. */
    private val reserved = setOf(
        "explore", "reels", "reel", "stories", "direct", "accounts", "p", "tv", "about", "home", "search",
        "notifications", "messages", "settings", "i", "login", "compose", "hashtag"
    )

    /** The photo's link for a profile link, or null when [url] is something else. */
    fun linkFor(url: String): String? {
        fun user(r: Regex) = r.find(url)?.groupValues?.get(1)?.takeIf { it.lowercase() !in reserved }
        user(instagram)?.let { return "https://www.instagram.com/$it/avatar/" }
        user(tiktok)?.let { return "https://www.tiktok.com/@$it/avatar" }
        user(x)?.let { return "https://x.com/$it/photo" }
        return null
    }

    fun isPhotoLink(url: String) = photo.containsMatchIn(url)
}

/**
 * Alternative yt-dlp settings to try when a site rejects the normal method.
 * X often blocks its regular API for logged-out users (HTTP 403), while the
 * "syndication" API used by embedded tweets still serves public videos.
 */
object SiteFallback {
    fun optionsFor(platform: Platform): List<Pair<String, String>>? = when (platform) {
        Platform.TWITTER -> listOf("--extractor-args" to "twitter:api=syndication")
        else -> null
    }
}

object FormatHelper {
    fun bytesToHuman(bytes: Long?): String {
        if (bytes == null || bytes <= 0) return "—"
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var size = bytes.toDouble()
        for (unit in units) {
            if (size < 1024.0) return String.format(Locale.US, if (unit == "B") "%.0f %s" else "%.1f %s", size, unit)
            size /= 1024.0
        }
        return String.format(Locale.US, "%.1f PB", size)
    }

    /** With thousandths, for precise cuts: "1:04.250". */
    fun preciseTime(ms: Long): String =
        secondsToHuman(ms / 1000) + String.format(Locale.US, ".%03d", ms % 1000)

    fun secondsToHuman(seconds: Long): String {
        if (seconds < 0) return "—"
        val hrs = seconds / 3600
        val mins = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hrs > 0) String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        else String.format(Locale.US, "%d:%02d", mins, secs)
    }

    fun mimeTypeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "wav" -> "audio/x-wav"
            "ogg" -> "audio/ogg"
            "opus" -> "audio/opus"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }
}

object ErrorTranslator {
    private val rules = listOf(
        "private video" to "Este video es privado y no se puede descargar.",
        "removed|no longer available|deleted" to "Este contenido fue eliminado o ya no está disponible.",
        "not available in your country|geo.?restrict" to "Este contenido está bloqueado en su región.",
        "unsupported url" to "Esta página no es compatible.",
        "invalid url" to "El enlace no es válido.",
        "HTTP Error 403" to "El servidor denegó el acceso (403). Actualice el motor en Ajustes e inténtelo de nuevo.",
        "HTTP Error 404" to "No se encontró el contenido (404).",
        "HTTP Error 429|rate.?limit" to "La plataforma limitó las descargas. Espere unos minutos.",
        "timed? ?out" to "La conexión tardó demasiado. Compruebe su conexión a internet.",
        "Connection (aborted|reset|refused)|Unable to resolve host|network is unreachable" to "Sin conexión. Compruebe su conexión a internet.",
        "No space left|disk full" to "No hay espacio suficiente en el teléfono.",
        "Permission denied" to "Permiso denegado al guardar el archivo.",
        "Sign in to confirm|login required|confirm your age|age.restricted" to "Este contenido requiere iniciar sesión o verificar la edad.",
        "cancell?ed" to "Descarga cancelada."
    ).map { (re, msg) -> Pattern.compile(re, Pattern.CASE_INSENSITIVE) to msg }

    fun translate(t: Throwable): String {
        val text = t.message ?: t.toString()
        for ((pattern, friendly) in rules) {
            if (pattern.matcher(text).find()) return friendly
        }
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("ERROR") }
            ?: text.trim().lineSequence().firstOrNull()
            ?: "Error desconocido"
        return "Error inesperado: " + line.removePrefix("ERROR:").trim().take(180)
    }
}
