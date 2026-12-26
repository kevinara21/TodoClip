package com.example.universalmediainstaller.gallery

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.example.universalmediainstaller.convert.FFmpegRunner
import com.example.universalmediainstaller.editor.EditorRenderer
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Photo posts from TikTok and Instagram arrive as loose pictures and a song; this turns them back into one video. */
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
    fun toVideo(ctx: Context, files: List<File>, workDir: File, site: String, highlightMs: Long, onStarted: (Process) -> Unit, isStopped: () -> Boolean): File? {
        val photos = files.filter { it.extension.lowercase() in pictures }
        val song = (files - photos.toSet()).singleOrNull() ?: return null
        if (photos.isEmpty()) return null
        val audioMs = songLength(song) ?: return null

        workDir.deleteRecursively()
        workDir.mkdirs()
        // Plain names: titles may hold characters FFmpeg reads as patterns.
        val copies = photos.mapIndexed { i, f -> f.copyTo(File(workDir, "in$i.${f.extension.lowercase()}")) }
        val output = File(workDir, videoName(photos.first().nameWithoutExtension, site))
        val (fromMs, lengthMs) = excerpt(photos.size, audioMs, highlightMs)
        val plan = EditorRenderer.slideshow(copies, song, lengthMs, frameSize(sizesOf(photos)), workDir, output, fromMs)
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
    fun videoName(photoName: String, site: String = "TikTok"): String {
        val m = Regex("""^(\d+)(?:_\d+)?\s*(.*?)\s*(?:\[[^\[\]]*\])?$""").find(photoName) ?: return "$photoName.mp4"
        val title = m.groupValues[2].ifBlank { site }
        return "$title [${m.groupValues[1]}].mp4"
    }

    fun isSong(f: File) = f.extension.lowercase() !in pictures && songLength(f) != null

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

    private fun sizesOf(photos: List<File>) = photos.map { f ->
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, o)
        o.outWidth to o.outHeight
    }

    /**
     * The frame for pictures of different shapes, up to 1080 × 1920. The one that is tallest when all
     * are equally wide decides the shape, so a square cover does not shrink the vertical ones.
     */
    fun frameSize(sizes: List<Pair<Int, Int>>): Pair<Int, Int> {
        val known = sizes.filter { it.first > 0 && it.second > 0 }
        if (known.isEmpty()) return 1080 to 1920
        // Nothing taller than a phone screen: a long screenshot would leave the rest tiny.
        val shape = min(16 / 9.0, known.maxOf { it.second.toDouble() / it.first })
        val w = known.maxOf { it.first }.toDouble()
        val h = w * shape
        val scale = min(1.0, min(1080.0 / min(w, h), 1920.0 / max(w, h)))
        fun even(v: Double) = max(2, (v / 2).roundToInt() * 2)
        return even(w * scale) to even(h * scale)
    }

    /**
     * Instagram gives the whole song and TikTok only the part that plays. From a long one, takes where
     * it starts and how much: 4 s for each picture, from the [highlightMs] that Instagram suggests.
     */
    fun excerpt(photos: Int, songMs: Long, highlightMs: Long): Pair<Long, Long> {
        if (songMs <= 60_000) return 0L to songMs
        val length = max(15_000L, photos * 4000L).coerceAtMost(songMs)
        return highlightMs.coerceIn(0L, songMs - length) to length
    }

    /** From what gallery-dl wrote about the post. */
    fun highlightOf(info: File): Long = runCatching {
        JSONObject(info.readText()).optJSONArray("audio_timestamps")?.optLong(0) ?: 0L
    }.getOrDefault(0L)
}
