package com.example.universalmediainstaller.gallery

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.example.universalmediainstaller.convert.FFmpegRunner
import com.example.universalmediainstaller.editor.EditorRenderer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** TikTok photo posts arrive as loose pictures and a song; this turns them back into one video. */
object TikTokPhotos {
    private val short = Regex("""^https?://(?:v[mt]\.tiktok\.com|(?:www\.)?tiktok\.com/t)/""", RegexOption.IGNORE_CASE)
    private val photo = Regex("""^https?://(?:www\.|m\.)?tiktok\.com/[^?#]*/photo/\d+""", RegexOption.IGNORE_CASE)
    private val pictures = setOf("jpg", "jpeg", "png", "webp", "heic", "avif", "bmp")

    /** TikTok also links photo posts as /video/ with this type in the address. */
    fun isPhotoLink(url: String) = photo.containsMatchIn(url) || (url.contains("tiktok.com/") && url.contains("aweme_type=150"))
    fun isShortLink(url: String) = short.containsMatchIn(url)

    /** Blocking: short links say nothing about the post, so follow them to the real address. */
    fun isPhotoPost(url: String): Boolean {
        var at = url
        repeat(4) {
            if (isPhotoLink(at)) return true
            if (!isShortLink(at)) return false
            at = runCatching { redirectOf(at) }.getOrNull() ?: return false
        }
        return isPhotoLink(at)
    }

    private fun redirectOf(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            return c.getHeaderField("Location")?.let { URL(URL(url), it).toString() }
        } finally {
            c.disconnect()
        }
    }

    /**
     * Joins the pictures and the song of one post. Returns null when [files] are something else
     * or FFmpeg fails, and then the loose files are kept.
     */
    fun toVideo(ctx: Context, files: List<File>, workDir: File, onStarted: (Process) -> Unit, isStopped: () -> Boolean): File? {
        val photos = files.filter { it.extension.lowercase() in pictures }
        val song = (files - photos.toSet()).singleOrNull() ?: return null
        if (photos.isEmpty()) return null
        val audioMs = songLength(song) ?: return null

        workDir.deleteRecursively()
        workDir.mkdirs()
        // Plain names: titles may hold characters FFmpeg reads as patterns.
        val copies = photos.mapIndexed { i, f -> f.copyTo(File(workDir, "in$i.${f.extension.lowercase()}")) }
        val output = File(workDir, videoName(photos.first().nameWithoutExtension))
        val plan = EditorRenderer.slideshow(copies, song, audioMs, frameSize(photos), workDir, output)
        plan.lists.forEach { (f, text) -> f.writeText(text) }
        for (step in plan.steps) {
            if (isStopped()) return null
            val r = FFmpegRunner.run(ctx, step.args, onStarted)
            if (r.exitCode != 0) {
                if (!isStopped()) throw IllegalStateException(r.log.lines().takeLast(3).joinToString(" | ").take(400))
                return null
            }
        }
        return output.takeIf { it.length() > 0 }
    }

    /** "123_01 Title [file]" → "Title [123]". */
    fun videoName(photoName: String): String {
        val m = Regex("""^(\d+)(?:_\d+)?\s*(.*?)\s*(?:\[[^\[\]]*\])?$""").find(photoName) ?: return "$photoName.mp4"
        val title = m.groupValues[2].ifBlank { "TikTok" }
        return "$title [${m.groupValues[1]}].mp4"
    }

    /** Null when the file is not just sound. */
    private fun songLength(f: File): Long? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(f.absolutePath)
            if (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") null
            else mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: RuntimeException) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    /** Fits every picture, up to 1080 × 1920. */
    private fun frameSize(photos: List<File>): Pair<Int, Int> {
        var w = 0
        var h = 0
        for (f in photos) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, o)
            w = max(w, o.outWidth)
            h = max(h, o.outHeight)
        }
        if (w <= 0 || h <= 0) return 1080 to 1920
        val scale = min(1.0, min(1080.0 / min(w, h), 1920.0 / max(w, h)))
        fun even(v: Double) = max(2, (v / 2).roundToInt() * 2)
        return even(w * scale) to even(h * scale)
    }
}
